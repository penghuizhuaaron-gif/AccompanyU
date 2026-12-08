package com.duoravens.charactermemory.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper

/**
 * 将 SQLite 外部故障转换为调用方可判断的结果。
 * @param operation 数据库读写操作。
 * @return 操作结果或 SQLite 失败。
 */
internal inline fun <T> sqliteResult(operation: () -> T): Result<T> = try {
    Result.success(operation())
} catch (error: SQLiteException) {
    Result.failure(error)
}

/**
 * 一个角色的记忆库，每个角色使用独立数据库。
 * @param context 用于打开数据库的上下文。
 * @param dbName 角色的数据库文件名。
 * @param onCreated 可选的初始数据写入操作，在建表事务内执行。
 */
internal class CharacterDb @JvmOverloads constructor(
    context: Context,
    dbName: String,
    private val onCreated: ((SQLiteDatabase) -> Unit)? = null,
) : SQLiteOpenHelper(context, dbName, null, 1) {

    init {
        context.getDatabasePath(dbName).parentFile?.mkdirs()
        setWriteAheadLoggingEnabled(true)
    }

    /**
     * 创建角色记忆库的消息、摘要和事实表。
     * @param db 正在初始化的数据库连接。
     */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE messages (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                role       TEXT NOT NULL,
                name       TEXT,
                content    TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        createSummaryTable(db)
        createFacts(db)
        onCreated?.invoke(db)
    }

    /**
     * 升级角色记忆库。现有表和数据会随重建清空。
     * @param db 正在升级的数据库连接。
     * @param oldVersion 升级前的数据库版本。
     * @param newVersion 目标数据库版本。
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = reset(db)

    /**
     * 降级角色记忆库。现有表和数据会随重建清空。
     * @param db 正在降级的数据库连接。
     * @param oldVersion 降级前的数据库版本。
     * @param newVersion 目标数据库版本。
     */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = reset(db)

    /**
     * 删除全部表并重建空库。
     * @param db 正在切换版本的数据库连接。
     */
    private fun reset(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS memory_facts")
        db.execSQL("DROP TABLE IF EXISTS memory_fact_state")
        db.execSQL("DROP TABLE IF EXISTS history_summary")
        db.execSQL("DROP TABLE IF EXISTS messages")
        onCreate(db)
    }

    /**
     * 创建保存唯一滚动摘要的表，并初始化为尚未覆盖任何消息。
     * @param db 正在初始化或升级的数据库连接。
     */
    private fun createSummaryTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history_summary (
                singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                through_id INTEGER NOT NULL,
                content TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("INSERT INTO history_summary VALUES (1, 0, '')")
    }

    /**
     * 建立角色的事实语料表和已连续交接的原文边界。
     * @param db 正在初始化或升级的数据库连接。
     */
    private fun createFacts(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE memory_facts (
                id INTEGER PRIMARY KEY,
                content TEXT NOT NULL,
                status TEXT NOT NULL,
                time_text TEXT,
                source_ids TEXT NOT NULL,
                lineage_id INTEGER,
                terms TEXT NOT NULL,
                vector_version TEXT,
                vector BLOB
            )
        """.trimIndent())
        db.execSQL("""
            CREATE INDEX IF NOT EXISTS idx_memory_facts_status_vector_id
            ON memory_facts(status, vector_version, id)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE memory_fact_state (
                singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                through_id INTEGER NOT NULL CHECK (through_id >= 0)
            )
        """.trimIndent())
        db.execSQL("INSERT INTO memory_fact_state VALUES (1, 0)")
    }
}
