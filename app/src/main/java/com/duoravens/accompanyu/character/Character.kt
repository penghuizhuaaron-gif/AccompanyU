package com.duoravens.accompanyu.character

import com.duoravens.text.NonBlankText

/**
 * 一个角色。身份和人设存这里，记忆在独立的记忆库里。
 */
@ConsistentCopyVisibility
data class Character private constructor(
    /** 唯一标识。 */
    val uuid: String,

    /** 角色名。 */
    val name: String,

    /** 人设正文，含性格和语气。 */
    val profileText: String,

    /** 记忆库文件名。 */
    val dbName: String,
) {
    companion object {
        /**
         * 从外部输入或存储字段解析角色。所有字段去掉首尾空白后必须非空。
         * @param uuid 原始角色标识。
         * @param name 原始角色名。
         * @param profileText 原始人设正文。
         * @param dbName 原始记忆库文件名。
         * @return 已验证的角色。任一字段缺失或全为空白时返回 null。
         */
        fun parse(uuid: String?, name: String?, profileText: String?, dbName: String?): Character? {
            val id = NonBlankText.parse(uuid) ?: return null
            val displayName = NonBlankText.parse(name) ?: return null
            val profile = NonBlankText.parse(profileText) ?: return null
            val database = NonBlankText.parse(dbName) ?: return null
            return Character(id.value, displayName.value, profile.value, database.value)
        }
    }
}
