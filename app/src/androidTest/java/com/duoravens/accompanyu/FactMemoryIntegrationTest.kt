package com.duoravens.accompanyu

import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.accompanyu.chat.SendFailureStage
import com.duoravens.accompanyu.chat.SendMessage
import com.duoravens.accompanyu.chat.SendResult
import com.duoravens.accompanyu.chat.SendTurnObserver
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.HistorySummaryUpdate
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmFailureKind
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 从正常发送入口验证长期事实交接。 */
@RunWith(AndroidJUnit4::class)
class FactMemoryIntegrationTest {
    /** 验证内部字符量超阈值仍携带全部原文。 */
    @Test(timeout = 15_000)
    fun softBudgetKeepsEveryPendingMessageDuringExtraction() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val extraction = model {
            started.countDown()
            release.await(8, TimeUnit.SECONDS)
            LlmCompletion.Text(body("""{"changes":[]}"""))
        }
        try {
            withMemory(extraction) { _, memory ->
                val texts = (0..5).map { "完整原文 $it".padEnd(4_300, '字') }
                texts.chunked(2).forEach { writeTurn(memory, it[0], it[1]) }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val reply = model { request ->
                    assertEquals(texts, request.messages.drop(1).dropLast(1).map { it.content })
                    LlmCompletion.Text(body("继续聊"))
                }
                assertTrue(SendMessage(memory, DefaultCharacter.create(), reply).send(body("继续")) is SendResult.Sent)
            }
        } finally {
            release.countDown()
        }
    }

    /** 验证服务明确拒绝必带原文后，先等待交接再重试回复。 */
    @Test(timeout = 15_000)
    fun confirmedCapacityRejectionWaitsForHandoff() {
        val extractionCalls = AtomicInteger()
        withMemory(model {
            extractionCalls.incrementAndGet()
            LlmCompletion.Text(body("""{"changes":[]}"""))
        }) { _, memory ->
            writeTurn(memory, "早先原文", "当时的回答")
            val replies = AtomicInteger()
            val reply = model { request ->
                if (replies.incrementAndGet() == 1) {
                    assertTrue(request.messages.any { it.content == "早先原文" })
                    LlmCompletion.Failed("上下文超出容量", LlmFailureKind.CONTEXT_LENGTH)
                } else {
                    assertEquals(1, extractionCalls.get())
                    LlmCompletion.Text(body("继续聊"))
                }
            }
            val events = mutableListOf<String>()
            assertTrue(SendMessage(memory, DefaultCharacter.create(), reply)
                .send(body("继续"), record(events)) is SendResult.Sent)
            assertEquals(2, replies.get())
            assertEquals(listOf("request", "attempt:CONTEXT_LENGTH", "handoff:0", "handoff:2",
                "request", "attempt:reply", "reply", "finished"), events)
            assertTrue(memory.advanceFactHandoff(0, { error("已交接时不进入等待") }, { error("没有等待可结束") }))
        }
    }

    /**
     * 按实际回调顺序保留重试和交接边界。
     * @param events 用于断言的事件序列。
     * @return 本轮观察器。
     */
    private fun record(events: MutableList<String>): SendTurnObserver = object : SendTurnObserver {
        /**
         * 记录一次实际模型请求。
         * @param request 实际请求。
         * @param context 实际上下文。
         */
        override fun request(request: LlmRequest, context: ReplyContext, contextCheck: LlmContextCheck?) { events += "request" }

        /**
         * 记录单次模型调用的结果。
         * @param completion 调用的回复或失败。
         */
        override fun attemptFinished(completion: LlmCompletion) {
            events += "attempt:${(completion as? LlmCompletion.Failed)?.kind ?: "reply"}"
        }

        /**
         * 记录等待前的原文边界。
         * @param boundary 已提交的边界。
         */
        override fun handoffStarted(boundary: Long) { events += "handoff:$boundary" }

        /**
         * 记录等待后的原文边界。
         * @param boundary 已提交的边界，无法读到时为空。
         */
        override fun handoffFinished(boundary: Long?) { events += "handoff:$boundary" }

        /**
         * 接收与本测试无关的摘要更新。
         * @param update 摘要任务状态。
         */
        override fun summary(update: HistorySummaryUpdate) = Unit

        /**
         * 记录模型成功返回正文。
         * @param text 回复正文。
         */
        override fun reply(text: String) { events += "reply" }

        /**
         * 记录本轮保存结束。
         * @param failure 失败阶段。
         * @param modelFailure 模型失败分类。
         * @param storageError 存储失败。
         */
        override fun finished(failure: SendFailureStage?, modelFailure: LlmFailureKind?, storageError: Throwable?) {
            events += "finished"
        }
    }

    /** 预判必带内容超出模型容量且无法交接时，不调用回复模型。 */
    @Test(timeout = 15_000)
    fun preflightCapacityFailureSendsNoReplyIfExtractionFails() {
        val extractionCalls = AtomicInteger()
        withMemory(model {
            extractionCalls.incrementAndGet()
            LlmCompletion.Failed("提取暂不可用")
        }) { _, memory ->
            writeTurn(memory, "早先原文", "此前回复")
            val replyCalls = AtomicInteger()
            val reply = model(fits = { request -> request.messages.none { it.content == "早先原文" } }) {
                replyCalls.incrementAndGet()
                LlmCompletion.Text(body("不应发出的回复"))
            }
            assertTrue(SendMessage(memory, DefaultCharacter.create(), reply).send(body("继续")) is SendResult.Failed)
            assertEquals(1, extractionCalls.get())
            assertEquals(0, replyCalls.get())
            assertEquals(listOf("早先原文", "此前回复"), memory.getReplyContext(body("继续"), 0, observe = false).getOrThrow().messages.map { it.content.value })
        }
    }

    /** 取消等待交接的发送后，关闭会话会取消提取且不会发出回复。 */
    @Test(timeout = 15_000)
    fun interruptingSendReleasesCapacityWait() {
        val extracting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exit = CountDownLatch(1)
        try {
            withMemory(model {
                extracting.countDown()
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    cancelled.countDown()
                }
                LlmCompletion.Failed("提取已结束")
            }) { _, memory ->
                writeTurn(memory, "早先原文", "此前回复")
                val replies = AtomicInteger()
                val client = model(fits = { false }) {
                    replies.incrementAndGet()
                    LlmCompletion.Text(body("不应发出的回复"))
                }
                val sending = thread(isDaemon = true) {
                    try {
                        SendMessage(memory, DefaultCharacter.create(), client).send(body("继续"))
                    } finally {
                        exit.countDown()
                    }
                }
                assertTrue(extracting.await(5, TimeUnit.SECONDS))
                sending.interrupt()
                assertTrue(exit.await(5, TimeUnit.SECONDS))
                memory.close()
                assertTrue(cancelled.await(5, TimeUnit.SECONDS))
                assertEquals(0, replies.get())
            }
        } finally {
            release.countDown()
        }
    }

    /** 验证事实在原文可省略后仍能从重开的角色库召回。 */
    @Test(timeout = 15_000)
    fun committedFactIsSearchableAfterReopen() {
        val original = "我家猫叫小满。".padEnd(8_100, '字')
        val extraction = model {
            LlmCompletion.Text(body("""{"changes":[{"kind":"ADD","text":"用户的猫叫小满","evidence":[{"message_id":1,"quote":"我家猫叫小满"}]}]}"""))
        }
        withMemory(extraction) { name, memory ->
            writeTurn(memory, original, "记住了")
            assertTrue(memory.advanceFactHandoff(0L))
            memory.close()
            CharacterMemory.open(InstrumentationRegistry.getInstrumentation().targetContext, name, factClient = extraction)
                .getOrThrow().use { reopened ->
                    val reply = model { request ->
                        assertFalse(request.messages.any { it.content == original })
                        assertTrue(request.messages.any { "【相关的历史事实】" in it.content && "用户的猫叫小满" in it.content })
                        LlmCompletion.Text(body("小满是你的猫"))
                    }
                    val longInput = body("小满是谁？".padEnd(22_000, '好'))
                    assertTrue(SendMessage(reopened, DefaultCharacter.create(), reply).send(longInput) is SendResult.Sent)
                }
        }
    }

    /** 验证已预加载的会话能感知同角色的另一会话提交事实更正。 */
    @Test(timeout = 15_000)
    fun openSessionRefreshesFactsAfterAnotherSessionCorrectsThem() {
        val extraction = model { request ->
            val changes = if ("之前说错了" in request.messages.last().content) {
                """{"kind":"CORRECT","target_id":1,"text":"用户的猫叫小雨","evidence":[{"message_id":3,"quote":"之前说错了，我家猫叫小雨"}]}"""
            } else {
                """{"kind":"ADD","text":"用户的猫叫小满","evidence":[{"message_id":1,"quote":"我家猫叫小满"}]}"""
            }
            LlmCompletion.Text(body("""{"changes":[$changes]}"""))
        }
        withMemory(extraction) { name, reader ->
            writeTurn(reader, "我家猫叫小满。", "记住了。")
            assertTrue(reader.advanceFactHandoff(0))
            val query = body("请问用户的猫叫什么？")
            val initial = reader.getReplyContext(query, 0, observe = true).getOrThrow()
            assertEquals(listOf(1L), initial.recall?.bm25?.map { it.id })

            val context = InstrumentationRegistry.getInstrumentation().targetContext
            CharacterMemory.open(context, name, factClient = extraction).getOrThrow().use { writer ->
                writeTurn(writer, "之前说错了，我家猫叫小雨。", "我记住新名字了。")
                assertTrue(writer.advanceFactHandoff(requireNotNull(initial.handoffThrough)))
                val corrected = reader.getReplyContext(query, 0, observe = true).getOrThrow()
                assertEquals(4L, corrected.handoffThrough)
                assertEquals(listOf(2L), corrected.recall?.bm25?.map { it.id })
                assertTrue(corrected.recall?.vector.orEmpty().none { it.id == 1L })
            }
        }
    }

    /**
     * 在独立数据库内运行测试。
     * @param extraction 事实提取使用的模型替身。
     * @param test 接收数据库名和记忆组件的测试操作。
     */
    private fun withMemory(extraction: ILlmClient, test: (String, CharacterMemory) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "facts-${UUID.randomUUID()}.db"
        try {
            CharacterMemory.open(context, name, factClient = extraction).getOrThrow().use { test(name, it) }
        } finally {
            context.deleteDatabase(name)
        }
    }

    /**
     * 保存一轮测试对话。
     * @param memory 测试数据库。
     * @param user 用户原文。
     * @param reply 助手原文。
     */
    private fun writeTurn(memory: CharacterMemory, user: String, reply: String) {
        memory.appendMessages(listOf(
            NewMessage(MessageContent(Role.USER, body(user), 1L)),
            NewMessage(MessageContent(Role.ASSISTANT, body(reply), 1L)),
        )).getOrThrow()
    }

    /**
     * 创建用测试响应驱动的模型客户端。
     * @param fits 测试模型对输入容量的判断。
     * @param respond 接收模型请求的测试响应函数。
     * @return 测试模型客户端。
     */
    private fun model(
        fits: (LlmRequest) -> Boolean? = { null },
        respond: (LlmRequest) -> LlmCompletion,
    ): ILlmClient = object : ILlmClient {
        /**
         * 交付测试设置的容量判断。
         * @param request 本次补全请求。
         * @return 测试指定的容量判断。
         */
        override fun checkContext(request: LlmRequest, collectMetrics: Boolean): LlmContextCheck =
            LlmContextCheck(fits(request))

        override fun complete(
            request: LlmRequest,
            cancellation: CancellationSignal?,
            collectMetrics: Boolean,
            checkedInputTokens: Int?,
        ): LlmCompletion = respond(request)
    }

    /**
     * 校验测试正文。
     * @param text 用例提供的正文。
     * @return 非空正文。
     */
    private fun body(text: String): NonBlankText = requireNotNull(NonBlankText.parse(text))
}
