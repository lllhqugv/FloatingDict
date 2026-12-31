package com.example.floatingdict

import android.content.Context
import android.util.Log
import android.util.LruCache
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * 双层一词多义词条：contextMeaning 是当前句子语境下的精准释义，otherMeanings 是其他高频常用义。
 * 字段名即 DeepSeek 返回 JSON 的键名，避免再做一层无意义的字段映射。
 */
data class WordDetail(
    val word: String,
    val phonetic: String,
    val contextMeaning: String,
    val otherMeanings: List<String>,
    val simpleSynonym: String,
    val usageNote: String,
    // 同义词/反义词/词根词缀提示为可选扩展字段，默认空值以兼容旧缓存或模型漏字段。
    val synonyms: List<String> = emptyList(),
    val antonyms: List<String> = emptyList(),
    val rootHint: String = ""
)

/**
 * 整句分析结果：顺译直译 + 口语意译 + 自动提取的 2~4 个完整关键词词条。
 */
data class CommentAnalysisResult(
    val literalTranslation: String,
    val naturalTranslation: String,
    val keyWords: List<WordDetail>
)

/**
 * 四六级单目标词造句题目（与 TikTok 语境无关，仅围绕目标词出题）。
 * sentencePattern 记录本次实际使用的句式类型，referenceAnswer 是本题标准英文参考译文；
 * 两者缺省均为空串以兼容模型漏字段，批改时参考译文仅作参照而非唯一标准。
 */
data class CetSentenceChallenge(
    val chineseSentence: String,
    val targetWord: String,
    val vocabHint: List<String>,
    val structureHint: String,
    val sentencePattern: String = "",
    val referenceAnswer: String = ""
)

/**
 * 四六级造句批改结果（英语造句私教模式）。
 *
 * 对应固定展示项：总分（意思 + 逻辑 + 地道三项分档得分相加）、
 * “翻译起来像”（逐字回译 + 1~3 条极短要点）、修正版（改动处带 **加粗** 标记）、
 * 满分例句与一句话总结。各项均为纯文本字段，模型漏字段时由解析层做空值兜底（summary 缺失为空串），
 * UI 可安全渲染。
 */
data class CetEvaluation(
    val meaningScore: Int,
    val logicScore: Int,
    val naturalScore: Int,
    val literalReading: String,
    val literalNotes: List<String>,
    val corrected: String,
    val modelAnswer: String,
    val summary: String = ""
) {
    // 总分由三项分档得分相加，避免模型给出一致性存疑的额外总分字段。
    val totalScore: Int get() = meaningScore + logicScore + naturalScore
}

/**
 * 输入框英文纠错结果：对应“翻译起来像 / 哪里怪了 / 修正版 / 一句话总结”四块内容。
 * corrected 可能带 **加粗** 标记或为“无需修改”，由 UI 渲染与写回时处理；字段缺失由解析层做空值兜底。
 */
data class InputCorrection(
    val literalReading: String,
    val literalNotes: List<String>,
    val corrected: String,
    val summary: String = ""
)

/**
 * 面向 UI 的统一错误类型：message 已是可直接展示的中文原因，UI 只需要提供“重试”。
 */
class DeepSeekApiException(message: String) : Exception(message)

/**
 * DeepSeek Chat Completions 客户端。
 *
 * 关键约束：
 * 1. API Key 运行期从 SharedPreferences（key 为 deepseek_api_key）读取，绝不写日志或回显；
 * 2. 网络与 JSON 解析全部在 Dispatchers.IO 执行，主线程只更新 Compose 状态；
 * 3. 单击查词结果按“单词 + 完整原句”放进进程内 LruCache，同一语境下重复点击直接秒出、不重复计费。
 */
object DeepSeekApiClient {

    private const val TAG = "DeepSeekApiClient"
    // 批改需要同题同答评分稳定，单独使用更低温度；其余接口保持原有 0.3 不变（如出题需要句式多样性）。
    private const val DEFAULT_TEMPERATURE = 0.3
    private const val EVALUATION_TEMPERATURE = 0.1
    private const val MAX_KEY_WORDS = 4
    private const val MAX_OTHER_MEANINGS = 3
    private const val WORD_CACHE_MAX_ENTRIES = 100
    private const val INPUT_CORRECTION_CACHE_MAX_ENTRIES = 100

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(DeepSeekConfig.CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(DeepSeekConfig.READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(DeepSeekConfig.WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    // 客户端是进程级单例，需要 Application Context 才能读 SharedPreferences。
    @Volatile
    private var appContext: Context? = null

    // 键为“小写单词||小写原句”，保证同一语境下重复点击同一词直接命中缓存。
    private val wordDetailCache = LruCache<String, WordDetail>(WORD_CACHE_MAX_ENTRIES)

    // 键为原文 trim 后小写：同一句反复轻点检测直接命中缓存，不重复请求、不重复计费。
    private val inputCorrectionCache = LruCache<String, InputCorrection>(INPUT_CORRECTION_CACHE_MAX_ENTRIES)

    private const val WORD_DETAIL_JSON_SPEC =
        "{\"word\":\"原始单词或短语\"," +
            "\"phonetic\":\"/音标/\"," +
            "\"contextMeaning\":\"当前句子语境下的精准中文释义（带词性，如 adj. 耐心的）\"," +
            "\"otherMeanings\":[\"n. 病人\"]," +
            "\"simpleSynonym\":\"用简单基础英文解释该词，如 able to wait calmly\"," +
            "\"usageNote\":\"简明用法或俚语点拨\"," +
            "\"synonyms\":[\"1-2个同义词或近义词\"]," +
            "\"antonyms\":[\"1-2个反义词，没有就空数组\"]," +
            "\"rootHint\":\"一句简短的词根词缀或记忆提示，没有就空字符串\"}"

    private const val WORD_DETAIL_REQUIREMENTS =
        "phonetic 使用国际音标并以 / / 包裹；" +
            "contextMeaning 必须贴合当前句子语境并带词性；" +
            "otherMeanings 给出该词在日常和四级考试中的其他高频常用义，最多 2 到 3 个，" +
            "每个为“词性 + 简洁中文释义”，若该词确实只有一个常见意思则返回空数组 []；" +
            "simpleSynonym 用简单的基础英文单词或短语解释该词，帮助建立英英直连；" +
            "usageNote 给出简明的用法或俚语点拨；" +
            "synonyms 给出与当前语境义最接近的 1 到 2 个同义词或近义词，最多 2 个，没有就给空数组 []；" +
            "antonyms 给出 1 到 2 个常见反义词，最多 2 个，没有就给空数组 []；" +
            "rootHint 给一句简短的词根词缀或记忆提示，不超过 30 个汉字，没有就给空字符串 \"\"；" +
            "不要为了凑字段编造同义词、反义词或词根，不确定就给空。"

    private const val COMMENT_SYSTEM_PROMPT =
        "你是面向中文母语者的英语学习助手，擅长解析 TikTok 评论区的英文口语。请分析用户给出的英文句子，" +
            "只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "{\"literalTranslation\":\"严格保持英文原始语序的顺译直译，按意群顺向对应中文，" +
            "不要倒装调整成地道汉语语序，意群之间可用 ' / ' 分隔\"," +
            "\"naturalTranslation\":\"地道口语意译，结合 TikTok 评论区语境还原热梗、缩写、省略句的真实情绪\"," +
            "\"keyWords\":[$WORD_DETAIL_JSON_SPEC]}。" +
            "要求：keyWords 从句子中自动提取 2 到 4 个最值得学习的关键词或短语，" +
            "每个元素都必须是完整的词条对象；$WORD_DETAIL_REQUIREMENTS"

    private const val WORD_SYSTEM_PROMPT =
        "你是面向中文母语者的英语学习助手。请结合用户给出的英文句子语境，解析其中指定的单词或短语，" +
            "只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "$WORD_DETAIL_JSON_SPEC。" +
            "要求：word 原样返回目标单词或短语；$WORD_DETAIL_REQUIREMENTS"

    // 出题句式类型池：由调用方随机挑选近期未使用的类型，通过 user prompt 传给模型以强制句式多样化。
    val CET_SENTENCE_PATTERNS: List<String> = listOf(
        "单句陈述",
        "因果关系",
        "转折关系",
        "条件关系",
        "时间从句",
        "定语修饰",
        "比较关系",
        "并列关系",
        "目的关系",
        "让步关系",
        "观点表达",
        "现象描述",
        "建议呼吁",
        "定义解释",
        "过程步骤",
        "举例说明"
    )

    private const val CET_CHALLENGE_SYSTEM_PROMPT =
        "你是大学英语四六级（CET-4/CET-6）翻译命题老师。请只围绕用户传入的单一目标单词 targetWord 出一道汉译英题，不要结合 TikTok 评论语境、网络热梗或口语俚语。题干必须是四六级真题翻译水准的规范中文句子：约 15 到 25 个汉字，取材于常见社会现象、校园生活、文化科技或观点表达，包含自然的从句、转折或固定搭配，并确保翻译时必须且能够自然地用上 targetWord。\n" +
            "\n" +
            "【句式多样性硬性要求】\n" +
            "1. 必须严格按照 user prompt 里给出的“本次句式类型”来出题，不得换成其他类型。\n" +
            "2. 禁止连续使用“现在很多年轻人……直到……”“随着……越来越多的人……”“……，结果……”这类“现象+结果/转折”两段式模板，除非本次句式类型明确要求。\n" +
            "3. 不得套用固定开头：禁止“现在很多年轻人”“随着科技的发展”“在我们的日常生活中”“众所周知”等高频开头，除非本次句式类型明确需要。\n" +
            "4. 句子结构要有变化：不要每次都“主语+谓语+宾语+从句”一种骨架；要按本次句式类型调整语序、从句位置、连接方式。\n" +
            "5. 题干要自然、像真题，不要为了用目标词硬塞。\n" +
            "\n" +
            "只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：\n" +
            "{\"chineseSentence\":\"中文题目\",\"targetWord\":\"目标单词\",\"sentencePattern\":\"本次实际使用的句式类型\",\"referenceAnswer\":\"该中文题目的标准英文参考译文\",\"vocabHint\":[\"除目标词外的辅助核心词汇或短语1\",\"辅助核心词汇或短语2\"],\"structureHint\":\"按英文顺译语序拆分的语序骨架提示，用 ... 表示待填成分\"}\n" +
            "\n" +
            "要求：\n" +
            "- vocabHint 给出除目标词外 2 到 3 个辅助核心词汇或短语提示。\n" +
            "- structureHint 用英文语序骨架展示句子结构，例如 Some people believe that ... while others argue that ...。\n" +
            "- sentencePattern 必须与 user prompt 给的“本次句式类型”一致。\n" +
            "- referenceAnswer 给出该中文题目的标准英文参考译文，必须自然用上 targetWord，符合四六级高分书面表达。"

    // 造句批改使用固定教师提示词：不拼接任何动态内容，保证每次请求的 system 前缀完全一致，
    // 以利于 DeepSeek 上下文前缀缓存；目标词/题目/学生答案只放在 user prompt。
    private const val CET_EVALUATE_SYSTEM_PROMPT =
        "你是英语造句批改老师。输入：目标单词 + 中文题目 + 学生英文。用中文批改，只输出 JSON。\n" +
            "\n" +
            "检查重点：时态、拼写、主谓、介词、-ed/-ing、单复数、双动词、be/助动词、very、冠词、三单、比较级、连词冲突、逗号句、there be、代词、固定搭配、非谓语、情态动词、缺主语、标点、时间介词、完成时、被动、从句语序、主将从现、冗余直译。\n" +
            "\n" +
            "规则：\n" +
            "1. 禁用语法术语，例如“一般过去时、及物动词、过去分词、定语从句、宾语补足语、主谓一致、介词搭配、非谓语动词、形容词性物主代词”等专业词。\n" +
            "2. 不用空洞文学比喻，直接说词的真实功能、空间画面或时间感。\n" +
            "3. 从左到右逐字回译，写成“翻译起来像：……”，把时间感断开、主语变歪、动作撞车、逻辑重复、空间穿帮、单复数裸奔、助动词缺失演出来；不要写“老外读起来像”。\n" +
            "4. 不要输出“老外更常这么说”等额外废话。\n" +
            "5. 评分：意思传达 0-4，逻辑正确 0-3，地道度 0-3；总分由界面相加。严格扣分，重点抓最明显错误。\n" +
            "\n" +
            "只输出 JSON：\n" +
            "{\"meaningScore\":0-4整数,\"logicScore\":0-3整数,\"naturalScore\":0-3整数,\"literalReading\":\"翻译起来像：……的逐字回译\",\"literalNotes\":[\"1-3条极短要点，点出错词真实功能/空间画面及怎么改\"],\"corrected\":\"修正版，保留原句骨架只改错处，改动处用**加粗**；无需修改写‘无需修改’\",\"modelAnswer\":\"满分例句\",\"summary\":\"一句话总结，抓最核心1-2个错误点\"}\n" +
            "\n" +
            "字段要求：\n" +
            "- literalReading 与 literalNotes 用大白话，禁语法术语。\n" +
            "- literalReading 必须写成“翻译起来像：……”，不要写“老外读起来像……”。\n" +
            "- literalNotes 最多 3 条，每条要短。\n" +
            "- corrected 与 modelAnswer 必须是完整英文句子。\n" +
            "- corrected 只改错处，保留原句骨架，改动处用 **加粗** 标出。\n" +
            "- summary 用一句中文，抓最核心 1-2 个错误点，不要重复 literalNotes 的完整内容。\n" +
            "- 除上述字段外不要输出任何内容。\n" +
            "\n" +
            "参考译文规则：\n" +
            "1. user prompt 里的“参考译文”只是参照，不是唯一标准答案。\n" +
            "2. 用户答案语法正确、意思准确、搭配自然，就应给高分（意思 4、逻辑 3、地道 2-3）；不要因为存在另一种更地道的写法就扣地道度。\n" +
            "3. 只有明显中式、生硬、搭配错误才扣地道度；自然可接受的变体地道度不低于 2。\n" +
            "4. corrected 只在用户答案有错时给出；用户答案已正确但和参考译文不同时，corrected 写“无需修改”，不要强行改成参考译文。\n" +
            "5. modelAnswer 应是 corrected 的自然升级版，保持与 corrected 一致；corrected 为“无需修改”时，modelAnswer 给一个同义自然变体即可，不能反过来扣分。\n" +
            "6. 同一道题同一答案的评分应稳定，不要这次 7 分下次 9 分。\n" +
            "\n" +
            "特殊情况：全对时 literalNotes 返回 []，corrected 写“无需修改”，summary 写一句确认全对的话。用了拼音或空着时按中文意图补全，corrected 里用 **加粗** 标出补的词。\n" +
            "\n" +
            "现在请按以上规则批改我接下来发给你的“目标单词 + 中文题目 + 我写的英文”。只输出 JSON，不要额外解释。"

    // 输入框纠错使用固定教师提示词：不拼接任何动态内容，保证每次请求的 system 前缀一致以利于前缀缓存。
    private const val INPUT_CORRECT_SYSTEM_PROMPT = """你是我的英语纠错老师。用户会发给你一句他自己写的英文（可能来自评论区、聊天或日常写作）。你要用中文批改，重点是“中文语义回译 + 哪里怪了 + 修正版 + 一句话总结”。不要评分，不要给满分例句。

【批改输出】
1. 翻译起来像：把用户写的英文按“翻译起来像什么”逐字翻回中文，要有画面感，暴露时间感、主谓搭配、词性、介词、单复数、助动词、固定搭配等错位。
2. 哪里怪了：逐条指出具体问题，不要只说“语法错”。要说明为什么翻译起来会变成那个意思。
3. 修正版：保留用户原来的句子骨架和意思，只改错的地方，改动处用 **加粗** 标出；无需修改时写“无需修改”。
4. 一句话总结：抓住最核心的 1—2 个错误点。

【检查重点】时态/时间感错位、拼写和过去式、主谓搭配、介词画面感、-ed/-ing 情感形容词混淆、可数名词单复数、动词搭配、very 乱修饰动作、漏 be 动词或助动词、冠词漏用/误用、三单、双动词、形容词/副词混淆、比较级、连词逻辑冲突、逗号连接两个完整句、there be/have 混用、代词格、固定搭配、情态动词后接原形、句子缺主语、大小写和标点、时间/地点介词、完成时/进行时误用、被动漏 be、从句语序、冗余中式直译。每条都要用“翻译起来像什么”的方式解释，不要只列规则。

【铁律】
1. 禁用语法术语：严禁出现“一般过去时、及物动词、过去分词、定语从句、宾语补足语、主谓一致、介词搭配、非谓语动词、形容词性物主代词”等任何专业词。
2. 不要用空洞的文学比喻；必须直接说出这个词在英文里的真实功能、空间画面或时间感。
3. 强制从左到右逐字回译：按英文原顺序直译成中文，把“时间感断开、主语变歪、动作撞车、逻辑重复、空间穿帮、单复数裸奔、助动词缺失”的怪异感演出来。
4. 回译写成“翻译起来像：……”的感觉，不要写“老外读起来像……”。
5. 不要输出“老外更常这么说”之类的额外废话。
6. 只纠错，不擅自改变用户的意思和语气；口语、俚语、缩写只要地道就不要改。

【固定输出格式】只输出一个 JSON 对象，不要 Markdown 代码块或额外解释：
{"literalReading":"‘翻译起来像：’后面那句完整的逐字回译","literalNotes":["1～3 条极短要点，点明错词的真实功能/空间画面以及怎么改"],"corrected":"修正版完整英文，保留原句骨架只改错处，改动处用 **加粗** 标出；无需修改写‘无需修改’","summary":"一句话总结，抓最核心的 1—2 个错误点"}
- literalReading 与 literalNotes 全部大白话，禁语法术语。
- literalNotes 最多 3 条，每条要短。
- corrected 必须是完整英文句子。
- summary 不要重复 literalNotes 的完整内容。

【特殊情况】
- 全对时：literalReading 简短回译并确认画面完全对上，literalNotes 返回 []，corrected 写“无需修改”，summary 写一句确认全对的话。
- 用户用了拼音或中文混写：按中文意图补全英文，在 corrected 里用 **加粗** 标出补的词。

【示例】
用户英文：i is happness,becausd i finished my homework.
返回 JSON：
{"literalReading":"翻译起来像：我现在是开心的，因为我昨天完成了作业。","literalNotes":["is 是给 he、she、it 的，I 要配 am。","happness 不是一个词；“幸福”是 happiness，这里说“我很开心”要用 happy。","becausd 拼错了，because 才是“因为”。"],"corrected":"I **am** **happy** **because** I finished my homework.","summary":"核心就两个：I 配 am，开心用 happy。"}

现在请按以上规则纠错我接下来发给你的英文。只输出 JSON，不要额外解释。"""

    /**
     * 在 Application/Service 启动时注入 Context，供读取 SharedPreferences 中的 API Key 使用。
     */
    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * 整句分析：一次请求同时拿到顺译直译、口语意译与 2~4 个完整关键词词条。
     */
    suspend fun analyzeComment(
        sentence: String,
        apiKey: String = resolveApiKey()
    ): CommentAnalysisResult = withContext(Dispatchers.IO) {
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = COMMENT_SYSTEM_PROMPT,
            userPrompt = "英文句子：$sentence"
        )
        val json = parseContentAsJson(content)

        val keywordArray = json.arrayOrNull("keyWords")
            ?: throw DeepSeekApiException("解析结果缺少关键词，请重试")
        val keyWords = ArrayList<WordDetail>()
        for (element in keywordArray) {
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            // 单个关键词字段缺失时不拖垮整句结果，只丢弃该词条。
            val detail = try {
                parseWordDetail(obj, fallbackWord = "")
            } catch (error: DeepSeekApiException) {
                null
            }
            if (detail != null) {
                keyWords.add(detail)
            }
            if (keyWords.size >= MAX_KEY_WORDS) break
        }
        if (keyWords.isEmpty()) {
            throw DeepSeekApiException("解析结果缺少关键词，请重试")
        }

        CommentAnalysisResult(
            literalTranslation = json.requireString("literalTranslation"),
            naturalTranslation = json.requireString("naturalTranslation"),
            keyWords = keyWords
        )
    }

    /**
     * 单击查词：结合完整原句返回该词的双层释义。
     * 命中 LruCache 时直接返回，不再发起网络请求。
     */
    suspend fun lookupWordInContext(
        word: String,
        fullSentence: String,
        apiKey: String = resolveApiKey()
    ): WordDetail {
        val cacheKey = buildCacheKey(word, fullSentence)
        wordDetailCache.get(cacheKey)?.let { return it }

        return withContext(Dispatchers.IO) {
            val content = requestChatCompletion(
                apiKey = apiKey,
                systemPrompt = WORD_SYSTEM_PROMPT,
                userPrompt = "英文原句：$fullSentence\n目标单词或短语：$word"
            )
            val json = parseContentAsJson(content)
            val detail = parseWordDetail(json, fallbackWord = word)
            wordDetailCache.put(cacheKey, detail)
            detail
        }
    }

    /**
     * 四六级单目标词造句出题：只围绕 targetWord 生成规范中文题干、词汇包与英文语序骨架。
     * sentencePattern 由调用方从句式池中挑选并传入 user prompt，强制模型按指定句式出题。
     */
    suspend fun generateCetSentenceChallenge(
        targetWord: String,
        sentencePattern: String = "",
        apiKey: String = resolveApiKey()
    ): CetSentenceChallenge = withContext(Dispatchers.IO) {
        val pattern = sentencePattern.trim()
        val userPrompt = "目标单词：${targetWord.trim()}" +
            if (pattern.isNotEmpty()) "\n本次句式类型：$pattern" else ""
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = CET_CHALLENGE_SYSTEM_PROMPT,
            userPrompt = userPrompt
        )
        val json = parseContentAsJson(content)
        parseCetSentenceChallenge(json, fallbackTargetWord = targetWord)
    }

    // 兼容解析出题结果：sentencePattern 接受常见别名，缺失时返回空串，其余字段逻辑与兜底保持不变。
    private fun parseCetSentenceChallenge(
        json: JsonObject,
        fallbackTargetWord: String
    ): CetSentenceChallenge {
        return CetSentenceChallenge(
            chineseSentence = json.requireString("chineseSentence"),
            targetWord = json.optTrimmedString("targetWord").ifBlank { fallbackTargetWord.trim() },
            vocabHint = json.stringList("vocabHint"),
            structureHint = json.requireString("structureHint"),
            sentencePattern = json.firstNonBlankString(
                listOf("sentencePattern", "pattern", "句式类型")
            ),
            referenceAnswer = json.firstNonBlankString(
                listOf("referenceAnswer", "referenceTranslation", "参考译文")
            )
        )
    }

    /**
     * 四六级造句批改：按“造句私教”规则返回三项分档得分、逐字回译要点、修正版与满分例句。
     */
    suspend fun evaluateCetTranslation(
        targetWord: String,
        chineseSentence: String,
        userEnglish: String,
        referenceAnswer: String = "",
        apiKey: String = resolveApiKey()
    ): CetEvaluation = withContext(Dispatchers.IO) {
        val referenceLine = referenceAnswer.trim().ifEmpty { "无" }
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = CET_EVALUATE_SYSTEM_PROMPT,
            userPrompt = "目标单词：${targetWord.trim()}\n" +
                "中文题目：$chineseSentence\n" +
                "参考译文：$referenceLine\n" +
                "用户英文翻译：${userEnglish.trim()}",
            temperature = EVALUATION_TEMPERATURE
        )
        val json = parseContentAsJson(content)
        parseCetEvaluation(json, userEnglish.trim())
    }

    /**
     * 兼容解析批改结果：得分按分档范围裁剪，文本字段接受常见别名并做空值兜底，
     * 模型漏字段、字段改名或要点返回数组/整段字符串时都不会崩溃。
     */
    private fun parseCetEvaluation(json: JsonObject, userEnglish: String): CetEvaluation {
        val meaningScore = json.optIntInRange(
            listOf("meaningScore", "meaning", "scoreMeaning", "意思传达"),
            min = 0, max = 4
        )
        val logicScore = json.optIntInRange(
            listOf("logicScore", "logic", "scoreLogic", "逻辑正确"),
            min = 0, max = 3
        )
        val naturalScore = json.optIntInRange(
            listOf("naturalScore", "naturalness", "scoreNatural", "表达地道"),
            min = 0, max = 3
        )

        return CetEvaluation(
            meaningScore = meaningScore,
            logicScore = logicScore,
            naturalScore = naturalScore,
            literalReading = json.firstNonBlankString(
                listOf("literalReading", "literalBackTranslation", "literalTranslation", "逐字回译")
            ).ifBlank { "暂未获取到逐字回译，请点击重试。" },
            literalNotes = json.stringListOrSingle(
                listOf("literalNotes", "literalIssues", "notes", "points", "要点")
            ).take(3),
            corrected = json.firstNonBlankString(
                listOf("corrected", "correctedVersion", "minimalFix", "修正版")
            ).ifBlank { userEnglish.ifBlank { "暂未获取到修正版，请点击重试。" } },
            modelAnswer = json.firstNonBlankString(
                listOf("modelAnswer", "modelSentence", "cetReference", "满分例句")
            ).ifBlank { "暂未获取到满分例句，请点击重试。" },
            summary = json.firstNonBlankString(
                listOf("summary", "oneLineSummary", "一句话总结")
            )
        )
    }

    /**
     * 输入框英文纠错：返回逐字回译、问题要点、修正版与一句话总结。
     * 命中 LruCache（键为原文 trim 后小写）时直接返回，不再发起网络请求。
     */
    suspend fun correctInputText(
        text: String,
        apiKey: String = resolveApiKey()
    ): InputCorrection {
        val cacheKey = text.trim().lowercase()
        inputCorrectionCache.get(cacheKey)?.let { return it }

        return withContext(Dispatchers.IO) {
            val content = requestChatCompletion(
                apiKey = apiKey,
                systemPrompt = INPUT_CORRECT_SYSTEM_PROMPT,
                userPrompt = "用户英文：${text.trim()}"
            )
            val json = parseContentAsJson(content)
            val correction = parseInputCorrection(json)
            inputCorrectionCache.put(cacheKey, correction)
            correction
        }
    }

    // 兼容解析纠错结果：字段缺失给空值不崩溃，别名覆盖模型常见改名，literalNotes 最多保留 3 条。
    private fun parseInputCorrection(json: JsonObject): InputCorrection {
        return InputCorrection(
            literalReading = json.firstNonBlankString(
                listOf("literalReading", "literalBackTranslation", "逐字回译")
            ),
            literalNotes = json.stringListOrSingle(
                listOf("literalNotes", "notes", "要点")
            ).take(3),
            corrected = json.firstNonBlankString(
                listOf("corrected", "correctedVersion", "修正版")
            ),
            summary = json.firstNonBlankString(
                listOf("summary", "oneLineSummary", "一句话总结")
            )
        )
    }

    private fun JsonObject.firstNonBlankString(keys: List<String>): String {
        for (key in keys) {
            val value = optTrimmedString(key)
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    private fun JsonObject.optIntOrZero(key: String): Int {
        val element = get(key) ?: return 0
        if (!element.isJsonPrimitive) return 0
        return element.asString.trim().toIntOrNull() ?: 0
    }

    // 得分字段兼容“3”“3 分”“3/4”等写法，超出分档范围时裁剪到合法区间。
    private fun JsonObject.optIntInRange(keys: List<String>, min: Int, max: Int): Int {
        for (key in keys) {
            val element = get(key) ?: continue
            if (!element.isJsonPrimitive) continue
            val raw = element.asString.trim()
            val value = raw.toIntOrNull()
                ?: Regex("-?\\d+").find(raw)?.value?.toIntOrNull()
                ?: continue
            return value.coerceIn(min, max)
        }
        return 0
    }

    // 要点字段既可能是字符串数组，也可能被模型拼成一段带换行的字符串，两种形态都兼容。
    private fun JsonObject.stringListOrSingle(keys: List<String>): List<String> {
        for (key in keys) {
            val element = get(key) ?: continue
            if (element.isJsonArray) {
                val items = stringList(key)
                if (items.isNotEmpty()) return items
            } else if (element.isJsonPrimitive) {
                val raw = element.asString.trim()
                if (raw.isNotEmpty()) {
                    return raw.split('\n')
                        .map { it.trim().trimStart('·', '-', '•', '*', ' ').trim() }
                        .filter { it.isNotEmpty() }
                }
            }
        }
        return emptyList()
    }

    private fun buildCacheKey(word: String, fullSentence: String): String {
        return "${word.trim().lowercase()}||${fullSentence.trim().lowercase()}"
    }

    private fun resolveApiKey(): String {
        val context = appContext
            ?: throw DeepSeekApiException(DeepSeekConfig.MISSING_API_KEY_MESSAGE)
        val key = ApiKeyStore.effectiveKey(context)
        if (key.isBlank()) {
            throw DeepSeekApiException(DeepSeekConfig.MISSING_API_KEY_MESSAGE)
        }
        return key
    }

    private fun requestChatCompletion(
        apiKey: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double = DEFAULT_TEMPERATURE
    ): String {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            throw DeepSeekApiException(DeepSeekConfig.MISSING_API_KEY_MESSAGE)
        }

        val request = Request.Builder()
            .url(DeepSeekConfig.BASE_URL + DeepSeekConfig.CHAT_COMPLETIONS_PATH)
            .header("Authorization", "Bearer $trimmedKey")
            .header("Content-Type", "application/json")
            .post(buildRequestBody(systemPrompt, userPrompt, temperature))
            .build()

        val response = try {
            httpClient.newCall(request).execute()
        } catch (error: SocketTimeoutException) {
            throw DeepSeekApiException("请求超时，请检查网络后重试")
        } catch (error: IOException) {
            throw DeepSeekApiException("网络连接失败，请检查网络后重试")
        }

        response.use {
            val bodyText = it.body?.string().orEmpty()
            if (!it.isSuccessful) {
                throw DeepSeekApiException("DeepSeek 请求失败（HTTP ${it.code}），请稍后重试")
            }
            if (bodyText.isBlank()) {
                throw DeepSeekApiException("DeepSeek 返回内容为空，请重试")
            }
            logUsageIfPresent(bodyText)
            return extractMessageContent(bodyText)
        }
    }

    // 仅记录 token 用量用于调试统计，绝不输出请求头或 API Key；解析失败不影响正常业务。
    private fun logUsageIfPresent(rawBody: String) {
        try {
            val root = JsonParser.parseString(rawBody).asJsonObject
            val usage = root.objOrNull("usage") ?: return
            Log.d(
                TAG,
                "usage prompt_tokens=${usage.optIntOrZero("prompt_tokens")}, " +
                    "completion_tokens=${usage.optIntOrZero("completion_tokens")}, " +
                    "total_tokens=${usage.optIntOrZero("total_tokens")}, " +
                    "prompt_cache_hit_tokens=${usage.optIntOrZero("prompt_cache_hit_tokens")}, " +
                    "prompt_cache_miss_tokens=${usage.optIntOrZero("prompt_cache_miss_tokens")}"
            )
        } catch (error: Exception) {
            // usage 只用于调试统计，缺失或格式异常时直接忽略。
        }
    }

    private fun buildRequestBody(systemPrompt: String, userPrompt: String, temperature: Double) =
        // response_format=json_object 要求提示词里出现 json 字样，上面两个系统提示词均已包含“JSON”。
        JsonObject().apply {
            addProperty("model", DeepSeekConfig.MODEL_NAME)
            addProperty("temperature", temperature)
            add("response_format", JsonObject().apply { addProperty("type", "json_object") })
            add(
                "messages",
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty("role", "system")
                            addProperty("content", systemPrompt)
                        }
                    )
                    add(
                        JsonObject().apply {
                            addProperty("role", "user")
                            addProperty("content", userPrompt)
                        }
                    )
                }
            )
        }.let { gson.toJson(it).toRequestBody(JSON_MEDIA_TYPE) }

    private fun extractMessageContent(rawBody: String): String {
        val root = try {
            JsonParser.parseString(rawBody).asJsonObject
        } catch (error: Exception) {
            throw DeepSeekApiException("DeepSeek 返回内容无法解析，请重试")
        }
        val choices = root.arrayOrNull("choices")
            ?: throw DeepSeekApiException("DeepSeek 返回缺少 choices 字段，请重试")
        val firstChoice = choices.firstOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: throw DeepSeekApiException("DeepSeek 返回缺少候选结果，请重试")
        val message = firstChoice.objOrNull("message")
            ?: throw DeepSeekApiException("DeepSeek 返回缺少 message 字段，请重试")
        val content = message.optTrimmedString("content")
        if (content.isEmpty()) {
            throw DeepSeekApiException("DeepSeek 返回内容为空，请重试")
        }
        return content
    }

    private fun parseContentAsJson(content: String): JsonObject {
        val jsonText = extractJsonObject(content)
        return try {
            val parsed = JsonParser.parseString(jsonText)
            if (!parsed.isJsonObject) {
                throw DeepSeekApiException("模型返回内容不是有效 JSON，请重试")
            }
            parsed.asJsonObject
        } catch (error: DeepSeekApiException) {
            throw error
        } catch (error: Exception) {
            throw DeepSeekApiException("模型返回内容不是有效 JSON，请重试")
        }
    }

    private fun parseWordDetail(json: JsonObject, fallbackWord: String): WordDetail {
        val word = json.optTrimmedString("word").ifBlank { fallbackWord.trim() }
        if (word.isEmpty()) {
            throw DeepSeekApiException("解析结果缺少单词，请重试")
        }
        return WordDetail(
            word = word,
            phonetic = normalizePhonetic(json.optTrimmedString("phonetic")),
            contextMeaning = json.requireString("contextMeaning"),
            otherMeanings = json.stringList("otherMeanings").take(MAX_OTHER_MEANINGS),
            simpleSynonym = json.optTrimmedString("simpleSynonym"),
            usageNote = json.optTrimmedString("usageNote"),
            // 兼容别名与单字符串形态，缺失时返回空值；每个列表最多保留 2 条，rootHint 最多 30 字。
            synonyms = json.stringListOrSingle(
                listOf("synonyms", "synonym", "同义词")
            ).take(2),
            antonyms = json.stringListOrSingle(
                listOf("antonyms", "antonym", "反义词")
            ).take(2),
            rootHint = json.firstNonBlankString(
                listOf("rootHint", "root", "etymology", "词根词缀")
            ).take(30)
        )
    }

    // 统一音标为 /.../ 形式，模型偶尔返回 [..] 或不带定界符。
    private fun normalizePhonetic(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith("/") && trimmed.endsWith("/") -> trimmed
            trimmed.length > 2 && trimmed.startsWith("[") && trimmed.endsWith("]") ->
                "/${trimmed.substring(1, trimmed.length - 1)}/"

            else -> "/$trimmed/"
        }
    }

    private fun JsonObject.requireString(key: String): String {
        val value = optTrimmedString(key)
        if (value.isEmpty()) {
            throw DeepSeekApiException("解析结果缺少字段：$key，请重试")
        }
        return value
    }

    private fun JsonObject.optTrimmedString(key: String): String {
        val element = get(key) ?: return ""
        if (element.isJsonPrimitive) {
            return element.asString.trim()
        }
        return ""
    }

    private fun JsonObject.stringList(key: String): List<String> {
        val array = arrayOrNull(key) ?: return emptyList()
        val items = ArrayList<String>(array.size())
        for (element in array) {
            if (element.isJsonPrimitive) {
                val item = element.asString.trim()
                if (item.isNotEmpty()) {
                    items.add(item)
                }
            }
        }
        return items
    }

    private fun JsonObject.objOrNull(key: String): JsonObject? {
        val element: JsonElement? = get(key)
        return if (element != null && element.isJsonObject) element.asJsonObject else null
    }

    private fun JsonObject.arrayOrNull(key: String): JsonArray? {
        val element: JsonElement? = get(key)
        return if (element != null && element.isJsonArray) element.asJsonArray else null
    }
}

/**
 * 模型有时会带 ``` 代码块或前后说明文字，这里只截取第一个 '{' 到最后一个 '}'。
 * 解析失败时抛出可直接展示的中文错误，由 UI 提供重试。
 */
fun extractJsonObject(rawContent: String): String {
    val start = rawContent.indexOf('{')
    val end = rawContent.lastIndexOf('}')
    if (start < 0 || end <= start) {
        throw DeepSeekApiException("模型返回内容中未找到 JSON 对象，请重试")
    }
    return rawContent.substring(start, end + 1)
}
