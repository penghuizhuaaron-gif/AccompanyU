package com.duoravens.charactermemory.embedding

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class WordPieceTest {
    private val tokenizer = WordPiece(listOf("[UNK]", "[CLS]", "[SEP]", "猫", "咪", "CAFÉ", "##s", "！"))

    /** 验证中文逐字切分、拉丁字母大小写和音标保留，以及标点和子词标识。 */
    @Test
    fun tokenizesChineseAndWordPieces() {
        assertArrayEquals(longArrayOf(1, 3, 4, 5, 6, 7, 2), tokenizer.encode("猫咪 CAFÉs！", 16))
    }

    /** 验证无法完整拆分的词只产生一个未知标识，截断时仍保留结束标识。 */
    @Test
    fun unknownWordsAreAtomicAndTruncationKeepsSeparator() {
        assertArrayEquals(longArrayOf(1, 0, 3, 2), tokenizer.encode("CAFÉz 猫咪", 4))
    }
}
