package com.duoravens.accompanyu

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.duoravens.accompanyu.ui.ChatRoute
import com.duoravens.accompanyu.ui.theme.AccompanyUTheme

/** 承载聊天界面的应用入口。 */
class MainActivity : ComponentActivity() {
    /**
     * 配置窗口并挂载聊天界面。
     * @param savedInstanceState Android 保存的 Activity 状态，首次创建时为 null。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AccompanyUTheme {
                ChatRoute()
            }
        }
    }
}
