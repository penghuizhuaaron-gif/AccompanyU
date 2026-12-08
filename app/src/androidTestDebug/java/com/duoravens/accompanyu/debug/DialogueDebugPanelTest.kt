package com.duoravens.accompanyu.debug

import android.os.CancellationSignal
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.accompanyu.chat.SendMessage
import com.duoravens.accompanyu.ui.ChatTools
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.FactRecallTiming
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseObservation
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmMessage
import com.duoravens.llm.LlmRequest
import com.duoravens.llm.LlmRole
import com.duoravens.text.NonBlankText
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DialogueDebugPanelTest {
    @get:Rule
    val compose = createComposeRule()

    /** 验证调试面板在性能标签页展示本轮实际发送的阶段耗时与准备细分。 */
    @Test
    fun displaysPerformanceTabForAnObservedSend() {
        val trace = DialogueTrace()
        val observation = trace.start("性能测试")
        observation.request(
            LlmRequest(listOf(LlmMessage(LlmRole.USER, "性能测试")), model = "测试模型"),
            ReplyContext(null, emptyList(), dbReadNanos = 2_000_000L),
            LlmContextCheck(true, elapsedNanos = 1_000_000L),
        )
        observation.reply("测试回复")
        observation.finished(null)
        val turn = trace.turns.value.single()
        compose.setContent {
            MaterialTheme { DialogueDebugPanel(listOf(turn), turn.id, {}, {}) }
        }

        compose.onNodeWithText("性能").performClick()
        compose.onNodeWithText("上下文准备").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("模型请求").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("保存").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("查看准备阶段细分").performScrollTo().performClick()
        compose.onNodeWithText("读取对话库").performScrollTo().assertIsDisplayed()
    }

    /** 并行支路共用召回起点，未就绪支路不显示完成时刻，候选详情结构化展开。 */
    @Test
    fun rendersOverlappingRoutesTimeoutAndStructuredCandidates() {
        val bm25 = RecallPhaseObservation(RecallLane.BM25, RecallStage.ROUTE, 32_000_000, 68_000_000,
            RecallPhaseOutcome.COMPLETE, count = 1)
        val vector = RecallPhaseObservation(RecallLane.VECTOR, RecallStage.ROUTE, 40_000_000, 80_000_000,
            RecallPhaseOutcome.COMPLETE, count = 1)
        val timing = FactRecallTiming(
            20_000_000, 220_000_000, 84_000_000, 400, 2, listOf(bm25, vector),
            vectorCount = 350, corpusCacheHit = true,
        )
        val recall = DebugRecallRecord(
            query = DebugText.capture("记得上次吗"),
            timing = timing,
            bm25 = listOf(DebugRecallHit(1, 1, 3.4567, adopted = true, DebugRecallFactSummary(DebugText.capture("用户的猫叫小满")))),
            vector = listOf(DebugRecallHit(2, 1, 0.8123, adopted = false, DebugRecallFactSummary(DebugText.capture("用户喜欢绿茶")))),
            omitted = listOf(DebugOmittedFact(2, "时间范围不匹配", DebugRecallFactSummary(DebugText.capture("用户喜欢绿茶")))),
            adoptedCount = 1,
            attemptNumber = 1,
        )
        var performance by mutableStateOf(DebugSendPerformance(
            startedNanos = 0,
            finishedNanos = 415_000_000,
            replyNanos = 410_000_000,
            recalls = listOf(recall),
        ))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        DialoguePerformancePanel(performance)
                    }
                }
            }
        }

        compose.onNodeWithText("向量 350 条").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("缓存命中").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("BM25 · 1 条").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("+12 ms → +48 ms · 耗时 36 ms").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("+20 ms → +60 ms · 耗时 40 ms").performScrollTo().assertIsDisplayed()

        compose.onNodeWithText("查看候选与取舍详情").performScrollTo().performClick()
        compose.onNodeWithText("分值 3.457").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("已采用").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("时间范围不匹配").performScrollTo().assertIsDisplayed()

        compose.runOnIdle {
            performance = performance.copy(recalls = listOf(recall.copy(
                timing = timing.copy(completedNanos = 220_000_000, phases = listOf(
                    bm25, vector.copy(endedNanos = null, outcome = RecallPhaseOutcome.NOT_READY, count = null),
                )),
                vector = null,
            )))
        }
        compose.onNodeWithText("+20 ms → +60 ms · 耗时 40 ms").assertDoesNotExist()
        compose.onNodeWithText("+20 ms 开始 · 未就绪").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("截止 +200 ms").performScrollTo().assertIsDisplayed()
    }

    /** 验证默认选中最新一轮、最近五轮淘汰、快捷切轮及重开恢复上次选择。 */
    @Test
    fun selectsLatestByDefaultSupportsQuickSwitchingAndRestoresSelectionOnReopen() {
        compose.setContent {
            MaterialTheme {
                ChatTools { observer, debugAction, _ ->
                    Column {
                        TextButton(onClick = {
                            repeat(6) { index ->
                                val turn = requireNotNull(observer).start("测试问题 ${index + 1}")
                                turn.reply("测试回复 ${index + 1}")
                                turn.finished(if (index == 1) SendFailureStage.SAVE else null)
                            }
                        }) { Text("发送测试轮次") }
                        debugAction?.invoke()
                    }
                }
            }
        }
        compose.onNodeWithText("发送测试轮次").performClick()
        compose.onNodeWithText("调试").performClick()
        compose.onNodeWithText("测试回复 6").assertIsDisplayed()
        compose.onNodeWithText("上一轮").performClick()
        compose.onNodeWithText("测试回复 5").assertIsDisplayed()
        compose.onNodeWithText("测试问题 5", substring = true).performClick()
        compose.onNodeWithText("测试问题 1", substring = true).assertDoesNotExist()
        compose.onNodeWithText("测试问题 2", substring = true).performClick()
        compose.onNodeWithText("保存失败").assertIsDisplayed()
        compose.onNodeWithText("测试回复 2").assertIsDisplayed()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithText("调试").performClick()
        compose.onNodeWithText("测试回复 2").assertIsDisplayed()
    }

    /** 验证预算裁剪、后台摘要归属及下一轮采用的实际摘要版本。 */
    @Test
    fun recordsBudgetAndSummaryFromRealSendPath() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "debug-panel-${UUID.randomUUID()}.db"
        val generating = CountDownLatch(1)
        val finishSummary = CountDownLatch(1)
        try {
            CharacterMemory.open(context, dbName).getOrThrow().use { memory ->
                val previous = List(6) { index ->
                    val role = if (index % 2 == 0) Role.USER else Role.ASSISTANT
                    val text = requireNotNull(NonBlankText.parse("历史 ${index + 1}".padEnd(4_000, '文')))
                    NewMessage(MessageContent(role, text, 1))
                }
                memory.appendMessages(previous).getOrThrow()
            }
            val summaryModel = object : ILlmClient {
                override fun complete(
                    request: LlmRequest,
                    cancellation: CancellationSignal?,
                    collectMetrics: Boolean,
                    checkedInputTokens: Int?,
                ): LlmCompletion {
                    generating.countDown()
                    return if (finishSummary.await(5, TimeUnit.SECONDS)) {
                        LlmCompletion.Text(requireNotNull(NonBlankText.parse("""{"through":2,"summary":"早先的约定"}""")))
                    } else {
                        LlmCompletion.Failed("等待生成超时")
                    }
                }
            }
            CharacterMemory.open(context, dbName, summaryClient = summaryModel).getOrThrow().use { memory ->
                val received = mutableListOf<LlmRequest>()
                val model = object : ILlmClient {
                    override fun complete(
                        request: LlmRequest,
                        cancellation: CancellationSignal?,
                        collectMetrics: Boolean,
                        checkedInputTokens: Int?,
                    ): LlmCompletion {
                        received += request
                        return LlmCompletion.Text(requireNotNull(NonBlankText.parse("测试回复")))
                    }
                }
                val trace = DialogueTrace()
                val send = SendMessage(memory, DefaultCharacter.create(), model)
                send.send(requireNotNull(NonBlankText.parse("本轮问题")), trace.start("本轮问题"))
                assertTrue(generating.await(5, TimeUnit.SECONDS))
                val original = trace.turns.value.single()
                assertTrue(original.olderHistoryOmitted)
                assertEquals(DebugTurn.Outcome.Sent, original.outcome)
                assertEquals(received.single().messages.dropLast(1).map { it.content },
                    original.request?.sources?.flatMap { source -> source.messages.map { it.body.text } })
                assertEquals("生成中", original.backgroundSummary?.summary)

                finishSummary.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (trace.turns.value.single().backgroundSummary?.messages.isNullOrEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                val completed = trace.turns.value.single()
                assertEquals("早先的约定", completed.backgroundSummary?.messages?.single()?.body?.text)
                assertEquals(original.request, completed.request)

                send.send(requireNotNull(NonBlankText.parse("下一轮")), trace.start("下一轮"))
                val adopted = trace.turns.value.first().request?.sources?.single { it.label == "历史摘要" }
                assertEquals(2L, adopted?.coveredThrough)
                assertEquals(received.last().messages[1].content, adopted?.messages?.single()?.body?.text)
            }
        } finally {
            finishSummary.countDown()
            context.deleteDatabase(dbName)
        }
    }

    /** 验证请求页取用依据按需展开、复制反馈以及后台摘要晚到时保留当前状态。 */
    @Test
    fun expandsRequestEvidenceAndLateSummaryAcrossTabs() {
        val request = DebugRequest(
            model = "测试模型",
            sources = listOf(
                DebugContextSource("历史摘要", "历史摘要", listOf(
                    DebugContextMessage(LlmRole.SYSTEM, DebugText.capture("摘要正文与覆盖范围")),
                )),
                DebugContextSource("相关历史事实", "召回采用 1 条", listOf(
                    DebugContextMessage(
                        LlmRole.USER,
                        DebugText.capture("候选 A 的入选片段"),
                        selectionEvidence = DebugText.capture("事实 1 · 原文 10"),
                    ),
                )),
            ),
        )
        val turn = DebugTurn(
            id = 1,
            startedAtMillis = 0,
            input = DebugText.capture("继续上次的话题"),
            request = request,
            reply = DebugText.capture("测试回复"),
            outcome = DebugTurn.Outcome.Sent,
        )
        var visibleTurn by mutableStateOf(turn)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1.5f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    DialogueDebugPanel(listOf(visibleTurn), visibleTurn.id, {}, {})
                }
            }
        }

        compose.onNodeWithText("历史摘要 · 召回采用 1 条").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("复制").performClick()
        compose.onNodeWithText("已复制").assertIsDisplayed()

        compose.onNodeWithText("查看模型请求").performScrollTo().performClick()
        compose.onNodeWithText("候选 A 的入选片段").assertDoesNotExist()
        compose.onNodeWithText("相关历史事实").performScrollTo().performClick()
        compose.onNodeWithText("候选 A 的入选片段").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("事实 1 · 原文 10").assertDoesNotExist()
        compose.onNodeWithText("查看取用依据").performScrollTo().performClick()
        compose.onNodeWithText("事实 1 · 原文 10").performScrollTo().assertIsDisplayed()

        compose.runOnIdle {
            visibleTurn = visibleTurn.copy(
                backgroundSummary = DebugContextSource("后台摘要", "已提交", listOf(
                    DebugContextMessage(LlmRole.SYSTEM, DebugText.capture("后台生成的新摘要")),
                )),
            )
        }
        compose.onNodeWithText("概览").performClick()
        compose.onNodeWithText("后台摘要 · 已提交").performScrollTo().performClick()
        compose.onNodeWithText("后台生成的新摘要").performScrollTo().assertIsDisplayed()
    }
}
