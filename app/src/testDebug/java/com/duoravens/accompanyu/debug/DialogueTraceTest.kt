package com.duoravens.accompanyu.debug

import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.FactRecallObservation
import com.duoravens.charactermemory.model.FactRecallTiming
import com.duoravens.charactermemory.model.FactSummary
import com.duoravens.charactermemory.model.RecallSkipReason
import com.duoravens.charactermemory.model.RecalledFact
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmMessage
import com.duoravens.llm.LlmRequest
import com.duoravens.llm.LlmRequestMetrics
import com.duoravens.llm.LlmRole
import com.duoravens.text.NonBlankText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogueTraceTest {
    /** 重试可复用同一次召回，仍保留每次真实请求采用的数量。 */
    @Test
    fun keepsOriginalRecallWhenRetryDropsItsFacts() {
        val trace = DialogueTrace()
        val turn = trace.start("咖啡")
        val request = LlmRequest(listOf(LlmMessage(LlmRole.USER, "咖啡")))
        val timing = FactRecallTiming(0, 200_000_000, 20_000_000, 500, 2, emptyList(), vectorCount = 480, corpusCacheHit = true)
        val context = ReplyContext(
            null,
            emptyList(),
            facts = listOf(RecalledFact(1, "偏好美式", setOf(10), null, false)),
            recall = FactRecallObservation(
                query = "咖啡",
                bm25 = listOf(FactRank(1, 1, 4.12345), FactRank(2, 2, 2.5)),
                vector = emptyList(),
                omitted = mapOf(2L to "超出记忆字符预算"),
                timing = timing,
                candidates = mapOf(
                    1L to FactSummary(1L, "偏好美式", null, false),
                    2L to FactSummary(2L, "去年喝过冷萃", "2025年", true),
                ),
            ),
        )
        val withFacts = request.copy(messages = listOf(LlmMessage(LlmRole.USER, "【相关的历史事实】\n- 偏好美式")) + request.messages)
        turn.request(withFacts, context)
        turn.attemptFinished(LlmCompletion.Failed("太长", LlmFailureKind.CONTEXT_LENGTH))
        turn.request(request, context.copy(facts = emptyList()))

        val result = trace.turns.value.single().performance
        assertEquals(listOf(1, 0), result.attempts.map { it.adoptedFacts })
        val recall = result.recalls.single()
        assertEquals(1, recall.attemptNumber)
        assertEquals(1, recall.adoptedCount)
        assertEquals(480, recall.timing?.vectorCount)
        assertEquals(true, recall.timing?.corpusCacheHit)
        val bm25 = requireNotNull(recall.bm25)
        assertTrue(bm25.first().adopted)
        assertFalse(bm25.last().adopted)
        assertEquals("偏好美式", bm25.first().summary?.text?.text)
        assertEquals("超出记忆字符预算", recall.omitted.single().reason)
        assertEquals("去年喝过冷萃", recall.omitted.single().summary?.text?.text)
    }

    /** 本地检查拦下的召回保留计时、精确输入量与准备边界，同时保持零次模型尝试。 */
    @Test
    fun keepsRecallAndRejectionBoundaryWithoutCountingAnAttempt() {
        var now = 100L
        val trace = DialogueTrace { now }
        val turn = trace.start("咖啡")
        val timing = FactRecallTiming(110, 310, 140, 500, 2, emptyList())
        now = 160L
        turn.contextRejected(
            ReplyContext(
                null,
                emptyList(),
                recall = FactRecallObservation("咖啡", emptyList(), emptyList(), emptyMap(), timing),
                dbReadNanos = 8L,
            ),
            LlmContextCheck(fits = false, inputTokens = 120_000, elapsedNanos = 15L, usedTokenizer = true),
        )
        now = 200L
        turn.handoffStarted(3L)
        now = 500L
        turn.handoffFinished(9L)
        now = 520L
        turn.finished(SendFailureStage.MODEL, LlmFailureKind.CONTEXT_LENGTH)

        val result = trace.turns.value.single().performance
        assertTrue(result.attempts.isEmpty())
        assertEquals(160L, result.modelPhaseStartNanos)
        assertEquals(8L, result.prep?.dbReadNanos)
        assertEquals(30L, result.prep?.recallNanos)
        assertEquals(15L, result.prep?.checkNanos)
        assertEquals(true, result.prep?.usedTokenizer)
        assertEquals(120_000, result.rejections.single().inputTokens)
        assertEquals(timing, result.recalls.single().timing)
        assertNull(result.recalls.single().adoptedCount)
    }

    /** 重试间的交接计入模型阶段，独立记录各次模型尝试和边界。 */
    @Test
    fun recordsRetryAndHandoffBetweenMonotonicMarkers() {
        var now = 100L
        val trace = DialogueTrace { now }
        val turn = trace.start("更新约定")
        val request = LlmRequest(listOf(LlmMessage(LlmRole.USER, "更新约定")), model = "test-model")
        val context = ReplyContext(null, emptyList())
        now = 120L
        turn.request(request, context, LlmContextCheck(true, elapsedNanos = 5L))
        now = 150L
        turn.attemptFinished(LlmCompletion.Failed("超出容量", LlmFailureKind.CONTEXT_LENGTH,
            LlmRequestMetrics(inputTokens = 40, httpStatus = 400)))
        now = 160L
        turn.handoffStarted(7L)
        now = 210L
        turn.handoffFinished(12L)
        now = 220L
        turn.request(request, context)
        now = 300L
        turn.attemptFinished(LlmCompletion.Text(
            requireNotNull(NonBlankText.parse("好的")),
            LlmRequestMetrics(inputTokens = 24, outputTokens = 2, httpStatus = 200, cacheHitTokens = 16, reasoningTokens = 10),
        ))
        turn.reply("好的")
        now = 310L
        turn.finished(null)

        val timing = trace.turns.value.single().performance
        assertEquals(100L, timing.startedNanos)
        assertEquals(120L, timing.modelPhaseStartNanos)
        assertEquals(300L, timing.replyNanos)
        assertEquals(310L, timing.finishedNanos)
        assertEquals(listOf(120L, 220L), timing.attempts.map { it.startedNanos })
        assertEquals(listOf(150L, 300L), timing.attempts.map { it.endedNanos })
        assertEquals(listOf(40, 24), timing.attempts.map { it.metrics?.inputTokens })
        assertEquals(16, timing.attempts.last().metrics?.cacheHitTokens)
        assertEquals(10, timing.attempts.last().metrics?.reasoningTokens)
        assertEquals(listOf(LlmFailureKind.CONTEXT_LENGTH, null), timing.attempts.map { it.failure })
        assertEquals(DebugHandoff(160L, 210L, 7L, 12L), timing.handoffs.single())
    }

    /** 跳过召回时也保留显式原因，便于面板展示。 */
    @Test
    fun recordsSkippedRecallWithoutTiming() {
        val trace = DialogueTrace()
        val turn = trace.start("嗯")
        turn.request(
            LlmRequest(listOf(LlmMessage(LlmRole.USER, "嗯"))),
            ReplyContext(
                null,
                emptyList(),
                recall = FactRecallObservation("", null, null, emptyMap(), skipReason = RecallSkipReason.BLANK_QUERY),
            ),
        )
        val recall = trace.turns.value.single().performance.recalls.single()
        assertEquals(RecallSkipReason.BLANK_QUERY, recall.skipReason)
        assertNull(recall.timing)
    }

    /** 本地容量拦截仍有准备耗时，且没有虚构的 HTTP 尝试。 */
    @Test
    fun measuresFailureBeforeAnyModelRequest() {
        var now = 10L
        val trace = DialogueTrace { now }
        val turn = trace.start("很长的输入")
        now = 41L
        turn.finished(SendFailureStage.MODEL, LlmFailureKind.CONTEXT_LENGTH)
        val timing = trace.turns.value.single().performance
        assertEquals(10L, timing.startedNanos)
        assertEquals(41L, timing.finishedNanos)
        assertNull(timing.replyNanos)
        assertTrue(timing.attempts.isEmpty())
    }

    /** 最近五轮按发送顺序倒排，失败和重试各有记录。 */
    @Test
    fun keepsFiveMostRecentAttempts() {
        val trace = DialogueTrace()
        repeat(6) { index ->
            trace.start("问题 ${index + 1}").finished(
                if (index == 4) SendFailureStage.MODEL else null,
            )
        }

        assertEquals(listOf("问题 6", "问题 5", "问题 4", "问题 3", "问题 2"), trace.turns.value.map { it.input.text })
        assertEquals(SendFailureStage.MODEL, trace.turns.value[1].failure)
    }

    /** 保存失败后仍可读到模型回复、请求顺序与字符统计。 */
    @Test
    fun saveFailureRetainsReplyAndOrderedRequest() {
        val trace = DialogueTrace()
        val turn = trace.start("本轮问题")
        turn.request(
            LlmRequest(
                listOf(
                    LlmMessage(LlmRole.SYSTEM, "角色指令"),
                    LlmMessage(LlmRole.ASSISTANT, "之前的回答"),
                    LlmMessage(LlmRole.USER, "之前的问题"),
                    LlmMessage(LlmRole.USER, "本轮问题"),
                ),
                model = "test-model",
            ),
            ReplyContext(null, emptyList()),
        )
        turn.reply("模型回复")
        turn.finished(SendFailureStage.SAVE)

        val recorded = trace.turns.value.single()
        assertEquals("test-model", recorded.request?.model)
        assertEquals(4, recorded.request?.totalMessageCount)
        assertEquals(18, recorded.request?.totalCharCount)
        assertEquals(
            listOf("角色指令", "之前的回答", "之前的问题"),
            recorded.request?.sources?.flatMap { source -> source.messages.map { it.body.text } },
        )
        assertEquals("模型回复", recorded.reply?.text)
        assertEquals(SendFailureStage.SAVE, recorded.failure)
    }

    /** 读取失败时保留输入和失败阶段，请求与回复都为空。 */
    @Test
    fun contextFailureLeavesRequestAndReplyAbsent() {
        val trace = DialogueTrace()
        val turn = trace.start("原始输入")
        turn.finished(SendFailureStage.HISTORY, storageError = IllegalStateException("不可展示的原始错误"))

        val recorded = trace.turns.value.single()
        assertEquals("原始输入", recorded.input.text)
        assertEquals(SendFailureStage.HISTORY, recorded.failure)
        assertEquals("对话库不可用", (recorded.outcome as DebugTurn.Outcome.Failed).storageHint)
        assertNull(recorded.request)
        assertNull(recorded.reply)
    }

    /** 会话清理后，仍在返回的请求不能重新创建诊断记录。 */
    @Test
    fun clearingTheSessionDiscardsLateUpdates() {
        val trace = DialogueTrace()
        val pending = trace.start("未完成的发送")

        trace.clear()
        pending.reply("迟到的回复")
        pending.finished(null)

        assertTrue(trace.turns.value.isEmpty())
    }

    /** 超长正文的内存副本可识别截断，且保留完整的 Unicode 代理对。 */
    @Test
    fun boundsTextWithoutSplittingSurrogatePair() {
        val text = DebugText.capture("a".repeat(4095) + "😊end")

        assertEquals("a".repeat(4095), text.text)
        assertTrue(text.truncated)
    }

    /** 验证时长、分值、整轮诊断快照和请求导出格式。 */
    @Test
    fun formatsDurationsScoresAndCopySnapshots() {
        assertEquals("0 ms", formatDuration(0L))
        assertEquals("<0.1 ms", formatDuration(20_000L))
        assertEquals("36 ms", formatDuration(36_000_000L))
        assertEquals("12.5 ms", formatDuration(12_500_000L))
        assertEquals("1.25 s", formatDuration(1_250_000_000L))
        assertEquals("0.876", formatScore(0.8764))

        var now = 0L
        val trace = DialogueTrace { now }
        val turn = trace.start("今晚喝什么")
        now = 25_000_000L
        turn.request(
            LlmRequest(
                listOf(
                    LlmMessage(LlmRole.SYSTEM, "人设提示"),
                    LlmMessage(LlmRole.USER, "今晚喝什么"),
                ),
                model = "deepseek-flash",
            ),
            ReplyContext(
                null,
                emptyList(),
                facts = listOf(RecalledFact(7, "晚上喝咖啡会睡不着", setOf(1), null, false)),
                recall = FactRecallObservation(
                    query = "今晚喝什么",
                    bm25 = listOf(FactRank(7, 1, 3.14159)),
                    vector = emptyList(),
                    omitted = mapOf(8L to "时间范围不匹配"),
                    timing = FactRecallTiming(5_000_000L, 205_000_000L, 20_000_000L, 100, 1, emptyList(), vectorCount = 80, corpusCacheHit = true),
                    candidates = mapOf(
                        7L to FactSummary(7, "晚上喝咖啡会睡不着", null, false),
                        8L to FactSummary(8, "2020年喝过绿茶", "2020年", true),
                    ),
                ),
            ),
        )
        now = 1_225_000_000L
        turn.attemptFinished(LlmCompletion.Text(
            requireNotNull(NonBlankText.parse("喝热牛奶吧")),
            LlmRequestMetrics(inputTokens = 120, outputTokens = 12, httpStatus = 200, cacheHitTokens = 80, reasoningTokens = 30),
        ))
        turn.reply("喝热牛奶吧")
        now = 1_235_000_000L
        turn.finished(null)

        val recorded = trace.turns.value.single()
        val snapshot = formatTurnSnapshot(recorded)
        assertTrue(snapshot.contains("deepseek-flash"))
        assertTrue(snapshot.contains("缓存命中 80"))
        assertTrue(snapshot.contains("思考 30"))
        assertTrue(snapshot.contains("3.142"))
        assertTrue(snapshot.contains("[已采用]"))
        assertTrue(snapshot.contains("晚上喝咖啡会睡不着"))
        assertTrue(snapshot.contains("时间范围不匹配"))

        val exportedRequest = formatRequestText(recorded)
        assertTrue(exportedRequest.contains("人设提示"))
        assertTrue(exportedRequest.contains("今晚喝什么"))
    }
}
