package com.duoravens.charactermemory.db

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.duoravens.charactermemory.HistorySummary
import com.duoravens.charactermemory.MESSAGE_OVERHEAD
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.MessageId
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText

/** 一次预算查询选出的原文，以及是否有原文因预算未被选中。 */
internal data class HistoryWindow(val messages: List<SavedMessage>, val budgetLimited: Boolean)

/** `messages` 表及历史摘要的读写。 */
internal class MessageTable(private val db: SQLiteOpenHelper) {
    private val columns = arrayOf("id", "role", "name", "content", "created_at")

    /**
     * 读取最近写入的消息。
     * @param limit 最多读取的条数。
     * @return 按数据库标识升序排列的消息，或数据库读取失败。
     */
    fun latest(limit: Int): Result<List<SavedMessage>> = sqliteResult {
        val rows = mutableListOf<SavedMessage>()
        db.readableDatabase.query(
            "messages",
            columns,
            null,
            null,
            null,
            null,
            "id DESC",
            limit.coerceAtLeast(0).toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) messageFromCursor(cursor)?.let { rows += it }
        }
        rows.asReversed()
    }

    /**
     * 在字符预算内读取指定位置之后的原文。
     * @param id 起点 ID，查询范围不含此条。
     * @param budget 窗口的字符预算。
     * @param newestFirst 为真时优先取近期消息，否则从最早消息开始。
     * @param through 查询的终止 ID，范围包含此条。
     * @return 按 ID 升序排列的历史窗口，或读取失败。
     */
    fun after(id: Long, budget: Int, newestFirst: Boolean, through: Long = Long.MAX_VALUE): Result<HistoryWindow> = sqliteResult {
        val rows = mutableListOf<SavedMessage>()
        var remaining = budget
        var budgetLimited = false
        val order = if (newestFirst) "id DESC" else "id ASC"
        val rowLimit = budget.coerceAtLeast(0) / MESSAGE_OVERHEAD + 1
        db.readableDatabase.query(
            "messages", columns, "id > ? AND id <= ?", arrayOf(id.toString(), through.toString()),
            null, null, order, rowLimit.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val message = messageFromCursor(cursor) ?: continue
                val textLength = message.content.value.length
                if (textLength > remaining - MESSAGE_OVERHEAD) {
                    budgetLimited = true
                    if (newestFirst && rows.lastOrNull()?.role == Role.ASSISTANT && message.role == Role.USER) {
                        rows.removeAt(rows.lastIndex)
                    }
                    break
                }
                remaining -= textLength + MESSAGE_OVERHEAD
                rows += message
            }
        }
        HistoryWindow(if (newestFirst) rows.asReversed() else rows, budgetLimited)
    }

    /**
     * 读取边界之后的全部原文。
     * @param id 查询的起始 ID，范围不含此条。
     * @return 按数据库标识升序返回的原文或数据库读取失败。
     */
    fun allAfter(id: Long): Result<List<SavedMessage>> = sqliteResult {
        db.readableDatabase.query("messages", columns, "id > ?", arrayOf(id.toString()), null, null, "id ASC")
            .use { cursor -> buildList { while (cursor.moveToNext()) messageFromCursor(cursor)?.let(::add) } }
    }

    /**
     * 读取当前提交的摘要和覆盖边界。
     * @return 摘要、空值或读取失败。
     */
    fun summary(): Result<HistorySummary?> = sqliteResult {
        db.readableDatabase.rawQuery("SELECT through_id, content FROM history_summary WHERE singleton = 1", null)
            .use { cursor ->
                if (!cursor.moveToFirst()) return@sqliteResult null
                val through = cursor.getLong(0)
                val text = NonBlankText.parse(cursor.getString(1)) ?: return@sqliteResult null
                HistorySummary(through, text)
            }
    }

    /**
     * 在覆盖边界匹配时原子更新摘要正文和覆盖位置。
     * @param expectedThrough 生成时依据的旧边界。
     * @param summary 要写入的新摘要。
     * @return 是否更新了摘要，或写入失败。
     */
    fun saveSummary(expectedThrough: Long, summary: HistorySummary): Result<Boolean> = sqliteResult {
        val values = ContentValues().apply {
            put("through_id", summary.through)
            put("content", summary.text.value)
        }
        db.writableDatabase.update(
            "history_summary",
            values,
            "singleton = 1 AND through_id = ?",
            arrayOf(expectedThrough.toString()),
        ) == 1
    }

    /**
     * 在一个事务里按给定顺序插入整批消息。
     * @param messages 已验证的待写入消息。
     * @return 已保存的消息，或数据库写入失败。空批次成功返回空列表。
     */
    fun appendMessageList(messages: List<NewMessage>): Result<List<SavedMessage>> = sqliteResult {
        if (messages.isEmpty()) return@sqliteResult emptyList()
        val database = db.writableDatabase
        val inserted = ArrayList<SavedMessage>(messages.size)
        database.beginTransaction()
        try {
            for (message in messages) {
                val saved = insertRow(database, message)
                    ?: return Result.failure(SQLiteException("消息写入未返回有效的行标识"))
                inserted += saved
            }
            database.setTransactionSuccessful()
            inserted
        } finally {
            database.endTransaction()
        }
    }

    /**
     * 将一条已验证的消息写入当前事务。
     * @param database 当前事务使用的数据库连接。
     * @param message 待写入的消息。
     * @return 带数据库标识的消息，插入失败时返回 null。
     */
    private fun insertRow(database: SQLiteDatabase, message: NewMessage): SavedMessage? {
        val payload = message.payload
        val values = ContentValues().apply {
            put("role", payload.role.name)
            payload.name?.let { put("name", it.value) }
            put("content", payload.content.value)
            put("created_at", payload.createdAt)
        }
        val id = MessageId.fromRowId(database.insertOrThrow("messages", null, values)) ?: return null
        return SavedMessage(id = id, payload = payload)
    }

    /**
     * 将当前 SQLite 行解码为已保存的消息。
     * @param cursor 已定位到消息行的游标。
     * @return 已验证的消息，标识、角色或正文无效时返回 null。
     */
    private fun messageFromCursor(cursor: Cursor): SavedMessage? {
        val id = MessageId.fromRowId(cursor.getLong(cursor.getColumnIndexOrThrow("id"))) ?: return null
        val role = Role.fromStoredName(cursor.getString(cursor.getColumnIndexOrThrow("role"))) ?: return null
        val content = NonBlankText.parse(cursor.getString(cursor.getColumnIndexOrThrow("content"))) ?: return null
        val name = cursor.getString(cursor.getColumnIndexOrThrow("name"))?.let(NonBlankText::parse)
        return SavedMessage(
            id = id,
            payload = MessageContent(
                role = role,
                content = content,
                createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                name = name,
            ),
        )
    }
}
