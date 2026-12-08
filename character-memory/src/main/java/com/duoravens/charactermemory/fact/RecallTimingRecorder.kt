package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.model.FactRecallTiming
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseObservation
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage

/** 为一次已开启诊断的召回收集同一时钟上的阶段与语料覆盖信息。 */
internal class RecallTimingRecorder(private val startedNanos: Long, private val deadlineNanos: Long?) {
    private val phases = mutableListOf<RecallPhase>()
    @Volatile private var vectorCount: Int? = null
    @Volatile private var corpusCacheHit: Boolean? = null
    @Volatile private var usedVectorShortlist: Boolean? = null

    /**
     * 记录语料快照的向量覆盖数及缓存命中状态。
     * @param vectorCount 语料中已有有效向量的条数。
     * @param cacheHit 语料是否直接命中会话内存缓存。
     */
    fun recordCorpusInfo(vectorCount: Int, cacheHit: Boolean) {
        this.vectorCount = vectorCount
        this.corpusCacheHit = cacheHit
    }

    /**
     * 记录本轮向量支路是否启用了 1-bit 汉明初筛。
     * @param used 是否触发初筛。
     */
    fun recordVectorShortlist(used: Boolean) {
        usedVectorShortlist = used
    }

    /**
     * 记录实际启动的阶段。截止后启动的有预算工作已无法参与本轮召回。
     * @param lane 阶段所属检索轨道。
     * @param stage 检索阶段。
     * @param atNanos 阶段实际起点。
     * @param timeBound 是否受召回截止时间约束。
     * @return 可完成的阶段，或已经超过截止时间时为空。
     */
    fun begin(lane: RecallLane, stage: RecallStage, atNanos: Long = System.nanoTime(), timeBound: Boolean = false): RecallPhase? {
        if (timeBound && deadlineNanos != null && atNanos - deadlineNanos > 0) {
            if (stage == RecallStage.ROUTE) recordUnstartedRoute(lane, RecallPhaseOutcome.NOT_READY)
            return null
        }
        return synchronized(phases) {
            RecallPhase(lane, stage, atNanos, deadlineNanos.takeIf { timeBound }).also(phases::add)
        }
    }

    /**
     * 记录缺少输入、能力或时间而未启动的支路。
     * @param lane 未启动的检索轨道。
     * @param outcome 这条支路未启动时的可观察状态。
     */
    fun recordUnstartedRoute(lane: RecallLane, outcome: RecallPhaseOutcome) = synchronized(phases) {
        phases.add(RecallPhase(lane, RecallStage.ROUTE, null, null, outcome))
        Unit
    }

    /**
     * 固化本轮取得的检索阶段及结果规模。
     * @param hasResult 是否至少有一路返回或已明确跳过空库查询。
     * @return 可跨线程显示的召回诊断。
     */
    fun snapshot(hasResult: Boolean): FactRecallTiming {
        val stages = synchronized(phases) { phases.map(RecallPhase::observation) }
        return FactRecallTiming(
            startedNanos, deadlineNanos ?: Long.MAX_VALUE, if (hasResult) System.nanoTime() else null,
            stages.firstOrNull { it.stage == RecallStage.CORPUS }?.count,
            stages.firstOrNull { it.stage == RecallStage.FUSION }?.count,
            stages,
            vectorCount = vectorCount,
            corpusCacheHit = corpusCacheHit,
            usedVectorShortlist = usedVectorShortlist,
        )
    }
}

/** 由执行线程完成、由发送线程在召回截止后读取的一段记录。 */
internal class RecallPhase(
    private val lane: RecallLane,
    private val stage: RecallStage,
    private val startedNanos: Long?,
    private val deadlineNanos: Long?,
    private val pendingOutcome: RecallPhaseOutcome = RecallPhaseOutcome.NOT_READY,
) {
    @Volatile private var completed: RecallPhaseObservation? = null
    @Volatile private var discarded = false

    /**
     * 记录截止时间内实际结束的阶段。
     * @param atNanos 实际结束时间。
     * @param count 阶段产出的记录或候选数，不适用时为空。
     * @param outcome 阶段的实际完成状态。
     */
    fun finish(atNanos: Long = System.nanoTime(), count: Int? = null, outcome: RecallPhaseOutcome = RecallPhaseOutcome.COMPLETE) {
        if (deadlineNanos != null && (atNanos - deadlineNanos > 0 || Thread.currentThread().isInterrupted)) return
        completed = RecallPhaseObservation(lane, stage, startedNanos, atNanos, outcome, count)
    }

    /** 将本轮没有接收到的阶段结果留作未就绪。 */
    fun discard() {
        discarded = true
    }

    /**
     * 生成诊断快照，超时阶段没有可展示的结束时间和数量。
     * @return 当前可观察的阶段记录。
     */
    fun observation(): RecallPhaseObservation = if (!discarded && completed != null) {
        requireNotNull(completed)
    } else {
        RecallPhaseObservation(lane, stage, startedNanos, null, pendingOutcome)
    }
}
