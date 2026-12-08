package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.MessageId
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 覆盖事实请求、证据校验及事实演变。 */
class FactExtractionTest {
    private val history = listOf(
        message(11, Role.USER, "我以前喝美式，现在改喝拿铁了。"),
        message(12, Role.ASSISTANT, "好的，下次记得推荐拿铁。"),
    )
    private val old = StoredFact(7, "用户喝美式", FactStatus.CURRENT, null, setOf(3))

    /** 验证提取输入保留说话方、原文和原始时间。 */
    @Test
    fun sendsVerifiableEvidenceAndRelatedFactIds() {
        val input = JSONObject(factExtractionRequest(history, listOf(old)).messages.last().content)
        val first = input.getJSONArray("history").getJSONObject(0)
        assertEquals(11L, first.getLong("id"))
        assertEquals("USER", first.getString("role"))
        assertEquals("我以前喝美式，现在改喝拿铁了。", first.getString("text"))
        assertEquals(1_767_225_600_000L, first.getLong("created_at_ms"))
        assertEquals(7L, input.getJSONArray("related").getJSONObject(0).getLong("id"))
    }

    /** 验证无来源、引文不符和未提供的旧事实不能通过校验。 */
    @Test
    fun rejectsUnverifiedSourcesAndTargets() {
        val valid = change("EVOLVE", 7, 11, "现在改喝拿铁")
        assertEquals(FactChangeKind.EVOLVE, parseFactChanges(valid, history, listOf(old))?.single()?.kind)
        assertNull(parseFactChanges(change("EVOLVE", 9, 11, "现在改喝拿铁"), history, listOf(old)))
        assertNull(parseFactChanges(change("EVOLVE", 7, 10, "现在改喝拿铁"), history, listOf(old)))
        assertNull(parseFactChanges(change("EVOLVE", 7, 11, "改喝美式"), history, listOf(old)))
        assertNull(parseFactChanges(change("ADD", 7, 11, "现在改喝拿铁"), history, listOf(old)))
        assertNull(parseFactChanges("""{"changes":[{"kind":"ADD","text":"用户喝拿铁","evidence":[]}]}""", history, listOf(old)))
    }

    /** 验证成功的空批与无效结果可区分。 */
    @Test
    fun distinguishesEmptyBatchesFromBadResponses() {
        assertEquals(emptyList<FactChange>(), parseFactChanges("""{"changes":[]}""", history, emptyList()))
        assertNull(parseFactChanges("""{"changes":[]} extra""", history, emptyList()))
        assertNull(parseFactChanges("""{"changes":null}""", history, emptyList()))
    }

    /** 验证明确纠正和自然变化给原事实赋予不同状态。 */
    @Test
    fun separatesCorrectionsFromHistoricalVersions() {
        val evolved = requireNotNull(parseFactChanges(change("EVOLVE", 7, 11, "现在改喝拿铁"), history, listOf(old)))
        val correction = listOf(message(11, Role.USER, "我上次说错了，我喝拿铁。"))
        val corrected = requireNotNull(parseFactChanges(change("CORRECT", 7, 11, "说错了，我喝拿铁"), correction, listOf(old)))
        assertEquals(listOf(FactStatus.HISTORICAL, FactStatus.CURRENT), applyFactChanges(listOf(old), evolved).map { it.status })
        assertEquals(listOf(FactStatus.CORRECTED, FactStatus.CURRENT), applyFactChanges(listOf(old), corrected).map { it.status })
        assertEquals(setOf(11L), applyFactChanges(listOf(old), evolved).last().sources)
        assertEquals(listOf(7L, 7L), applyFactChanges(listOf(old), evolved).map { it.lineage })
    }

    /** 不用与引文不符的纠错关系覆盖已提交的事实。 */
    @Test
    fun keepsOldFactWhenCorrectionIsUnclear() {
        val ambiguous = requireNotNull(parseFactChanges(change("CORRECT", 7, 11, "现在改喝拿铁"), history, listOf(old)))
        assertEquals(FactChangeKind.ADD, ambiguous.single().kind)
        assertEquals(FactStatus.CURRENT, applyFactChanges(listOf(old), ambiguous).first().status)
        val unrelated = listOf(message(11, Role.USER, "今天下雨。"))
        assertNull(parseFactChanges(change("CORRECT", 7, 11, "今天下雨"), unrelated, listOf(old)))
    }

    /** 验证重复提及沿用事实标识，疑似冲突在缺少更正关系时仍被保留。 */
    @Test
    fun mergesDuplicatesAndKeepsAmbiguousFacts() {
        val mentioned = FactChange("用户喝美式", null, listOf(FactEvidence(11, "喝美式")))
        val ambiguous = FactChange("用户喝拿铁", null, listOf(FactEvidence(12, "推荐拿铁")))
        assertEquals(
            listOf(old.copy(sources = setOf(3L, 11L)), StoredFact(8, "用户喝拿铁", FactStatus.CURRENT, null, setOf(12L))),
            applyFactChanges(listOf(old), listOf(mentioned, ambiguous)),
        )
    }

    /**
     * 创建用于验证提取协议的已保存消息。
     * @param id 来源 ID。
     * @param role 说话方。
     * @param text 正文。
     * @return 包含固定记录时间的原始消息。
     */
    private fun message(id: Long, role: Role, text: String): SavedMessage = SavedMessage(
        requireNotNull(MessageId.fromRowId(id)),
        MessageContent(role, requireNotNull(NonBlankText.parse(text)), 1_767_225_600_000L),
    )

    /**
     * 创建带一条证据的变更响应。
     * @param kind 提取模型指定的关联类型。
     * @param target 关联的事实 ID。
     * @param source 引用的消息 ID。
     * @param quote 应逐字出现在消息内的短引文。
     * @return 供解析的 JSON 正文。
     */
    private fun change(kind: String, target: Long, source: Long, quote: String): String =
        """{"changes":[{"kind":"$kind","target_id":$target,"text":"用户喝拿铁","time":null,"evidence":[{"message_id":$source,"quote":"$quote"}]}]}"""
}
