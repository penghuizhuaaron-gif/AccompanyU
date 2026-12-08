package com.duoravens.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NonBlankTextTest {
    /** 验证空字符串和纯空白均无法构造可发送的正文。 */
    @Test
    fun rejectsBlankInput() {
        assertNull(NonBlankText.parse(null))
        assertNull(NonBlankText.parse(""))
        assertNull(NonBlankText.parse(" \n\t "))
    }

    /** 验证正文只去掉首尾空白并保留内部换行。 */
    @Test
    fun trimsOnlyOuterWhitespace() {
        assertEquals("第一行\n第二行", NonBlankText.parse("  第一行\n第二行\t")?.value)
    }
}
