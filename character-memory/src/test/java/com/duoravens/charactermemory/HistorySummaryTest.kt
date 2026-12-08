package com.duoravens.charactermemory

import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.MessageId
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistorySummaryTest {
    /** 验证同一批候选消息接受模型返回的不同完整轮次边界。 */
    @Test
    fun modelChoosesHowFarToSummarize() {
        val boundaries = summaryBoundaries(messages(), keepFromId = 5)
        assertEquals(setOf(2L, 4L), boundaries)
        assertEquals(2L, parseSummary("""{"through":2,"summary":"第一轮"}""", boundaries)?.through)
        assertEquals(4L, parseSummary("""{"through":4,"summary":"前两轮"}""", boundaries)?.through)
    }

    /** 验证跳过、越界、切断轮次和无效正文均不能推进边界。 */
    @Test
    fun invalidDecisionsCannotAdvanceCoverage() {
        val boundaries = summaryBoundaries(messages(), keepFromId = 5)
        val invalid = listOf(
            """{"through":null}""",
            """{"through":1,"summary":"切断轮次"}""",
            """{"through":6,"summary":"包含最后一轮"}""",
            """{"through":"2","summary":"边界类型错误"}""",
            """{"through":2,"summary":"   "}""",
            """{"through":2,"summary":12}""",
            """{"through":2,"summary":"${"长".repeat(2_401)}"}""",
            "格式错误",
        )
        invalid.forEach { assertNull(it, parseSummary(it, boundaries)) }
    }

    /** 验证候选必须存在用户和助手组成的一轮才允许在该处切分。 */
    @Test
    fun orphanReplyIsNotABoundary() {
        assertEquals(setOf(4L), summaryBoundaries(messages().drop(1), keepFromId = 5))
    }

    /** 验证预算内的长消息以完整正文提供给摘要模型。 */
    @Test
    fun sendsCompleteLongCandidateToModel() {
        val text = "甲".repeat(2_200) + "应当保留的中间事实" + "乙".repeat(2_200)
        val original = messages()
        val longMessage = SavedMessage(
            original.first().id,
            MessageContent(Role.USER, requireNotNull(NonBlankText.parse(text)), 1),
        )
        val request = summaryRequest(null, listOf(longMessage) + original.drop(1), setOf(2L, 4L))
        val history = JSONObject(request.messages.last().content).getJSONArray("history")
        assertEquals(text, history.getJSONObject(0).getString("text"))
    }

    /**
     * 构造三轮按 ID 排序的测试对话。
     * @return 用户和助手交替的消息。
     */
    private fun messages(): List<SavedMessage> = (1L..6L).map { id ->
        SavedMessage(
            requireNotNull(MessageId.fromRowId(id)),
            MessageContent(
                if (id % 2 == 1L) Role.USER else Role.ASSISTANT,
                requireNotNull(NonBlankText.parse("消息$id")),
                id,
            ),
        )
    }
}
