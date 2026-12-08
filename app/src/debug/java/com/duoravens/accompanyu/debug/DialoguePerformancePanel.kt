package com.duoravens.accompanyu.debug

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseObservation
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage
import kotlin.math.roundToInt

/** 同一张时间图中各区间共享的单调时钟范围。 */
private data class TimelineAxis(val start: Long, val end: Long) {
    /**
     * 把时间戳换算为横轴上的相对位置。
     * @param time 单调时钟时间戳，单位为纳秒。
     * @return 限制在横轴内的位置比例。
     */
    fun fraction(time: Long): Float = ((time - start).toDouble() / (end - start).coerceAtLeast(1)).toFloat()
        .coerceIn(0f, 1f)
}

/** 用于展示的阶段区间。缺少结束时刻时只显示起点和实测状态。 */
private data class TimelineInterval(val label: String, val start: Long?, val end: Long?, val status: String? = null)

/** 阶段占比条中的一段。 */
private data class StageSegment(val label: String, val durationNanos: Long, val color: Color)

/** 模型请求区中按执行时间排序的拦截或调用条目。 */
private sealed interface AttemptTimelineEntry {
    val sortNanos: Long

    data class Rejection(val rejection: DebugCapacityRejection) : AttemptTimelineEntry {
        override val sortNanos: Long get() = rejection.atNanos
    }

    data class Attempt(val index: Int, val attempt: DebugModelAttempt) : AttemptTimelineEntry {
        override val sortNanos: Long get() = attempt.startedNanos
    }
}

/**
 * 性能标签页主体：以卡片分区展示阶段耗时、记忆召回、模型尝试/容量拦截和事实交接等待。
 * @param performance 当前轮次的性能快照。
 */
@Composable
internal fun DialoguePerformancePanel(performance: DebugSendPerformance) {
    val started = performance.startedNanos
    if (started == null) {
        DebugCard {
            SectionTitle("发送性能")
            Text("暂无性能数据", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StageBreakdownCard(performance, started)
        performance.recalls.forEach { recall ->
            RecallCard(recall, performance.recalls.size > 1)
        }
        if (performance.attempts.isNotEmpty() || performance.rejections.isNotEmpty()) {
            ModelAttemptsCard(performance, started)
        }
        if (performance.handoffs.isNotEmpty()) {
            HandoffWaitsCard(performance, started)
        }
    }
}

/** 展示端到端/收到回复摘要、阶段占比条、相对时间线及可选的准备子阶段细分。 */
@Composable
private fun StageBreakdownCard(performance: DebugSendPerformance, started: Long) {
    val colors = MaterialTheme.colorScheme
    val modelStart = performance.modelPhaseStartNanos
    val response = performance.replyNanos
    val finished = performance.finishedNanos
    val lastActivity = listOfNotNull(
        performance.attempts.lastOrNull()?.let { it.endedNanos ?: it.startedNanos },
        performance.rejections.lastOrNull()?.atNanos,
        performance.handoffs.lastOrNull()?.let { it.endedNanos ?: it.startedNanos },
    ).maxOrNull()
    val end = finished ?: response ?: lastActivity ?: started
    val axis = TimelineAxis(started, end)
    val totalNanos = (end - started).coerceAtLeast(0L)

    val prepEnd = modelStart ?: finished
    val modelEnd = response ?: finished
    val stages = buildList {
        add(Triple("上下文准备", TimelineInterval("上下文准备", started, prepEnd), colors.secondary))
        if (modelStart != null) {
            add(Triple("模型请求", TimelineInterval("模型请求", modelStart, modelEnd), colors.primary))
        }
        if (response != null) {
            add(Triple("保存", TimelineInterval("保存", response, finished), colors.tertiary))
        }
    }
    val segments = stages.mapNotNull { (label, interval, color) ->
        val start = interval.start ?: return@mapNotNull null
        val stop = interval.end ?: return@mapNotNull null
        StageSegment(label, (stop - start).coerceAtLeast(0L), color)
    }

    DebugCard {
        SectionTitle("阶段耗时")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            finished?.let { MetricChip("端到端 ${formatDuration(it - started)}") }
            response?.let { MetricChip("收到回复 ${formatDuration(it - started)}") }
            if (finished == null && response == null) MetricChip("计时中")
        }
        if (segments.isNotEmpty() && totalNanos > 0L) {
            StageProportionBar(segments, totalNanos)
        }
        TimelineRuler(axis)
        stages.forEach { (_, interval, color) ->
            val share = if (interval.start != null && interval.end != null && totalNanos > 0L) {
                val pct = (((interval.end - interval.start).coerceAtLeast(0L) * 100.0) / totalNanos).roundToInt()
                "$pct%"
            } else null
            TimelineRow(interval = interval, axis = axis, color = color, shareLabel = share)
        }
        performance.prep?.let { prep ->
            val breakdown = listOfNotNull(
                prep.dbReadNanos?.let { "读取对话库" to formatDuration(it) },
                prep.recallNanos?.let { "记忆召回" to formatDuration(it) },
                prep.checkNanos?.let {
                    (if (prep.usedTokenizer) "容量核算（本地分词）" else "容量核算（快速估算）") to formatDuration(it)
                },
            )
            if (breakdown.isNotEmpty()) {
                HorizontalDivider()
                var showPrep by remember { mutableStateOf(false) }
                Disclosure(if (showPrep) "收起准备阶段细分" else "查看准备阶段细分", showPrep) { showPrep = !showPrep }
                if (showPrep) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        breakdown.forEach { (name, value) ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(name, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                Text(value, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 绘制阶段耗时占比堆叠条，保证短阶段仍具有可见最小宽度。 */
@Composable
private fun StageProportionBar(segments: List<StageSegment>, totalNanos: Long) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
            .clip(RoundedCornerShape(5.dp)),
    ) {
        drawRect(track)
        if (totalNanos <= 0L || segments.isEmpty()) return@Canvas
        val minSlice = 4.dp.toPx()
        val gap = 2.dp.toPx()
        val totalGap = gap * (segments.size - 1)
        val available = (size.width - totalGap).coerceAtLeast(0f)
        val rawWidths = segments.map { ((it.durationNanos.toDouble() / totalNanos) * available).toFloat() }
        val adjusted = rawWidths.map { if (it > 0f) maxOf(it, minSlice) else 0f }
        val sum = adjusted.sum().coerceAtLeast(1f)
        val scale = if (sum > available) available / sum else 1f
        var x = 0f
        segments.forEachIndexed { index, segment ->
            val width = adjusted[index] * scale
            if (width > 0f) {
                drawRect(segment.color, topLeft = Offset(x, 0f), size = Size(width, size.height))
                x += width + gap
            }
        }
    }
}

/** 合并展示一次召回的语料覆盖、并行时间线与结构化候选取舍详情。 */
@Composable
private fun RecallCard(recall: DebugRecallRecord, showAttempt: Boolean) {
    val timing = recall.timing
    val title = when {
        recall.attemptNumber == null -> "记忆召回 · 本地容量拦截"
        showAttempt -> "记忆召回 · 请求 ${recall.attemptNumber}"
        else -> "记忆召回"
    }
    val colors = MaterialTheme.colorScheme

    DebugCard {
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        if (recall.query.text.isNotEmpty()) {
            Text("查询 · ${recall.query.text}", style = MaterialTheme.typography.bodyMedium)
            if (recall.query.truncated) {
                Text("查询已截断", style = MaterialTheme.typography.labelSmall, color = colors.error)
            }
        }
        recall.skipReason?.let { reason ->
            StatusBadge(formatSkipReason(reason), colors.secondaryContainer, colors.onSecondaryContainer)
        }
        val chips = buildList {
            timing?.corpusSize?.let { add("语料 $it 条") }
            timing?.vectorCount?.let { add("向量 $it 条") }
            timing?.corpusCacheHit?.let { add(if (it) "缓存命中" else "冷加载") }
            if (timing?.usedVectorShortlist == true) add("汉明初筛")
            timing?.fusedCount?.let { add("融合 $it 条") }
            recall.adoptedCount?.let { add("采用 $it 条") }
            timing?.completedNanos?.let { add("耗时 ${formatDuration(it - timing.startedNanos)}") }
        }
        if (chips.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                chips.forEach { MetricChip(it) }
            }
        }
        if (timing != null && timing.phases.isNotEmpty()) {
            val lastEnd = timing.phases.mapNotNull { it.endedNanos }.maxOrNull()
            val hadTimeout = timing.phases.any { it.outcome == RecallPhaseOutcome.NOT_READY }
            val completion = timing.completedNanos ?: lastEnd ?: timing.startedNanos
            val end = maxOf(
                timing.startedNanos,
                lastEnd ?: completion,
                completion,
                if (hadTimeout) timing.deadlineNanos else timing.startedNanos,
            )
            val axis = TimelineAxis(timing.startedNanos, end)
            val deadline = timing.deadlineNanos.takeIf { it <= end }
            val phaseDetails = timing.phases.filter { it.lane != RecallLane.SHARED && it.stage != RecallStage.ROUTE }

            TimelineRuler(axis)
            if (deadline != null) {
                Text(
                    "截止 +${formatDuration(deadline - axis.start)}",
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            timing.phases
                .filter { it.lane == RecallLane.SHARED && it.stage != RecallStage.FUSION && it.stage != RecallStage.SELECTION }
                .forEach { phase -> TimelineRow(recallInterval(phase), axis, colors.secondary, deadline) }
            timing.phases
                .filter { it.stage == RecallStage.ROUTE }
                .sortedBy { it.lane.ordinal }
                .forEach { phase ->
                    val count = when (phase.lane) {
                        RecallLane.BM25 -> recall.bm25?.size
                        RecallLane.VECTOR -> recall.vector?.size
                        RecallLane.SHARED -> null
                    }
                    TimelineRow(recallInterval(phase, count), axis, laneColor(phase.lane), deadline)
                }
            timing.phases
                .filter { it.lane == RecallLane.SHARED && (it.stage == RecallStage.FUSION || it.stage == RecallStage.SELECTION) }
                .forEach { phase -> TimelineRow(recallInterval(phase), axis, colors.secondary, deadline) }
            if (phaseDetails.isNotEmpty()) {
                var showDetails by remember { mutableStateOf(false) }
                Disclosure(if (showDetails) "收起支路阶段" else "查看支路阶段", showDetails) {
                    showDetails = !showDetails
                }
                if (showDetails) {
                    phaseDetails
                        .sortedWith(compareBy({ it.lane.ordinal }, { it.startedNanos ?: Long.MAX_VALUE }))
                        .forEach { phase -> TimelineRow(recallInterval(phase), axis, laneColor(phase.lane), deadline) }
                }
            }
        }
        val hasCandidates = !recall.bm25.isNullOrEmpty() || !recall.vector.isNullOrEmpty() || recall.omitted.isNotEmpty()
        if (hasCandidates) {
            HorizontalDivider()
            var showCandidates by remember { mutableStateOf(false) }
            val trailing = listOfNotNull(
                recall.bm25?.size?.let { "BM25 $it" },
                recall.vector?.size?.let { "向量 $it" },
                recall.omitted.size.takeIf { it > 0 }?.let { "未采用 $it" },
            ).joinToString(" · ")
            Disclosure(
                label = if (showCandidates) "收起候选与取舍详情" else "查看候选与取舍详情",
                expanded = showCandidates,
                trailing = trailing.ifEmpty { null },
            ) { showCandidates = !showCandidates }
            if (showCandidates) {
                RecallCandidatesDetails(recall)
            }
        }
    }
}

/** 结构化列出 BM25 候选、向量候选及未采用事实的具体淘汰原因。 */
@Composable
private fun RecallCandidatesDetails(recall: DebugRecallRecord) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        recall.bm25?.takeIf { it.isNotEmpty() }?.let { hits ->
            RecallHitGroup("BM25 候选", hits)
        }
        recall.vector?.takeIf { it.isNotEmpty() }?.let { hits ->
            RecallHitGroup("向量候选", hits)
        }
        if (recall.omitted.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("未采用 / 过滤原因", style = MaterialTheme.typography.labelLarge)
                recall.omitted.forEach { item ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text("事实 #${item.id}", style = MaterialTheme.typography.labelLarge)
                                StatusBadge(
                                    item.reason,
                                    MaterialTheme.colorScheme.secondaryContainer,
                                    MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            item.summary?.let { summary ->
                                Text(
                                    formatFactSummary(summary),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 展示单路检索的排名、分数、采用状态与事实正文预览。 */
@Composable
private fun RecallHitGroup(title: String, hits: List<DebugRecallHit>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        hits.forEach { hit ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("第 ${hit.rank} 名 · 事实 #${hit.id}", style = MaterialTheme.typography.labelLarge)
                        MetricChip("分值 ${formatScore(hit.score)}")
                        if (hit.adopted) {
                            StatusBadge(
                                "已采用",
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    hit.summary?.let { summary ->
                        Text(
                            formatFactSummary(summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 为一条实际记录生成状态和时间，缺少完成时保留状态文字。
 * @param phase 策略无关的召回阶段。
 * @param routeCount 支路的实际候选数。
 * @return 供时间线显示的区间。
 */
private fun recallInterval(phase: RecallPhaseObservation, routeCount: Int? = null): TimelineInterval {
    val lane = when (phase.lane) {
        RecallLane.SHARED -> null
        RecallLane.BM25 -> "BM25"
        RecallLane.VECTOR -> "向量"
    }
    val operation = when (phase.stage) {
        RecallStage.QUERY -> "查询准备"
        RecallStage.CORPUS -> "语料准备"
        RecallStage.ROUTE -> null
        RecallStage.ENCODE -> "查询编码"
        RecallStage.CANDIDATES -> "候选生成"
        RecallStage.SCORE -> "候选评分"
        RecallStage.FUSION -> "排名融合"
        RecallStage.SELECTION -> "上下文选用"
    }
    val count = routeCount ?: phase.count
    val label = listOfNotNull(lane, operation, count?.takeIf { phase.outcome == RecallPhaseOutcome.COMPLETE }?.let { "$it 条" })
        .joinToString(" · ")
    val status = when (phase.outcome) {
        RecallPhaseOutcome.COMPLETE -> null
        RecallPhaseOutcome.NOT_READY -> "未就绪"
        RecallPhaseOutcome.SKIPPED -> "已跳过"
        RecallPhaseOutcome.FAILED -> "失败"
    }
    return TimelineInterval(label, phase.startedNanos, phase.endedNanos.takeIf { phase.outcome == RecallPhaseOutcome.COMPLETE }, status)
}

/** 按执行顺序展示本地容量拦截与每次真实模型请求尝试。 */
@Composable
private fun ModelAttemptsCard(performance: DebugSendPerformance, started: Long) {
    val attemptCount = performance.attempts.size
    val rejectionCount = performance.rejections.size
    val titleParts = buildList {
        if (attemptCount > 0) add("请求尝试 $attemptCount 次")
        if (attemptCount > 1) add("重试 ${attemptCount - 1} 次")
        if (rejectionCount > 0) add("本地拦截 $rejectionCount 次")
    }
    val entries = buildList<AttemptTimelineEntry> {
        performance.rejections.forEach { add(AttemptTimelineEntry.Rejection(it)) }
        performance.attempts.forEachIndexed { index, attempt -> add(AttemptTimelineEntry.Attempt(index, attempt)) }
    }.sortedBy { it.sortNanos }

    DebugCard {
        Text(
            titleParts.joinToString(" · "),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        entries.forEach { entry ->
            when (entry) {
                is AttemptTimelineEntry.Rejection -> {
                    val rejection = entry.rejection
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                StatusBadge(
                                    "本地容量拦截",
                                    MaterialTheme.colorScheme.errorContainer,
                                    MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Text(
                                    "+${formatDuration(rejection.atNanos - started)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            val meta = listOfNotNull(
                                rejection.inputTokens?.let { "输入 token $it" },
                                rejection.checkElapsedNanos?.let { "核算耗时 ${formatDuration(it)}" },
                                rejection.adoptedFacts.takeIf { it > 0 }?.let { "待降级事实 $it 条" },
                            )
                            if (meta.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    meta.forEach { MetricChip(it) }
                                }
                            }
                        }
                    }
                }
                is AttemptTimelineEntry.Attempt -> {
                    val attempt = entry.attempt
                    val duration = intervalText(TimelineInterval("", attempt.startedNanos, attempt.endedNanos), started)
                    val failureText = attempt.failure?.let(::formatFailureKind) ?: "请求失败".takeIf { attempt.failed }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text("第 ${entry.index + 1} 次 · ${attempt.model}", style = MaterialTheme.typography.labelLarge)
                                failureText?.let {
                                    StatusBadge(
                                        it,
                                        MaterialTheme.colorScheme.errorContainer,
                                        MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                            duration?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            val metricsChips = buildList {
                                attempt.metrics?.let { metrics ->
                                    metrics.httpStatus?.let { add("HTTP $it") }
                                    metrics.httpElapsedNanos?.let { add("HTTP 耗时 ${formatDuration(it)}") }
                                    metrics.inputTokens?.let { add("输入 token $it") }
                                    metrics.cacheHitTokens?.let { add("缓存命中 $it") }
                                    metrics.outputTokens?.let { add("输出 token $it") }
                                    metrics.reasoningTokens?.let { add("思考 token $it") }
                                }
                                if (attemptCount > 1) attempt.adoptedFacts?.let { add("记忆采用 $it 条") }
                            }
                            if (metricsChips.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    metricsChips.forEach { MetricChip(it) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 显示实际等待交接的时间及前后边界。 */
@Composable
private fun HandoffWaitsCard(performance: DebugSendPerformance, started: Long) {
    DebugCard {
        Text("事实交接等待", modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        performance.handoffs.forEach { handoff ->
            val duration = intervalText(TimelineInterval("", handoff.startedNanos, handoff.endedNanos), started)
            val boundary = when {
                handoff.endedNanos == null -> "起始边界 ${handoff.before}"
                handoff.after == null -> "起始边界 ${handoff.before} · 结束边界未知"
                handoff.after > handoff.before -> "边界推进 ${handoff.before} → ${handoff.after}"
                else -> "边界维持 ${handoff.before}"
            }
            Text(
                listOfNotNull(duration, boundary).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 在每条轨道上方展示同一相对时钟的刻度。 */
@Composable
private fun TimelineRuler(axis: TimelineAxis) {
    val duration = (axis.end - axis.start).coerceAtLeast(0L)
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.labelSmall
    Box(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
        Text("+0 ms", Modifier.align(Alignment.CenterStart), color = color, style = style)
        if (duration > 0L) {
            Text("+${formatDuration(duration / 2)}", Modifier.align(Alignment.Center), color = color, style = style)
            Text("+${formatDuration(duration)}", Modifier.align(Alignment.CenterEnd), color = color, style = style)
        }
    }
}

/** 在统一横轴中绘制区间，并提供同样精度的可访问文字。 */
@Composable
private fun TimelineRow(
    interval: TimelineInterval,
    axis: TimelineAxis,
    color: Color,
    deadline: Long? = null,
    shareLabel: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Text(interval.label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            shareLabel?.let {
                Text(it, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        }
        intervalText(interval, axis.start)?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Canvas(Modifier.fillMaxWidth().height(9.dp)) {
            val markerRadius = 2.dp.toPx()
            val usableWidth = (size.width - 2 * markerRadius).coerceAtLeast(0f)
            val middle = size.height / 2
            val trackHeight = 4.dp.toPx()
            val top = middle - trackHeight / 2
            val radius = CornerRadius(trackHeight / 2)
            drawRoundRect(colors.surfaceVariant, Offset(markerRadius, top), Size(usableWidth, trackHeight), radius)
            for (tick in 0..2) {
                val x = markerRadius + usableWidth * tick / 2f
                drawLine(colors.outlineVariant, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
            }
            interval.start?.let { start ->
                val left = markerRadius + usableWidth * axis.fraction(start)
                val right = interval.end?.let { markerRadius + usableWidth * axis.fraction(it) } ?: left
                if (right > left) {
                    drawRoundRect(color, Offset(left, top), Size(right - left, trackHeight), radius)
                } else {
                    drawCircle(color, markerRadius, Offset(left, middle))
                }
            }
            deadline?.let {
                val x = markerRadius + usableWidth * axis.fraction(it)
                drawLine(colors.error, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
            }
        }
    }
}

/** 为时间线生成相对起止时刻、实测耗时和状态。 */
private fun intervalText(interval: TimelineInterval, origin: Long): String? {
    val start = interval.start ?: return interval.status
    val end = interval.end
    val begin = "+${formatDuration(start - origin)}"
    if (end == null) return "$begin 开始 · ${interval.status ?: "进行中"}"
    return "$begin → +${formatDuration(end - origin)} · 耗时 ${formatDuration(end - start)}"
}

/** 按支路分配与主题一致的轨道颜色。 */
@Composable
private fun laneColor(lane: RecallLane): Color = when (lane) {
    RecallLane.SHARED -> MaterialTheme.colorScheme.secondary
    RecallLane.BM25 -> MaterialTheme.colorScheme.primary
    RecallLane.VECTOR -> MaterialTheme.colorScheme.tertiary
}
