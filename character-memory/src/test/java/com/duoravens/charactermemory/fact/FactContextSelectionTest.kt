package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.MESSAGE_OVERHEAD
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.MessageId
import com.duoravens.charactermemory.model.RecalledFact
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FactContextSelectionTest {
    /** 验证去重同时兼容来源 ID、全半角与大小写差异。 */
    @Test
    fun repeatsRawMatchesSourceIdsAndNormalizedText() {
        val raw = RawTextIndex(
            listOf(
                saved(1L, Role.USER, "我平时喜欢喝 Ａmericano 美式咖啡。"),
                saved(2L, Role.ASSISTANT, "记住了。"),
            ),
        )
        assertTrue(repeatsRaw(RecalledFact(10L, "不相关正文", setOf(1L), null, false), raw))
        assertTrue(repeatsRaw(RecalledFact(11L, "用户喜欢喝americano美式咖啡", setOf(99L), null, false), raw))
        assertFalse(repeatsRaw(RecalledFact(12L, "用户养了一只猫叫小满", setOf(99L), null, false), raw))
    }

    /** 验证预算紧张时优先保留最近一轮，并为相关事实预留空间。 */
    @Test
    fun selectReplyContextReservesFactSpaceBeforeOlderHistory() {
        val recent = listOf(
            saved(1L, Role.USER, "早先问候".padEnd(600, '啊')),
            saved(2L, Role.ASSISTANT, "早先回答".padEnd(600, '好')),
            saved(3L, Role.USER, "最近一轮问题"),
            saved(4L, Role.ASSISTANT, "最近一轮回答"),
        )
        val fact = StoredFact(5L, "用户的猫叫小满", FactStatus.CURRENT, null, setOf(99L))
        val snapshot = FactContextSnapshot(
            through = 4L,
            pending = emptyList(),
            recent = recent,
            recentLimited = false,
            queryHistory = recent.takeLast(2),
            summary = null,
        )
        val recall = FactRecallResult(
            query = "小满",
            ranks = RankedFacts(listOf(FactRank(5L, 1, 1.0)), emptyList(), listOf(5L)),
            bm25 = true,
            facts = mapOf(5L to fact),
        )

        val context = selectReplyContext(snapshot, softRemaining = 1_000, result = recall, observe = true, maxFacts = 5, factBudget = 400)
        assertEquals(listOf(3L, 4L), context.messages.map { it.id.value })
        assertEquals(listOf(5L), context.facts.map { it.id })
        assertTrue(context.budgetLimited)
        assertEquals("用户的猫叫小满", context.recall?.candidates?.get(5L)?.text)
    }

    /** 验证观察模式区分条数上限、字符预算、原文重复与融合淘汰原因，并附带候选正文。 */
    @Test
    fun selectReplyContextRecordsSpecificOmissionReasonsAndSummaries() {
        val recent = listOf(
            saved(1L, Role.USER, "我最喜欢拿铁咖啡"),
            saved(2L, Role.ASSISTANT, "好的"),
        )
        val facts = mapOf(
            10L to StoredFact(10L, "用户喜欢拿铁咖啡", FactStatus.CURRENT, null, setOf(1L)),
            11L to StoredFact(11L, "用户住在苏州", FactStatus.CURRENT, null, setOf(90L)),
            12L to StoredFact(12L, "用户的猫叫小满".padEnd(120, '猫'), FactStatus.CURRENT, null, setOf(91L)),
            13L to StoredFact(13L, "用户对花生过敏", FactStatus.CURRENT, null, setOf(92L)),
            14L to StoredFact(14L, "用户在 2020 年去过成都", FactStatus.HISTORICAL, "2020年", setOf(93L)),
        )
        val snapshot = FactContextSnapshot(
            through = 2L,
            pending = emptyList(),
            recent = recent,
            recentLimited = false,
            queryHistory = recent,
            summary = null,
        )
        val recall = FactRecallResult(
            query = "2025年",
            ranks = RankedFacts(
                bm25 = listOf(10L, 11L, 12L, 13L, 14L).mapIndexed { i, id -> FactRank(id, i + 1, 5.0 - i) },
                vector = emptyList(),
                ids = listOf(10L, 11L, 12L, 13L),
                droppedReasons = mapOf(14L to "时间范围不匹配"),
            ),
            bm25 = true,
            facts = facts,
        )

        val context = selectReplyContext(snapshot, softRemaining = 1_000, result = recall, observe = true, maxFacts = 1, factBudget = 80, dbReadNanos = 1_500_000L)
        assertEquals(listOf(11L), context.facts.map { it.id })
        assertEquals(1_500_000L, context.dbReadNanos)
        val observation = requireNotNull(context.recall)
        assertEquals("近期原文已包含", observation.omitted[10L])
        assertEquals("超出最大条数上限", observation.omitted[12L])
        assertEquals("超出最大条数上限", observation.omitted[13L])
        assertEquals("时间范围不匹配", observation.omitted[14L])
        assertEquals("用户在 2020 年去过成都", observation.candidates[14L]?.text)
        assertEquals("2020年", observation.candidates[14L]?.time)
        assertTrue(observation.candidates[14L]?.historical == true)

        val budgetLimited = selectReplyContext(snapshot, softRemaining = 1_000, result = recall, observe = true, maxFacts = 5, factBudget = 40)
        assertEquals("超出记忆字符预算", budgetLimited.recall?.omitted?.get(12L))
    }

    /** 验证超长消息拆段不会切裂 Unicode 代理对。 */
    @Test
    fun extractionSectionsPreserveSurrogatePairs() {
        val text = "a".repeat(99) + "😊" + "b".repeat(50)
        val batch = listOf(saved(1L, Role.USER, text))
        val sections = extractionSections(batch, batchChars = 100 + MESSAGE_OVERHEAD)
        assertEquals(2, sections.size)
        assertEquals("a".repeat(99), sections[0].single().content.value)
        assertEquals("😊" + "b".repeat(50), sections[1].single().content.value)
    }

    private fun saved(id: Long, role: Role, text: String): SavedMessage = SavedMessage(
        requireNotNull(MessageId.fromRowId(id)),
        MessageContent(role, requireNotNull(NonBlankText.parse(text)), 0L),
    )
}
