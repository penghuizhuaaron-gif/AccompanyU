package com.duoravens.accompanyu.debug

import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseObservation
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallSkipReason
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRole
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val turnTimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * 将纳秒差格式化为易读时长，兼顾短阶段精度与秒级大耗时。
 * @param nanos 需要格式化的时钟差。
 * @return 带单位的时长文本。
 */
internal fun formatDuration(nanos: Long): String {
    val value = nanos.coerceAtLeast(0L)
    return when {
        value >= 1_000_000_000L -> String.format(Locale.ROOT, "%.2f s", value / 1_000_000_000.0)
        value % 1_000_000L == 0L -> "${value / 1_000_000L} ms"
        value < 50_000L -> "<0.1 ms"
        else -> String.format(Locale.ROOT, "%.1f ms", value / 1_000_000.0)
    }
}

/**
 * 格式化检索原始分数为固定三位小数。
 * @param score 原始检索分值。
 * @return 三位小数文本。
 */
internal fun formatScore(score: Double): String = String.format(Locale.ROOT, "%.3f", score)

/**
 * 将时间和输入组织成便于识别轮次的单行文本。
 * @param turn 当前要标识的发送记录。
 * @return 本地时间和压缩空白后的输入预览。
 */
internal fun formatTurnLabel(turn: DebugTurn): String {
    val time = Instant.ofEpochMilli(turn.startedAtMillis).atZone(ZoneId.systemDefault()).format(turnTimeFormat)
    val line = turn.input.text.lineSequence().joinToString(" ") { it.trim() }
    val preview = DebugText.capture(line, limit = 60)
    val ellipsis = if (preview.truncated) "…" else ""
    return "$time  ${preview.text}$ellipsis"
}

/** 返回本轮结果的主状态文案。 */
internal fun formatOutcomeStatus(turn: DebugTurn): String = when (val outcome = turn.outcome) {
    DebugTurn.Outcome.Sending -> "发送中"
    DebugTurn.Outcome.Sent -> "回复已保存"
    is DebugTurn.Outcome.Failed -> when (outcome.stage) {
        SendFailureStage.HISTORY -> "读取上下文失败"
        SendFailureStage.MODEL -> "模型请求失败"
        SendFailureStage.SAVE -> "保存失败"
    }
}

/** 返回本轮失败的可读说明，成功或进行中时为空。 */
internal fun formatOutcomeExplanation(turn: DebugTurn): String? {
    val failure = turn.outcome as? DebugTurn.Outcome.Failed ?: return null
    return failure.storageHint ?: when (failure.stage) {
        SendFailureStage.HISTORY -> if (turn.request == null) "本轮未调用模型" else "重试前重新读取上下文失败"
        SendFailureStage.MODEL -> when (failure.modelFailure) {
            LlmFailureKind.CONFIGURATION -> "请求配置无效，本轮未发出"
            LlmFailureKind.CONNECTION -> "连接模型服务失败"
            LlmFailureKind.READING_RESPONSE -> "读取模型服务响应失败"
            LlmFailureKind.SERVICE -> "模型服务返回错误"
            LlmFailureKind.CONTEXT_LENGTH -> "模型上下文容量不足"
            LlmFailureKind.INVALID_REPLY -> "模型服务的响应没有可用正文"
            null -> "本轮未收到可用回复"
        }
        SendFailureStage.SAVE -> "已收到回复，本轮消息未写入聊天记录"
    }
}

/** 将模型失败类别转为简短文案。 */
internal fun formatFailureKind(failure: LlmFailureKind): String = when (failure) {
    LlmFailureKind.CONFIGURATION -> "请求配置无效"
    LlmFailureKind.CONNECTION -> "连接失败"
    LlmFailureKind.READING_RESPONSE -> "读取响应失败"
    LlmFailureKind.SERVICE -> "服务返回错误"
    LlmFailureKind.CONTEXT_LENGTH -> "上下文容量不足"
    LlmFailureKind.INVALID_REPLY -> "响应无可用正文"
}

/** 将召回跳过原因转为可读说明。 */
internal fun formatSkipReason(reason: RecallSkipReason): String = when (reason) {
    RecallSkipReason.BLANK_QUERY -> "输入无有效检索线索，已跳过召回"
    RecallSkipReason.EMPTY_CORPUS -> "尚无可召回事实，已跳过检索"
    RecallSkipReason.REQUIRED_EXCEEDS_CAPACITY -> "必带内容超出模型容量，已跳过召回"
}

/** 将消息角色转为中文徽章文本。 */
internal fun formatRoleLabel(role: LlmRole): String = when (role) {
    LlmRole.SYSTEM -> "系统"
    LlmRole.USER -> "用户"
    LlmRole.ASSISTANT -> "助手"
}

/** 将候选事实摘要拼接为带时间与历史标记的一行展示文案。 */
internal fun formatFactSummary(summary: DebugRecallFactSummary): String = buildString {
    if (summary.historical) append("[曾经成立] ")
    summary.time?.let { append("[$it] ") }
    append(summary.text.text)
    if (summary.text.truncated) append("…")
}

/** 返回最后一次带有效用量或最终执行的模型尝试，供概览摘要使用。 */
internal fun primaryAttempt(performance: DebugSendPerformance): DebugModelAttempt? =
    performance.attempts.lastOrNull { it.metrics != null } ?: performance.attempts.lastOrNull()

/**
 * 生成本轮结构化诊断快照，供一键复制与离线排查使用。
 * 仅输出已脱敏的面板记录，不包含凭据、鉴权头或原始错误响应体。
 */
internal fun formatTurnSnapshot(turn: DebugTurn): String = buildString {
    val time = Instant.ofEpochMilli(turn.startedAtMillis).atZone(ZoneId.systemDefault()).format(turnTimeFormat)
    appendLine("【对话调试快照】$time")
    appendLine("状态：${formatOutcomeStatus(turn)}")
    formatOutcomeExplanation(turn)?.let { appendLine("原因：$it") }
    turn.request?.let { req ->
        appendLine("模型：${req.model}（${req.totalMessageCount} 条消息 · ${req.totalCharCount} 字）")
    }
    val perf = turn.performance
    perf.startedNanos?.let { started ->
        val summaryParts = buildList {
            perf.finishedNanos?.let { add("端到端 ${formatDuration(it - started)}") }
            perf.replyNanos?.let { add("收到回复 ${formatDuration(it - started)}") }
            val modelBoundary = perf.modelPhaseStartNanos
            val prepEnd = modelBoundary ?: perf.finishedNanos
            prepEnd?.let { add("准备 ${formatDuration(it - started)}") }
            if (modelBoundary != null) {
                (perf.replyNanos ?: perf.finishedNanos)?.let { add("模型 ${formatDuration(it - modelBoundary)}") }
            }
            if (perf.replyNanos != null && perf.finishedNanos != null) {
                add("保存 ${formatDuration(perf.finishedNanos - perf.replyNanos)}")
            }
        }
        if (summaryParts.isNotEmpty()) appendLine("耗时：${summaryParts.joinToString(" · ")}")
    }
    primaryAttempt(perf)?.metrics?.let { metrics ->
        val tokenParts = listOfNotNull(
            metrics.httpStatus?.let { "HTTP $it" },
            metrics.inputTokens?.let { "输入 $it" },
            metrics.cacheHitTokens?.let { "缓存命中 $it" },
            metrics.outputTokens?.let { "输出 $it" },
            metrics.reasoningTokens?.let { "思考 $it" },
        )
        if (tokenParts.isNotEmpty()) appendLine("用量：${tokenParts.joinToString(" · ")}")
    }
    if (perf.rejections.isNotEmpty()) {
        val tokens = perf.rejections.mapNotNull { it.inputTokens }.joinToString("、")
        appendLine("本地容量拦截：${perf.rejections.size} 次" + if (tokens.isNotEmpty()) "（输入 token：$tokens）" else "")
    }
    if (perf.attempts.size > 1) {
        appendLine("模型尝试：${perf.attempts.size} 次（重试 ${perf.attempts.size - 1} 次）")
    }
    appendLine()
    appendLine("【本轮输入】" + if (turn.input.truncated) "（记录已截断）" else "")
    appendLine(turn.input.text)
    appendLine()
    appendLine("【模型回复】" + if (turn.reply?.truncated == true) "（记录已截断）" else "")
    appendLine(turn.reply?.text ?: if (turn.outcome == DebugTurn.Outcome.Sending) "等待回复" else "本轮无回复")
    turn.request?.let { req ->
        appendLine()
        appendLine("【上下文来源】")
        req.sources.forEach { source ->
            val coverage = source.coveredThrough?.let { "（覆盖至第 $it 条）" }.orEmpty()
            appendLine("- ${source.summary} · ${source.charCount} 字$coverage")
        }
        if (turn.olderHistoryOmitted) appendLine("- 提示：更早的历史未纳入本轮")
    }
    if (perf.recalls.isNotEmpty()) {
        appendLine()
        appendLine("【记忆召回】")
        perf.recalls.forEachIndexed { index, recall ->
            val header = when {
                recall.attemptNumber == null -> "本地容量拦截"
                perf.recalls.size > 1 -> "请求 ${recall.attemptNumber}"
                else -> "第 ${index + 1} 次"
            }
            appendLine("[$header] 查询：${recall.query.text.ifEmpty { "（空）" }}")
            recall.skipReason?.let { appendLine("  状态：${formatSkipReason(it)}") }
            recall.timing?.let { timing ->
                val meta = listOfNotNull(
                    timing.corpusSize?.let { "语料 $it 条" },
                    timing.vectorCount?.let { "向量 $it 条" },
                    timing.corpusCacheHit?.let { if (it) "缓存命中" else "冷加载" },
                    timing.usedVectorShortlist?.takeIf { it }?.let { "汉明初筛" },
                    timing.fusedCount?.let { "融合 $it 条" },
                    recall.adoptedCount?.let { "采用 $it 条" },
                    timing.completedNanos?.let { "耗时 ${formatDuration(it - timing.startedNanos)}" },
                )
                if (meta.isNotEmpty()) appendLine("  指标：${meta.joinToString(" · ")}")
                timing.phases.filter { it.stage == RecallStage.ROUTE }.forEach { phase ->
                    appendLine("  ${routeLine(phase)}")
                }
            }
            recall.bm25?.takeIf { it.isNotEmpty() }?.let { hits ->
                appendLine("  BM25 候选：")
                hits.forEach { hit -> appendLine("    #${hit.rank} 事实${hit.id} (${formatScore(hit.score)})" +
                    (if (hit.adopted) " [已采用]" else "") +
                    (hit.summary?.let { " ${formatFactSummary(it)}" }.orEmpty())) }
            }
            recall.vector?.takeIf { it.isNotEmpty() }?.let { hits ->
                appendLine("  向量候选：")
                hits.forEach { hit -> appendLine("    #${hit.rank} 事实${hit.id} (${formatScore(hit.score)})" +
                    (if (hit.adopted) " [已采用]" else "") +
                    (hit.summary?.let { " ${formatFactSummary(it)}" }.orEmpty())) }
            }
            if (recall.omitted.isNotEmpty()) {
                appendLine("  未采用：")
                recall.omitted.forEach { item ->
                    appendLine("    事实${item.id} · ${item.reason}" +
                        (item.summary?.let { " · ${formatFactSummary(it)}" }.orEmpty()))
                }
            }
        }
    }
    if (perf.handoffs.isNotEmpty()) {
        appendLine()
        appendLine("【事实交接等待】")
        perf.handoffs.forEach { handoff ->
            val elapsed = handoff.endedNanos?.let { formatDuration(it - handoff.startedNanos) } ?: "进行中"
            val boundary = when {
                handoff.endedNanos == null -> "边界 ${handoff.before}"
                handoff.after == null -> "边界 ${handoff.before} → 未知"
                handoff.after > handoff.before -> "边界 ${handoff.before} → ${handoff.after}"
                else -> "边界维持 ${handoff.before}"
            }
            appendLine("- 耗时 $elapsed · $boundary")
        }
    }
    turn.backgroundSummary?.let { summary ->
        appendLine()
        appendLine("【后台摘要】${summary.summary}")
    }
}.trimEnd()

/**
 * 按发送顺序导出提交给模型的请求正文，供请求页一键复制。
 */
internal fun formatRequestText(turn: DebugTurn): String {
    val request = turn.request ?: return ""
    return buildString {
        appendLine("模型：${request.model}")
        appendLine("消息数：${request.totalMessageCount} · 总字数：${request.totalCharCount}")
        request.sources.forEach { source ->
            appendLine()
            val coverage = source.coveredThrough?.let { "（覆盖至第 $it 条）" }.orEmpty()
            appendLine("=== ${source.label}$coverage ===")
            source.messages.forEach { message ->
                val truncated = if (message.body.truncated) " [记录已截断]" else ""
                appendLine("[${formatRoleLabel(message.role)}]$truncated")
                appendLine(message.body.text)
            }
        }
        appendLine()
        appendLine("=== 本轮输入 ===")
        val truncated = if (turn.input.truncated) " [记录已截断]" else ""
        appendLine("[用户]$truncated")
        appendLine(turn.input.text)
    }.trimEnd()
}

private fun routeLine(phase: RecallPhaseObservation): String {
    val lane = when (phase.lane) {
        RecallLane.BM25 -> "BM25"
        RecallLane.VECTOR -> "向量"
        RecallLane.SHARED -> "共享"
    }
    val detail = when (phase.outcome) {
        RecallPhaseOutcome.COMPLETE -> {
            val start = phase.startedNanos
            val end = phase.endedNanos
            val dur = if (start != null && end != null) formatDuration(end - start) else "完成"
            val count = phase.count?.let { " · $it 条" }.orEmpty()
            "$dur$count"
        }
        RecallPhaseOutcome.NOT_READY -> "未就绪"
        RecallPhaseOutcome.SKIPPED -> "已跳过"
        RecallPhaseOutcome.FAILED -> "失败"
    }
    return "$lane：$detail"
}
