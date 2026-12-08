package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.HistorySummary
import com.duoravens.charactermemory.MESSAGE_OVERHEAD
import com.duoravens.charactermemory.model.FactRecallObservation
import com.duoravens.charactermemory.model.FactSummary
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallSkipReason
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.charactermemory.model.RecalledFact
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText

/** 组装回复时从同一数据快照读取的资料。 */
internal data class FactContextSnapshot(
    val through: Long,
    val pending: List<SavedMessage>,
    val recent: List<SavedMessage>,
    val recentLimited: Boolean,
    val queryHistory: List<SavedMessage>,
    val summary: HistorySummary?,
)

/** 一次检索产出的查询、渠道排名与事实索引快照。 */
internal data class FactRecallResult(
    val query: String,
    val ranks: RankedFacts = RankedFacts(emptyList(), emptyList(), emptyList()),
    val bm25: Boolean = false,
    val vector: Boolean = false,
    val facts: Map<Long, StoredFact> = emptyMap(),
    val timing: RecallTimingRecorder? = null,
    val skipReason: RecallSkipReason? = null,
)

/**
 * 在保留全部未交接原文后，按优先级与预算选择附加历史资料并去重。
 * @param snapshot 本轮原文、摘要和事实快照。
 * @param softRemaining 必带内容之外的内部字符预算。
 * @param result 本地检索返回的排名。
 * @param observe 是否输出过滤取舍。
 * @param maxFacts 单轮最多采用的事实条数。
 * @param factBudget 长期事实的字符预算上限。
 * @param dbReadNanos 开启诊断时记录的上下文快照读库耗时。
 * @return 供模型使用的完整上下文。
 */
internal fun selectReplyContext(
    snapshot: FactContextSnapshot,
    softRemaining: Int,
    result: FactRecallResult,
    observe: Boolean,
    maxFacts: Int,
    factBudget: Int,
    dbReadNanos: Long? = null,
): ReplyContext {
    val selection = result.timing?.begin(RecallLane.SHARED, RecallStage.SELECTION)
    var remaining = softRemaining
    val recent = snapshot.recent.chunked(2).asReversed()
    val nearest = if (snapshot.pending.isEmpty()) recent.firstOrNull()?.takeIf { messageCost(it) <= remaining } else null
    remaining -= messageCost(nearest.orEmpty()).toInt()
    val omitted = if (observe) mutableMapOf<Long, String>() else null
    val candidates = result.ranks.ids.mapNotNull { id ->
        result.facts[id]?.let { row ->
            RecalledFact(id, row.text, row.sources, row.time, row.status == FactStatus.HISTORICAL)
        }
    }
    val recentRawIndex = RawTextIndex(snapshot.pending + nearest.orEmpty())
    val reserve = candidates.asSequence().filterNot { repeatsRaw(it, recentRawIndex) }.take(maxFacts)
        .sumOf { it.promptText().length + MESSAGE_OVERHEAD }.coerceAtMost(factBudget).coerceAtMost(remaining)
    remaining -= reserve
    val summary = snapshot.summary?.takeIf { it.text.value.length + MESSAGE_OVERHEAD <= remaining }
    remaining -= summary?.let { it.text.value.length + MESSAGE_OVERHEAD } ?: 0
    val older = recent.drop(if (nearest == null) 0 else 1).takeWhile { turn ->
        val chars = messageCost(turn).toInt()
        if (chars > remaining) false else {
            remaining -= chars
            true
        }
    }.asReversed().flatten() + nearest.orEmpty()
    val raw = older + snapshot.pending
    val rawIndex = if (older.size == nearest.orEmpty().size) recentRawIndex else RawTextIndex(raw)
    var factSpace = minOf(remaining + reserve, factBudget)
    val selected = buildList {
        for (fact in candidates) {
            val candidateCost = fact.promptText().length + MESSAGE_OVERHEAD
            when {
                repeatsRaw(fact, rawIndex) -> omitted?.put(fact.id, "近期原文已包含")
                size >= maxFacts -> omitted?.put(fact.id, "超出最大条数上限")
                candidateCost > factSpace -> omitted?.put(fact.id, "超出记忆字符预算")
                else -> {
                    add(fact)
                    factSpace -= candidateCost
                }
            }
        }
    }
    if (omitted != null) {
        val ranked = result.ranks.ids.toSet()
        (result.ranks.bm25 + result.ranks.vector).forEach { hit ->
            if (hit.id !in ranked) {
                omitted[hit.id] = result.ranks.droppedReasons[hit.id] ?: "未通过融合筛选"
            }
        }
    }
    selection?.finish(count = selected.size)
    val observation = omitted?.let { dropped ->
        val summaries = buildMap {
            val ids = buildSet {
                result.ranks.bm25.forEach { add(it.id) }
                result.ranks.vector.forEach { add(it.id) }
                selected.forEach { add(it.id) }
                addAll(dropped.keys)
            }
            for (id in ids) {
                result.facts[id]?.let { row ->
                    put(id, FactSummary(id, row.text, row.time, row.status == FactStatus.HISTORICAL))
                }
            }
        }
        val completed = result.bm25 || result.vector || result.skipReason == RecallSkipReason.EMPTY_CORPUS
        FactRecallObservation(
            query = result.query,
            bm25 = result.ranks.bm25.takeIf { result.bm25 },
            vector = result.ranks.vector.takeIf { result.vector },
            omitted = dropped,
            timing = result.timing?.snapshot(completed),
            candidates = summaries,
            skipReason = result.skipReason,
        )
    }
    return ReplyContext(
        summary?.text,
        raw,
        summary?.through,
        snapshot.recentLimited || older.size != snapshot.recent.size || summary != snapshot.summary,
        selected,
        snapshot.through,
        observation,
        dbReadNanos = dbReadNanos,
    )
}

/** 预计算近期原文 ID 集合并按需缓存正规化正文，避免对每条候选事实重复过滤整段对话。 */
internal class RawTextIndex(private val messages: List<SavedMessage>) {
    val ids: Set<Long> = messages.mapTo(HashSet(messages.size * 2)) { it.id.value }
    val normalizedTexts: List<String> by lazy(LazyThreadSafetyMode.NONE) {
        messages.map { normalizeText(it.content.value).filter(Char::isLetterOrDigit) }
    }
}

/**
 * 判断事实的证据已完整在原文里，或事实正文已直接出现。
 * @param fact 候选事实。
 * @param raw 预计算索引后的近期原文。
 * @return 候选是否可从原文直接获取。
 */
internal fun repeatsRaw(fact: RecalledFact, raw: RawTextIndex): Boolean {
    if (fact.sourceIds.isNotEmpty() && raw.ids.containsAll(fact.sourceIds)) return true
    val normalized = normalizeText(fact.text.removePrefix("用户").removePrefix("助手")).filter(Char::isLetterOrDigit)
    return normalized.length >= 4 && raw.normalizedTexts.any { normalized in it }
}

/**
 * 把超过提取批次预算的单轮按 Unicode 字符拆成可独立验证证据的片段。
 * @param batch 需要一并提交的完整轮次。
 * @param batchChars 单次提取请求的字符预算上限。
 * @return 供提取模型分次读取的原文片段。
 */
internal fun extractionSections(batch: List<SavedMessage>, batchChars: Int): List<List<SavedMessage>> {
    if (messageCost(batch) <= batchChars) return listOf(batch)
    return batch.flatMap { message ->
        val text = message.content.value
        buildList {
            var start = 0
            while (start < text.length) {
                var end = minOf(start + batchChars - MESSAGE_OVERHEAD, text.length)
                if (end < text.length && text[end].isLowSurrogate()) end -= 1
                NonBlankText.parse(text.substring(start, end))?.let { part ->
                    add(listOf(SavedMessage(message.id, com.duoravens.charactermemory.model.MessageContent(message.role, part, message.createdAt, message.name))))
                }
                start = end
            }
        }
    }
}

/**
 * 取消息序列中的完整用户与助手轮次。
 * @param source 按时间顺序读取的消息。
 * @return 成对排列的完整对话原文。
 */
internal fun completeMessages(source: List<SavedMessage>): List<SavedMessage> = buildList {
    source.zipWithNext { user, reply ->
        if (user.role == Role.USER && reply.role == Role.ASSISTANT) {
            add(user)
            add(reply)
        }
    }
}

/**
 * 计算包含消息开销的字符量。
 * @param source 需要放入请求的原文。
 * @return 用于内部预算的字符数。
 */
internal fun messageCost(source: List<SavedMessage>): Long =
    source.sumOf { it.content.value.length.toLong() + MESSAGE_OVERHEAD }
