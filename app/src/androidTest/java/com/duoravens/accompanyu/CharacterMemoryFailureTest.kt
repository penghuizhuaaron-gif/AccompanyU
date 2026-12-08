package com.duoravens.accompanyu

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.Role
import com.duoravens.text.NonBlankText
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacterMemoryFailureTest {
    /** 验证无效的数据库名以失败值返回。 */
    @Test
    fun invalidConfigurationReturnsFailure() = withDatabaseName { context, _ ->
        assertTrue(CharacterMemory.open(context, " \t ").isFailure)
    }

    /** 验证缺少消息表的旧数据库会返回打开失败。 */
    @Test
    fun missingTableReturnsOpenFailure() = withDatabaseName { context, name ->
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { it.version = 1 }

        assertTrue(CharacterMemory.open(context, name).exceptionOrNull() is SQLiteException)
    }

    /** 验证运行中的历史读取、消息写入及模型上下文查询都返回数据库故障。 */
    @Test
    fun storageFailuresAreReturned() = withDatabaseName { context, name ->
        CharacterMemory.open(context, name).getOrThrow().use { memory ->
            val text = requireNotNull(NonBlankText.parse("待保存消息"))
            val batch = listOf(NewMessage(MessageContent(Role.USER, text, 1)))
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { it.execSQL("DROP TABLE messages") }

            assertTrue(memory.latest(10).exceptionOrNull() is SQLiteException)
            assertTrue(memory.appendMessages(batch).exceptionOrNull() is SQLiteException)
            assertTrue(memory.getReplyContext(text, 0, observe = false).exceptionOrNull() is SQLiteException)
        }
    }

    /** 验证旧库中的未知角色会跳过，有效消息仍可读取。 */
    @Test
    fun unknownStoredRoleIsSkipped() = withDatabaseName { context, name ->
        CharacterMemory.open(context, name).getOrThrow().close()
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val insert = "INSERT INTO messages (role, content, created_at) VALUES (?, ?, 1)"
            db.execSQL(insert, arrayOf("UNKNOWN", "无效消息"))
            db.execSQL(insert, arrayOf("USER", "有效消息"))
        }

        CharacterMemory.open(context, name).getOrThrow().use { memory ->
            assertEquals(listOf("有效消息"), memory.latest(10).getOrThrow().map { it.content.value })
        }
    }

    /**
     * 为测试提供独立的数据库文件名，并在测试结束后清理文件。
     * @param run 接收应用上下文和数据库文件名的测试逻辑。
     */
    private fun withDatabaseName(run: (Context, String) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "memory-failure-${UUID.randomUUID()}.db"
        try {
            run(context, name)
        } finally {
            context.deleteDatabase(name)
        }
    }
}
