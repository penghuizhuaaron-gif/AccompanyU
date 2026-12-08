package com.duoravens.charactermemory.model

import com.duoravens.text.NonBlankText

/** 一条消息的发言方。 */
enum class Role {
    USER,
    ASSISTANT;

    companion object {
        /**
         * 解码 SQLite 存储的角色名称。
         * @param name 存储的原始名称，大小写须与枚举名称一致。
         * @return 对应的角色，名称缺失或未知时返回 null。
         */
        internal fun fromStoredName(name: String?): Role? = entries.firstOrNull { it.name == name }
    }
}

/** 由记忆库分配的正数消息标识。 */
@JvmInline
value class MessageId private constructor(val value: Long) {
    companion object {
        /**
         * 解析 SQLite 返回的消息标识。
         * @param rowId 数据库生成的行标识或读取到的标识。
         * @return 正数消息标识，值不为正时返回 null。
         */
        internal fun fromRowId(rowId: Long): MessageId? = rowId.takeIf { it > 0 }?.let(::MessageId)
    }
}

/**
 * 一条对话消息的发言信息和正文。
 * @property role 发言角色。
 * @property content 已验证的正文。
 * @property createdAt 记录时间（epoch millis）。
 * @property name 可选的发言者名称。
 */
data class MessageContent(
    val role: Role,
    val content: NonBlankText,
    val createdAt: Long,
    val name: NonBlankText? = null,
)

/** 待写入记忆库的对话消息。 */
data class NewMessage(val payload: MessageContent)

/** 已写入记忆库并获得数据库标识的对话消息。 */
@ConsistentCopyVisibility
data class SavedMessage internal constructor(
    val id: MessageId,
    private val payload: MessageContent,
) {
    val role: Role get() = payload.role
    val content: NonBlankText get() = payload.content
    val createdAt: Long get() = payload.createdAt
    val name: NonBlankText? get() = payload.name
}
