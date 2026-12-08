package com.duoravens.accompanyu.chat

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 本机保存的 DeepSeek Key。
 */
class DeepSeekSettings internal constructor(private val prefs: SharedPreferences) {
    /**
     * 打开应用私有的 DeepSeek 设置。
     * @param context 用于打开设置文件的 Android 上下文。
     */
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
    )

    /** 已保存的 API Key。缺失或存储类型无效时为空字符串。 */
    val apiKey: String
        get() = (prefs.all[KEY_API] as? String).orEmpty()

    /**
     * 写入 Key。
     *
     * @param apiKey DeepSeek 的 Bearer 令牌。会去掉首尾空白。
     */
    fun save(apiKey: String) {
        prefs.edit {
            putString(KEY_API, apiKey.trim())
        }
    }

    private companion object {
        private const val FILE: String = "deepseek"
        private const val KEY_API: String = "api_key"
    }
}
