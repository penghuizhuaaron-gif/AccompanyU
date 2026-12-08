package com.duoravens.accompanyu

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.accompanyu.chat.DeepSeekSettings
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeepSeekSettingsTest {
    /** 验证无法解码的凭据值视为未配置，并可以被有效凭据替换。 */
    @Test
    fun legacyNonStringKeyIsTreatedAsMissing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "deepseek-settings-test-${UUID.randomUUID()}"
        try {
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putInt("api_key", 1).commit())
            val settings = DeepSeekSettings(prefs)
            assertEquals("", settings.apiKey)

            settings.save(" new-key ")
            assertEquals("new-key", settings.apiKey)
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
