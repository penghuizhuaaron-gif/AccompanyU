package com.duoravens.accompanyu

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.accompanyu.character.AppDb
import com.duoravens.accompanyu.character.Character
import com.duoravens.accompanyu.character.CharacterTable
import com.duoravens.accompanyu.character.DefaultCharacter
import com.duoravens.accompanyu.chat.ChatSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacterTableTest {
    /** 验证旧行沿用外部输入的解析规则，查找报告无效角色，列表只显示有效角色。 */
    @Test
    fun decodesLegacyRowsWithTheSameRulesAsExternalInput() = withTable { db, table ->
        val insert = "INSERT INTO characters (uuid, name, profile_text, db_name) VALUES (?, ?, ?, ?)"
        val padded = arrayOf("legacy-id", " 小芸 ", " 第一行\n第二行 ", " memory.db ")
        db.execSQL(insert, padded)
        db.execSQL(insert, arrayOf("blank-name", " \t", "人设", "memory.db"))
        db.execSQL(insert, arrayOf(null, "小芸", "人设", "memory.db"))
        val expected = requireNotNull(Character.parse(padded[0], padded[1], padded[2], padded[3]))

        assertEquals(expected, table.get("legacy-id").getOrThrow())
        assertTrue(table.get("blank-name").isFailure)
        assertEquals(listOf(expected), table.list().getOrThrow())
    }

    /** 验证已验证的角色写入数据库后可以完整读回。 */
    @Test
    fun roundTripsValidatedCharacter() = withTable { _, table ->
        val character = requireNotNull(Character.parse("id", "小芸", "人设", "memory.db"))

        assertTrue(table.save(character).isSuccess)
        assertEquals(character, table.get("id").getOrThrow())
    }

    /** 验证一次查询或写入失败可与正常的缺失记录区分。 */
    @Test
    fun sqliteFailuresAreReturnedByStore() = withTable { db, table ->
        val character = requireNotNull(Character.parse("id", "小芸", "人设", "memory.db"))
        assertNull(table.get("id").getOrThrow())
        db.execSQL("DROP TABLE characters")

        assertTrue(table.get("id").exceptionOrNull() is SQLiteException)
        assertTrue(table.list().exceptionOrNull() is SQLiteException)
        assertTrue(table.save(character).exceptionOrNull() is SQLiteException)
    }

    /** 验证默认角色初始化写入失败时，会话收到目录写入失败。 */
    @Test
    fun failedDefaultCharacterWritePreventsSessionOpening() = withTable { db, table ->
        db.execSQL(
            """CREATE TRIGGER reject_character BEFORE INSERT ON characters
                BEGIN SELECT RAISE(ABORT, 'reject character'); END""",
        )

        assertTrue(ChatSession.loadDefaultCharacter(table).exceptionOrNull() is SQLiteException)
        assertNull(table.get(DefaultCharacter.UUID).getOrThrow())
    }

    /** 验证默认角色记录无效时会话打开失败，且原记录得到保留。 */
    @Test
    fun invalidDefaultCharacterIsPreserved() = withTable { db, table ->
        db.execSQL(
            "INSERT INTO characters (uuid, name, profile_text, db_name) VALUES (?, ?, ?, ?)",
            arrayOf(DefaultCharacter.UUID, " ", "现有人设", "existing.db"),
        )

        assertTrue(ChatSession.loadDefaultCharacter(table).isFailure)
        db.rawQuery("SELECT profile_text FROM characters WHERE uuid = ?", arrayOf(DefaultCharacter.UUID)).use {
            assertTrue(it.moveToFirst())
            assertEquals("现有人设", it.getString(0))
        }
    }

    /**
     * 使用实际角色表结构运行测试，并在结束后关闭内存数据库。
     * @param run 接收测试数据库和角色表的测试逻辑。
     */
    private fun withTable(run: (SQLiteDatabase, CharacterTable) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = object : SQLiteOpenHelper(context, null, null, 1) {
            /**
             * 在测试数据库中创建正式角色表。
             * @param db 内存数据库连接。
             */
            override fun onCreate(db: SQLiteDatabase) {
                AppDb(context).use { it.onCreate(db) }
            }

            /**
             * 拒绝测试内存库的版本升级。
             * @param db 内存数据库连接。
             * @param oldVersion 当前版本。
             * @param newVersion 请求的版本。
             */
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                error("测试数据库只使用固定版本")
            }
        }
        helper.use { run(it.writableDatabase, CharacterTable(it)) }
    }
}
