package com.duoravens.accompanyu.chat

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** 管理聊天页的会话、发送和设置状态。界面在主线程调用其操作。 */
internal class ChatController(
    private val context: Context,
    private val settings: DeepSeekSettings,
    private val screenScope: CoroutineScope,
    private val sendObserver: SendObserver?,
    private val startup: ChatStartup,
) {
    private sealed interface State {
        data object NeedsKey : State
        data object Opening : State
        data class OpenFailed(val message: String) : State
        data class Ready(
            val session: ChatSession,
            val scope: CoroutineScope,
        ) : State
    }

    /** 打开的设置对话框中的输入和校验结果。 */
    data class KeyEditor(val draft: String, val error: String? = null)

    private val initialKey = settings.apiKey
    private var state by mutableStateOf<State>(
        if (initialKey.isBlank() && !startup.canOpenWithoutKey) State.NeedsKey else State.Opening,
    )
    private var conversation by mutableStateOf(ChatConversation())

    /** 从旧到新排列的聊天历史。 */
    val messages: List<SavedMessage> get() = conversation.messages

    /** 等待模型回复的正文。 */
    val pending: NonBlankText? get() = (conversation.turn as? ChatConversation.Turn.Sending)?.text

    /** 会话是否正在打开。 */
    val loading: Boolean get() = state == State.Opening

    /** 最近一次打开会话的失败原因。 */
    val loadError: String? get() = (state as? State.OpenFailed)?.message

    /** 最近一轮发送的失败原因。 */
    val sendError: String? get() = (conversation.turn as? ChatConversation.Turn.Failed)?.message

    /** 用户尚未发送的正文。 */
    val draft: String get() = conversation.draft

    /** 当前设置对话框，关闭时为空。 */
    var keyEditor by mutableStateOf<KeyEditor?>(null)
        private set

    /** 首次进入聊天页时使用本机凭据打开会话，或显示设置。 */
    fun start() {
        if (initialKey.isBlank() && !startup.canOpenWithoutKey) openSettings() else openChat(initialKey)
    }

    /**
     * 更新聊天输入框。
     * @param text 输入框中的全文。
     */
    fun editDraft(text: String) {
        conversation = conversation.copy(draft = text)
    }

    /** 将有效草稿加入当前会话的发送任务，或在会话不可用时打开设置。 */
    fun sendDraft() {
        val ready = state as? State.Ready
        if (ready == null || settings.apiKey.isBlank()) {
            openSettings()
            return
        }
        if (pending != null) return
        val text = NonBlankText.parse(draft) ?: return
        conversation = conversation.copy(draft = "", turn = ChatConversation.Turn.Sending(text))
        val observer = sendObserver?.start(text.value)
        ready.scope.launch { send(ready, text, observer) }
    }

    /** 从本机已保存的凭据打开设置对话框。 */
    fun openSettings() {
        keyEditor = KeyEditor(settings.apiKey)
    }

    /**
     * 更新设置对话框中的凭据草稿。
     * @param text 输入框中的全文。
     */
    fun editKey(text: String) {
        keyEditor = keyEditor?.copy(draft = text)
    }

    /** 关闭设置对话框。 */
    fun dismissSettings() {
        keyEditor = null
    }

    /** 保存有效凭据，并打开会话或更新已打开会话的凭据。 */
    fun saveKey() {
        val editor = keyEditor ?: return
        if (editor.draft.isBlank()) {
            keyEditor = editor.copy(error = "先填 API Key")
            return
        }
        settings.save(editor.draft)
        dismissSettings()
        val apiKey = settings.apiKey
        when (val current = state) {
            is State.Ready -> current.session.updateApiKey(apiKey)
            State.Opening -> Unit
            State.NeedsKey, is State.OpenFailed -> openChat(apiKey)
        }
    }

    /**
     * 在聊天页作用域内打开会话，并持有会话直到聊天页离开。
     * @param apiKey 打开会话时已保存的 DeepSeek Key。
     */
    private fun openChat(apiKey: String) {
        state = State.Opening
        screenScope.launch {
            startup.open(context, apiKey, ::holdOpenSession).onFailure { error ->
                state = State.OpenFailed(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    /**
     * 发布可用会话，为发送任务提供会随会话一同结束的作用域。
     * @param session 完成初始化的会话。
     */
    private suspend fun holdOpenSession(session: ChatSession): Unit = coroutineScope {
        session.updateApiKey(settings.apiKey)
        conversation = ChatConversation(messages = session.initialMessages, draft = draft)
        state = State.Ready(session, this)
        awaitCancellation()
    }

    /**
     * 发送一轮聊天，并将结果应用到仍然有效的会话。
     * @param ready 发起发送时的会话。
     * @param text 已验证的用户正文。
     * @param observer 本轮可选的发送观察器。
     */
    private suspend fun send(ready: State.Ready, text: NonBlankText, observer: SendTurnObserver?) {
        val result = ready.session.send(text, observer)
        if (state === ready) conversation = conversation.complete(result)
    }
}

/** 聊天页的历史、草稿和当前发送进度。 */
internal data class ChatConversation(
    val messages: List<SavedMessage> = emptyList(),
    val draft: String = "",
    val turn: Turn = Turn.Idle,
) {
    /** 当前发送轮次的进度及关联信息。 */
    sealed interface Turn {
        data object Idle : Turn
        data class Sending(val text: NonBlankText) : Turn
        data class Failed(val message: String) : Turn
    }

    /**
     * 将发送结果应用到正在发送的轮次。发送失败且草稿为空白时恢复本轮正文。
     * @param result 本轮发送结果。
     * @return 更新后的聊天状态。没有正在发送的轮次时返回当前状态。
     */
    fun complete(result: SendResult): ChatConversation {
        val sending = turn as? Turn.Sending ?: return this
        return when (result) {
            is SendResult.Sent -> copy(
                messages = (messages + result.messages).takeLast(CHAT_HISTORY_LIMIT),
                turn = Turn.Idle,
            )
            is SendResult.Failed -> copy(
                draft = draft.ifBlank { sending.text.value },
                turn = Turn.Failed(result.message),
            )
        }
    }
}
