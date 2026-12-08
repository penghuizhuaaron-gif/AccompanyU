package com.duoravens.accompanyu.debug

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.accompanyu.chat.SendObserver
import com.duoravens.accompanyu.chat.SendTurnObserver
import com.duoravens.charactermemory.model.FactRecallTiming
import com.duoravens.charactermemory.model.FactSummary
import com.duoravens.charactermemory.model.HistorySummaryUpdate
import com.duoravens.charactermemory.model.RecallSkipReason
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.llm.DeepSeekClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRequest
import com.duoravens.llm.LlmRequestMetrics
import com.duoravens.llm.LlmRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val MAX_TURNS = 5
private const val MAX_TEXT_LENGTH = 4096
private const val MAX_FACT_SUMMARY_LENGTH = 240

/** 有长度上限的展示正文。 */
@ConsistentCopyVisibility
internal data class DebugText private constructor(val text: String, val truncated: Boolean) {
    companion object {
        /**
         * 截取正文以限制诊断记录的内存用量。
         * @param text 原始正文。
         * @param limit 正文允许的 UTF-16 长度，必须为正数。
         * @return 可展示的正文，以及是否因长度上限而截断。
         */
        fun capture(text: String, limit: Int = MAX_TEXT_LENGTH): DebugText {
            if (text.length <= limit) return DebugText(text, truncated = false)
            val end = if (text[limit - 1].isHighSurrogate()) limit - 1 else limit
            return DebugText(text.substring(0, end), truncated = true)
        }
    }
}

/** 请求中按原始顺序组织、可独立展开的上下文来源。 */
internal data class DebugContextSource(
    val label: String,
    val summary: String,
    val messages: List<DebugContextMessage>,
    val coveredThrough: Long? = null,
    val charCount: Int = messages.sumOf { it.body.text.length },
)

/** 一条请求消息及其可选的上下文取用依据。 */
internal data class DebugContextMessage(
    val role: LlmRole,
    val body: DebugText,
    val selectionEvidence: DebugText? = null,
)

/** 交给模型客户端的请求。当前用户输入保存在轮次概览中。 */
internal data class DebugRequest(
    val model: String,
    val sources: List<DebugContextSource>,
    val totalMessageCount: Int = sources.sumOf { it.messages.size } + 1,
    val totalCharCount: Int = sources.sumOf { it.charCount },
)

/** 首次上下文准备的可观测子阶段耗时。 */
internal data class DebugContextPrep(
    val endedNanos: Long,
    val dbReadNanos: Long? = null,
    val recallNanos: Long? = null,
    val checkNanos: Long? = null,
    val usedTokenizer: Boolean = false,
)

/** 一次被本地容量检查拦下的请求前检查事件。 */
internal data class DebugCapacityRejection(
    val atNanos: Long,
    val inputTokens: Int? = null,
    val adoptedFacts: Int = 0,
    val checkElapsedNanos: Long? = null,
)

/** 候选事实的截断只读摘要。 */
internal data class DebugRecallFactSummary(
    val text: DebugText,
    val time: String? = null,
    val historical: Boolean = false,
)

/** 单条检索支路的命中记录。 */
internal data class DebugRecallHit(
    val id: Long,
    val rank: Int,
    val score: Double,
    val adopted: Boolean,
    val summary: DebugRecallFactSummary? = null,
)

/** 单条未采用候选及其淘汰原因。 */
internal data class DebugOmittedFact(
    val id: Long,
    val reason: String,
    val summary: DebugRecallFactSummary? = null,
)

/** 一次召回（或跳过召回）的统一结构化记录，合并计时、语料覆盖与候选明细。 */
internal data class DebugRecallRecord(
    val query: DebugText,
    val timing: FactRecallTiming? = null,
    val bm25: List<DebugRecallHit>? = null,
    val vector: List<DebugRecallHit>? = null,
    val omitted: List<DebugOmittedFact> = emptyList(),
    val adoptedCount: Int? = null,
    val attemptNumber: Int? = null,
    val skipReason: RecallSkipReason? = null,
)

/** 同一发送轮次的单调时钟标记和可展开的实际操作。 */
internal data class DebugSendPerformance(
    val startedNanos: Long? = null,
    val prep: DebugContextPrep? = null,
    val finishedNanos: Long? = null,
    val replyNanos: Long? = null,
    val attempts: List<DebugModelAttempt> = emptyList(),
    val rejections: List<DebugCapacityRejection> = emptyList(),
    val handoffs: List<DebugHandoff> = emptyList(),
    val recalls: List<DebugRecallRecord> = emptyList(),
) {
    /** 上下文准备结束、模型请求阶段开始的单调时钟边界。 */
    val modelPhaseStartNanos: Long?
        get() = prep?.endedNanos
            ?: listOfNotNull(attempts.firstOrNull()?.startedNanos, rejections.firstOrNull()?.atNanos).minOrNull()
}

/** 一次实际交给模型客户端的调用及其完成信息。 */
internal data class DebugModelAttempt(
    val startedNanos: Long,
    val endedNanos: Long? = null,
    val model: String,
    val metrics: LlmRequestMetrics? = null,
    val failure: LlmFailureKind? = null,
    val failed: Boolean = false,
    val adoptedFacts: Int? = null,
)

/** 一次等待中的原文交接边界变化。 */
internal data class DebugHandoff(
    val startedNanos: Long,
    val endedNanos: Long? = null,
    val before: Long,
    val after: Long? = null,
)

/** 一次有效发送的面板记录。 */
internal data class DebugTurn(
    val id: Long,
    val startedAtMillis: Long,
    val input: DebugText,
    val request: DebugRequest? = null,
    val reply: DebugText? = null,
    val olderHistoryOmitted: Boolean = false,
    val outcome: Outcome = Outcome.Sending,
    val backgroundSummary: DebugContextSource? = null,
    val performance: DebugSendPerformance = DebugSendPerformance(),
) {
    /** 本轮发送状态。 */
    sealed interface Outcome {
        data object Sending : Outcome
        data object Sent : Outcome
        data class Failed(
            val stage: SendFailureStage,
            val modelFailure: LlmFailureKind?,
            val storageHint: String?,
        ) : Outcome
    }

    /** 本轮失败的阶段。 */
    val failure: SendFailureStage? get() = (outcome as? Outcome.Failed)?.stage
}

/**
 * 在聊天页存活期间保留五轮记录，并从 I/O 线程接收各轮进度。
 * @param nanoTime 用于计算经过时间的单调时钟。
 */
internal class DialogueTrace(private val nanoTime: () -> Long = System::nanoTime) : SendObserver {
    private var nextId = 0L
    private val recordedTurns = MutableStateFlow<List<DebugTurn>>(emptyList())

    /** 按发送时间倒序排列的轮次快照。 */
    val turns = recordedTurns.asStateFlow()

    /**
     * 将这次发送放入最近五轮。在聊天页主线程调用。
     * @param text 本轮用户输入。
     * @return 可从发送线程更新这轮记录的观察器。
     */
    override fun start(text: String): SendTurnObserver {
        val started = nanoTime()
        val turn = DebugTurn(++nextId, System.currentTimeMillis(), DebugText.capture(text),
            performance = DebugSendPerformance(startedNanos = started))
        recordedTurns.update { listOf(turn) + it.take(MAX_TURNS - 1) }
        return Recorder(turn.id)
    }

    /** 在会话结束时释放所有轮次，正在返回的请求只能更新仍存在的记录。 */
    fun clear() {
        recordedTurns.value = emptyList()
    }

    private inner class Recorder(private val id: Long) : SendTurnObserver {
        /**
         * 记录实际交给客户端的模型、上下文与准备阶段子耗时。最后一条用户输入沿用概览数据。
         * @param request 发送用例组装的补全请求。
         * @param context 本轮取用的记忆快照，包含摘要覆盖边界和预算结果。
         * @param contextCheck 发出前本地容量核算结果。
         */
        override fun request(request: LlmRequest, context: ReplyContext, contextCheck: LlmContextCheck?) {
            val started = nanoTime()
            val messages = request.messages.dropLast(1)
            val sources = buildList {
                val system = messages.takeWhile { it.role == LlmRole.SYSTEM }
                if (system.isNotEmpty()) {
                    val prompts = system.map { DebugContextMessage(it.role, DebugText.capture(it.content)) }
                    add(DebugContextSource("系统提示词", "人设", prompts, charCount = system.sumOf { it.content.length }))
                }
                val history = messages.drop(system.size)
                var recentHistory = history
                if (context.summary != null) {
                    recentHistory.firstOrNull()?.let { summary ->
                        add(DebugContextSource(
                            label = "历史摘要",
                            summary = "历史摘要",
                            messages = listOf(DebugContextMessage(summary.role, DebugText.capture(summary.content))),
                            coveredThrough = context.summaryThrough,
                            charCount = summary.content.length,
                        ))
                        recentHistory = recentHistory.drop(1)
                    }
                }
                if (context.facts.isNotEmpty()) {
                    recentHistory.firstOrNull()?.let { used ->
                        val evidence = context.facts.joinToString("\n") { fact ->
                            "事实 ${fact.id} · 原文 ${fact.sourceIds.sorted().joinToString("、")}" +
                                (if (fact.historical) " · 曾经成立" else "")
                        }
                        add(DebugContextSource(
                            label = "相关历史事实",
                            summary = "召回采用 ${context.facts.size} 条",
                            messages = listOf(DebugContextMessage(used.role, DebugText.capture(used.content), DebugText.capture(evidence))),
                            charCount = used.content.length,
                        ))
                        recentHistory = recentHistory.drop(1)
                    }
                }
                if (recentHistory.isNotEmpty()) {
                    val recent = recentHistory.map { DebugContextMessage(it.role, DebugText.capture(it.content)) }
                    add(DebugContextSource(
                        label = "近期原文",
                        summary = "近期原文 ${recent.size} 条",
                        messages = recent,
                        charCount = recentHistory.sumOf { it.content.length },
                    ))
                }
            }
            val model = request.model ?: DeepSeekClient.DEFAULT_MODEL
            val snapshot = DebugRequest(
                model = model,
                sources = sources,
                totalMessageCount = request.messages.size,
                totalCharCount = request.messages.sumOf { it.content.length },
            )
            update { turn ->
                val previous = turn.performance
                val attempt = DebugModelAttempt(started, model = model, adoptedFacts = context.recall?.let { context.facts.size })
                val prep = previous.prep ?: buildContextPrep(started, context, contextCheck)
                turn.copy(
                    request = snapshot,
                    olderHistoryOmitted = context.budgetLimited,
                    performance = previous.withRecall(context, previous.attempts.size + 1)
                        .copy(
                            prep = prep,
                            attempts = previous.endAttempt(started, null, null) + attempt,
                        ),
                )
            }
        }

        /**
         * 记录被本地容量检查拦下的真实召回、精确输入量与准备边界。
         * @param context 拦下的这次上下文。
         * @param contextCheck 触发拦截的本地容量核算结果。
         */
        override fun contextRejected(context: ReplyContext, contextCheck: LlmContextCheck?) {
            val at = nanoTime()
            val rejection = DebugCapacityRejection(
                atNanos = at,
                inputTokens = contextCheck?.inputTokens,
                adoptedFacts = context.facts.size,
                checkElapsedNanos = contextCheck?.elapsedNanos,
            )
            update { turn ->
                val previous = turn.performance
                val prep = previous.prep ?: buildContextPrep(at, context, contextCheck)
                turn.copy(
                    performance = previous.withRecall(context, null).copy(
                        prep = prep,
                        rejections = previous.rejections + rejection,
                    ),
                )
            }
        }

        /**
         * 收束一次模型调用并保留重试前的结果。
         * @param completion 模型调用结果及传输指标。
         */
        override fun attemptFinished(completion: LlmCompletion) {
            val ended = nanoTime()
            val failure = (completion as? LlmCompletion.Failed)?.kind
            update { turn ->
                turn.copy(performance = turn.performance.copy(
                    attempts = turn.performance.endAttempt(ended, completion.metrics, failure, completion is LlmCompletion.Failed),
                ))
            }
        }

        /**
         * 登记本轮开始等待事实交接。
         * @param boundary 开始等待时的已提交原文边界。
         */
        override fun handoffStarted(boundary: Long) {
            val started = nanoTime()
            update { turn ->
                turn.copy(performance = turn.performance.copy(
                    handoffs = turn.performance.handoffs + DebugHandoff(started, before = boundary),
                ))
            }
        }

        /**
         * 收束交接等待并登记最新边界。
         * @param boundary 等待结束后读到的原文边界。
         */
        override fun handoffFinished(boundary: Long?) {
            val ended = nanoTime()
            update { turn ->
                val handoffs = turn.performance.handoffs
                val open = handoffs.lastOrNull()?.takeIf { it.endedNanos == null } ?: return@update turn
                turn.copy(performance = turn.performance.copy(
                    handoffs = handoffs.dropLast(1) + open.copy(endedNanos = ended, after = boundary),
                ))
            }
        }

        /**
         * 更新触发轮的后台摘要结果。
         * @param update 与当前触发轮绑定的进度或结果。
         */
        override fun summary(update: HistorySummaryUpdate) {
            val status = when (update) {
                HistorySummaryUpdate.Queued -> "等待检查"
                HistorySummaryUpdate.Running -> "生成中"
                HistorySummaryUpdate.Coalesced -> "已并入后续轮次的检查"
                HistorySummaryUpdate.BelowThreshold -> "未达到生成阈值"
                HistorySummaryUpdate.NoCandidate -> "没有符合条件的完整轮次"
                HistorySummaryUpdate.ReadFailed -> "读取候选历史失败"
                HistorySummaryUpdate.RequestFailed -> "摘要模型请求失败"
                HistorySummaryUpdate.NoUpdate -> "模型未返回可提交的摘要"
                HistorySummaryUpdate.SaveFailed -> "摘要写入失败"
                HistorySummaryUpdate.BoundaryChanged -> "覆盖边界已变化"
                is HistorySummaryUpdate.Committed -> "已提交，覆盖至第 ${update.through} 条消息"
            }
            val messages = if (update is HistorySummaryUpdate.Committed) {
                listOf(DebugContextMessage(LlmRole.ASSISTANT, DebugText.capture(update.text.value)))
            } else emptyList()
            val summary = DebugContextSource(
                label = "后台摘要",
                summary = status,
                messages = messages,
                coveredThrough = (update as? HistorySummaryUpdate.Committed)?.through,
            )
            update { it.copy(backgroundSummary = summary) }
        }

        /**
         * 保存本轮观察到的模型回复。
         * @param text 已验证的回复正文。
         */
        override fun reply(text: String) {
            val received = nanoTime()
            val reply = DebugText.capture(text)
            update { turn ->
                turn.copy(reply = reply, performance = turn.performance.copy(
                    replyNanos = received,
                    attempts = turn.performance.endAttempt(received, null, null),
                ))
            }
        }

        /**
         * 更新本轮的最终结果。
         * @param failure 失败阶段，成功时为空。
         * @param modelFailure 模型客户端提供的失败类型。
         * @param storageError 存储操作返回的错误，用于生成固定提示。
         */
        override fun finished(failure: SendFailureStage?, modelFailure: LlmFailureKind?, storageError: Throwable?) {
            val ended = nanoTime()
            val storageHint = when (storageError) {
                is SQLiteFullException -> "设备存储空间不足"
                is SQLiteDatabaseLockedException -> "对话库正被占用"
                is SQLiteReadOnlyDatabaseException -> "对话库处于只读状态"
                is SQLiteDatabaseCorruptException -> "对话库损坏"
                is SQLiteException -> "访问对话库失败"
                is IllegalStateException -> "对话库不可用"
                else -> null
            }
            val outcome = if (failure == null) DebugTurn.Outcome.Sent
                else DebugTurn.Outcome.Failed(failure, modelFailure, storageHint)
            update { turn ->
                turn.copy(outcome = outcome, performance = turn.performance.copy(
                    finishedNanos = ended,
                    attempts = turn.performance.endAttempt(ended, null, modelFailure, failure == SendFailureStage.MODEL),
                ))
            }
        }

        /**
         * 原子替换当前轮次的快照。轮次已淘汰时保留现有列表。
         * @param transform 从当前轮次得到更新后的快照。
         */
        private fun update(transform: (DebugTurn) -> DebugTurn) {
            recordedTurns.update { turns -> turns.map { if (it.id == id) transform(it) else it } }
        }
    }
}

/** 构造首次上下文准备的子阶段耗时快照。 */
private fun buildContextPrep(endedNanos: Long, context: ReplyContext, contextCheck: LlmContextCheck?): DebugContextPrep {
    val timing = context.recall?.timing
    val recallNanos = timing?.completedNanos?.let { (it - timing.startedNanos).coerceAtLeast(0L) }
    return DebugContextPrep(
        endedNanos = endedNanos,
        dbReadNanos = context.dbReadNanos,
        recallNanos = recallNanos,
        checkNanos = contextCheck?.elapsedNanos,
        usedTokenizer = contextCheck?.usedTokenizer == true,
    )
}

/**
 * 保留召回执行与首次实际采用它的请求，后续请求单独记录采用数。
 * @param context 包含实际召回或跳过说明的上下文。
 * @param attemptNumber 实际发出的请求编号，本地拦截时为空。
 * @return 附带结构化召回记录的发送快照。
 */
private fun DebugSendPerformance.withRecall(context: ReplyContext, attemptNumber: Int?): DebugSendPerformance {
    val observation = context.recall ?: return this
    val timing = observation.timing
    val prior = if (timing != null) {
        recalls.firstOrNull { it.timing === timing }
    } else {
        recalls.lastOrNull()?.takeIf {
            it.timing == null && it.skipReason == observation.skipReason && it.query.text == observation.query
        }
    }
    if (prior != null && (prior.attemptNumber != null || attemptNumber == null)) return this
    val adoptedIds = context.facts.mapTo(hashSetOf()) { it.id }
    val summaries = observation.candidates.mapValues { (_, summary) -> summary.toDebug() }
    val bm25 = observation.bm25?.map { hit ->
        DebugRecallHit(hit.id, hit.rank, hit.score, hit.id in adoptedIds, summaries[hit.id])
    }
    val vector = observation.vector?.map { hit ->
        DebugRecallHit(hit.id, hit.rank, hit.score, hit.id in adoptedIds, summaries[hit.id])
    }
    val omitted = observation.omitted.entries.sortedBy { it.key }.map { (factId, reason) ->
        DebugOmittedFact(factId, reason, summaries[factId])
    }
    val observed = DebugRecallRecord(
        query = DebugText.capture(observation.query),
        timing = timing,
        bm25 = bm25,
        vector = vector,
        omitted = omitted,
        adoptedCount = context.facts.size.takeIf { attemptNumber != null },
        attemptNumber = attemptNumber,
        skipReason = observation.skipReason,
    )
    return copy(recalls = if (prior == null) recalls + observed else recalls.map { if (it === prior) observed else it })
}

/** 将候选事实摘要转为长度受限的调试结构。 */
private fun FactSummary.toDebug(): DebugRecallFactSummary = DebugRecallFactSummary(
    text = DebugText.capture(text, limit = MAX_FACT_SUMMARY_LENGTH),
    time = time,
    historical = historical,
)

/**
 * 为尚未结束的最后一次模型调用设置实际结束信息。
 * @param endedNanos 调用结束的单调时钟时间。
 * @param metrics 可用的模型和传输指标。
 * @param failure 本次模型调用的失败类型。
 * @param failed 此次调用是否失败。
 * @return 按开始时间排列的模型调用记录。
 */
private fun DebugSendPerformance.endAttempt(
    endedNanos: Long,
    metrics: LlmRequestMetrics?,
    failure: LlmFailureKind?,
    failed: Boolean = false,
): List<DebugModelAttempt> {
    val active = attempts.lastOrNull()?.takeIf { it.endedNanos == null } ?: return attempts
    return attempts.dropLast(1) + active.copy(endedNanos = endedNanos, metrics = metrics, failure = failure, failed = failed)
}
