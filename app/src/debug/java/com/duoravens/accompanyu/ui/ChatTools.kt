package com.duoravens.accompanyu.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import com.duoravens.accompanyu.chat.SendObserver
import com.duoravens.accompanyu.debug.DialogueDebugPanel
import com.duoravens.accompanyu.debug.DialogueTrace

/**
 * 让聊天页和全屏调试面板共享只在当前会话内存在的诊断记录。
 * @param content 接收发送观察器、调试入口和聊天覆盖状态。
 */
@Composable
internal fun ChatTools(content: @Composable (SendObserver?, (@Composable () -> Unit)?, Boolean) -> Unit) {
    val trace = remember { DialogueTrace() }
    val focusManager = LocalFocusManager.current
    val turns by trace.turns.collectAsState()
    var open by remember { mutableStateOf(false) }
    var selectedId by remember { mutableStateOf<Long?>(null) }

    DisposableEffect(trace) {
        onDispose { trace.clear() }
    }
    LaunchedEffect(turns, selectedId, open) {
        if (selectedId != null && turns.none { it.id == selectedId }) {
            selectedId = if (open) turns.firstOrNull()?.id else null
        } else if (open && selectedId == null && turns.isNotEmpty()) {
            selectedId = turns.first().id
        }
    }

    content(trace, {
        TextButton(onClick = {
            focusManager.clearFocus()
            if (selectedId == null || turns.none { it.id == selectedId }) {
                selectedId = turns.firstOrNull()?.id
            }
            open = true
        }) { Text("调试") }
    }, open)

    if (open) {
        DialogueDebugPanel(
            turns = turns,
            selectedId = selectedId,
            onSelect = { selectedId = it },
            onClose = { open = false },
        )
    }
}
