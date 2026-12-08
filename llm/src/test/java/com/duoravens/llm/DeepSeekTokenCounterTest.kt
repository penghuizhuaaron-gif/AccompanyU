package com.duoravens.llm

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** 使用公开编码器和 Hugging Face tokenizer 的对照值验证文本输入。 */
class DeepSeekTokenCounterTest {
    private val tokenizer = DeepSeekTokenCounter {
        val path = "src/main/assets/deepseek-tokenizer/flash-1017.bin"
        (File(path).takeIf { it.isFile } ?: File("llm/$path")).inputStream()
    }

    /** 验证系统提示、当前输入和生成标记都计入 token。 */
    @Test
    fun countsDefaultThinkingEnvelope() {
        assertEquals(37, tokenizer.count(listOf(LlmMessage(LlmRole.SYSTEM, "Speak briefly."), LlmMessage(LlmRole.USER, "Hello world!"))))
    }

    /** 验证汉字、数字、组合标点和近期完整轮次都按公开规则分词。 */
    @Test
    fun countsMixedLanguageHistory() {
        val messages = listOf(
            LlmMessage(LlmRole.SYSTEM, "用中文聊天。"),
            LlmMessage(LlmRole.USER, "我下周三要去复诊 📅"),
            LlmMessage(LlmRole.ASSISTANT, "我记住了。"),
            LlmMessage(LlmRole.USER, "那天是 2026-12-09？\n\nCafé\u00a0test\t\n"),
        )
        assertEquals(65, tokenizer.count(messages))
    }

    /** 验证非思考模式的结束标记以及用户文本中的已知特殊标记。 */
    @Test
    fun countsNonThinkingAndSpecialTokens() {
        val messages = listOf(
            LlmMessage(LlmRole.USER, "1234567中文Hello\r\n👩🏻‍💻"),
            LlmMessage(LlmRole.SYSTEM, "Recall."),
            LlmMessage(LlmRole.USER, "<think><｜User｜>あテスト\u2003XYZ"),
        )
        assertEquals(27, tokenizer.count(messages, thinking = false))
    }

    /** 验证相邻用户消息的分隔符、重复归并和 Unicode 空白。 */
    @Test
    fun mergesConsecutiveUserMessagesLikeThePublicFraming() {
        val messages = listOf(
            LlmMessage(LlmRole.USER, "aaaa".repeat(10)),
            LlmMessage(LlmRole.USER, "  repeated  \u00a0\u00a0  whitespace???"),
        )
        assertEquals(44, tokenizer.count(messages))
    }
}
