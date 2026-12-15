package com.example.floatingdict

import android.content.Context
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
    val usageNote: String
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
 */
data class CetSentenceChallenge(
    val chineseSentence: String,
    val targetWord: String,
    val vocabHint: List<String>,
    val structureHint: String
)

/**
 * 四六级造句批改结果：目标词用法检查 + 保底微调版 + 高分参考译文 + 教练详细点评。
 *
 * 教练点评拆成“亮点肯定 / 改进解析 / 下次小建议”三个独立字段，默认值为空字符串，
 * 这样旧缓存或模型漏字段时 UI 仍可安全渲染。
 */
data class CetEvaluation(
    val targetWordCheck: String,
    val minimalFix: String,
    val cetReference: String,
    val feedbackHighlight: String = "",
    val feedbackImprovement: String = "",
    val feedbackNextTip: String = ""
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

    private const val MAX_KEY_WORDS = 4
    private const val MAX_OTHER_MEANINGS = 3
    private const val WORD_CACHE_MAX_ENTRIES = 100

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

    private const val WORD_DETAIL_JSON_SPEC =
        "{\"word\":\"原始单词或短语\"," +
            "\"phonetic\":\"/音标/\"," +
            "\"contextMeaning\":\"当前句子语境下的精准中文释义（带词性，如 adj. 耐心的）\"," +
            "\"otherMeanings\":[\"n. 病人\"]," +
            "\"simpleSynonym\":\"用简单基础英文解释该词，如 able to wait calmly\"," +
            "\"usageNote\":\"简明用法或俚语点拨\"}"

    private const val WORD_DETAIL_REQUIREMENTS =
        "phonetic 使用国际音标并以 / / 包裹；" +
            "contextMeaning 必须贴合当前句子语境并带词性；" +
            "otherMeanings 给出该词在日常和四级考试中的其他高频常用义，最多 2 到 3 个，" +
            "每个为“词性 + 简洁中文释义”，若该词确实只有一个常见意思则返回空数组 []；" +
            "simpleSynonym 用简单的基础英文单词或短语解释该词，帮助建立英英直连；" +
            "usageNote 给出简明的用法或俚语点拨。"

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

    private const val CET_CHALLENGE_SYSTEM_PROMPT =
        "你是大学英语四六级（CET-4/CET-6）翻译命题老师。请只围绕用户传入的单一目标单词 targetWord 出一道汉译英题，" +
            "不要结合 TikTok 评论语境、网络热梗或口语俚语。题干必须是四六级真题翻译水准的规范中文句子：" +
            "约 15 到 25 个汉字，取材于常见社会现象、校园生活、文化科技或观点表达，" +
            "包含自然的从句、转折或固定搭配，并确保翻译时必须且能够自然地用上 targetWord。" +
            "只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "{\"chineseSentence\":\"中文题目\"," +
            "\"targetWord\":\"目标单词\"," +
            "\"vocabHint\":[\"除目标词外的辅助核心词汇或短语1\",\"辅助核心词汇或短语2\"]," +
            "\"structureHint\":\"按英文顺译语序拆分的语序骨架提示，用 ... 表示待填成分\"}。" +
            "要求：vocabHint 给出除目标词外 2 到 3 个辅助核心词汇或短语提示；" +
            "structureHint 用英文语序骨架展示句子结构，例如 Some people believe that ... while others argue that ...。"

    private const val CET_EVALUATE_SYSTEM_PROMPT =
        "你是一位耐心、专业的中文英语学习教练，负责批改大学英语四六级（CET-4/CET-6）汉译英练习。" +
            "请以鼓励为主、讲解具体的方式批改用户针对给定中文题目写出的英文翻译，重点检查目标单词 targetWord 是否使用正确、地道，" +
            "同时兼顾语法、时态、语序、搭配与书面表达。不要只说“正确/错误”，要给出原因和可执行的改法。" +
            "只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "{\"targetWordCheck\":\"目标词用法检查：明确判断目标词在用户译文中的使用是否正确，" +
            "逐项说明词性、固定搭配、主谓一致或上下文逻辑是否恰当，并给出简短理由（2 到 3 句中文）\"," +
            "\"minimalFix\":\"保底微调版：尽量保留用户原本的选词与句型结构，只修正语法、时态、单复数、介词或搭配瑕疵，输出一句完整自然的英文\"," +
            "\"cetReference\":\"四六级高分参考译文：符合四六级翻译高分标准的自然书面英文表达，必要时可在译文后用中文补充 1 个常见地道替换句型\"," +
            "\"detailedFeedback\":{\"highlight\":\"亮点肯定：具体指出用户这句译文里写得自然、准确或有想法的地方，1 到 2 句中文\"," +
            "\"improvement\":\"改进解析：具体说明哪里存在语法、语序、词性或搭配偏差，以及为什么这样改更符合英文习惯，2 到 3 句中文\"," +
            "\"nextTip\":\"下次小建议：给出一句简短、可落地的练习或改写建议，语气温和不打击积极性\"}}。" +
            "要求：所有点评使用中文，minimalFix 与 cetReference 主体必须为完整英文句子；" +
            "字段内容要具体、有层次，避免“正确/错误/很好”之类敷衍结论。"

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
     */
    suspend fun generateCetSentenceChallenge(
        targetWord: String,
        apiKey: String = resolveApiKey()
    ): CetSentenceChallenge = withContext(Dispatchers.IO) {
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = CET_CHALLENGE_SYSTEM_PROMPT,
            userPrompt = "目标单词：${targetWord.trim()}"
        )
        val json = parseContentAsJson(content)
        CetSentenceChallenge(
            chineseSentence = json.requireString("chineseSentence"),
            targetWord = json.optTrimmedString("targetWord").ifBlank { targetWord.trim() },
            vocabHint = json.stringList("vocabHint"),
            structureHint = json.requireString("structureHint")
        )
    }

    /**
     * 四六级造句批改：重点点评目标词用法，并给出保底微调版与高分参考译文。
     */
    suspend fun evaluateCetTranslation(
        targetWord: String,
        chineseSentence: String,
        userEnglish: String,
        apiKey: String = resolveApiKey()
    ): CetEvaluation = withContext(Dispatchers.IO) {
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = CET_EVALUATE_SYSTEM_PROMPT,
            userPrompt = "目标单词：${targetWord.trim()}\n" +
                "中文题目：$chineseSentence\n" +
                "用户英文翻译：${userEnglish.trim()}"
        )
        val json = parseContentAsJson(content)
        parseCetEvaluation(json, userEnglish.trim())
    }

    /**
     * 兼容解析批改结果：核心字段接受常见别名并做空值兜底，教练点评支持嵌套对象、
     * 顶层平铺字段或整段字符串三种形态，模型细微调整表述时也不会崩溃。
     */
    private fun parseCetEvaluation(json: JsonObject, userEnglish: String): CetEvaluation {
        val feedbackObj = json.objOrNull("detailedFeedback")
            ?: json.objOrNull("feedback")
            ?: json.objOrNull("coachFeedback")
        val flatFeedback = json.firstNonBlankString(listOf("detailedFeedback", "feedback"))

        val highlight = feedbackObj
            ?.firstNonBlankString(listOf("highlight", "strength", "goodPoints", "亮点肯定"))
            .orEmpty()
            .ifBlank { json.firstNonBlankString(listOf("highlight", "feedbackHighlight", "亮点肯定")) }
        val improvement = feedbackObj
            ?.firstNonBlankString(listOf("improvement", "analysis", "improvements", "改进解析"))
            .orEmpty()
            .ifBlank { json.firstNonBlankString(listOf("improvement", "feedbackImprovement", "改进解析")) }
            .ifBlank { flatFeedback }
        val nextTip = feedbackObj
            ?.firstNonBlankString(listOf("nextTip", "suggestion", "tip", "下次小建议"))
            .orEmpty()
            .ifBlank { json.firstNonBlankString(listOf("nextTip", "feedbackNextTip", "suggestion", "下次小建议")) }

        return CetEvaluation(
            targetWordCheck = json.firstNonBlankString(
                listOf("targetWordCheck", "targetWordUsage", "targetWordEvaluation", "目标词用法检查")
            ).ifBlank { "暂未获取到目标词用法检查结果，请点击重试。" },
            minimalFix = json.firstNonBlankString(
                listOf("minimalFix", "minimalRevision", "保底微调版")
            ).ifBlank { userEnglish.ifBlank { "暂未获取到保底微调版，请点击重试。" } },
            cetReference = json.firstNonBlankString(
                listOf("cetReference", "referenceTranslation", "四六级高分参考译文")
            ).ifBlank { "暂未获取到高分参考译文，请点击重试。" },
            feedbackHighlight = highlight,
            feedbackImprovement = improvement,
            feedbackNextTip = nextTip
        )
    }

    private fun JsonObject.firstNonBlankString(keys: List<String>): String {
        for (key in keys) {
            val value = optTrimmedString(key)
            if (value.isNotEmpty()) return value
        }
        return ""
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
        userPrompt: String
    ): String {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            throw DeepSeekApiException(DeepSeekConfig.MISSING_API_KEY_MESSAGE)
        }

        val request = Request.Builder()
            .url(DeepSeekConfig.BASE_URL + DeepSeekConfig.CHAT_COMPLETIONS_PATH)
            .header("Authorization", "Bearer $trimmedKey")
            .header("Content-Type", "application/json")
            .post(buildRequestBody(systemPrompt, userPrompt))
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
            return extractMessageContent(bodyText)
        }
    }

    private fun buildRequestBody(systemPrompt: String, userPrompt: String) =
        // response_format=json_object 要求提示词里出现 json 字样，上面两个系统提示词均已包含“JSON”。
        JsonObject().apply {
            addProperty("model", DeepSeekConfig.MODEL_NAME)
            addProperty("temperature", 0.3)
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
            usageNote = json.optTrimmedString("usageNote")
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
