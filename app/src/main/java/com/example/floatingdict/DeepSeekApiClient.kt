package com.example.floatingdict

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 句式分析结果，字段与模型约定的 JSON 一一对应。
 */
data class SentenceAnalysisResult(
    val keywords: List<String>,
    val literalTranslation: String,
    val naturalTranslation: String
)

/**
 * 单词/短语在当前语境下的分析结果。
 */
data class WordAnalysisResult(
    val meaning: String,
    val simpleAlternatives: List<String>,
    val nativeSynonyms: List<String>
)

/**
 * 面向 UI 的统一错误类型：message 已是可直接展示的中文原因，UI 只需要提供“重试”。
 */
class DeepSeekApiException(message: String) : Exception(message)

/**
 * DeepSeek Chat Completions 客户端。
 *
 * 关键约束：
 * 1. API Key 只在运行时从 BuildConfig 读取，绝不写日志或回显；
 * 2. 网络与 JSON 解析全部在 Dispatchers.IO 执行，主线程只更新 Compose 状态；
 * 3. 词义结果按“句子 + 目标词”做线程安全缓存，避免悬浮词卡反复点击时重复计费。
 */
object DeepSeekApiClient {

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(DeepSeekConfig.CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(DeepSeekConfig.READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(DeepSeekConfig.WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    // 键必须精确为 "句子||目标词"（均小写并去首尾空白），保证同一语境下重复点击直接命中缓存。
    private val wordAnalysisCache = ConcurrentHashMap<String, WordAnalysisResult>()

    private const val SENTENCE_SYSTEM_PROMPT =
        "你是英语学习助手。请分析用户给出的英文句子，并且只输出一个 JSON 对象，" +
            "不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "{\"keywords\": [\"词1\", \"词2\"], " +
            "\"literal_translation\": \"按英文原始语序逐块直译，用 ' / ' 分隔\", " +
            "\"natural_translation\": \"流畅自然的中文整句翻译\"}。" +
            "要求：keywords 提取 2 到 4 个理解该句最关键、最值得学习的英文单词或短语；" +
            "literal_translation 必须保留英文原始语序，按语块直译并用 ' / ' 分隔；" +
            "natural_translation 给出通顺自然的整句中文翻译。"

    private const val WORD_SYSTEM_PROMPT =
        "你是英语学习助手。请结合用户给出的英文句子语境，解释其中指定的单词或短语，" +
            "并且只输出一个 JSON 对象，不要输出 Markdown 代码块或任何额外解释。JSON 结构必须严格为：" +
            "{\"meaning\": \"该词或短语在当前句子语境下的简明中文含义\", " +
            "\"simple_alternatives\": [\"简单基础英语平替1\", \"简单基础英语平替2\"], " +
            "\"native_synonyms\": [\"地道同义词或常见表达1\", \"地道同义词或常见表达2\"]}。"

    suspend fun analyzeSentence(
        sentence: String,
        apiKey: String
    ): SentenceAnalysisResult = withContext(Dispatchers.IO) {
        val content = requestChatCompletion(
            apiKey = apiKey,
            systemPrompt = SENTENCE_SYSTEM_PROMPT,
            userPrompt = "英文句子：$sentence"
        )
        val json = parseContentAsJson(content)
        val keywords = json.stringList("keywords")
        if (keywords.isEmpty()) {
            throw DeepSeekApiException("解析结果缺少关键词，请重试")
        }
        SentenceAnalysisResult(
            keywords = keywords,
            literalTranslation = json.requireString("literal_translation"),
            naturalTranslation = json.requireString("natural_translation")
        )
    }

    suspend fun analyzeWord(
        sentence: String,
        targetPhrase: String,
        apiKey: String
    ): WordAnalysisResult {
        val cacheKey = "${sentence.lowercase().trim()}||${targetPhrase.lowercase().trim()}"
        wordAnalysisCache[cacheKey]?.let { return it }

        return withContext(Dispatchers.IO) {
            val content = requestChatCompletion(
                apiKey = apiKey,
                systemPrompt = WORD_SYSTEM_PROMPT,
                userPrompt = "英文句子：$sentence\n目标单词或短语：$targetPhrase"
            )
            val json = parseContentAsJson(content)
            val result = WordAnalysisResult(
                meaning = json.requireString("meaning"),
                simpleAlternatives = json.stringList("simple_alternatives"),
                nativeSynonyms = json.stringList("native_synonyms")
            )
            wordAnalysisCache[cacheKey] = result
            result
        }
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

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userPrompt))
        val payload = JSONObject()
            .put("model", DeepSeekConfig.MODEL_NAME)
            .put("temperature", 0.3)
            .put("response_format", JSONObject().put("type", "json_object"))
            .put("messages", messages)

        val request = Request.Builder()
            .url(DeepSeekConfig.BASE_URL + DeepSeekConfig.CHAT_COMPLETIONS_PATH)
            .header("Authorization", "Bearer $trimmedKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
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

    private fun extractMessageContent(rawBody: String): String {
        val root = try {
            JSONObject(rawBody)
        } catch (error: Exception) {
            throw DeepSeekApiException("DeepSeek 返回内容无法解析，请重试")
        }
        val choices = root.optJSONArray("choices")
            ?: throw DeepSeekApiException("DeepSeek 返回缺少 choices 字段，请重试")
        val firstChoice = choices.optJSONObject(0)
            ?: throw DeepSeekApiException("DeepSeek 返回缺少候选结果，请重试")
        val message = firstChoice.optJSONObject("message")
            ?: throw DeepSeekApiException("DeepSeek 返回缺少 message 字段，请重试")
        val content = message.optString("content").trim()
        if (content.isEmpty()) {
            throw DeepSeekApiException("DeepSeek 返回内容为空，请重试")
        }
        return content
    }

    private fun parseContentAsJson(content: String): JSONObject {
        val jsonText = extractJsonObject(content)
        return try {
            JSONObject(jsonText)
        } catch (error: Exception) {
            throw DeepSeekApiException("模型返回内容不是有效 JSON，请重试")
        }
    }

    private fun JSONObject.requireString(key: String): String {
        val value = optString(key).trim()
        if (value.isEmpty()) {
            throw DeepSeekApiException("解析结果缺少字段：$key，请重试")
        }
        return value
    }

    private fun JSONObject.stringList(key: String): List<String> {
        val array = optJSONArray(key) ?: return emptyList()
        val items = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optString(index).trim()
            if (item.isNotEmpty()) {
                items.add(item)
            }
        }
        return items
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
