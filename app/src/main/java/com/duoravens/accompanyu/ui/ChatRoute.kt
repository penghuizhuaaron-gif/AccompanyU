package com.duoravens.accompanyu.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.duoravens.accompanyu.chat.ChatController
import com.duoravens.accompanyu.chat.ChatStartup
import com.duoravens.accompanyu.chat.DeepSeekSettings
import com.duoravens.accompanyu.chat.SendObserver

/** 将聊天页及其设置界面绑定到随组合结束而取消的会话作用域。 */
@Composable
internal fun ChatRoute() {
    ChatTools { observer, headerAction, covered ->
        ChatContent(observer, headerAction, covered)
    }
}

/**
 * 挂载聊天页及随组合结束而取消的会话。
 * @param observer 当前构建变体提供的可选发送观察器。
 * @param headerAction 当前构建变体提供的可选标题栏操作。
 * @param covered 聊天页是否被工具面板覆盖。
 */
@Composable
private fun ChatContent(
    observer: SendObserver?,
    headerAction: (@Composable () -> Unit)?,
    covered: Boolean,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val startup = remember(context) { ChatStartup() }
    val controller = remember(context, scope, observer, startup) {
        ChatController(context, DeepSeekSettings(context), scope, observer, startup)
    }
    LaunchedEffect(controller) { controller.start() }

    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
        ChatScreen(
            messages = controller.messages,
            pending = controller.pending,
            loading = controller.loading,
            loadError = controller.loadError,
            sendError = controller.sendError,
            draft = controller.draft,
            onDraftChange = controller::editDraft,
            onSend = controller::sendDraft,
            onOpenSettings = controller::openSettings,
            modifier = Modifier.padding(padding),
            headerAction = headerAction,
            pauseAutoScroll = covered,
            title = startup.title,
            subtitle = startup.subtitle(),
        )
    }
    controller.keyEditor?.let { editor ->
        ApiKeyDialog(
            apiKey = editor.draft,
            error = editor.error,
            onApiKeyChange = controller::editKey,
            onDismiss = controller::dismissSettings,
            onSave = controller::saveKey,
        )
    }
}
