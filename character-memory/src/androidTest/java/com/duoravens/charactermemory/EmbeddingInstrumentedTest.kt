package com.duoravens.charactermemory

import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 验证 Android 上的模型资源、ONNX 运行时和中文向量召回。 */
@RunWith(AndroidJUnit4::class)
class EmbeddingInstrumentedTest {
    /** 验证语义查询能通过真实 Android 模型召回已经退出原文的记忆。 */
    @Test(timeout = 20_000)
    fun retrievesChineseParaphraseWithBundledModel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "local-embedding-${UUID.randomUUID()}.db"
        try {
            CharacterMemory.open(context, name, factClient = extraction()).getOrThrow().use { memory ->
                val origin = memory.appendMessages(listOf(
                    NewMessage(MessageContent(Role.USER, body("我晚上喝咖啡会睡不着。"), 0L)),
                    NewMessage(MessageContent(Role.ASSISTANT, body("知道了。" + "闲聊".repeat(500)), 0L)),
                )).getOrThrow()
                assertTrue(memory.advanceFactHandoff(0))
                val reply = awaitVectorRecall(memory)
                assertTrue(reply.messages.isEmpty())
                assertEquals("用户说晚上喝咖啡会睡不着。", reply.facts.single().text)
                assertEquals(setOf(origin.first().id.value), reply.facts.single().sourceIds)
                val observation = requireNotNull(reply.recall)
                assertTrue(observation.vector!!.single().score > 0.40)
                val timing = requireNotNull(observation.timing)
                assertEquals(1, timing.corpusSize)
                assertEquals(1, timing.fusedCount)
                val vector = timing.phases.filter { it.lane == RecallLane.VECTOR }
                assertEquals(setOf(RecallStage.ROUTE, RecallStage.ENCODE, RecallStage.SCORE), vector.map { it.stage }.toSet())
                assertTrue(vector.all {
                    it.outcome == RecallPhaseOutcome.COMPLETE &&
                        requireNotNull(it.startedNanos) >= timing.startedNanos &&
                        requireNotNull(it.endedNanos) <= timing.deadlineNanos
                })
                assertNull(memory.getReplyContext(body("夜里困了想来杯提神饮品，行吗？"), 23_650, observe = false).getOrThrow().recall)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    /**
     * 等待异步向量建库后，用与事实表达不同的措辞查询。
     * @param memory 测试角色记忆库。
     * @return 带有向量候选的回复上下文。
     */
    private fun awaitVectorRecall(memory: CharacterMemory): ReplyContext {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        do {
            val context = memory.getReplyContext(body("夜里困了想来杯提神饮品，行吗？"), 23_650, observe = true).getOrThrow()
            if (!context.recall?.vector.isNullOrEmpty()) return context
            Thread.sleep(30)
        } while (System.nanoTime() < deadline)
        error("等待本地向量召回超时")
    }

    /**
     * 创建返回可追溯咖啡事实的提取客户端。设备端推理仍由真实模型执行。
     * @return 该测试可使用的事实提取客户端。
     */
    private fun extraction(): ILlmClient = object : ILlmClient {
        /**
         * 引用请求中的用户消息，返回测试事实。
         * @param request 真实的事实提取请求。
         * @return 包含来源的提取结果。
         */
        override fun complete(
            request: LlmRequest,
            cancellation: CancellationSignal?,
            collectMetrics: Boolean,
            checkedInputTokens: Int?,
        ): LlmCompletion {
            val source = JSONObject(request.messages.last().content).getJSONArray("history").getJSONObject(0).getLong("id")
            return LlmCompletion.Text(body(
                """{"changes":[{"kind":"ADD","text":"用户说晚上喝咖啡会睡不着。","evidence":[{"message_id":$source,"quote":"我晚上喝咖啡会睡不着。"}]}]}""",
            ))
        }
    }

    /**
     * 验证测试数据中的文本。
     * @param text 测试正文。
     * @return 非空正文。
     */
    private fun body(text: String): NonBlankText = requireNotNull(NonBlankText.parse(text))
}
