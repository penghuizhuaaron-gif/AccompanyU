package com.duoravens.accompanyu.chat

import com.duoravens.charactermemory.model.HistorySummaryUpdate
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRequest

/** 发送未完成的业务阶段。 */
internal enum class SendFailureStage { HISTORY, MODEL, SAVE }

/** 从发送用例接收当前尝试的观察结果。调用发生在 I/O 线程。 */
internal interface SendTurnObserver {
    /**
     * 观察将交给模型客户端的补全请求。
     * @param request 该轮按实际顺序组装的补全请求。
     * @param context 组成该请求的记忆快照，包含取用的摘要和预算结果。
     * @param contextCheck 发出前本地容量核算的结果与耗时。
     */
    fun request(request: LlmRequest, context: ReplyContext, contextCheck: LlmContextCheck? = null)

    /**
     * 保留本地容量检查拦下的上下文、已完成的召回及精确输入量。
     * @param context 本次容量检查使用的上下文。
     * @param contextCheck 触发拦截的本地容量核算结果。
     */
    fun contextRejected(context: ReplyContext, contextCheck: LlmContextCheck? = null) = Unit

    /**
     * 观察本次模型调用完成的时刻，包括会触发重试的失败。
     * @param completion 本次调用结果及可选性能指标。
     */
    fun attemptFinished(completion: LlmCompletion) = Unit

    /**
     * 观察模型容量门槛导致的交接等待开始。
     * @param boundary 等待前的事实交接边界。
     */
    fun handoffStarted(boundary: Long) = Unit

    /**
     * 观察事实交接等待结束。
     * @param boundary 等待后读到的边界，无法读取时为空。
     */
    fun handoffFinished(boundary: Long?) = Unit

    /**
     * 观察该轮触发的后台摘要检查。
     * @param update 检查的进度或结果。
     */
    fun summary(update: HistorySummaryUpdate)

    /**
     * 观察模型回复。
     * @param text 已验证的回复正文。
     */
    fun reply(text: String)

    /**
     * 观察发送结果。
     * @param failure 失败的阶段，成功保存时为空。
     * @param modelFailure 模型客户端提供的失败类型。
     * @param storageError 存储操作返回的错误，供观察器识别可展示的原因。
     */
    fun finished(
        failure: SendFailureStage?,
        modelFailure: LlmFailureKind? = null,
        storageError: Throwable? = null,
    )
}

/** 在发送开始时创建本轮使用的观察器。 */
internal fun interface SendObserver {
    /**
     * 为一次有效的发送尝试开始观察。在聊天页主线程调用。
     * @param text 已验证的用户输入。
     * @return 本次尝试专用的观察器。
     */
    fun start(text: String): SendTurnObserver
}
