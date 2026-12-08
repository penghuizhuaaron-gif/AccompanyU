package com.duoravens.accompanyu.debug

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRole
import kotlinx.coroutines.delay

/** 调试面板的三类核心视图。 */
private enum class DebugTab(val title: String) {
    OVERVIEW("概览"),
    REQUEST("请求"),
    PERFORMANCE("性能"),
}

/**
 * 覆盖聊天页，以概览、请求、性能三标签页展示最近发送记录。
 * @param turns 按发送时间倒序排列的最近轮次。
 * @param selectedId 用户选中的轮次 ID，未指定或已淘汰时默认展示最新一轮。
 * @param onSelect 选择轮次时接收其 ID。
 * @param onClose 返回聊天页的操作。
 */
@Composable
internal fun DialogueDebugPanel(
    turns: List<DebugTurn>,
    selectedId: Long?,
    onSelect: (Long) -> Unit,
    onClose: () -> Unit,
) {
    val selected = turns.firstOrNull { it.id == selectedId } ?: turns.firstOrNull()
    val selectedIndex = selected?.let { current -> turns.indexOfFirst { it.id == current.id } } ?: -1
    var activeTab by remember { mutableStateOf(DebugTab.OVERVIEW) }
    var copiedTurnTick by remember { mutableIntStateOf(0) }
    var turnCopied by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(copiedTurnTick) {
        if (copiedTurnTick > 0) {
            turnCopied = true
            delay(1_500)
            turnCopied = false
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onClose) { Text("返回") }
                    Text(
                        "对话调试",
                        modifier = Modifier.weight(1f).padding(horizontal = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (selected != null) {
                        TextButton(onClick = {
                            copyPlainText(context, "对话调试快照", formatTurnSnapshot(selected))
                            copiedTurnTick++
                        }) {
                            Text(if (turnCopied) "已复制" else "复制")
                        }
                    }
                }
                if (turns.isEmpty() || selected == null) {
                    HorizontalDivider()
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.TopStart) {
                        Text(
                            "发送消息后可在这里查看",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                } else {
                    TurnSelectorBar(
                        turns = turns,
                        selected = selected,
                        selectedIndex = selectedIndex,
                        onSelect = onSelect,
                    )
                    SecondaryTabRow(selectedTabIndex = activeTab.ordinal) {
                        DebugTab.entries.forEach { tab ->
                            Tab(
                                selected = activeTab == tab,
                                onClick = { activeTab = tab },
                                text = { Text(tab.title, maxLines = 1) },
                            )
                        }
                    }
                    key(selected.id) {
                        val overviewScroll = rememberScrollState()
                        val requestScroll = rememberScrollState()
                        val performanceScroll = rememberScrollState()
                        when (activeTab) {
                            DebugTab.OVERVIEW -> Column(
                                modifier = Modifier.fillMaxSize().verticalScroll(overviewScroll)
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                OverviewTab(
                                    turn = selected,
                                    onOpenRequest = { activeTab = DebugTab.REQUEST },
                                    onOpenPerformance = { activeTab = DebugTab.PERFORMANCE },
                                )
                            }
                            DebugTab.REQUEST -> Column(
                                modifier = Modifier.fillMaxSize().verticalScroll(requestScroll)
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RequestTab(selected)
                            }
                            DebugTab.PERFORMANCE -> Column(
                                modifier = Modifier.fillMaxSize().verticalScroll(performanceScroll)
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                DialoguePerformancePanel(selected.performance)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 展示轮次下拉选择器以及上一轮/下一轮快捷切换条。 */
@Composable
private fun TurnSelectorBar(
    turns: List<DebugTurn>,
    selected: DebugTurn,
    selectedIndex: Int,
    onSelect: (Long) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var anchorWidthPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = !expanded },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { anchorWidthPx = it.size.width }
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" },
            ) {
                Text(
                    formatTurnLabel(selected),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("▾", modifier = Modifier.padding(start = 8.dp).clearAndSetSemantics {})
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = if (anchorWidthPx > 0) Modifier.width(with(density) { anchorWidthPx.toDp() }) else Modifier,
            ) {
                turns.forEach { turn ->
                    val status = when (turn.outcome) {
                        DebugTurn.Outcome.Sending -> "发送中"
                        is DebugTurn.Outcome.Failed -> "失败"
                        DebugTurn.Outcome.Sent -> "已保存"
                    }
                    val current = if (turn.id == selected.id) "已选中" else null
                    val supporting = listOfNotNull(status, current).joinToString(" · ")
                    DropdownMenuItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(formatTurnLabel(turn), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    supporting,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        },
                        onClick = {
                            expanded = false
                            onSelect(turn.id)
                        },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = { onSelect(turns[selectedIndex + 1].id) },
                enabled = selectedIndex in 0 until turns.lastIndex,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("上一轮")
            }
            Text(
                "${selectedIndex + 1} / ${turns.size}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = { onSelect(turns[selectedIndex - 1].id) },
                enabled = selectedIndex > 0,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("下一轮")
            }
        }
    }
}

/** 概览标签页：本轮结果与核心指标、输入与回复、上下文摘要。 */
@Composable
private fun OverviewTab(
    turn: DebugTurn,
    onOpenRequest: () -> Unit,
    onOpenPerformance: () -> Unit,
) {
    OutcomeSummaryCard(turn)

    DebugCard {
        DialogueBodyBlock(title = "本轮输入", role = LlmRole.USER, body = turn.input)
        HorizontalDivider()
        val reply = turn.reply
        if (reply == null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RoleBadge(LlmRole.ASSISTANT)
                SectionTitle("模型回复")
            }
            Text(
                if (turn.outcome == DebugTurn.Outcome.Sending) "等待回复" else "本轮无回复",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            DialogueBodyBlock(title = "模型回复", role = LlmRole.ASSISTANT, body = reply)
        }
    }

    DebugCard {
        SectionTitle("上下文")
        val request = turn.request
        if (request == null) {
            Text(
                when {
                    turn.failure == SendFailureStage.HISTORY -> "未读取到上下文"
                    turn.outcome == DebugTurn.Outcome.Sending -> "正在准备上下文"
                    else -> "本轮没有发出的模型请求"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text(
                request.sources.joinToString(" · ") { it.summary },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                request.sources.forEach { source ->
                    MetricChip("${source.summary} · ${source.charCount} 字")
                }
            }
            if (turn.olderHistoryOmitted) {
                Text(
                    "更早的历史未纳入本轮",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        turn.backgroundSummary?.let { summary ->
            HorizontalDivider()
            val title = "${summary.label} · ${summary.summary}"
            if (summary.messages.isEmpty()) {
                Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                ExpandableSourceContent(summary, title)
            }
        }
        if (turn.request != null || turn.performance.startedNanos != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (turn.request != null) {
                    OutlinedButton(onClick = onOpenRequest, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                        Text("查看模型请求")
                    }
                }
                if (turn.performance.startedNanos != null) {
                    OutlinedButton(onClick = onOpenPerformance, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                        Text("查看性能详情")
                    }
                }
            }
        }
    }
}

/** 展示本轮结果状态、失败说明及关键性能/用量摘要指标。 */
@Composable
private fun OutcomeSummaryCard(turn: DebugTurn) {
    val colors = MaterialTheme.colorScheme
    val status = formatOutcomeStatus(turn)
    val explanation = formatOutcomeExplanation(turn)
    val (container, content) = when (turn.outcome) {
        DebugTurn.Outcome.Sending -> colors.secondaryContainer to colors.onSecondaryContainer
        DebugTurn.Outcome.Sent -> colors.primaryContainer to colors.onPrimaryContainer
        is DebugTurn.Outcome.Failed -> colors.errorContainer to colors.onErrorContainer
    }
    val perf = turn.performance
    val summaryChips = buildList {
        perf.startedNanos?.let { started ->
            perf.finishedNanos?.let { add("端到端 ${formatDuration(it - started)}") }
            perf.replyNanos?.let { add("收到回复 ${formatDuration(it - started)}") }
            if (perf.finishedNanos == null && perf.replyNanos == null) add("计时中")
        }
        turn.request?.let { add(it.model) }
        primaryAttempt(perf)?.metrics?.let { metrics ->
            metrics.inputTokens?.let { add("输入 $it tok") }
            metrics.cacheHitTokens?.let { add("缓存命中 $it") }
            metrics.outputTokens?.let { add("输出 $it tok") }
            metrics.reasoningTokens?.let { add("思考 $it tok") }
        }
        if (perf.attempts.size > 1) add("重试 ${perf.attempts.size - 1} 次")
        if (perf.rejections.isNotEmpty()) add("本地拦截 ${perf.rejections.size} 次")
    }

    DebugCard {
        Column(
            modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusBadge(text = status, containerColor = container, contentColor = content)
            explanation?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
            }
            if (summaryChips.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    summaryChips.forEach { MetricChip(it) }
                }
            }
        }
    }
}

/** 请求标签页：按发送顺序展示提交给模型的全部来源与消息。 */
@Composable
private fun RequestTab(turn: DebugTurn) {
    val request = turn.request
    if (request == null) {
        DebugCard {
            SectionTitle("模型请求")
            Text(
                when {
                    turn.failure == SendFailureStage.HISTORY -> "未读取到上下文，本轮未组装请求"
                    turn.outcome == DebugTurn.Outcome.Sending -> "正在准备上下文与请求"
                    else -> "本轮没有发出的模型请求"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }
    val context = LocalContext.current
    var copiedTick by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            copied = true
            delay(1_500)
            copied = false
        }
    }

    val failure = turn.outcome as? DebugTurn.Outcome.Failed
    val requestNotice = if (turn.failure == SendFailureStage.MODEL) {
        when (failure?.modelFailure) {
            LlmFailureKind.CONFIGURATION -> "以下为本轮组装的请求（配置无效，未发出）"
            LlmFailureKind.CONNECTION, LlmFailureKind.READING_RESPONSE, null -> "已组装请求，送达状态未知"
            LlmFailureKind.SERVICE, LlmFailureKind.CONTEXT_LENGTH, LlmFailureKind.INVALID_REPLY -> null
        }
    } else null

    DebugCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("模型 · ${request.model}", style = MaterialTheme.typography.titleSmall)
                Text(
                    "共 ${request.totalMessageCount} 条消息 · ${request.totalCharCount} 字",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(
                onClick = {
                    copyPlainText(context, "模型请求", formatRequestText(turn))
                    copiedTick++
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(if (copied) "已复制" else "复制请求")
            }
        }
        requestNotice?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }

    request.sources.forEach { source ->
        DebugCard {
            val trailing = if (source.messages.size > 1) {
                "${source.messages.size} 条 · ${source.charCount} 字"
            } else {
                "${source.charCount} 字"
            }
            ExpandableSourceContent(source = source, title = source.label, trailing = trailing)
        }
    }

    DebugCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RoleBadge(LlmRole.USER)
            SectionTitle("本轮输入（最后一条消息）")
        }
        SelectableBody(turn.input, previewLines = 4)
    }
}

/** 可折叠展示一个上下文来源内的全部消息及可选取用依据。 */
@Composable
private fun ExpandableSourceContent(
    source: DebugContextSource,
    title: String,
    trailing: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Disclosure(label = title, expanded = expanded, trailing = trailing) { expanded = !expanded }
    if (expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            source.coveredThrough?.let {
                Text(
                    "覆盖至第 $it 条消息",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            source.messages.forEachIndexed { index, message ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            RoleBadge(message.role)
                            if (source.messages.size > 1) {
                                Text(
                                    "#${index + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        SelectableBody(message.body, previewLines = 4)
                        message.selectionEvidence?.let { evidence ->
                            var showEvidence by remember { mutableStateOf(false) }
                            HorizontalDivider()
                            Disclosure("查看取用依据", showEvidence) { showEvidence = !showEvidence }
                            if (showEvidence) {
                                SelectableBody(evidence, previewLines = 6)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 展示带角色徽章的对话正文区块。 */
@Composable
private fun DialogueBodyBlock(title: String, role: LlmRole, body: DebugText) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RoleBadge(role)
            SectionTitle(title)
        }
        SelectableBody(body, previewLines = 4)
    }
}

/** 展示可选择、可独立展开全文且带截断标识的正文。 */
@Composable
internal fun SelectableBody(body: DebugText, previewLines: Int = 4) {
    var expanded by remember(body) { mutableStateOf(false) }
    var overflows by remember(body) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectionContainer {
            Text(
                body.text,
                maxLines = if (expanded) Int.MAX_VALUE else previewLines,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (body.truncated) {
            Text("记录已截断", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
        if (expanded || overflows) {
            Disclosure(if (expanded) "收起正文" else "展开正文", expanded) { expanded = !expanded }
        }
    }
}

/** 调试面板统一使用的卡片容器。 */
@Composable
internal fun DebugCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

/** 左对齐、带无障碍展开语义的折叠操作行。 */
@Composable
internal fun Disclosure(
    label: String,
    expanded: Boolean,
    trailing: String? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .heightIn(min = 36.dp)
            .padding(vertical = 6.dp)
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            if (expanded) "▾" else "▸",
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        if (trailing != null) {
            Text(
                trailing,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 紧凑的状态/分类文字标签。 */
@Composable
internal fun StatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/** 紧凑的摘要指标胶囊。 */
@Composable
internal fun MetricChip(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/** 按消息角色着色的小型徽章。 */
@Composable
internal fun RoleBadge(role: LlmRole) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (role) {
        LlmRole.SYSTEM -> colors.secondaryContainer to colors.onSecondaryContainer
        LlmRole.USER -> colors.primaryContainer to colors.onPrimaryContainer
        LlmRole.ASSISTANT -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    StatusBadge(formatRoleLabel(role), container, content)
}

/** 以统一层级展示区块标题。 */
@Composable
internal fun SectionTitle(label: String) {
    Text(label, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

private fun copyPlainText(context: android.content.Context, label: String, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}
