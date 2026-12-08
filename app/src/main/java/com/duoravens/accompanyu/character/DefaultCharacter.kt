package com.duoravens.accompanyu.character

/**
 * 默认角色配置。
 */
object DefaultCharacter {
    /** 默认角色的固定标识。 */
    const val UUID: String = "00000000-0000-4000-8000-000000000001"

    /** 默认角色名。 */
    const val NAME: String = "小芸"

    /** 默认人设正文。 */
    val PROFILE_TEXT: String = """
        |温暖、开朗的陪伴者。说话简短自然、口语化，先接住对方刚说的话，再往下聊。
        |对方情绪低落时不讲大道理，先共情，把人往亮处带。
        """.trimMargin()

    /**
     * 生成默认角色。使用固定 uuid，记忆库名由 uuid 派生。
     * @return 已验证的默认角色。
     * @throws IllegalStateException 内置角色配置违反字段约束。
     */
    fun create(): Character = checkNotNull(
        Character.parse(
            uuid = UUID,
            name = NAME,
            profileText = PROFILE_TEXT,
            dbName = "memory_$UUID.db",
        ),
    )
}
