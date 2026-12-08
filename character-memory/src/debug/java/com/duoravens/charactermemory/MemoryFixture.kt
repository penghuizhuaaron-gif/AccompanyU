package com.duoravens.charactermemory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.util.JsonReader
import android.util.JsonToken
import com.duoravens.charactermemory.db.CharacterDb
import com.duoravens.charactermemory.db.factValues
import com.duoravens.charactermemory.fact.FactStatus
import com.duoravens.charactermemory.fact.StoredFact
import com.duoravens.charactermemory.model.Role
import java.io.IOException
import java.io.StringReader

private const val ASSET_DIRECTORY = "memory-fixture"
private const val MESSAGES_ASSET = "$ASSET_DIRECTORY/message.json"
private const val FACTS_ASSET = "$ASSET_DIRECTORY/facts.json"

/** 一条保持输入标识、发言方和记录时间的预置消息。 */
private data class FixtureMessage(val id: Long, val role: Role, val text: String, val createdAt: Long)

/** 解析预置资产的显式值结果。 */
private sealed interface FixtureParse<out T> {
    data class Ok<T>(val value: T) : FixtureParse<T>
    data class Error(val failure: Throwable) : FixtureParse<Nothing>
}

/** 仅用于在 SQLiteOpenHelper.onCreate 边界触发建表事务回滚。 */
private class FixtureRollback(val failure: Throwable) : RuntimeException()

/**
 * 只在首次建库时导入预置消息和事实，与建表使用同一事务。
 * @param context 测试角色库及 Debug 资产所在的应用上下文。
 * @param databaseName 测试角色独立使用的数据库文件名。
 * @param readAsset 可选的预置 JSON 来源，缺省时使用包内资产。
 * @return 数据库可用，或预置输入、SQLite 打开与写入的失败原因。
 */
fun initializeMemoryFixture(
    context: Context,
    databaseName: String,
    readAsset: ((String) -> String)? = null,
): Result<Unit> = try {
    CharacterDb(context, databaseName) { database ->
        val read = readAsset ?: packagedFixtureReader(context) ?: return@CharacterDb
        val messages = when (val parsed = parseMessages(read)) {
            is FixtureParse.Ok -> parsed.value
            is FixtureParse.Error -> throw FixtureRollback(parsed.failure)
        }
        val facts = when (val parsed = parseFacts(read, messages.mapTo(hashSetOf()) { it.id })) {
            is FixtureParse.Ok -> parsed.value
            is FixtureParse.Error -> throw FixtureRollback(parsed.failure)
        }
        for (message in messages) {
            val values = ContentValues().apply {
                put("id", message.id)
                put("role", message.role.name)
                put("content", message.text)
                put("created_at", message.createdAt)
            }
            database.insertOrThrow("messages", null, values)
        }
        for (fact in facts) {
            database.insertOrThrow("memory_facts", null, factValues(fact).apply { put("id", fact.id) })
        }
        val through = ContentValues().apply { put("through_id", messages.lastOrNull()?.id ?: 0L) }
        database.update("memory_fact_state", through, "singleton = 1", null)
    }.use { it.writableDatabase }
    Result.success(Unit)
} catch (rollback: FixtureRollback) {
    Result.failure(rollback.failure)
} catch (failure: SQLiteException) {
    Result.failure(failure)
} catch (failure: IOException) {
    Result.failure(IOException("无法检查 Debug 预置资产", failure))
}

/**
 * 检查包内是否有本地预置，提供其 JSON 读取操作。
 * @param context 提供包内资产的应用上下文。
 * @return 两份文件都缺席时为空，否则返回按相对路径读取资产的操作。
 */
private fun packagedFixtureReader(context: Context): ((String) -> String)? {
    val assets = context.assets
    val files = assets.list(ASSET_DIRECTORY).orEmpty()
    if (listOf(MESSAGES_ASSET, FACTS_ASSET).none { it.substringAfterLast('/') in files }) return null
    return { path -> assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() } }
}

/**
 * 读取按 ID 升序排列的消息，保留单条消息和不完整轮次。
 * @param readAsset 按应用内路径读取预置 JSON。
 * @return 保留原有 ID 和顺序的消息，或输入无效说明。
 */
private fun parseMessages(readAsset: (String) -> String): FixtureParse<List<FixtureMessage>> =
    parseAsset(MESSAGES_ASSET, readAsset) { rows ->
        var previousId = 0L
        val messages = ArrayList<FixtureMessage>(rows.size)
        for ((index, row) in rows.withIndex()) {
            val id = parsePositiveId(row["id"], "id").getOrFail { return@parseAsset it }
            if (id <= previousId) return@parseAsset invalid("消息 ID 须严格递增（第 ${index + 1} 条）")
            if (id >= Long.MAX_VALUE) return@parseAsset invalid("消息 ID 须为后续聊天保留可用标识")
            previousId = id
            val role = Role.entries.firstOrNull { it.name == row["role"] }
                ?: return@parseAsset invalid("第 ${index + 1} 条消息的 role 须为 USER 或 ASSISTANT")
            val text = row.parseRequiredText("text").getOrFail { return@parseAsset it }
            val createdAt = parseInteger(row["createdAt"], "createdAt").getOrFail { return@parseAsset it }
            messages.add(FixtureMessage(id, role, text, createdAt))
        }
        FixtureParse.Ok(messages)
    }

/**
 * 读取已具备有效状态和来源引用的预置事实。
 * @param readAsset 按应用内路径读取预置 JSON。
 * @param messageIds 已验证的消息 ID 集合。
 * @return 已验证的事实列表，或输入无效说明。
 */
private fun parseFacts(readAsset: (String) -> String, messageIds: Set<Long>): FixtureParse<List<StoredFact>> =
    parseAsset(FACTS_ASSET, readAsset) { rows ->
        val ids = hashSetOf<Long>()
        val facts = ArrayList<StoredFact>(rows.size)
        for (row in rows) {
            val id = parsePositiveId(row["id"], "id").getOrFail { return@parseAsset it }
            if (id >= Long.MAX_VALUE) return@parseAsset invalid("事实 ID 须为后续提取保留可用标识")
            if (!ids.add(id)) return@parseAsset invalid("事实 ID 重复（$id）")
            val status = if ("status" in row) {
                val name = row.parseRequiredText("status").getOrFail { return@parseAsset it }
                FactStatus.entries.firstOrNull { it.name == name }
                    ?: return@parseAsset invalid("未知的事实状态（$name）")
            } else FactStatus.CURRENT
            val sources = if ("sourceIds" in row) {
                val references = row["sourceIds"] as? List<*>
                    ?: return@parseAsset invalid("sourceIds 须为消息 ID 数组")
                linkedSetOf<Long>().apply {
                    for (reference in references) {
                        val sourceId = parsePositiveId(reference, "sourceIds").getOrFail { return@parseAsset it }
                        if (sourceId !in messageIds) return@parseAsset invalid("事实 $id 引用了不存在的消息 $sourceId")
                        add(sourceId)
                    }
                }
            } else emptySet()
            val text = row.parseRequiredText("text").getOrFail { return@parseAsset it }
            val time = if ("time" in row) row.parseRequiredText("time").getOrFail { return@parseAsset it } else null
            val lineage = row["lineageId"]?.let { parsePositiveId(it, "lineageId").getOrFail { return@parseAsset it } }
            facts.add(StoredFact(id = id, text = text, status = status, time = time, sources = sources, lineage = lineage))
        }
        for (fact in facts) {
            if (fact.lineage != null && fact.lineage !in ids) {
                return@parseAsset invalid("事实 ${fact.id} 引用了不存在的事实组 ${fact.lineage}")
            }
        }
        FixtureParse.Ok(facts)
    }

/**
 * 读取一个完整的 JSON 数组，在输入无效时保留资产名及失败原因。
 * @param path 应用内资产路径。
 * @param readAsset 用于读取 JSON 正文的操作。
 * @param parse 校验并转换数组的操作。
 * @return 解析得到的预置数据或错误。
 */
private inline fun <T> parseAsset(
    path: String,
    readAsset: (String) -> String,
    parse: (List<Map<String, Any>>) -> FixtureParse<T>,
): FixtureParse<T> {
    val json = try {
        readAsset(path)
    } catch (failure: IOException) {
        return FixtureParse.Error(IOException("$path：无法读取", failure))
    }
    val rows = try {
        JsonReader(StringReader(json)).use { reader ->
            reader.beginArray()
            val items = mutableListOf<Map<String, Any>>()
            while (reader.hasNext()) {
                when (val row = reader.readRow()) {
                    is FixtureParse.Ok -> items.add(row.value)
                    is FixtureParse.Error -> return FixtureParse.Error(IllegalArgumentException("$path：${row.failure.message}", row.failure))
                }
            }
            reader.endArray()
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return FixtureParse.Error(IllegalArgumentException("$path：须为一个 JSON 数组"))
            }
            items
        }
    } catch (failure: IOException) {
        return FixtureParse.Error(IllegalArgumentException("$path：JSON 格式不正确", failure))
    } catch (failure: IllegalStateException) {
        return FixtureParse.Error(IllegalArgumentException("$path：JSON 格式不正确", failure))
    }
    return when (val result = parse(rows)) {
        is FixtureParse.Ok -> result
        is FixtureParse.Error -> FixtureParse.Error(IllegalArgumentException("$path：${result.failure.message}", result.failure))
    }
}

/** 读取一个消息或事实对象并校验字段值的 JSON 类型。 */
private fun JsonReader.readRow(): FixtureParse<Map<String, Any>> {
    val map = linkedMapOf<String, Any>()
    beginObject()
    while (hasNext()) {
        val field = nextName()
        val value: Any = when (peek()) {
            JsonToken.STRING -> nextString()
            JsonToken.NUMBER -> readInteger(field).getOrFail { return it }
            JsonToken.BEGIN_ARRAY -> buildList {
                beginArray()
                while (hasNext()) add(readInteger(field).getOrFail { return it })
                endArray()
            }
            else -> return invalid("$field 须为字符串、整数或整数数组")
        }
        if (map.put(field, value) != null) return invalid("字段 $field 重复")
    }
    endObject()
    return FixtureParse.Ok(map)
}

/** 读取当前位置的 JSON 整数。 */
private fun JsonReader.readInteger(field: String): FixtureParse<Long> {
    if (peek() != JsonToken.NUMBER) return invalid("$field 须为整数")
    val parsed = nextString().toLongOrNull() ?: return invalid("$field 须为整数")
    return FixtureParse.Ok(parsed)
}

/** 读取必填的非空字符串字段。 */
private fun Map<String, Any>.parseRequiredText(field: String): FixtureParse<String> {
    val text = this[field] as? String
    if (text == null || text.isBlank()) return invalid("$field 须为非空字符串")
    return FixtureParse.Ok(text)
}

/** 读取 JSON 中可由 SQLite 存储的整数。 */
private fun parseInteger(value: Any?, field: String): FixtureParse<Long> =
    (value as? Long)?.let { FixtureParse.Ok(it) } ?: invalid("$field 须为整数")

/** 读取正整数标识。 */
private fun parsePositiveId(value: Any?, field: String): FixtureParse<Long> =
    when (val parsed = parseInteger(value, field)) {
        is FixtureParse.Ok -> if (parsed.value > 0L) parsed else invalid("$field 须为正整数")
        is FixtureParse.Error -> parsed
    }

private fun invalid(message: String): FixtureParse.Error = FixtureParse.Error(IllegalArgumentException(message))

private inline fun <T> FixtureParse<T>.getOrFail(onError: (FixtureParse.Error) -> Nothing): T = when (this) {
    is FixtureParse.Ok -> value
    is FixtureParse.Error -> onError(this)
}
