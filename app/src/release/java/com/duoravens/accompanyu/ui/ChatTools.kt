package com.duoravens.accompanyu.ui

import androidx.compose.runtime.Composable
import com.duoravens.accompanyu.chat.SendObserver

/**
 * 挂载当前构建变体的聊天内容。
 * @param content 接收可选的发送观察器、标题栏操作和覆盖状态。
 */
@Composable
internal fun ChatTools(content: @Composable (SendObserver?, (@Composable () -> Unit)?, Boolean) -> Unit) {
    content(null, null, false)
}
