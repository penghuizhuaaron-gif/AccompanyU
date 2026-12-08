package com.duoravens.accompanyu.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText

/**
 * 连续聊天的界面。
 *
 * @param messages 已有的对话消息，从旧到新。
 * @param pending 正在等回复的用户正文，空闲时为 null。
 * @param loading 正在打开对话库。
 * @param loadError 对话库打不开时的说明。没有则为 null。
 * @param sendError 这一轮没接上时的说明。没有则为 null。
 * @param draft 输入框里的字。
 * @param onDraftChange 输入变化。
 * @param onSend 发送当前输入。
 * @param onOpenSettings 打开 Key 设置。
 * @param modifier 外层修饰。
 * @param headerAction 标题栏右侧的可选操作。
 * @param pauseAutoScroll 面板覆盖聊天页时暂停自动滚动。
 * @param title 当前聊天页的标题。
 * @param subtitle 当前聊天页的可选状态。
 */
@Composable
fun ChatScreen(
    messages: List<SavedMessage>,
    pending: NonBlankText?,
    loading: Boolean,
    loadError: String?,
    sendError: String?,
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    headerAction: (@Composable () -> Unit)? = null,
    pauseAutoScroll: Boolean = false,
    title: String = "聊天",
    subtitle: String? = null,
) {
    val listState = rememberLazyListState()
    val sending = pending != null
    val tail = messages.size + if (sending) 2 else 0
    val assistantBubble = MaterialTheme.colorScheme.surfaceVariant
    val assistantText = MaterialTheme.colorScheme.onSurfaceVariant
    val userBubble = MaterialTheme.colorScheme.primary
    val userText = MaterialTheme.colorScheme.onPrimary

    val lastTail = remember { mutableIntStateOf(0) }
    LaunchedEffect(tail, pauseAutoScroll) {
        val changed = tail != lastTail.intValue
        lastTail.intValue = tail
        if (changed && tail > 0 && !pauseAutoScroll) listState.animateScrollToItem(tail - 1)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                headerAction?.invoke()
                TextButton(onClick = onOpenSettings) { Text("设置") }
            }
        }
        when {
            loading -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            loadError != null -> Box(
                Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("对话库打不开：$loadError")
            }
            else -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                if (messages.isEmpty() && !sending) {
                    item {
                        Text(
                            "从这里开始聊天。",
                            color = assistantText,
                            modifier = Modifier.padding(top = 24.dp),
                        )
                    }
                }
                items(messages, key = { it.id.value }) { message ->
                    Bubble(message, assistantBubble, assistantText, userBubble, userText)
                }
                if (pending != null) {
                    item {
                        BubbleText(pending.value, fromUser = true, assistantBubble, assistantText, userBubble, userText)
                    }
                    item {
                        BubbleText("……", fromUser = false, assistantBubble, assistantText, userBubble, userText)
                    }
                }
            }
        }
        Column(Modifier.imePadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
            if (sendError != null) {
                Text(
                    sendError,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("说点什么") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSend() }),
                    maxLines = 4,
                    enabled = !sending && !loading && loadError == null,
                )
                Button(
                    onClick = onSend,
                    modifier = Modifier.padding(start = 8.dp),
                    enabled = !sending && !loading && loadError == null && draft.isNotBlank(),
                ) {
                    Text("发送")
                }
            }
        }
    }
}

/**
 * 绘制一条历史消息的聊天气泡。
 * @param message 已保存的消息。
 * @param assistantBubble 助手气泡的背景色。
 * @param assistantText 助手正文的文字颜色。
 * @param userBubble 用户气泡的背景色。
 * @param userText 用户正文的文字颜色。
 */
@Composable
private fun Bubble(
    message: SavedMessage,
    assistantBubble: Color,
    assistantText: Color,
    userBubble: Color,
    userText: Color,
) {
    BubbleText(
        text = message.content.value,
        fromUser = message.role == Role.USER,
        assistantBubble = assistantBubble,
        assistantText = assistantText,
        userBubble = userBubble,
        userText = userText,
    )
}

/**
 * 为正文绘制与发言方相符的气泡样式。
 * @param text 气泡中显示的正文。
 * @param fromUser 正文是否由用户发送。
 * @param assistantBubble 助手气泡的背景色。
 * @param assistantText 助手正文的文字颜色。
 * @param userBubble 用户气泡的背景色。
 * @param userText 用户正文的文字颜色。
 */
@Composable
private fun BubbleText(
    text: String,
    fromUser: Boolean,
    assistantBubble: Color,
    assistantText: Color,
    userBubble: Color,
    userText: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start,
    ) {
        Text(
            text = text,
            color = if (fromUser) userText else assistantText,
            modifier = Modifier
                .widthIn(max = 280.dp)
                .background(
                    if (fromUser) userBubble else assistantBubble,
                    RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}
