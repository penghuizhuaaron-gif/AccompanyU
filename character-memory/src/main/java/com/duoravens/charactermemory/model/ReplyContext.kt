package com.duoravens.charactermemory.model

import com.duoravens.text.NonBlankText

/** 一条候选的事实 ID、渠道排名和原始分数。 */
data class FactRank(val id: Long, val rank: Int, val score: Double)

/** 召回候选事实的只读摘要，供调试查看正文与状态。 */
data class FactSummary(
    val id: Long,
    val text: String,
    val time: String?,
    val historical: Boolean,
)

/** 召回未实际执行检索时的明确原因。 */
enum class RecallSkipReason {
    BLANK_QUERY,
    EMPTY_CORPUS,
    REQUIRED_EXCEEDS_CAPACITY,
}

/** 供模型回复参考的历史资料及按时间排序的原始消息。 */
data class ReplyContext(
    val summary: NonBlankText?,
    val messages: List<SavedMessage>,
    val summaryThrough: Long? = null,
    val budgetLimited: Boolean = false,
    val facts: List<RecalledFact> = emptyList(),
    val handoffThrough: Long? = null,
    val recall: FactRecallObservation? = null,
    val dbReadNanos: Long? = null,
)

/** 一条实际采用的长期事实及其来源。 */
data class RecalledFact(
    val id: Long,
    val text: String,
    val sourceIds: Set<Long>,
    val time: String?,
    val historical: Boolean,
) {
    /**
     * 将事实连同必要的时间和状态写成一条历史资料。
     * @return 用于回复请求的事实正文。
     */
    fun promptText(): String = buildString {
        if (historical) append("（曾经成立）")
        time?.let { append("（").append(it).append("）") }
        append(text)
    }
}

/** 本次召回实际观察到的候选、正文摘要及其选取结果。 */
data class FactRecallObservation(
    val query: String,
    val bm25: List<FactRank>?,
    val vector: List<FactRank>?,
    val omitted: Map<Long, String>,
    val timing: FactRecallTiming? = null,
    val candidates: Map<Long, FactSummary> = emptyMap(),
    val skipReason: RecallSkipReason? = null,
)
