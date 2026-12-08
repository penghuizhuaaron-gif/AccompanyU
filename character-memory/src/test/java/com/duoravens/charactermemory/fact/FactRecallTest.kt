package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.db.FactWrite
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.MessageId
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.text.NonBlankText
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FactRecallTest {
    private data class TestFact(
        val fact: StoredFact,
        val vector: FloatArray? = null,
        val terms: List<String> = factTerms(fact.text),
    )

    private fun testFact(
        id: Long,
        text: String,
        historical: Boolean = false,
        time: String? = null,
        vector: FloatArray? = null,
        terms: List<String> = factTerms(text),
        lineage: Long? = null,
    ) = TestFact(
        StoredFact(id, text, if (historical) FactStatus.HISTORICAL else FactStatus.CURRENT, time, emptySet(), lineage),
        vector,
        terms,
    )

    private fun buildBm25(items: List<TestFact>): Bm25Index =
        Bm25Index.Builder(items.size).apply {
            for (item in items.sortedBy { it.fact.id }) addDocument(item.fact.id, item.terms, item.fact.time)
        }.build()

    private fun buildVectors(items: List<TestFact>): VectorIndex =
        VectorIndex.Builder(items.size).apply {
            for (item in items.sortedBy { it.fact.id }) item.vector?.let { add(item.fact.id, it) }
        }.build()

    private fun shortlistIds(query: FloatArray, items: List<TestFact>, limit: Int): List<Long> {
        val index = buildVectors(items)
        val shortlist = requireNotNull(hammingCandidates(requireNotNull(SearchVector.build(query)), index, limit))
        return List(shortlist.size) { i -> index.blocks[shortlist.blockIndices[i]].ids[shortlist.localIndices[i]] }
    }

    /** 对照用线性 BM25 评分，用于验证倒排索引与全量扫描分数和次序完全等价。 */
    private fun referenceLinearBm25(query: String, items: List<TestFact>): List<FactRank> {
        fun isSingleHan(term: String): Boolean = term.codePointCount(0, term.length) == 1 &&
            Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN

        val queryTerms = lexicalQueryTerms(query).toList()
        if (queryTerms.isEmpty() || items.isEmpty()) return emptyList()
        val queryTermSet = queryTerms.toSet()
        val strongTerms = queryTerms.filterNot(::isSingleHan).toSet().ifEmpty { queryTermSet }
        val frequencies = items.map { item ->
            val terms = if (item.fact.time.isNullOrEmpty()) item.terms else item.terms + factTerms(item.fact.time)
            terms.groupingBy { it }.eachCount()
        }
        val lengths = frequencies.map { it.values.sum() }
        val averageLength = lengths.average().coerceAtLeast(1.0)
        val docFreq = frequencies.asSequence().flatMap { it.keys.asSequence() }
            .filter { it in queryTermSet }.groupingBy { it }.eachCount()
        val weights = DoubleArray(queryTerms.size) { idx ->
            val term = queryTerms[idx]
            val df = docFreq[term] ?: 0
            val idf = ln(1 + (items.size - df + 0.5) / (df + 0.5))
            if (term in strongTerms) idf else idf * 0.15
        }
        return items.mapIndexedNotNull { index, item ->
            val terms = frequencies[index]
            if (strongTerms.none { it in terms }) return@mapIndexedNotNull null
            val lengthFactor = 1.2 * (0.25 + 0.75 * lengths[index] / averageLength)
            var score = 0.0
            for (t in queryTerms.indices) {
                val count = terms[queryTerms[t]] ?: continue
                score += weights[t] * (count * 2.2) / (count + lengthFactor)
            }
            item.fact.id to score
        }.sortedWith(compareByDescending<Pair<Long, Double>> { it.second }.thenBy { it.first })
            .take(12)
            .mapIndexed { index, (id, score) -> FactRank(id, index + 1, score) }
    }

    /** 验证倒排查询保留线性评分的分数、顺序、日期词面和字符权重。 */
    @Test
    fun invertedBm25MatchesLinearScoring() {
        val documents = listOf(
            testFact(4L, "苏州 小满 小满 pets", time = "2026-05"),
            testFact(2L, "苏州 小满 小满 pets", time = "2026-05"),
            testFact(3L, "小雨在苏州，养了一只猫。", time = "2025-09"),
            testFact(1L, "南京杭州", time = "2026-05"),
            testFact(5L, "用户", terms = emptyList()),
        )
        val index = buildBm25(documents)
        for (query in listOf("小满 苏州 苏州 2026", "pets 小雨 2025年9月", "苏", "州小", "用户", "无匹配")) {
            assertEquals(query, referenceLinearBm25(query, documents), index.ranks(query))
        }
    }

    /** 验证已提交的更正和新增能更新召回快照，未变更条目的向量保持就绪。 */
    @Test
    fun committedChangesUpdateExistingCorpusAndPostings() {
        val vector = floatArrayOf(1f, 0f)
        val corrected = StoredFact(1L, "用户的猫叫小满", FactStatus.CURRENT, null, setOf(1L), null)
        val unchanged = StoredFact(2L, "喜欢苏州园林", FactStatus.CURRENT, null, setOf(2L), null)
        val replacement = StoredFact(3L, "用户的猫叫小雨", FactStatus.CURRENT, "2026年5月", setOf(3L), 1L)
        val initialFacts = listOf(corrected, unchanged)
        val bm25 = Bm25Index.buildFromFacts(initialFacts)
        val vectors = VectorIndex.Builder(2).apply {
            add(corrected.id, vector)
            add(unchanged.id, vector)
        }.build()
        val original = RecallCorpus.create(2L, initialFacts.associateBy { it.id }, 2, bm25, vectors)
        val updated = original.withFacts(4L, listOf(
            FactWrite(corrected, corrected.copy(status = FactStatus.CORRECTED)),
            FactWrite(null, replacement),
        ))

        assertEquals(2, updated.searchableCount)
        assertEquals(FactStatus.CORRECTED, updated.facts.getValue(1L).status)
        assertEquals(listOf(3L), updated.bm25.ranks("小雨").map { it.id })
        assertTrue(updated.bm25.ranks("小满").isEmpty())
        assertEquals(listOf(1L), original.bm25.ranks("小满").map { it.id })
        assertTrue(updated.vectors.contains(2L))
        assertTrue(!updated.vectors.contains(1L))
        assertTrue(!updated.vectors.contains(3L))
        assertEquals(1, updated.vectorCount)
        assertEquals(4L, updated.through)
        assertSame(updated.bm25, updated.withFacts(6L, emptyList()).bm25)
        assertSame(updated.vectors, updated.withFacts(6L, emptyList()).vectors)
        val merged = updated.withVectors(mapOf(3L to SavedVector(replacement.text, floatArrayOf(0f, 1f))))
        assertEquals(2, merged.vectorCount)
        assertTrue(merged.vectors.contains(3L))
        assertSame(updated.facts, merged.facts)
    }

    /** 验证符号候选可能漏掉最近向量或词面实体，由策略明确选择词面范围。 */
    @Test
    fun shortlistCanMissAnExactEntity() {
        val query = floatArrayOf(0.99f, 0.1f)
        val documents = listOf(
            testFact(1L, "今天喝清茶", vector = floatArrayOf(0.01f, 0.99f)),
            testFact(2L, "猫叫小满", vector = floatArrayOf(0.99f, -0.01f)),
            testFact(3L, "无效向量", vector = floatArrayOf(Float.NaN, 1f)),
        )
        val index = buildBm25(documents)
        val vectorIndex = buildVectors(documents)

        assertEquals(listOf(1L), shortlistIds(query, documents, limit = 1))
        assertEquals(listOf(2L), vectorRanks(requireNotNull(SearchVector.build(query)), vectorIndex).map { it.id })
        assertEquals(listOf(2L), index.ranks("小满").map { it.id })
    }

    /** 验证多组签名的距离、稳定 ID 次序及精排分数。 */
    @Test
    fun hammingCandidatesCoverMoreThanOneWord() {
        val query = FloatArray(65) { 1f }
        val changed = query.copyOf().also { it[64] = -1f }
        val documents = listOf(
            testFact(3L, "距离一", vector = changed),
            testFact(2L, "同分二", vector = query),
            testFact(1L, "同分一", vector = query),
        )
        val searchQuery = requireNotNull(SearchVector.build(query))
        val vectorIndex = buildVectors(documents)
        val shortlist = requireNotNull(hammingCandidates(searchQuery, vectorIndex, limit = 2))
        val ids = List(shortlist.size) { i -> vectorIndex.blocks[shortlist.blockIndices[i]].ids[shortlist.localIndices[i]] }
        assertEquals(listOf(1L, 2L), ids)
        assertEquals(listOf(FactRank(1L, 1, 1.0), FactRank(2L, 2, 1.0)), vectorRanks(searchQuery, vectorIndex, shortlist))
    }

    /** 验证增量追加多块向量后的初筛并列排序、重复去重与压实一致性。 */
    @Test
    fun vectorIndexAppendsCompactsAndShortlistsConsistently() {
        val query = FloatArray(512) { 1f }
        val near = query.copyOf().also { it[0] = -1f }
        val far = FloatArray(512) { -1f }
        var index = VectorIndex.EMPTY
        for (batch in 0 until 9) {
            val base = batch * 2L + 1L
            index = index.withAppended(listOf(base to far, (base + 1L) to near))
        }
        assertEquals(18, index.count)
        assertEquals(1, index.blocks.size)
        index = index.withAppended(listOf(19L to far, 20L to near))
        assertEquals(20, index.count)
        assertEquals(2, index.blocks.size)
        val q = requireNotNull(SearchVector.build(query))
        val shortlist = requireNotNull(hammingCandidates(q, index, limit = 5))
        assertEquals(5, shortlist.size)
        val ranked = vectorRanks(q, index, shortlist)
        assertEquals(listOf(2L, 4L, 6L, 8L, 10L), ranked.map { it.id })
        val trimmed = index.withoutIds(setOf(2L, 4L))
        assertEquals(18, trimmed.count)
        assertTrue(!trimmed.contains(2L))
        assertTrue(trimmed.contains(6L))
    }

    /** 验证双字地名和人名排在只共享零散汉字的记忆前面。 */
    @Test
    fun chineseNamesRankAsTerms() {
        val result = rankFacts(
            "苏州的小满",
            listOf(
                testFact(1L, "用户从小在杭州长大，忙碌时也觉得生活充实。"),
                testFact(2L, "用户在苏州有一只叫小满的猫。"),
            ),
            null,
        )

        assertEquals(listOf(2L), result.bm25.map { it.id })
        assertEquals(2L, result.ids.first())
    }

    /** 验证词面无重叠时语义向量仍可提供相关记忆。 */
    @Test
    fun vectorCanFindParaphraseWithoutLexicalMatch() {
        val result = rankFacts(
            "今晚喝点什么",
            listOf(
                testFact(1L, "咖啡会影响睡眠。", vector = floatArrayOf(0.516f, 0.857f)),
                testFact(2L, "蓝色游泳包。", vector = floatArrayOf(0.271f, 0.963f)),
            ),
            floatArrayOf(1f, 0f),
        )

        assertTrue(result.bm25.isEmpty())
        assertEquals(listOf(1L), result.vector.map { it.id })
        assertEquals(listOf(1L), result.ids)
    }

    /** 验证两路都命中的事实以及正文重复的事实只会入选一次。 */
    @Test
    fun fusionDeduplicatesIdsAndIdenticalFacts() {
        val vector = floatArrayOf(1f, 0f)
        val result = rankFacts(
            "苏州",
            listOf(
                testFact(1L, "用户住在苏州。", vector = vector),
                testFact(2L, "用户住在苏州！", vector = vector),
            ),
            vector,
        )

        assertEquals(2, result.bm25.size)
        assertEquals(2, result.vector.size)
        assertEquals(1, result.ids.size)
    }

    /** 验证正文去重保留改变事实含义的正负号。 */
    @Test
    fun factDeduplicationPreservesSigns() {
        val result = rankFacts(
            "设备工作温度",
            listOf(
                testFact(1L, "设备工作温度上限是 -5℃。"),
                testFact(2L, "设备工作温度上限是 5℃。"),
            ),
            null,
        )

        assertEquals(setOf(1L, 2L), result.ids.toSet())
    }

    /** 验证问当前偏好时当前事实优先，查询过去的情况时历史事实优先。 */
    @Test
    fun rankingFollowsRequestedTime() {
        val documents = listOf(
            testFact(1L, "用户喜欢拿铁咖啡。", historical = false, time = "2026-01"),
            testFact(2L, "用户喜欢美式咖啡。", historical = true, time = "2024-04"),
        )

        assertEquals(1L, rankFacts("喜欢什么咖啡", documents, null).ids.first())
        assertEquals(2L, rankFacts("以前喜欢什么咖啡", documents, null).ids.first())
        assertEquals(2L, rankFacts("2024 年的咖啡偏好", documents, null).ids.first())
    }

    /** 同年发生变化时按具体月份召回同一事实的适用版本。 */
    @Test
    fun picksOneVersionForAnExplicitMonth() {
        val records = listOf(
            testFact(1L, "喜欢美式咖啡", historical = true, time = "2026年5月", lineage = 1L),
            testFact(2L, "喜欢拿铁咖啡", historical = false, time = "2026年11月", lineage = 1L),
        )
        assertEquals(listOf(1L), rankFacts("2026年5月喜欢什么咖啡", records, null).ids)
        assertEquals(listOf(2L), rankFacts("喜欢什么咖啡", records, null).ids)
        assertEquals(setOf(1L, 2L), rankFacts("咖啡偏好怎么变的，前后对比", records, null).ids.toSet())
        assertEquals(setOf(1L, 2L), rankFacts("咖啡偏好\n和以前相比，前后有什么变化？", records, null).ids.toSet())
    }

    /** 验证空查询、无关查询和异常向量不会产生候选。 */
    @Test
    fun invalidOrUnrelatedEvidenceDoesNotProduceHits() {
        val documents = listOf(
            testFact(1L, "用户住在苏州。", vector = floatArrayOf(Float.NaN, 0f)),
            testFact(2L, "用户喜欢喝茶。", vector = floatArrayOf(0f)),
        )

        assertTrue(rankFacts("！！", documents, null).ids.isEmpty())
        assertTrue(rankFacts("太阳系框架", documents, floatArrayOf(1f, 0f)).ids.isEmpty())
    }

    /** 验证融合阶段在诊断模式下为时间、同系版本和正文去重输出精准淘汰原因。 */
    @Test
    fun mergeFactRanksRecordsPreciseDropReasonsWhenObserved() {
        val records = listOf(
            testFact(1L, "喜欢美式咖啡", historical = true, time = "2024年5月", lineage = 1L),
            testFact(2L, "喜欢拿铁咖啡", historical = false, time = "2026年5月", lineage = 1L),
            testFact(3L, "喜欢拿铁咖啡！", historical = false, time = "2026年5月", lineage = 3L),
            testFact(4L, "住在上海", historical = false, time = "2023年1月", lineage = 4L),
        )
        val facts = records.associate { it.fact.id to it.fact }
        val bm25 = listOf(
            FactRank(2L, 1, 5.0),
            FactRank(3L, 2, 4.0),
            FactRank(1L, 3, 3.0),
            FactRank(4L, 4, 2.0),
        )
        val timed = mergeFactRanks("2026年咖啡", facts, bm25, emptyList(), recordDropReasons = true)
        assertEquals(listOf(2L), timed.ids)
        assertEquals("时间范围不匹配", timed.droppedReasons[1L])
        assertEquals("时间范围不匹配", timed.droppedReasons[4L])
        assertEquals("与更高排名事实正文重复", timed.droppedReasons[3L])

        val untimed = mergeFactRanks("喜欢什么咖啡", facts, bm25, emptyList(), recordDropReasons = true)
        assertEquals(listOf(2L), untimed.ids)
        assertEquals("同系事实已有更优版本", untimed.droppedReasons[1L])
        assertEquals("与更高排名事实正文重复", untimed.droppedReasons[3L])
        assertEquals("候选相关性不足", untimed.droppedReasons[4L])
    }

    /** 验证短回应取最近完整轮次提供线索，具体问题直接使用原输入。 */
    @Test
    fun shortRepliesUseTheLastCompleteTurn() {
        val messages = listOf(
            SavedMessage(
                requireNotNull(MessageId.fromRowId(1L)),
                MessageContent(Role.USER, requireNotNull(NonBlankText.parse("我想预约复诊。")), 0L),
            ),
            SavedMessage(
                requireNotNull(MessageId.fromRowId(2L)),
                MessageContent(Role.ASSISTANT, requireNotNull(NonBlankText.parse("下周三方便吗？")), 0L),
            ),
        )

        assertTrue(factQuery("嗯", messages).contains("复诊"))
        assertTrue(factQuery("那个可以吗", messages).contains("下周三"))
        for (query in listOf("嗯，那要带哪张？", "好呀，那要先放啥？", "然后我要去哪儿？", "那本能续吗？", "那我得自己带啥？", "那之前喂啥？")) {
            assertTrue(query, factQuery(query, messages).contains("复诊"))
        }
        assertEquals("那曲市今天冷吗", factQuery("那曲市今天冷吗", messages))
        assertEquals("", factQuery("早上好呀。", messages))
        assertEquals("", factQuery("辛苦啦！", messages))
        assertEquals("早上好，今天也打个招呼。", factQuery("早上好，今天也打个招呼。", messages))
        assertEquals("早安呀，昨晚睡得好吗？", factQuery("早安呀，昨晚睡得好吗？", messages))
        assertEquals("晚安，睡前喝点什么合适？", factQuery("晚安，睡前喝点什么合适？", messages))
        assertEquals("小满今天怎么样", factQuery("小满今天怎么样", messages))
    }

    /** 验证过去时口语选用历史版本，当前查询中的地名保持原意。 */
    @Test
    fun recognizesColloquialHistoryWithoutMatchingPlaceName() {
        val documents = listOf(
            testFact(1L, "用户打算在糕饼铺买桂花糕", historical = true, lineage = 1L),
            testFact(2L, "用户打算在糕饼铺买芝麻饼", lineage = 1L),
        )
        assertEquals(listOf(1L), rankFacts("那会儿在糕饼铺买什么", documents, null).ids)
        assertEquals(listOf(2L), rankFacts("原来县的糕饼铺现在买什么", documents, null).ids)
    }

    /** 验证弱词命中不能抢占强向量，缺少充分证据时没有事实被采纳。 */
    @Test
    fun relevanceGatesWeakMatchesAndPreservesDiagnosticRanks() {
        val facts = listOf(
            testFact(1L, "用户报名之后会捏一颗软胶球。"),
            testFact(2L, "用户担心硬壳罩影响听觉。"),
        ).associate { it.fact.id to it.fact }
        val bm25 = listOf(FactRank(1L, 1, 4.4))
        val weak = listOf(FactRank(2L, 1, 0.47), FactRank(1L, 2, 0.46))
        val empty = mergeFactRanks("怎么给文件报名？", facts, bm25, weak, recordDropReasons = true)
        assertTrue(empty.ids.isEmpty())
        assertEquals(weak, empty.vector)
        assertEquals("候选相关性不足", empty.droppedReasons[1L])
        val relevant = mergeFactRanks("报名后有没有什么能隔开声响？", facts, bm25,
            listOf(FactRank(2L, 1, 0.62), FactRank(1L, 2, 0.48)))
        assertEquals(listOf(2L), relevant.ids)
    }

    /** 验证两路相互印证能够保留普通长句中的单个罕见短实体。 */
    @Test
    fun agreeingRoutesRetainShortEntityInsideLongQuestion() {
        val query = "和洛歆约碰面的话，哪天大家手头没事？"
        val facts = listOf(
            testFact(1L, "用户每周四会见手工班同学洛歆。"),
            testFact(2L, "用户周末帮邻居整理旧杂志。"),
        ).associate { it.fact.id to it.fact }
        val lexical = listOf(FactRank(1L, 1, 8.0), FactRank(2L, 2, 6.0))
        val semantic = listOf(FactRank(1L, 1, 0.502), FactRank(2L, 2, 0.481))
        assertEquals(listOf(1L), mergeFactRanks(query, facts, lexical, semantic).ids)
        val dominantLexical = listOf(FactRank(1L, 1, 11.0), FactRank(2L, 2, 6.0))
        assertEquals(listOf(1L), mergeFactRanks(query, facts, dominantLexical, emptyList()).ids)
    }

    /** 验证虚词组合与同一位置的重叠双字词不会独立证明相关。 */
    @Test
    fun commonAndOverlappingTermsDoNotCreateSeparateEvidence() {
        val recordings = listOf(testFact(1L, "用户想留一点时间感受自己的心情。"))
        assertTrue(buildBm25(recordings).ranks("第一次听到自己的录音。").isEmpty())
        val documents = listOf(testFact(1L, "用户用交通卡进出车站。"))
        val result = rankFacts("新闻里介绍交通卡的密码协议，有什么原理？", documents, null)
        assertEquals(listOf(1L), result.bm25.map { it.id })
        assertTrue(result.ids.isEmpty())
    }

    /** 验证语义证据的录取门槛与用户是否使用第一人称无关。 */
    @Test
    fun phrasingDoesNotChangeVectorEvidenceThreshold() {
        val documents = listOf(testFact(1L, "喝燕麦奶更适合用户。"), testFact(2L, "用户傍晚会散步。"))
        val facts = documents.associate { it.fact.id to it.fact }
        val weak = listOf(FactRank(1L, 1, 0.478), FactRank(2L, 2, 0.472))
        val clear = listOf(FactRank(1L, 1, 0.502), FactRank(2L, 2, 0.462))
        assertTrue(mergeFactRanks("我该换成哪一杯？", facts, emptyList(), weak).ids.isEmpty())
        assertEquals(listOf(1L), mergeFactRanks("哪杯喝完肚子比较舒服？", facts, emptyList(), clear).ids)
    }

    /** 验证向量支路不可用时，常规问句中的精确短实体仍独立召回。 */
    @Test
    fun exactEntityQuestionWorksWithOnlyBm25() {
        val documents = listOf(testFact(1L, "用户领养了小满。"), testFact(2L, "用户最近搬到了临江。"))
        assertEquals(listOf(1L), rankFacts("小满叫什么？", documents, null).ids)
        assertEquals(listOf(1L), rankFacts("小满今天怎么样？", documents, null).ids)
        assertEquals(listOf(1L), rankFacts("小满是谁？" + "好".repeat(600), documents, null).ids)
    }

    /** 验证不符合查询日期的向量高分项不参与剩余候选的分差判定。 */
    @Test
    fun incompatibleDatesDoNotSuppressAnEligibleVectorMatch() {
        val documents = listOf(
            testFact(1L, "用户下班后去上课。", time = "2024年4月"),
            testFact(2L, "用户下班后去游泳。", time = "2023年4月"),
        )
        val scores = listOf(FactRank(1L, 1, 0.79), FactRank(2L, 2, 0.68))
        val result = mergeFactRanks("2023 年那阵下班后都做什么？", documents.associate { it.fact.id to it.fact },
            emptyList(), scores, recordDropReasons = true)
        assertEquals(listOf(2L), result.ids)
        assertEquals(scores, result.vector)
        assertEquals("时间范围不匹配", result.droppedReasons[1L])
    }

    /**
     * 执行生产环境使用的两路评分和融合。
     * @param query 本轮查询。
     * @param documents 当前角色可检索的事实。
     * @param vector 查询向量，暂不可用时为 null。
     * @return 带独立排名和融合顺序的结果。
     */
    private fun rankFacts(query: String, documents: List<TestFact>, vector: FloatArray?): RankedFacts {
        val bm25 = buildBm25(documents).ranks(query)
        val vec = vector?.let(SearchVector::build)?.let { vectorRanks(it, buildVectors(documents)) }.orEmpty()
        return mergeFactRanks(query, documents.associate { it.fact.id to it.fact }, bm25, vec)
    }
}
