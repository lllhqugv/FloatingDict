package com.example.floatingdict

import android.content.Context

/**
 * 本机 API Key 存储。
 *
 * 优先使用用户在 App 内保存的 Key；未保存过时回退到编译期内置的 BuildConfig 值。
 * 使用 MODE_PRIVATE 的 SharedPreferences，Key 不会出现在日志或界面明文里。
 */
object ApiKeyStore {

    private const val PREFS_NAME = "deepseek_settings"
    private const val KEY_API_KEY = "deepseek_api_key"

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getStoredKey(context: Context): String {
        return prefs(context).getString(KEY_API_KEY, "").orEmpty().trim()
    }

    fun effectiveKey(context: Context): String {
        val stored = getStoredKey(context)
        return stored.ifBlank { BuildConfig.DEEPSEEK_API_KEY.trim() }
    }

    fun save(context: Context, apiKey: String) {
        prefs(context).edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_API_KEY).apply()
    }
}
