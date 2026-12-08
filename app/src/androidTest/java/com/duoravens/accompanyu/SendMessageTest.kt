package com.duoravens.accompanyu

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
import com.duoravens.llm.LlmContextCheck
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SendMessageTest {
    /** 无观察器的发送使用普通模型入口及容量检查。 */
    @Test
    fun sendWithoutObserverDoesNotBuildPerformanceMetrics() = withMemory { _, _, memory ->
        val client = object : ILlmClient {
            override fun checkContext(request: LlmRequest, collectMetrics: Boolean): LlmContextCheck {
                if (collectMetrics) error("无观察器时不采集容量指标")
                return LlmContextCheck(null)
            }

            override fun complete(
                request: LlmRequest,
                cancellation: CancellationSignal?,
                collectMetrics: Boolean,
                checkedInputTokens: Int?,
            ): LlmCompletion {
                if (collectMetrics || checkedInputTokens != null) error("无观察器时不采集模型指标")
                return LlmCompletion.Text(body("收到"))
            }
        }
        assertTrue(SendMessage(memory, DefaultCharacter.create(), client).send(body("新问题")) is SendResult.Sent)
    }

    /** 验证聊天上下文读取失败时本轮发送结束，模型客户端保持未调用。 */
    @Test
    fun historyReadFailureStopsBeforeModelRequest() = withMemory { context, dbName, memory ->
        context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null).use { it.execSQL("DROP TABLE messages") }
        val send = SendMessage(memory, DefaultCharacter.create(), model { error("读取失败后不可调用模型") })

        assertTrue(send.send(body("新问题")) is SendResult.Failed)
    }

    /** 验证模型失败时返回原错误，历史中保留已有消息。 */
    @Test
    fun modelFailureKeepsExistingHistory() = withMemory { _, _, memory ->
        val baseline = memory.appendMessages(listOf(NewMessage(MessageContent(Role.USER, body("旧消息"), 1))))
            .getOrThrow()
        assertEquals(1, baseline.size)
        val send = SendMessage(memory, DefaultCharacter.create(), model { LlmCompletion.Failed("模型错误") })

        assertEquals(SendResult.Failed("模型错误"), send.send(body("新问题")))
        assertEquals(baseline, memory.latest(10).getOrThrow())
        assertEquals(baseline, memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().messages)
    }

    /** 验证模型适配层报告缺少正文时，本轮消息不会入库。 */
    @Test
    fun missingModelReplyIsNotSaved() = withMemory { _, _, memory ->
        val send = SendMessage(memory, DefaultCharacter.create(), model { LlmCompletion.Failed("模型没有回复") })

        assertEquals(SendResult.Failed("模型没有回复"), send.send(body("新问题")))
        assertTrue(memory.latest(10).getOrThrow().isEmpty())
        assertTrue(memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().messages.isEmpty())
    }

    /** 验证第二条写入被 SQLite 拒绝时，已经写入的用户消息随事务回滚。 */
    @Test
    fun secondInsertFailureRollsBackWholeTurn() = withMemory { context, dbName, memory ->
        val baseline = memory.appendMessages(listOf(NewMessage(MessageContent(Role.USER, body("旧消息"), 1))))
            .getOrThrow()
        assertEquals(1, baseline.size)
        SQLiteDatabase.openDatabase(context.getDatabasePath(dbName).path, null, 0).use { db ->
            db.execSQL(
                """CREATE TRIGGER reject_reply BEFORE INSERT ON messages
                    WHEN NEW.role = 'ASSISTANT'
                    BEGIN SELECT RAISE(ABORT, 'reject reply'); END""",
            )
        }
        val send = SendMessage(memory, DefaultCharacter.create(), model { LlmCompletion.Text(body("回复")) })

        assertTrue(send.send(body("这句也必须回滚")) is SendResult.Failed)
        assertEquals(baseline, memory.latest(10).getOrThrow())
        assertEquals(baseline, memory.getReplyContext(body("查询"), 0, observe = false).getOrThrow().messages)
    }

    /** 验证提示词按入库顺序取其他连接提交的最近消息，重开后完整历史仍可读取。 */
    @Test
    fun historyFollowsInsertionOrderAcrossReopen() = withMemory { context, dbName, memory ->
        val seed = CharacterMemory.open(context, dbName).getOrThrow().use { other ->
            other.appendMessages(
                listOf(
                    NewMessage(MessageContent(Role.ASSISTANT, body("更早写入"), 300)),
                    NewMessage(MessageContent(Role.USER, body("先写入"), 200)),
                    NewMessage(MessageContent(Role.ASSISTANT, body("后写入"), 100)),
                ),
            ).getOrThrow()
        }
        assertEquals(3, seed.size)
        val send = SendMessage(memory, DefaultCharacter.create(), model { request ->
            assertEquals(listOf("更早写入", "先写入", "后写入", "现在发送"), request.messages.drop(1).map { it.content })
            LlmCompletion.Text(body("收到"))
        })

        val sent = send.send(body("现在发送")) as SendResult.Sent
        assertEquals(listOf(Role.USER, Role.ASSISTANT), sent.messages.map { it.role })
        memory.close()
        CharacterMemory.open(context, dbName).getOrThrow().use { reopened ->
            assertEquals(
                listOf("更早写入", "先写入", "后写入", "现在发送", "收到"),
                reopened.latest(10).getOrThrow().map { it.content.value },
            )
            assertEquals(listOf("现在发送", "收到"), reopened.latest(2).getOrThrow().map { it.content.value })
        }
    }

    /**
     * 构造测试消息的已验证正文。
     * @param value 测试使用的非空内容。
     * @return 去除首尾空白的正文。
     */
    private fun body(value: String): NonBlankText = requireNotNull(NonBlankText.parse(value))

    /**
     * 提供响应可控的模型客户端。
     * @param respond 根据模型请求返回预设结果。
     * @return 供发送用例调用的客户端。
     */
    private fun model(respond: (LlmRequest) -> LlmCompletion): ILlmClient = object : ILlmClient {
        /**
         * 将请求交给本测试指定的响应逻辑。
         * @param request 发送用例构造的补全请求。
         * @return 测试指定的补全结果。
         */
        override fun complete(
            request: LlmRequest,
            cancellation: CancellationSignal?,
            collectMetrics: Boolean,
            checkedInputTokens: Int?,
        ): LlmCompletion = respond(request)
    }

    /**
     * 在独立的 SQLite 数据库中运行测试，并在结束后删除该数据库。
     * @param run 接收应用上下文、数据库名和记忆组件的测试逻辑。
     */
    private fun withMemory(
        run: (Context, String, CharacterMemory) -> Unit,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "send-test-${UUID.randomUUID()}.db"
        try {
            CharacterMemory.open(context, dbName).getOrThrow().use { run(context, dbName, it) }
        } finally {
            context.deleteDatabase(dbName)
        }
    }
}
