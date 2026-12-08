package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证召回阶段的并行边界和截止语义。 */
class RecallTimingRecorderTest {
    /** 无截止时间的召回保留超过普通单轮预算的实测支路耗时。 */
    @Test
    fun recordsCompleteRouteWithoutDeadline() {
        val recorder = RecallTimingRecorder(0, null)
        val route = requireNotNull(recorder.begin(RecallLane.VECTOR, RecallStage.ROUTE, 250_000_000, timeBound = true))
        route.finish(580_000_000, count = 2)

        val timing = recorder.snapshot(hasResult = true)
        assertEquals(Long.MAX_VALUE, timing.deadlineNanos)
        assertEquals(RecallPhaseOutcome.COMPLETE, timing.phases.single().outcome)
        assertEquals(580_000_000L, timing.phases.single().endedNanos)
        assertEquals(2, timing.phases.single().count)
    }

    /** 截止之后无法启动的支路有状态，且没有虚构起止时间。 */
    @Test
    fun unopenedRouteAfterDeadlineRetainsItsStatus() {
        val recorder = RecallTimingRecorder(100, 300)
        assertNull(recorder.begin(RecallLane.VECTOR, RecallStage.ROUTE, 310, timeBound = true))
        val route = recorder.snapshot(hasResult = false).phases.single()
        assertEquals(RecallPhaseOutcome.NOT_READY, route.outcome)
        assertNull(route.startedNanos)
        assertNull(route.endedNanos)
    }

    /** 记录重叠的轨道时，向量迟到不能污染候选数与耗时。 */
    @Test
    fun separatesParallelPhasesAndOmitsLateDuration() {
        val recorder = RecallTimingRecorder(100, 300)
        recorder.begin(RecallLane.SHARED, RecallStage.CORPUS, 102, timeBound = true)?.finish(140, count = 2_000)
        recorder.begin(RecallLane.BM25, RecallStage.ROUTE, 142, timeBound = true)?.finish(195, count = 3)
        recorder.begin(RecallLane.VECTOR, RecallStage.ROUTE, 145, timeBound = true)?.finish(303, count = 12)
        recorder.begin(RecallLane.SHARED, RecallStage.FUSION, 306)?.finish(311, count = 3)

        val timing = recorder.snapshot(hasResult = true)
        assertEquals(2_000, timing.corpusSize)
        assertEquals(3, timing.fusedCount)
        val (lexical, semantic) = timing.phases.filter { it.stage == RecallStage.ROUTE }
        assertEquals(142L, lexical.startedNanos)
        assertEquals(195L, lexical.endedNanos)
        assertEquals(145L, semantic.startedNanos)
        assertEquals(RecallPhaseOutcome.NOT_READY, semantic.outcome)
        assertNull(semantic.endedNanos)
        assertNull(semantic.count)
    }

    /** 本轮停止等待的结果保持未就绪，即使工作线程后来记录了完成。 */
    @Test
    fun discardedResultKeepsNoCompletedDuration() {
        val recorder = RecallTimingRecorder(100, 300)
        val phase = requireNotNull(recorder.begin(RecallLane.SHARED, RecallStage.CORPUS, 102, timeBound = true))
        phase.discard()
        phase.finish(295, count = 20_000)

        val timing = recorder.snapshot(hasResult = false)
        assertEquals(RecallPhaseOutcome.NOT_READY, timing.phases.single().outcome)
        assertNull(timing.completedNanos)
        assertNull(timing.corpusSize)
        assertNull(timing.phases.single().endedNanos)
    }

    /** 记录语料向量覆盖数、缓存命中与汉明初筛标记。 */
    @Test
    fun capturesCorpusCoverageAndShortlistFlags() {
        val recorder = RecallTimingRecorder(100, 300)
        recorder.recordCorpusInfo(vectorCount = 1_800, cacheHit = true)
        recorder.recordVectorShortlist(used = true)
        recorder.begin(RecallLane.SHARED, RecallStage.CORPUS, 102, timeBound = true)?.finish(110, count = 2_500)
        val timing = recorder.snapshot(hasResult = true)
        assertEquals(2_500, timing.corpusSize)
        assertEquals(1_800, timing.vectorCount)
        assertEquals(true, timing.corpusCacheHit)
        assertEquals(true, timing.usedVectorShortlist)
    }
}
