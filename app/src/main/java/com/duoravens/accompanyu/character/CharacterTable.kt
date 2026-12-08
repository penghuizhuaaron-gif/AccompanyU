package com.duoravens.accompanyu.character

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

/** `characters` 表的读写。 */
class CharacterTable(private val db: SQLiteOpenHelper) {
    private val columns = arrayOf("uuid", "name", "profile_text", "db_name")

    /**
     * 按库存标识查找并解码角色。
     * @param uuid 查询的角色标识。
     * @return 校验通过的角色，或数据库读取、字段校验失败。仅记录缺失时成功返回 null。
     */
    fun get(uuid: String): Result<Character?> = sqliteResult {
        db.readableDatabase.query(
            "characters",
            columns,
            "uuid = ?",
            arrayOf(uuid),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            characterFromCursor(cursor)
                ?: return Result.failure(IllegalStateException("角色记录包含无效字段"))
        }
    }

    /**
     * 读取角色目录。
     * @return 按库存标识升序排列的有效角色，或数据库读取失败。
     */
    fun list(): Result<List<Character>> = sqliteResult {
        val rows = mutableListOf<Character>()
        db.readableDatabase.query(
            "characters",
            columns,
            null,
            null,
            null,
            null,
            "uuid ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) characterFromCursor(cursor)?.let { rows += it }
        }
        rows
    }

    /**
     * 按标识新增或覆盖已验证的角色。
     * @param character 要保存的角色。
     * @return 写入成功，或数据库写入失败。
     */
    fun save(character: Character): Result<Unit> = sqliteResult {
        val values = ContentValues().apply {
            put("uuid", character.uuid)
            put("name", character.name)
            put("profile_text", character.profileText)
            put("db_name", character.dbName)
        }
        val rowId = db.writableDatabase.insertWithOnConflict(
            "characters",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        if (rowId == -1L) return Result.failure(SQLiteException("角色写入未返回行标识"))
    }

    /**
     * 解码当前 SQLite 行中的角色字段。
     * @param cursor 已定位到角色记录的游标。
     * @return 校验通过的角色，字段缺失或无效时返回 null。
     */
    private fun characterFromCursor(cursor: Cursor): Character? = Character.parse(
        uuid = cursor.getString(cursor.getColumnIndexOrThrow("uuid")),
        name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
        profileText = cursor.getString(cursor.getColumnIndexOrThrow("profile_text")),
        dbName = cursor.getString(cursor.getColumnIndexOrThrow("db_name")),
    )

    /**
     * 将 Android SQLite 调用的失败转换为角色目录操作结果。
     * @param operation 要执行的 SQLite 操作。
     * @return 操作结果或 SQLite 失败原因。
     */
    private inline fun <T> sqliteResult(operation: () -> T): Result<T> = try {
        Result.success(operation())
    } catch (error: SQLiteException) {
        Result.failure(error)
    }
}
