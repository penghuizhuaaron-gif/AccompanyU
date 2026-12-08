package com.duoravens.accompanyu

import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.accompanyu.chat.SendMessage
import com.duoravens.accompanyu.chat.SendResult
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.Role
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistorySummaryIntegrationTest {
    /** 验证同一历史可采用不同模型边界，并在重开后保留摘要和原始历史。 */
    @Test
    fun modelBoundaryIsPersistedWithoutChangingHistory() {
        for (through in listOf(2, 4)) {
            withDatabase(model { LlmCompletion.Text(body("""{"through":$through,"summary":"记住此前的约定"}""")) }) {
                    name, memory ->
                repeat(3) { writeTurn(memory) }
                awaitSummary(memory)
                assertEquals((through + 1L..6L).toList(), memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().messages.map { it.id.value })
                val history = memory.latest(10).getOrThrow()
                assertEquals((1L..6L).toList(), history.map { it.id.value })
                memory.close()
                CharacterMemory.open(context, name).getOrThrow().use { reopened ->
                    assertEquals(history, reopened.latest(10).getOrThrow())
                    val send = SendMessage(reopened, DefaultCharacter.create(), model { request ->
                        val contents = request.messages.map { it.content }
                        assertTrue(contents.any { it.contains("记住此前的约定") })
                        assertFalse(contents.contains("第1条原文".padEnd(2_000, '内')))
                        assertTrue(contents.contains("第5条原文".padEnd(2_000, '内')))
                        LlmCompletion.Text(body("收到"))
                    })
                    assertTrue(send.send(body("接着聊")) is SendResult.Sent)
                }
            }
        }
    }

    /** 验证后台请求等待时聊天可继续，关闭会话后摘要不能提交。 */
    @Test(timeout = 15_000)
    fun pendingSummaryDoesNotBlockChatAndIsCancelledOnClose() {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = model {
            started.countDown()
            try {
                release.await()
            } catch (_: InterruptedException) {
                cancelled.countDown()
            }
            LlmCompletion.Text(body("""{"through":2,"summary":"关闭后不能提交"}"""))
        }
        withDatabase(client) { name, memory ->
            try {
                repeat(3) { writeTurn(memory) }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val send = SendMessage(memory, DefaultCharacter.create(), model { LlmCompletion.Text(body("收到")) })
                assertTrue(send.send(body("继续聊天")) is SendResult.Sent)
                assertEquals(8, memory.latest(10).getOrThrow().size)
                memory.close()
                assertTrue(cancelled.await(5, TimeUnit.SECONDS))
                CharacterMemory.open(context, name).getOrThrow().use { reopened ->
                    assertNull(reopened.getReplyContext(body("查询"), 0, observe = false).getOrThrow().summary)
                    assertEquals(8, reopened.latest(10).getOrThrow().size)
                }
            } finally {
                release.countDown()
            }
        }
    }

    /** 验证预算只够一个完整轮次时，近期原文优先于摘要。 */
    @Test
    fun mostRecentTurnHasPriorityOverSummary() =
        withDatabase(model { LlmCompletion.Text(body("""{"through":2,"summary":"记住此前的约定"}""")) }) { _, memory ->
            repeat(3) { writeTurn(memory) }
            awaitSummary(memory)
            val recentOnly = memory.getReplyContext(body("查询"), reservedCharacters = 19_936, observe = false).getOrThrow()
            assertNull(recentOnly.summary)
            assertEquals(listOf(5L, 6L), recentOnly.messages.map { it.id.value })
        }

    /** 验证旧会话请求仍在退出时，新会话的摘要检查会等待并继续。 */
    @Test
    fun reopenedMemoryRunsItsPendingSummaryAfterPreviousWorkerStops() {
        val previousStarted = CountDownLatch(1)
        val previousCancelled = CountDownLatch(1)
        val letPreviousExit = CountDownLatch(1)
        val newStarted = CountDownLatch(1)
        withDatabase(model {
            previousStarted.countDown()
            try {
                letPreviousExit.await()
            } catch (_: InterruptedException) {
                previousCancelled.countDown()
                letPreviousExit.await()
            }
            LlmCompletion.Failed("旧会话关闭")
        }) { name, previous ->
            try {
                repeat(3) { writeTurn(previous) }
                assertTrue(previousStarted.await(5, TimeUnit.SECONDS))
                previous.close()
                assertTrue(previousCancelled.await(5, TimeUnit.SECONDS))
                val newClient = model {
                    newStarted.countDown()
                    LlmCompletion.Text(body("""{"through":2,"summary":"记住此前的约定"}"""))
                }
                CharacterMemory.open(context, name, newClient).getOrThrow().use { reopened ->
                    writeTurn(reopened)
                    assertEquals(1L, newStarted.count)
                    letPreviousExit.countDown()
                    awaitSummary(reopened)
                }
            } finally {
                letPreviousExit.countDown()
            }
        }
    }

    /** 验证 SQLite 拒绝更新时保留已提交的摘要和覆盖边界。 */
    @Test
    fun failedSummaryWriteKeepsPreviousSummaryAndCoverage() {
        val calls = AtomicInteger()
        val updateRequested = CountDownLatch(1)
        val retryRequested = CountDownLatch(1)
        val client = model {
            when (calls.incrementAndGet()) {
                1 -> LlmCompletion.Text(body("""{"through":2,"summary":"记住此前的约定"}"""))
                2 -> {
                    updateRequested.countDown()
                    LlmCompletion.Text(body("""{"through":4,"summary":"写入将被拒绝"}"""))
                }
                else -> {
                    retryRequested.countDown()
                    LlmCompletion.Text(body("""{"through":null}"""))
                }
            }
        }
        withDatabase(client) { name, memory ->
            repeat(3) { writeTurn(memory) }
            awaitSummary(memory)
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL(
                    """CREATE TRIGGER reject_summary BEFORE UPDATE ON history_summary
                        BEGIN SELECT RAISE(ABORT, 'reject summary'); END""",
                )
            }
            writeTurn(memory)
            assertTrue(updateRequested.await(5, TimeUnit.SECONDS))
            writeTurn(memory)
            assertTrue(retryRequested.await(5, TimeUnit.SECONDS))
            val replyContext = memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow()
            assertEquals("记住此前的约定", replyContext.summary?.value)
            assertEquals((3L..10L).toList(), replyContext.messages.map { it.id.value })
            assertEquals((1L..10L).toList(), memory.latest(10).getOrThrow().map { it.id.value })
        }
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * 保存一轮达到测试所需文本量的对话。
     * @param memory 使用空库开始并按顺序写入的记忆组件。
     */
    private fun writeTurn(memory: CharacterMemory) {
        val next = (memory.latest(1).getOrThrow().lastOrNull()?.id?.value ?: 0) + 1
        val messages = listOf(Role.USER, Role.ASSISTANT).mapIndexed { index, role ->
            NewMessage(MessageContent(role, body("第${next + index}条原文".padEnd(2_000, '内')), 1))
        }
        memory.appendMessages(messages).getOrThrow()
    }

    /**
     * 等待后台任务提交摘要。
     * @param memory 需读取摘要的记忆组件。
     */
    private fun awaitSummary(memory: CharacterMemory) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().summary == null && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("记住此前的约定", memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().summary?.value)
    }

    /**
     * 在独立数据库中执行测试。
     * @param summaryClient 摘要使用的模型替身。
     * @param run 接收数据库名和记忆组件的测试逻辑。
     */
    private fun withDatabase(summaryClient: ILlmClient, run: (String, CharacterMemory) -> Unit) {
        val name = "summary-test-${UUID.randomUUID()}.db"
        try {
            CharacterMemory.open(context, name, summaryClient).getOrThrow().use { run(name, it) }
        } finally {
            context.deleteDatabase(name)
        }
    }

    /**
     * 创建可控的模型客户端。
     * @param respond 请求对应的响应。
     * @return 模型客户端替身。
     */
    private fun model(respond: (LlmRequest) -> LlmCompletion): ILlmClient = object : ILlmClient {
        /**
         * 交付测试指定的响应。
         * @param request 本次模型请求。
         * @return 模型响应。
         */
        override fun complete(
            request: LlmRequest,
            cancellation: CancellationSignal?,
            collectMetrics: Boolean,
            checkedInputTokens: Int?,
        ): LlmCompletion = respond(request)
    }

    /**
     * 构造测试用的非空正文。
     * @param value 原文。
     * @return 验证后的正文。
     */
    private fun body(value: String): NonBlankText = requireNotNull(NonBlankText.parse(value))
}
