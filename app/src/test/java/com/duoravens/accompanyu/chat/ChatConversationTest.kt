package com.duoravens.accompanyu.chat

import com.duoravens.text.NonBlankText
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatConversationTest {
    /** 验证发送失败时保留发送期间录入的新草稿。 */
    @Test
    fun failedSendPreservesNewDraft() {
        val sent = requireNotNull(NonBlankText.parse("刚发送的消息"))
        val conversation = ChatConversation(draft = "新草稿", turn = ChatConversation.Turn.Sending(sent))

        val completed = conversation.complete(SendResult.Failed("发送失败"))

        assertEquals("新草稿", completed.draft)
        assertEquals(ChatConversation.Turn.Failed("发送失败"), completed.turn)
    }

    /** 验证发送失败且输入框为空白时恢复本轮正文。 */
    @Test
    fun failedSendRestoresTextWhenDraftIsBlank() {
        val sent = requireNotNull(NonBlankText.parse("刚发送的消息"))
        val conversation = ChatConversation(draft = " \t", turn = ChatConversation.Turn.Sending(sent))

        val completed = conversation.complete(SendResult.Failed("发送失败"))

        assertEquals("刚发送的消息", completed.draft)
    }
}
