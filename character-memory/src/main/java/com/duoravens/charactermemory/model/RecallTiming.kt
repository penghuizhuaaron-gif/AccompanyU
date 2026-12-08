package com.duoravens.charactermemory.model

/**
 * 单轮召回在同一单调时钟上的并行阶段、语料覆盖与候选数量。
 * @property deadlineNanos 指定截止时间的纳秒值，无截止时间时为 [Long.MAX_VALUE]。
 */
data class FactRecallTiming(
    val startedNanos: Long,
    val deadlineNanos: Long,
    val completedNanos: Long?,
    val corpusSize: Int?,
    val fusedCount: Int?,
    val phases: List<RecallPhaseObservation>,
    val vectorCount: Int? = null,
    val corpusCacheHit: Boolean? = null,
    val usedVectorShortlist: Boolean? = null,
)

/** 可独立计时的检索阶段，未返回时没有结束时间和结果数量。 */
data class RecallPhaseObservation(
    val lane: RecallLane,
    val stage: RecallStage,
    val startedNanos: Long?,
    val endedNanos: Long?,
    val outcome: RecallPhaseOutcome,
    val count: Int? = null,
)

/** 两条检索支路及其共用的准备和结果处理阶段。 */
enum class RecallLane { SHARED, BM25, VECTOR }

/** 与检索算法无关的阶段名称。 */
enum class RecallStage { QUERY, CORPUS, ROUTE, ENCODE, CANDIDATES, SCORE, FUSION, SELECTION }

/** 某阶段在本轮召回内实际观察到的结果。 */
enum class RecallPhaseOutcome { COMPLETE, NOT_READY, SKIPPED, FAILED }
