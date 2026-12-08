package com.duoravens.llm

import java.io.DataInputStream
import java.io.InputStream
import java.util.regex.Pattern

private const val TOKENIZER_MAGIC = 0x44534231
private const val NO_SYMBOL = -1
private const val REMOVED_SYMBOL = -2
private const val BOS = "<｜begin▁of▁sentence｜>"
private const val EOS = "<｜end▁of▁sentence｜>"
private const val SYSTEM = "<｜System｜>"
private const val USER = "<｜User｜>"
private const val ASSISTANT = "<｜Assistant｜>"
private const val THINK_START = "<think>"
private const val THINK_END = "</think>"
private const val DEFAULT_EFFORT = "Reasoning Effort: 75 (range 1-100, the higher the value, the more thorough the reasoning)\n\n"
private const val UNICODE_SPACE = "\\u0009-\\u000D \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

/** 使用 DeepSeek V4.1 Flash 的公开词表和文本聊天格式核算请求输入。 */
internal class DeepSeekTokenCounter(load: () -> InputStream) {
    private val tokenizer by lazy { load().use(::readTokenizer) }

    /**
     * 统计纯文本聊天请求经公开模板编码后的输入 token 数。
     * @param messages 向接口发送的系统、用户和助手消息。
     * @param thinking 请求是否启用默认推理强度的思考模式。
     * @return 包含聊天标记及生成起始标记的输入 token 数。
     */
    fun count(messages: List<LlmMessage>, thinking: Boolean = true): Int =
        tokenizer.count(renderPrompt(messages, thinking))
}

/**
 * 将纯文本消息按公开 DeepSeek V4.1 模板展开。
 * @param messages 不包含工具调用和图像的聊天消息。
 * @param thinking 请求是否启用思考模式。
 * @return 供 ByteLevel BPE 编码的完整输入文本。
 */
private fun renderPrompt(messages: List<LlmMessage>, thinking: Boolean): String = buildString {
    append(BOS)
    if (messages.isEmpty()) return@buildString
    if (thinking || messages.first().role == LlmRole.SYSTEM) append(SYSTEM)
    if (thinking) append(DEFAULT_EFFORT)
    val lastTurnStart = messages.indices.lastOrNull { index ->
        messages[index].role == LlmRole.USER || (index > 0 && messages[index].role == LlmRole.SYSTEM)
    } ?: -1
    var index = 0
    while (index < messages.size) {
        val message = messages[index]
        val startsTurn = message.role == LlmRole.USER || (index > 0 && message.role == LlmRole.SYSTEM)
        when (message.role) {
            LlmRole.SYSTEM -> {
                if (index > 0) append(SYSTEM)
                append(message.content)
            }
            LlmRole.USER -> {
                append(USER).append(message.content)
                while (messages.getOrNull(index + 1)?.role == LlmRole.USER) {
                    index++
                    append("\n\n").append(messages[index].content)
                }
            }
            LlmRole.ASSISTANT -> {
                if (thinking && index > lastTurnStart) append(THINK_END)
                append(message.content).append(EOS)
            }
        }
        if (startsTurn && (index == messages.lastIndex || messages[index + 1].role == LlmRole.ASSISTANT)) {
            append(ASSISTANT).append(if (thinking && index >= lastTurnStart) THINK_START else THINK_END)
        }
        index++
    }
}

/** 不可变的 ByteLevel BPE 规则及文本切分数据。 */
private class ByteLevelTokenizer(
    private val byteIds: IntArray,
    private val pairs: LongArray,
    private val ranks: IntArray,
    private val products: IntArray,
    private val patterns: List<Pattern>,
    private val specialTokens: AddedTokenNode,
) {
    /**
     * 先识别词表里的特殊标记，再对普通文本执行各轮预切分和归并。
     * @param text 已展开的模型输入。
     * @return 输入对应的 token 数。
     */
    fun count(text: String): Int {
        var tokens = 0
        var index = 0
        var plainStart = 0
        while (index < text.length) {
            val end = specialTokens.matchEnd(text, index)
            if (end == index) {
                index++
                continue
            }
            tokens += countSplit(text, plainStart, index, 0) + 1
            index = end
            plainStart = end
        }
        return tokens + countSplit(text, plainStart, text.length, 0)
    }

    /**
     * 对一段普通文本依次应用原词表的孤立式正则切分。
     * @param text 包含该段的输入。
     * @param start 该段起点，包含此位置。
     * @param end 该段终点，排除此位置。
     * @param stage 当前预切分规则序号。
     * @return 该段归并后的 token 数。
     */
    private fun countSplit(text: String, start: Int, end: Int, stage: Int): Int {
        if (start == end) return 0
        if (end - start == 1 && text[start].code <= 127) return 1
        if (stage == patterns.size) return countMerges(text.substring(start, end).toByteArray(Charsets.UTF_8))
        val matcher = patterns[stage].matcher(text).region(start, end)
        var offset = start
        var tokens = 0
        while (matcher.find()) {
            tokens += countSplit(text, offset, matcher.start(), stage + 1)
            tokens += countSplit(text, matcher.start(), matcher.end(), stage + 1)
            offset = matcher.end()
        }
        return tokens + countSplit(text, offset, end, stage + 1)
    }

    /**
     * 按规则排名和相同排名时的文本位置，依次归并相邻的字节 token。
     * @param bytes 一个独立预切分片段的 UTF-8 字节。
     * @return 片段归并后的 token 数。
     */
    private fun countMerges(bytes: ByteArray): Int {
        if (bytes.size <= 1) return bytes.size
        val ids = IntArray(bytes.size) { byteIds[bytes[it].toInt() and 255] }
        val next = IntArray(ids.size) { if (it == ids.lastIndex) NO_SYMBOL else it + 1 }
        val previous = IntArray(ids.size) { it - 1 }
        val queue = MergeQueue()

        /**
         * 将当前位置已存在的归并规则加入最小堆。
         * @param left 可作归并左侧的片段位置。
         */
        fun schedule(left: Int) {
            if (left < 0 || next[left] < 0) return
            val rule = pairs.binarySearch(pairKey(ids[left], ids[next[left]]))
            if (rule >= 0) queue.push(pairKey(ranks[rule], left))
        }

        for (index in 0 until ids.lastIndex) schedule(index)
        var count = ids.size
        while (!queue.empty) {
            val operation = queue.pop()
            val left = operation.toInt()
            val right = next[left]
            if (right < 0) continue
            val rule = pairs.binarySearch(pairKey(ids[left], ids[right]))
            if (rule < 0 || ranks[rule] != (operation ushr 32).toInt()) continue
            val after = next[right]
            ids[left] = products[rule]
            next[left] = after
            next[right] = REMOVED_SYMBOL
            if (after >= 0) previous[after] = left
            count--
            schedule(previous[left])
            schedule(left)
        }
        return count
    }
}

/** 以原始 Long 保存待归并位置的最小堆，避免长输入的逐项装箱。 */
private class MergeQueue {
    private var values = LongArray(16)
    private var size = 0
    val empty: Boolean get() = size == 0

    /**
     * 入堆一项归并规则，较小的排名优先，相同排名优先文本中靠左的一项。
     * @param value 高 32 位为规则排名，低 32 位为左侧位置。
     */
    fun push(value: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        var index = size++
        while (index > 0) {
            val parent = (index - 1) / 2
            if (values[parent] <= value) break
            values[index] = values[parent]
            index = parent
        }
        values[index] = value
    }

    /**
     * 取出最优先的一项归并，调用前堆内至少有一项。
     * @return 编码的排名和左侧位置。
     */
    fun pop(): Long {
        val result = values[0]
        val value = values[--size]
        var index = 0
        while (index < size / 2) {
            var child = index * 2 + 1
            if (child + 1 < size && values[child + 1] < values[child]) child++
            if (value <= values[child]) break
            values[index] = values[child]
            index = child
        }
        values[index] = value
        return result
    }
}

/** 已加入标记的前缀树，以最长可识别的匹配切分普通文本。 */
private class AddedTokenNode {
    private val children = mutableMapOf<Char, AddedTokenNode>()
    private var terminal = false

    /**
     * 登记一项公开词表中的特殊标记。
     * @param token 标记的原始文本。
     */
    fun add(token: String) {
        var current = this
        for (char in token) current = current.children.getOrPut(char, ::AddedTokenNode)
        current.terminal = true
    }

    /**
     * 查找从指定位置开始的最长标记。
     * @param text 被扫描的输入。
     * @param start 待匹配起点。
     * @return 命中标记的末尾位置，没有命中时返回起点。
     */
    fun matchEnd(text: String, start: Int): Int {
        var current = this
        var end = start
        var index = start
        while (index < text.length) {
            current = current.children[text[index]] ?: break
            index++
            if (current.terminal) end = index
        }
        return end
    }
}

/**
 * 将两个非负 Int 合并为一个可按高位和低位排序的键。
 * @param upper 高位值。
 * @param lower 低位值。
 * @return 打包后的 Long 键。
 */
private fun pairKey(upper: Int, lower: Int): Long = (upper.toLong() shl 32) or lower.toLong()

/**
 * 从以 DSB1 为标记的紧凑词表资产读取正则及按词对排列的 BPE 规则。
 * @param source 已打开的词表字节流。
 * @return 可复用于纯文本请求的编码器。
 */
private fun readTokenizer(source: InputStream): ByteLevelTokenizer {
    val input = DataInputStream(source.buffered())
    check(input.readInt() == TOKENIZER_MAGIC) { "无效的 DeepSeek tokenizer 资产" }
    val byteIds = IntArray(256) { input.readInt() }
    val pairCount = input.readInt()
    check(pairCount == 127_741) { "无效的 DeepSeek tokenizer 规则数" }
    val pairs = LongArray(pairCount)
    val ranks = IntArray(pairCount)
    val products = IntArray(pairCount)
    for (index in pairs.indices) {
        pairs[index] = pairKey(input.readInt(), input.readInt())
        ranks[index] = input.readInt()
        products[index] = input.readInt()
    }
    val patterns = List(input.readInt()) {
        val expression = input.readText().replace("\\s", "[$UNICODE_SPACE]").replace("\\S", "[^$UNICODE_SPACE]")
        Pattern.compile(expression)
    }
    val special = AddedTokenNode()
    repeat(input.readInt()) { special.add(input.readText()) }
    return ByteLevelTokenizer(byteIds, pairs, ranks, products, patterns, special)
}

/**
 * 读取以无符号 16 位字节长度开头的 UTF-8 词表文本。
 * @receiver 词表二进制输入。
 * @return 解码后的文本。
 */
private fun DataInputStream.readText(): String =
    ByteArray(readUnsignedShort()).also(::readFully).toString(Charsets.UTF_8)
