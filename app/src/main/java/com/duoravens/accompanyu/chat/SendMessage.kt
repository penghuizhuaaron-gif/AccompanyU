package com.duoravens.accompanyu.chat

import android.os.CancellationSignal
import com.duoravens.accompanyu.character.Character
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText

/** 一轮聊天发送的结果。 */
internal sealed interface SendResult {
    /** 已提交到记忆库的本轮消息，按用户、助手的顺序排列。 */
    data class Sent(val messages: List<SavedMessage>) : SendResult

    /** 本轮未写入记忆库，包含可显示的原因。 */
    data class Failed(val message: String) : SendResult
}

/** 读取对话上下文，请求回复，并将完整的一轮写入记忆库。 */
internal class SendMessage(
    private val memory: CharacterMemory,
    private val character: Character,
    private val llmClient: ILlmClient,
) {

    /**
     * 发送已验证的输入并尝试原子写入本轮消息。调用会阻塞当前线程。
     *
     * @param userText 即将发送的非空正文。
     * @param observer 本轮观察器，缺省时直接执行发送。
     * @param cancellation 可选的取消信号，用于中止在途网络请求。
     * @return 按写入顺序排列的本轮消息，或失败原因。
     */
    fun send(
        userText: NonBlankText,
        observer: SendTurnObserver? = null,
        cancellation: CancellationSignal? = null,
    ): SendResult {
        val reservedCharacters = userText.value.length + character.profileText.length + character.name.length + 400
        var context = contextFor(userText, reservedCharacters, observer != null).getOrElse { error ->
            observer?.finished(SendFailureStage.HISTORY, storageError = error)
            return SendResult.Failed("没能读取聊天记录")
        }
        var completion: LlmCompletion
        while (true) {
            if (isCanceled(cancellation)) return SendResult.Failed("发送已取消")
            val request = LlmRequest(assembleReply(character, context, userText))
            val collectMetrics = observer != null
            val checked = llmClient.checkContext(request, collectMetrics)
            completion = if (checked.fits == false) {
                observer?.contextRejected(context, checked)
                LlmCompletion.Failed("超出模型上下文容量", LlmFailureKind.CONTEXT_LENGTH)
            } else {
                observer?.request(request, context, checked)
                llmClient.complete(request, cancellation, collectMetrics, checked.inputTokens).also {
                    observer?.attemptFinished(it)
                }
            }
            if (completion !is LlmCompletion.Failed || completion.kind != LlmFailureKind.CONTEXT_LENGTH) break
            val boundary = context.handoffThrough ?: break
            val minimum = mandatoryContext(context, boundary)
            if (context.messages.size != minimum.messages.size || context.summary != null || context.facts.isNotEmpty()) {
                context = minimum
                continue
            }
            if (context.messages.isEmpty()) {
                observer?.finished(SendFailureStage.MODEL, LlmFailureKind.CONTEXT_LENGTH)
                return SendResult.Failed("本轮输入超出模型可处理的长度")
            }
            val advanced = memory.advanceFactHandoff(boundary, observer?.let { it::handoffStarted },
                observer?.let { it::handoffFinished })
            if (!advanced) {
                observer?.finished(SendFailureStage.MODEL, LlmFailureKind.CONTEXT_LENGTH)
                return SendResult.Failed("历史原文暂时无法完成记忆交接，请重试")
            }
            context = contextFor(userText, reservedCharacters, observer != null)
                .getOrElse { error ->
                    observer?.finished(SendFailureStage.HISTORY, storageError = error)
                    return SendResult.Failed("没能读取聊天记录")
                }
        }
        if (isCanceled(cancellation)) return SendResult.Failed("发送已取消")
        return when (completion) {
            is LlmCompletion.Text -> {
                observer?.reply(completion.content.value)
                saveTurn(userText, completion.content, observer)
            }
            is LlmCompletion.Failed -> {
                observer?.finished(SendFailureStage.MODEL, completion.kind)
                SendResult.Failed(completion.message)
            }
        }
    }

    private fun isCanceled(cancellation: CancellationSignal?): Boolean =
        cancellation?.isCanceled == true || Thread.currentThread().isInterrupted

    /**
     * 准备本轮上下文，先验证必带内容再进行可选的历史装配。
     * @param userText 本轮输入。
     * @param reservedCharacters 固定请求内容使用的字符数。
     * @param observe 是否记录召回诊断。
     * @return 达到视图边界时读取的上下文，或数据库失败。
     */
    private fun contextFor(userText: NonBlankText, reservedCharacters: Int, observe: Boolean): Result<ReplyContext> =
        memory.getReplyContext(userText, reservedCharacters, observe, fits = { required ->
            llmClient.checkContext(LlmRequest(assembleReply(character, required, userText))).fits
        })

    /**
     * 重组只包含未交接原文的历史上下文。
     * @param context 刚被模型拒绝的上下文。
     * @param through 已交接的最后一条原文标识。
     * @return 省略可选资料后的请求上下文。
     */
    private fun mandatoryContext(context: ReplyContext, through: Long): ReplyContext = context.copy(
        summary = null,
        summaryThrough = null,
        messages = context.messages.filter { it.id.value > through },
        facts = emptyList(),
        budgetLimited = true,
        recall = context.recall?.let { it.copy(omitted = it.omitted + context.facts.associate { fact ->
            fact.id to "超出模型上下文容量"
        }) },
    )

    /**
     * 使用同一时间戳保存本轮的两条消息。
     * @param userText 用户发送的正文。
     * @param reply 助手返回的正文。
     * @param observer 本轮可选观察器。
     * @return 已提交的消息，或写入失败原因。
     */
    private fun saveTurn(userText: NonBlankText, reply: NonBlankText, observer: SendTurnObserver?): SendResult {
        return memory.appendMessages(
            turnMessages(userText, reply, System.currentTimeMillis()),
            onSummaryUpdate = observer?.let { it::summary },
        ).fold(
            onSuccess = {
                observer?.finished(null)
                SendResult.Sent(it)
            },
            onFailure = { error ->
                observer?.finished(SendFailureStage.SAVE, storageError = error)
                SendResult.Failed("没能记下这一轮对话")
            },
        )
    }
}

/**
 * 按发言顺序构造同一轮的待写入消息。
 * @param userText 用户发送的正文。
 * @param reply 助手返回的正文。
 * @param createdAt 两条消息的记录时间（epoch millis）。
 * @return 用户消息在前、助手消息在后的列表。
 */
private fun turnMessages(userText: NonBlankText, reply: NonBlankText, createdAt: Long): List<NewMessage> =
    listOf(
        NewMessage(MessageContent(Role.USER, userText, createdAt)),
        NewMessage(MessageContent(Role.ASSISTANT, reply, createdAt)),
    )
