package com.example.floatingdict

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 轻量 TTS 封装，固定使用美式英语。
 *
 * 使用约束：
 * 1. TextToSpeech 初始化是异步的，首次调用 speak 时若引擎尚未就绪，会暂存一条待朗读文本；
 * 2. 引擎缺失或缺少美式英语语音包时通过 onError 反馈，调用方用 Toast 降级提示，不影响词卡其他功能；
 * 3. 持有者必须成对调用 release()（服务/页面销毁时），否则 TTS 底层服务连接会泄漏。
 */
class TtsManager(
    context: Context,
    private val onError: (String) -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var isReady = false
    private var initFailed = false
    private var released = false
    private var pendingText: String? = null

    override fun onInit(status: Int) {
        if (released) return
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            initFailed = true
            pendingText = null
            onError("语音引擎初始化失败，请检查系统 TTS 设置")
            return
        }

        val languageResult = engine.setLanguage(Locale.US)
        if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            initFailed = true
            pendingText = null
            onError("系统缺少美式英语语音包，请先安装语音引擎或英语语音数据")
            return
        }

        isReady = true
        pendingText?.let { text ->
            pendingText = null
            speak(text)
        }
    }

    fun speak(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        val engine = tts
        if (released || engine == null || initFailed) {
            onError("语音朗读不可用，请先在系统设置中启用 TTS 引擎")
            return
        }
        if (!isReady) {
            // 初始化尚未完成，只保留最后一次点击，避免连续点击堆积朗读任务。
            pendingText = trimmed
            return
        }

        val result = engine.speak(trimmed, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        if (result != TextToSpeech.SUCCESS) {
            onError("语音朗读暂不可用，请稍后重试")
        }
    }

    fun release() {
        released = true
        pendingText = null
        isReady = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    private companion object {
        const val UTTERANCE_ID = "vocab_tts_utterance"
    }
}
