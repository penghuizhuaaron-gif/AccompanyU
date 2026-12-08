package com.duoravens.accompanyu

import com.duoravens.accompanyu.character.Character
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CharacterValidationTest {
    /** 验证角色输入的每个字段都去除首尾空白，并保留人设正文内部的换行。 */
    @Test
    fun normalizesExternalCharacterFields() {
        val character = requireNotNull(Character.parse("  legacy-id ", " 小芸 ", " 第一行\n第二行 ", " memory.db "))

        assertEquals("legacy-id", character.uuid)
        assertEquals("小芸", character.name)
        assertEquals("第一行\n第二行", character.profileText)
        assertEquals("memory.db", character.dbName)
    }

    /** 验证任一个必填字段缺失或全是空白时，无法创建角色。 */
    @Test
    fun rejectsEachMissingOrBlankField() {
        for (invalid in listOf(null, "", " \t\n ")) {
            assertNull(Character.parse(invalid, "小芸", "人设", "memory.db"))
            assertNull(Character.parse("id", invalid, "人设", "memory.db"))
            assertNull(Character.parse("id", "小芸", invalid, "memory.db"))
            assertNull(Character.parse("id", "小芸", "人设", invalid))
        }
    }
}
