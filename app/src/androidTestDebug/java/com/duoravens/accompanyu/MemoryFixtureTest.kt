package com.duoravens.accompanyu

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.initializeMemoryFixture
import com.duoravens.charactermemory.model.FactVectorStatus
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
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在设备上验证首次预置、重启复用及正式召回。 */
@RunWith(AndroidJUnit4::class)
class MemoryFixtureTest {
    /** 从预置历史后继续聊天，重启时检查库中仍只有原来的记录。 */
    @Test
    fun seedsOnlyOnCreationAndPreservesAppendedMessages() = withDatabase { context, database ->
        initializeMemoryFixture(context, database) { path ->
            if (path.endsWith("message.json")) HISTORY else FACTS
        }.getOrThrow()
        val path = context.getDatabasePath(database).path
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT source_ids, through_id FROM memory_facts, memory_fact_state WHERE id = 5", null)
                .use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals("7", rows.getString(0))
                    assertEquals(9L, rows.getLong(1))
                }
        }
        CharacterMemory.open(context, database).getOrThrow().use { memory ->
            assertEquals(listOf(3L, 7L, 9L), memory.latest(10).getOrThrow().map { it.id.value })
            val next = NewMessage(MessageContent(Role.USER, body("继续聊"), 3L))
            assertEquals(10L, memory.appendMessages(listOf(next)).getOrThrow().single().id.value)
        }
        initializeMemoryFixture(context, database) { error("已有库无需读资产") }.getOrThrow()
        CharacterMemory.open(context, database).getOrThrow().use { memory ->
            assertEquals(listOf(3L, 7L, 9L, 10L), memory.latest(10).getOrThrow().map { it.id.value })
        }
    }

    /** 无原文时用正式的关键词召回读取已预置事实。 */
    @Test
    fun recallsFromFactOnlyDatabase() = withDatabase { context, database ->
        initializeMemoryFixture(context, database) { path ->
            if (path.endsWith("message.json")) "[]" else """[{"id":5,"text":"用户常去雪松图书馆。"}]"""
        }.getOrThrow()
        CharacterMemory.open(context, database, factClient = offline).getOrThrow().use { memory ->
            val reply = memory.getReplyContext(body("雪松图书馆"), 0, observe = true).getOrThrow()
            assertEquals(0L, reply.handoffThrough)
            assertTrue(reply.messages.isEmpty())
            assertEquals(5L, reply.recall?.bm25?.first()?.id)
            assertEquals(5L, reply.facts.single().id)
        }
    }

    /** 使用合成预置验证关键词命中和实际设备端向量候选。 */
    @Test(timeout = 60_000)
    fun recallsSeededFactsUsingBothRoutes() = withDatabase { context, database ->
        initializeMemoryFixture(context, database) { path ->
            if (path.endsWith("message.json")) HISTORY else SEARCHABLE_FACTS
        }.getOrThrow()
        val finished = CountDownLatch(1)
        val status = AtomicReference<FactVectorStatus>()
        val buildEvents = AtomicInteger()
        CharacterMemory.open(context, database, factClient = offline, onVectorStatus = { update ->
            status.set(update)
            if (update == FactVectorStatus.BUILDING) buildEvents.incrementAndGet() else finished.countDown()
        }).getOrThrow().use { memory ->
            assertTrue("向量准备任务应当结束", finished.await(45, TimeUnit.SECONDS))
            assertEquals(FactVectorStatus.READY, status.get())
            val completedBuildEvents = buildEvents.get()

            val keyword = memory.getReplyContext(body("蓝色折叠伞放在哪里？"), 0, observe = true).getOrThrow()
            assertEquals(9L, keyword.handoffThrough)
            assertEquals(1L, keyword.recall?.bm25?.first()?.id)
            assertTrue(keyword.facts.any { it.id == 1L })

            val semantic = memory.getReplyContext(body("我平日用什么交通方式通勤？"), 0, observe = true)
                .getOrThrow()
            assertTrue("应召回用户骑车上班的事实", semantic.recall?.vector.orEmpty().any { it.id == 2L })
            assertEquals("已补齐的向量应保持就绪", completedBuildEvents, buildEvents.get())
        }
    }

    /** 无效资产使整次创建失败，修正后能通过正常入口初始化。 */
    @Test
    fun invalidInputLeavesNoPartialCreation() = withDatabase { context, database ->
        val invalid = listOf(
            """[{"id":1,"text":"事实","sourceIds":[77]}]""",
            """[{"id":1,"text":"事实"},{"id":1,"text":"重复"}]""",
            """[{"id":"1","text":"字符串 ID"}]""",
            """[{id:1,text:'JSON 字符串必须用双引号'}]""",
        )
        for (facts in invalid) {
            val result = initializeMemoryFixture(context, database) { path ->
                if (path.endsWith("message.json")) HISTORY else facts
            }
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("facts.json"))
        }
        initializeMemoryFixture(context, database) { path ->
            if (path.endsWith("message.json")) HISTORY else FACTS
        }.getOrThrow()
        CharacterMemory.open(context, database).getOrThrow().use { memory ->
            assertEquals(listOf(3L, 7L, 9L), memory.latest(10).getOrThrow().map { it.id.value })
        }
    }

    /**
     * 在单独的临时角色库执行测试，结束后删除该库。
     * @param test 接收目标上下文和独立数据库名的测试操作。
     */
    private fun withDatabase(test: (Context, String) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = "fixture-test-${UUID.randomUUID()}.db"
        try {
            test(context, database)
        } finally {
            context.deleteDatabase(database)
        }
    }

    /**
     * 构造测试所用的非空正文。
     * @param value 测试文本。
     * @return 已验证的正文。
     */
    private fun body(value: String): NonBlankText = checkNotNull(NonBlankText.parse(value))

    private val offline = object : ILlmClient {
        /**
         * 检查本地预置与召回流程不会请求远端模型。
         * @param request 传入的模型请求。
         * @return 模型补全结果，此处任何调用均视为测试失败。
         */
        override fun complete(
            request: LlmRequest,
            cancellation: CancellationSignal?,
            collectMetrics: Boolean,
            checkedInputTokens: Int?,
        ): LlmCompletion = error("意外发出模型请求")
    }

    private companion object {
        const val HISTORY = """[
            {"id":3,"role":"ASSISTANT","text":"一条独立的助手消息。","createdAt":0},
            {"id":7,"role":"USER","text":"我收集手绘地图。","createdAt":1},
            {"id":9,"role":"ASSISTANT","text":"这项收藏很有趣。","createdAt":2}
        ]"""
        const val FACTS = """[{"id":5,"text":"用户收集不同城市的地图。","sourceIds":[7]}]"""
        const val SEARCHABLE_FACTS = """[
            {"id":1,"text":"用户的蓝色折叠伞放在门厅鞋柜上。"},
            {"id":2,"text":"用户通常骑自行车去上班。"}
        ]"""
    }
}
