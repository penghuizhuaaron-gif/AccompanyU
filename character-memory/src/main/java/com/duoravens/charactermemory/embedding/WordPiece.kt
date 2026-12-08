package com.duoravens.charactermemory.embedding

/**
 * 使用随应用分发的词表将中文和其他文本编码为 BGE 模型的 WordPiece 标识。
 * @param vocabulary 按模型标识排列的词表。
 */
internal class WordPiece(vocabulary: List<String>) {
    private val ids = vocabulary.withIndex().associate { (id, token) -> token to id.toLong() }
    private val unknown = ids.getValue("[UNK]")
    private val start = ids.getValue("[CLS]")
    private val end = ids.getValue("[SEP]")

    /**
     * 按模型词表编码文本，超过模型长度时保留起止标识。
     * @param text 需要编码的文本。
     * @param limit 包含起止标识的最大长度，至少为 2。
     * @return 带起止标识的模型输入序列。
     */
    fun encode(text: String, limit: Int): LongArray {
        require(limit >= 2)
        val output = LongArray(limit)
        output[0] = start
        var size = 1
        for (word in basicTokens(text)) {
            for (id in pieces(word)) {
                if (size == limit - 1) break
                output[size++] = id
            }
            if (size == limit - 1) break
        }
        output[size++] = end
        return output.copyOf(size)
    }

    /**
     * 清理控制字符并沿空白、汉字和标点边界切分文本，保留大小写和变音符号。
     * @param text 待切分正文。
     * @return 按输入顺序生成的基本词元。
     */
    private fun basicTokens(text: String): Sequence<String> = sequence {
        val word = StringBuilder()
        var offset = 0
        while (offset < text.length) {
            val point = text.codePointAt(offset)
            offset += Character.charCount(point)
            val whitespace = Character.isWhitespace(point) || Character.getType(point) == Character.SPACE_SEPARATOR.toInt()
            if (!whitespace && isControl(point)) continue
            val separated = isHan(point) || isPunctuation(point)
            if (whitespace || separated) {
                if (word.isNotEmpty()) {
                    yield(word.toString())
                    word.clear()
                }
                if (separated) yield(String(Character.toChars(point)))
            } else {
                word.appendCodePoint(point)
            }
        }
        if (word.isNotEmpty()) yield(word.toString())
    }

    /**
     * 从当前位置匹配最长子词；无法完整分解时以一个未知标识表示整词。
     * @param word 待分解的基本词元。
     * @return 整词对应的子词标识。
     */
    private fun pieces(word: String): List<Long> {
        if (word.codePointCount(0, word.length) > 100) return listOf(unknown)
        val result = mutableListOf<Long>()
        var from = 0
        while (from < word.length) {
            var until = word.length
            var id: Long? = null
            while (until > from) {
                val piece = word.substring(from, until)
                id = ids[if (from == 0) piece else "##$piece"]
                if (id != null) break
                until = word.offsetByCodePoints(until, -1)
            }
            result += id ?: return listOf(unknown)
            from = until
        }
        return result
    }
}

/**
 * 判断模型分词规则中的汉字及其扩展区字符。
 * @param point Unicode 码点。
 * @return 汉字应该作为单独词元时为真。
 */
private fun isHan(point: Int): Boolean = point in 0x4E00..0x9FFF || point in 0x3400..0x4DBF ||
    point in 0x20000..0x2A6DF || point in 0x2A700..0x2B73F || point in 0x2B740..0x2B81F ||
    point in 0x2B820..0x2CEAF || point in 0xF900..0xFAFF || point in 0x2F800..0x2FA1F

/**
 * 判断标点是否需要从相邻词元中分离。
 * @param point Unicode 码点。
 * @return 模型分词规则视作标点时为真。
 */
private fun isPunctuation(point: Int): Boolean = point in 33..47 || point in 58..64 ||
    point in 91..96 || point in 123..126 || when (Character.getType(point)) {
    Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
    Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
    Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
    Character.OTHER_PUNCTUATION.toInt(),
    -> true
    else -> false
}

/**
 * 判断文本清理时需要丢弃的控制字符和替换字符。
 * @param point Unicode 码点。
 * @return 应该丢弃时为真。
 */
private fun isControl(point: Int): Boolean = point == 0xFFFD || when (Character.getType(point)) {
    Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.PRIVATE_USE.toInt(),
    Character.SURROGATE.toInt(), Character.UNASSIGNED.toInt(),
    -> true
    else -> false
}
