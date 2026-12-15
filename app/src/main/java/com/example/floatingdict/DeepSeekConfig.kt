package com.example.floatingdict

/**
 * DeepSeek 接口的固定配置与缺省提示文案。
 * 集中放置便于后续调整模型或超时时间，避免散落在请求代码与 UI 层。
 */
object DeepSeekConfig {
    const val BASE_URL = "https://api.deepseek.com/"
    const val CHAT_COMPLETIONS_PATH = "chat/completions"
    const val MODEL_NAME = "deepseek-chat"
    const val CONNECT_TIMEOUT_SEC = 15L
    const val READ_TIMEOUT_SEC = 30L
    const val WRITE_TIMEOUT_SEC = 15L

    // 词卡与主界面共用同一条提示，保证用户看到的配置指引完全一致。
    const val MISSING_API_KEY_MESSAGE =
        "未配置 DeepSeek API Key，请回到主界面在「API Key 设置」中填写并保存"
}
