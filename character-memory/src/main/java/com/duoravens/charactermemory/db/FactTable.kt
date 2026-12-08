package com.duoravens.charactermemory.db

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.duoravens.charactermemory.fact.Bm25Index
import com.duoravens.charactermemory.fact.FactStatus
import com.duoravens.charactermemory.fact.RecallCorpus
import com.duoravens.charactermemory.fact.StoredFact
import com.duoravens.charactermemory.fact.VectorIndex
import com.duoravens.charactermemory.fact.factTerms
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 同一次事务应用到数据库和内存语料的事实变更。 */
internal data class FactWrite(
    val previous: StoredFact?,
    val fact: StoredFact,
    val terms: List<String> = factTerms(fact.text),
)

/** 后台补建向量所需的最小事实字段。 */
internal data class PendingVectorFact(val id: Long, val text: String)

/** 同一角色的事实语料、索引和提交边界。 */
internal class FactTable(private val db: SQLiteOpenHelper) {
    /**
     * 在同一 SQLite 快照中读取原文与事实状态。
     * @param read 在快照内执行的只读操作，显式返回读取结果。
     * @return 读取结果或数据库失败。
     */
    fun <T> snapshot(read: (Long) -> Result<T>): Result<T> = sqliteResult {
        val database = db.readableDatabase
        database.beginTransactionNonExclusive()
        try {
            val result = read(boundary(database))
            if (result.isSuccess) database.setTransactionSuccessful()
            return result
        } finally {
            database.endTransaction()
        }
    }

    /**
     * 按主键分页读取全部事实元数据，不读取词项与向量列（供后台提取冷路径兜底）。
     * @return 按事实标识升序排列的事实列表，或数据库读取失败。
     */
    fun readAllFacts(): Result<List<StoredFact>> = sqliteResult {
        val result = ArrayList<StoredFact>()
        var lastId = Long.MIN_VALUE
        val args = arrayOf("")
        val sql = """
            SELECT id, content, status, time_text, source_ids, lineage_id
            FROM memory_facts
            WHERE id > ?
            ORDER BY id ASC LIMIT $PAGE_SIZE
        """.trimIndent()
        while (!Thread.currentThread().isInterrupted) {
            args[0] = lastId.toString()
            var fetched = 0
            db.readableDatabase.rawQuery(sql, args).use { cursor ->
                while (!Thread.currentThread().isInterrupted && cursor.moveToNext()) {
                    fetched++
                    val id = cursor.getLong(0)
                    lastId = id
                    val status = parseFactStatus(cursor.getString(2)) ?: continue
                    result.add(
                        StoredFact(
                            id = id,
                            text = cursor.getString(1),
                            status = status,
                            time = cursor.getString(3),
                            sources = parseSourceIds(cursor.getString(4)),
                            lineage = if (cursor.isNull(5)) null else cursor.getLong(5),
                        ),
                    )
                }
            }
            if (fetched < PAGE_SIZE) break
        }
        result
    }

    /**
     * 保留预加载使用的数据库引用，供调用方在读取完成后释放。
     * @return 已增加引用计数的可读数据库。
     */
    fun retainReader(): SQLiteDatabase = db.readableDatabase.also { it.acquireReference() }

    /**
     * 在交接边界稳定时分页流式构建语料快照，避免中间 IndexedFact 列表与逐行词项/向量对象分配。
     * @param database 本次后台读取持有的数据库引用。
     * @param vectorVersion 当前启用的嵌入模型版本；为空时不读取向量列。
     * @return 构建完成的不可变语料快照。边界变化或读取被取消时为空。
     */
    fun readRecallCorpus(database: SQLiteDatabase, vectorVersion: String?): Result<RecallCorpus?> = sqliteResult {
        val through = boundary(database)
        val totalRows = database.rawQuery("SELECT COUNT(*) FROM memory_facts", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        if (Thread.currentThread().isInterrupted) return@sqliteResult null
        if (totalRows == 0) {
            return@sqliteResult if (boundary(database) != through) null
            else RecallCorpus.create(through, emptyMap(), 0, Bm25Index.EMPTY, VectorIndex.EMPTY)
        }
        val facts = HashMap<Long, StoredFact>(totalRows * 2)
        val bm25Builder = Bm25Index.Builder(totalRows)
        val vectorBuilder = VectorIndex.Builder(if (vectorVersion == null) 16 else totalRows)
        var searchableCount = 0
        var lastId = Long.MIN_VALUE
        val sql = if (vectorVersion != null) {
            """
            SELECT id, content, status, time_text, source_ids, lineage_id,
                   CASE WHEN status != 'CORRECTED' THEN terms ELSE NULL END,
                   CASE WHEN status != 'CORRECTED' AND vector_version = ? THEN vector ELSE NULL END
            FROM memory_facts
            WHERE id > ?
            ORDER BY id ASC LIMIT $PAGE_SIZE
            """.trimIndent()
        } else {
            """
            SELECT id, content, status, time_text, source_ids, lineage_id,
                   CASE WHEN status != 'CORRECTED' THEN terms ELSE NULL END,
                   NULL
            FROM memory_facts
            WHERE id > ?
            ORDER BY id ASC LIMIT $PAGE_SIZE
            """.trimIndent()
        }
        val args = if (vectorVersion != null) arrayOf(vectorVersion, "") else arrayOf("")
        val idArgIndex = args.lastIndex
        while (!Thread.currentThread().isInterrupted) {
            args[idArgIndex] = lastId.toString()
            var fetched = 0
            database.rawQuery(sql, args).use { cursor ->
                while (!Thread.currentThread().isInterrupted && cursor.moveToNext()) {
                    fetched++
                    val id = cursor.getLong(0)
                    lastId = id
                    val status = parseFactStatus(cursor.getString(2)) ?: continue
                    val time = cursor.getString(3)
                    val fact = StoredFact(
                        id,
                        cursor.getString(1),
                        status,
                        time,
                        parseSourceIds(cursor.getString(4)),
                        if (cursor.isNull(5)) null else cursor.getLong(5),
                    )
                    facts[id] = fact
                    if (status != FactStatus.CORRECTED) {
                        searchableCount++
                        val rawTerms = if (cursor.isNull(6)) "" else cursor.getString(6)
                        bm25Builder.addDocument(id, rawTerms, time)
                        if (!cursor.isNull(7)) {
                            vectorBuilder.addFromLittleEndianBytes(id, cursor.getBlob(7))
                        }
                    }
                }
            }
            if (fetched < PAGE_SIZE) break
        }
        if (Thread.currentThread().isInterrupted || boundary(database) != through) {
            null
        } else {
            RecallCorpus.create(through, facts, searchableCount, bm25Builder.build(), vectorBuilder.build())
        }
    }

    /**
     * 判断角色是否已有可参与召回的事实。
     * @return 是否已有事实，或数据库读取失败。
     */
    fun hasSearchableFacts(): Result<Boolean> = sqliteResult {
        db.readableDatabase.rawQuery("SELECT 1 FROM memory_facts WHERE status != 'CORRECTED' LIMIT 1", null)
            .use { it.moveToFirst() }
    }

    /**
     * 找到尚未具有所需模型向量的事实，只读取补建向量所需的标识与正文。
     * @param version 正在使用的嵌入模型版本。
     * @param limit 单次后台准备的最大事实数。
     * @param afterId 上次已扫描的事实标识，按主键增量推进避免重复扫描。
     * @return 待生成向量的事实或数据库读取失败。
     */
    fun pendingVectors(version: String, limit: Int, afterId: Long = 0L): Result<List<PendingVectorFact>> = sqliteResult {
        db.readableDatabase.rawQuery(
            """
            SELECT id, content FROM memory_facts
            WHERE id > ? AND status != 'CORRECTED'
              AND (vector_version IS NULL OR vector_version != ? OR vector IS NULL)
            ORDER BY id ASC LIMIT ?
            """.trimIndent(),
            arrayOf(afterId.toString(), version, limit.coerceAtLeast(0).toString()),
        ).use { cursor ->
            buildList {
                while (!Thread.currentThread().isInterrupted && cursor.moveToNext()) {
                    add(PendingVectorFact(cursor.getLong(0), cursor.getString(1)))
                }
            }
        }
    }

    /**
     * 在单个事务内批量保存向量，并确认事实正文及可召回状态仍然有效。
     * @param version 生成向量的模型版本。
     * @param updates 本批需要写入的事实及对应向量。
     * @return 实际写入成功的事实列表，或数据库失败。
     */
    fun saveVectors(version: String, updates: List<Pair<PendingVectorFact, FloatArray>>): Result<List<PendingVectorFact>> = sqliteResult {
        if (updates.isEmpty()) return@sqliteResult emptyList()
        val database = db.writableDatabase
        database.beginTransactionNonExclusive()
        try {
            val saved = ArrayList<PendingVectorFact>(updates.size)
            var bytes = ByteArray(0)
            database.compileStatement(
                "UPDATE memory_facts SET vector_version = ?, vector = ? WHERE id = ? AND content = ? AND status != 'CORRECTED'",
            ).use { statement ->
                for ((fact, vector) in updates) {
                    val required = vector.size * Float.SIZE_BYTES
                    if (bytes.size != required) bytes = ByteArray(required)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(vector)
                    statement.clearBindings()
                    statement.bindString(1, version)
                    statement.bindBlob(2, bytes)
                    statement.bindLong(3, fact.id)
                    statement.bindString(4, fact.text)
                    if (statement.executeUpdateDelete() == 1) saved.add(fact)
                }
            }
            database.setTransactionSuccessful()
            saved
        } finally {
            database.endTransaction()
        }
    }

    /**
     * 原子写入事实、BM25 所用的词项和可退出原文的边界。
     * @param expectedThrough 生成批次时读取的边界。
     * @param through 完成本批后的交接边界。
     * @param writes 这一批需要持久化的事实变更。
     * @return 边界是否成功推进或数据库失败。
     */
    fun commit(expectedThrough: Long, through: Long, writes: List<FactWrite>): Result<Boolean> =
        sqliteResult {
            val database = db.writableDatabase
            database.beginTransactionNonExclusive()
            try {
                if (boundary(database) != expectedThrough || through <= expectedThrough) return@sqliteResult false
                for ((old, fact, terms) in writes) {
                    val values = factValues(fact, terms).apply {
                        if (old?.text != fact.text) {
                            putNull("vector")
                            putNull("vector_version")
                        }
                    }
                    if (old == null) {
                        values.put("id", fact.id)
                        database.insertOrThrow("memory_facts", null, values)
                    } else {
                        if (database.update("memory_facts", values, "id = ?", arrayOf(fact.id.toString())) != 1) {
                            return@sqliteResult false
                        }
                    }
                }
                val edge = ContentValues().apply { put("through_id", through) }
                if (database.update("memory_fact_state", edge, "singleton = 1", null) != 1) return@sqliteResult false
                database.setTransactionSuccessful()
                true
            } finally {
                database.endTransaction()
            }
        }

    /**
     * 读取当前交易里的交接边界。
     * @param database 已打开的数据库。
     * @return 已交接的最后一条原文标识。
     */
    private fun boundary(database: SQLiteDatabase): Long =
        database.rawQuery("SELECT through_id FROM memory_fact_state WHERE singleton = 1", null).use {
            if (!it.moveToFirst()) throw SQLiteException("缺少事实交接边界")
            it.getLong(0)
        }

    private companion object {
        const val PAGE_SIZE = 500
    }
}

/**
 * 解析持久化的事实状态名。
 * @param name 数据库中的状态字符串。
 * @return 对应的枚举值，无法识别时为空。
 */
internal fun parseFactStatus(name: String?): FactStatus? = when (name) {
    "CURRENT" -> FactStatus.CURRENT
    "HISTORICAL" -> FactStatus.HISTORICAL
    "CORRECTED" -> FactStatus.CORRECTED
    else -> null
}

/**
 * 无临时切分列表地解析以空格分隔的正整数消息来源。
 * @param raw 数据库中保存的来源 ID 文本。
 * @return 有效的消息 ID 集合。
 */
internal fun parseSourceIds(raw: String): Set<Long> {
    if (raw.isEmpty()) return emptySet()
    val result = linkedSetOf<Long>()
    var index = 0
    val length = raw.length
    while (index < length) {
        while (index < length && raw[index] == ' ') index++
        if (index >= length) break
        val start = index
        var value = 0L
        var valid = true
        while (index < length && raw[index] != ' ') {
            val digit = raw[index] - '0'
            if (digit in 0..9 && value <= (Long.MAX_VALUE - digit) / 10L) {
                value = value * 10L + digit
            } else {
                valid = false
            }
            index++
        }
        if (valid && index > start) result.add(value)
    }
    return result
}

/**
 * 将事实内容、状态、来源和关键词索引编码成事实表的列值。
 * @param fact 已验证的事实。
 * @param terms 事实正文对应的词项。
 * @return 事实正文及派生词项的数据库列值。
 */
internal fun factValues(fact: StoredFact, terms: List<String> = factTerms(fact.text)): ContentValues = ContentValues().apply {
    put("content", fact.text)
    put("status", fact.status.name)
    put("time_text", fact.time)
    put("source_ids", fact.sources.sorted().joinToString(" "))
    put("lineage_id", fact.lineage)
    put("terms", terms.joinToString(" "))
}
