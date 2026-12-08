package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import java.text.Normalizer
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import kotlin.math.ln

/** 两路候选、按规则合并后的事实 ID 及可选的融合淘汰原因。 */
internal data class RankedFacts(
    val bm25: List<FactRank>,
    val vector: List<FactRank>,
    val ids: List<Long>,
    val droppedReasons: Map<Long, String> = emptyMap(),
)

internal const val ROUTE_LIMIT = 12
internal val WHITESPACE = Regex("\\s+")
private val TERM_SEGMENTS = Regex("""\p{IsHan}+|[\p{L}\p{N}&&[^\p{IsHan}]]+""")
private val DATE = Regex("""(?<!\d)((?:19|20)\d{2})(?!\d)(?:\s*(?:年|[-/])\s*(\d{1,2})(?!\d)(?:\s*(?:月|[-/])\s*(\d{1,2})(?!\d))?)?""")
private val HISTORY_CUES = Regex("以前|曾经|当时|从前|过去|之前|原先|小时候|那年|上次|上一回|那会儿|那时候|当初|早先|原来(?:的|住|在|用|是|喜欢)")
private val CURRENT_CUES = Regex("现在|目前|如今|现阶段")
private val CHANGE_QUERY = Regex("怎么变|如何变|哪些变化|前后|对比|从.*到|以前.*现在|现在.*以前")
private val CONTEXT_CUES = Regex("^(?:[这那][个件样些次天本张份条位只支杯种段款部首]|[这那](?:我|要|之前|后来|还有|接着|先|得|能|再|怎么|之后)|然后|接下来|[它他她](?!们)|上次那个)")
private val ACKNOWLEDGEMENTS = setOf("嗯", "啊", "哦", "好", "好的", "好呀", "好吧", "行", "可以", "对", "是的", "ok")
private val LEADING_CLAUSE = Regex("""^([\p{L}]+)[\s,。!?、…;:]+""")
private val SOCIAL_WORDS = setOf(
    "嗨", "嘿", "哈喽", "你好", "您好", "早安", "早上好", "上午好", "下午好", "晚上好", "晚安", "再见", "拜拜",
    "谢谢", "谢谢你", "谢谢您", "谢", "多谢", "感谢", "感谢你", "辛苦", "辛苦了", "hi", "hello", "thanks", "bye",
)
private const val LEXICAL_LEAD_RATIO = 1.5
private const val STRONG_VECTOR_SCORE = 0.46
private const val VECTOR_SCORE_MARGIN = 0.035
private val ENTITY_QUESTION = Regex(
    """^(?:你(?:还)?记得|你(?:知道|认识)|关于)?([\p{L}\p{N}]{2,6}?)(?:(?:今天|最近)?(?:怎么样|咋样|怎么了)|""" +
        """叫(?:什么|啥)(?:名字)?|是谁|在哪里|在哪儿|在哪|住哪儿|去哪了|吗|呢)(?:呀|呢|吗)?$""",
)
private val GENERIC_TERMS = setOf(
    "的", "了", "我", "你", "他", "她", "它", "在", "是", "吗", "呢", "呀", "嗯", "哦", "好",
    "用户", "助手", "什么", "怎么", "怎样", "哪里", "可以", "一下", "这个", "那个", "以前", "现在",
    "我们", "你们", "平时", "是否", "如何", "请问", "时候", "看看", "帮我",
    "今天", "刚才", "刚刚", "之后", "一次", "有点", "东西", "碰到", "后来", "一般", "自己",
    "the", "an", "a", "of", "it", "you", "to", "i", "is", "and", "what", "how",
)
private const val FUNCTION_CHARACTERS = "的了是我你在"

/**
 * 将汉字切为单字和相邻双字，将其他字母和数字按连续词切分。
 * @param text 待索引或查询的文本。
 * @return 正规化后的词项，保留出现次数。词项可用空格分隔存储。
 */
internal fun factTerms(text: String): List<String> = buildList {
    TERM_SEGMENTS.findAll(normalizeText(text)).forEach { match ->
        val term = match.value
        if (!isHan(term.codePointAt(0))) {
            add(term)
            return@forEach
        }
        val characters = term.codePoints().toArray()
        characters.indices.forEach { index ->
            add(String(characters, index, 1))
            if (index < characters.lastIndex) add(String(characters, index, 2))
        }
    }
}

/**
 * 从索引词项中保留可参与词面检索的查询词，跳过跨核心虚词的伪双字词。
 * @param text 检索文本。
 * @return 可查询现有倒排索引的不同词项。
 */
internal fun lexicalQueryTerms(text: String): Set<String> = factTerms(text).filterTo(linkedSetOf()) { term ->
    term !in GENERIC_TERMS && !(term.any { it in FUNCTION_CHARACTERS } &&
        term.codePointCount(0, term.length) == 2 && isHan(term.codePointAt(0)) && isHan(term.codePointBefore(term.length)))
}

/**
 * 为短回应和指代补入最近一轮原文，其他查询沿用本轮输入。
 * @param input 本轮输入。
 * @param recent 按时间排序的近期原文。
 * @return 长度受限的设备端查询；无可用语义线索时可以为空。
 */
internal fun factQuery(input: String, recent: List<SavedMessage>): String {
    val current = takeCodePoints(input.trim(), 512)
    val surface = surfaceForm(current)
    if (surface.length <= 6 && surface.trimEnd('呀', '啊', '啦', '哦', '喔') in SOCIAL_WORDS) return ""
    val acknowledgement = surface in ACKNOWLEDGEMENTS
    val normalized = normalizeText(current)
    val prefix = LEADING_CLAUSE.find(normalized)?.takeIf { it.groupValues[1] in ACKNOWLEDGEMENTS }
    val followUp = if (prefix == null) surface else surfaceForm(normalized.substring(prefix.range.last + 1))
    val needsContext = surface.isEmpty() || acknowledgement ||
        followUp.length <= 24 && CONTEXT_CUES.containsMatchIn(followUp)
    if (!needsContext) return current

    val lastTurn = recent.zipWithNext().lastOrNull { (user, assistant) ->
        user.role == Role.USER && assistant.role == Role.ASSISTANT
    } ?: return current.takeIf { surface.isNotEmpty() && !acknowledgement }.orEmpty()
    return listOf(
        takeCodePoints(current, 128),
        takeCodePoints(lastTurn.first.content.value, 224),
        takeCodePoints(lastTurn.second.content.value, 160),
    ).filter(String::isNotEmpty).joinToString("\n")
}

/** 一份会话快照的紧凑槽位倒排词项及 BM25 文档统计。 */
internal class Bm25Index private constructor(
    private val postings: Map<String, PostingList>,
    private val docIds: LongArray,
    private val docLengths: IntArray,
    private val idToSlot: Map<Long, Int>,
    private val activeCount: Int,
    private val totalLength: Long,
) {
    /** 按紧凑文档槽位升序排列的倒排项（8 字节/项）。 */
    private class PostingList(val slots: IntArray, val counts: IntArray) {
        /**
         * 将当前词项的槽位变更与已排序的倒排项合并。
         * @param changes 按槽位指定新词频；词频为 0 时删除该槽位。
         * @return 合并后的倒排列表。
         */
        fun withChanges(changes: Map<Int, Int>): PostingList {
            val result = PostingBuilder(maxOf(4, slots.size + changes.size))
            var existing = 0
            for ((slot, count) in changes.entries.sortedBy { it.key }) {
                while (existing < slots.size && slots[existing] < slot) {
                    result.append(slots[existing], counts[existing])
                    existing++
                }
                if (existing < slots.size && slots[existing] == slot) existing++
                if (count > 0) result.append(slot, count)
            }
            while (existing < slots.size) {
                result.append(slots[existing], counts[existing])
                existing++
            }
            return result.build()
        }
    }

    /** 构建倒排项时使用的原始类型缓冲，按单调槽位就地累加同文档词频。 */
    private class PostingBuilder(initialCapacity: Int = 4) {
        private var slots = IntArray(initialCapacity.coerceAtLeast(4))
        private var counts = IntArray(initialCapacity.coerceAtLeast(4))
        private var size = 0

        /**
         * 为当前按升序处理的文档槽位记录一次词项出现。
         * @param slot 文档槽位（不小于上次写入的槽位）。
         */
        fun addOccurrence(slot: Int) {
            if (size > 0 && slots[size - 1] == slot) {
                counts[size - 1]++
                return
            }
            append(slot, 1)
        }

        /**
         * 追加一条槽位大于上一项的文档记录。
         * @param slot 文档槽位。
         * @param count 词项在该文档中的出现次数。
         */
        fun append(slot: Int, count: Int) {
            if (size == slots.size) {
                val next = size * 2
                slots = slots.copyOf(next)
                counts = counts.copyOf(next)
            }
            slots[size] = slot
            counts[size] = count
            size++
        }

        /** 生成仅包含有效记录的倒排列表。 */
        fun build(): PostingList = PostingList(
            if (size == slots.size) slots else slots.copyOf(size),
            if (size == counts.size) counts else counts.copyOf(size),
        )
    }

    /** 流式构建倒排索引，直接扫描原始词项文本并就地累计词频，避免每行临时 Map/List。 */
    class Builder(initialCapacity: Int = 64) {
        private val builders = HashMap<String, PostingBuilder>(initialCapacity * 4)
        private var docIds = LongArray(initialCapacity.coerceAtLeast(16))
        private var docLengths = IntArray(initialCapacity.coerceAtLeast(16))
        private val idToSlot = HashMap<Long, Int>(initialCapacity * 2)
        private var size = 0
        private var totalLength = 0L

        /**
         * 直接解析库中空格分隔的词项文本并写入索引，零中间切分列表。
         * @param id 事实 ID。
         * @param storedTerms 持久化在表中的空格分隔词项。
         * @param time 可选的事实时间文本。
         */
        fun addDocument(id: Long, storedTerms: String, time: String?) {
            val slot = allocateSlot(id)
            var termCount = 0
            var index = 0
            val length = storedTerms.length
            while (index < length) {
                while (index < length && storedTerms[index] == ' ') index++
                if (index >= length) break
                val start = index
                while (index < length && storedTerms[index] != ' ') index++
                val term = storedTerms.substring(start, index)
                builders.getOrPut(term) { PostingBuilder() }.addOccurrence(slot)
                termCount++
            }
            if (!time.isNullOrEmpty()) {
                for (term in factTerms(time)) {
                    builders.getOrPut(term) { PostingBuilder() }.addOccurrence(slot)
                    termCount++
                }
            }
            docLengths[slot] = termCount
            totalLength += termCount
        }

        /**
         * 使用已切分的词项列表写入一条文档。
         * @param id 事实 ID。
         * @param terms 正文词项。
         * @param time 可选的事实时间文本。
         */
        fun addDocument(id: Long, terms: List<String>, time: String?) {
            val slot = allocateSlot(id)
            var termCount = 0
            for (term in terms) {
                builders.getOrPut(term) { PostingBuilder() }.addOccurrence(slot)
                termCount++
            }
            if (!time.isNullOrEmpty()) {
                for (term in factTerms(time)) {
                    builders.getOrPut(term) { PostingBuilder() }.addOccurrence(slot)
                    termCount++
                }
            }
            docLengths[slot] = termCount
            totalLength += termCount
        }

        /** 生成不可变的紧凑倒排索引快照。 */
        fun build(): Bm25Index {
            val finalPostings = HashMap<String, PostingList>(builders.size * 2)
            for ((term, builder) in builders) finalPostings[term] = builder.build()
            val finalIds = if (size == docIds.size) docIds else docIds.copyOf(size)
            val finalLengths = if (size == docLengths.size) docLengths else docLengths.copyOf(size)
            return Bm25Index(finalPostings, finalIds, finalLengths, idToSlot, size, totalLength)
        }

        /** 分配递增文档槽位并在需要时成倍扩容。 */
        private fun allocateSlot(id: Long): Int {
            if (size == docIds.size) {
                val next = size * 2
                docIds = docIds.copyOf(next)
                docLengths = docLengths.copyOf(next)
            }
            val slot = size++
            docIds[slot] = id
            idToSlot[id] = slot
            return slot
        }
    }

    /**
     * 按旧新事实对照增量更新倒排索引，仅重建可检索状态或词项发生变化的条目。
     * @param changes 每个元素为（旧事实，新事实）对照对。
     * @param termsFor 提供新事实正文词项的函数，缺省时按正文即时切词。
     * @return 更新后的倒排索引。
     */
    fun withFactDiff(
        changes: Iterable<Pair<StoredFact?, StoredFact>>,
        termsFor: (StoredFact) -> List<String> = { factTerms(it.text) },
    ): Bm25Index {
        val removed = mutableListOf<StoredFact>()
        val added = mutableListOf<Pair<StoredFact, List<String>>>()
        for ((old, fact) in changes) {
            if (old == fact) continue
            val wasSearchable = old != null && old.status != FactStatus.CORRECTED
            val nowSearchable = fact.status != FactStatus.CORRECTED
            if (wasSearchable != nowSearchable || (wasSearchable && (old.text != fact.text || old.time != fact.time))) {
                if (wasSearchable) removed.add(old)
                if (nowSearchable) added.add(fact to termsFor(fact))
            }
        }
        return withDocuments(removed, added)
    }

    /**
     * 用同一事实事务中的变化生成索引快照，复用未修改的倒排列表。
     * @param removed 需要删除的旧事实。
     * @param added 需要加入的新事实及其正文词项。
     * @return 更新后的倒排索引和全库统计。
     */
    fun withDocuments(removed: Collection<StoredFact>, added: Collection<Pair<StoredFact, List<String>>>): Bm25Index {
        if (removed.isEmpty() && added.isEmpty()) return this
        val changed = HashMap<String, HashMap<Int, Int>>()
        val updatedIds = docIds.copyOf(docIds.size + added.size)
        val updatedLengths = docLengths.copyOf(docLengths.size + added.size)
        val updatedIdToSlot = HashMap(idToSlot)
        var updatedActive = activeCount
        var updatedTotal = totalLength
        for (fact in removed) {
            val slot = updatedIdToSlot.remove(fact.id) ?: continue
            updatedTotal -= updatedLengths[slot]
            updatedActive--
            updatedIds[slot] = -1L
            updatedLengths[slot] = 0
            val terms = if (fact.time.isNullOrEmpty()) factTerms(fact.text) else factTerms(fact.text) + factTerms(fact.time)
            for (term in terms.toSet()) {
                changed.getOrPut(term) { HashMap() }[slot] = 0
            }
        }
        var nextSlot = docIds.size
        for ((fact, bodyTerms) in added) {
            val slot = nextSlot++
            val allTerms = if (fact.time.isNullOrEmpty()) bodyTerms else bodyTerms + factTerms(fact.time)
            updatedIds[slot] = fact.id
            updatedLengths[slot] = allTerms.size
            updatedIdToSlot[fact.id] = slot
            updatedActive++
            updatedTotal += allTerms.size
            for ((term, count) in allTerms.groupingBy { it }.eachCount()) {
                changed.getOrPut(term) { HashMap() }[slot] = count
            }
        }
        val updatedPostings = HashMap(postings)
        for ((term, entries) in changed) {
            val previous = postings[term] ?: PostingList(IntArray(0), IntArray(0))
            val updated = previous.withChanges(entries)
            if (updated.slots.isEmpty()) updatedPostings.remove(term) else updatedPostings[term] = updated
        }
        return Bm25Index(updatedPostings, updatedIds, updatedLengths, updatedIdToSlot, updatedActive, updatedTotal)
    }

    /**
     * 仅访问与查询词项相交的倒排列表，在原始数组上零对象分配地计算精确 BM25 评分。
     * @param query 本次设备端查询。
     * @return 按原始分数降序和稳定 ID 升序排列的有限候选。
     */
    fun ranks(query: String): List<FactRank> {
        val terms = lexicalQueryTerms(query).toList()
        if (terms.isEmpty() || activeCount == 0) return emptyList()
        val isStrong = BooleanArray(terms.size) { !isSingleHan(terms[it]) }
        var hasStrong = false
        for (flag in isStrong) {
            if (flag) {
                hasStrong = true
                break
            }
        }
        if (!hasStrong) isStrong.fill(true)

        val termPostings = Array(terms.size) { postings[terms[it]] }
        var upperHits = 0
        for (t in terms.indices) {
            if (isStrong[t]) upperHits += termPostings[t]?.slots?.size ?: 0
        }
        if (upperHits == 0) return emptyList()

        val slotCapacity = docIds.size
        val strongMask = BooleanArray(slotCapacity)
        val hitSlots = IntArray(minOf(slotCapacity, upperHits))
        var hitCount = 0
        for (t in terms.indices) {
            if (!isStrong[t]) continue
            val entries = termPostings[t] ?: continue
            val slots = entries.slots
            for (i in slots.indices) {
                if ((i and 1023) == 0 && Thread.currentThread().isInterrupted) return emptyList()
                val slot = slots[i]
                if (!strongMask[slot]) {
                    strongMask[slot] = true
                    hitSlots[hitCount++] = slot
                }
            }
        }
        if (hitCount == 0) return emptyList()

        val averageLength = (totalLength.toDouble() / activeCount).coerceAtLeast(1.0)
        val lengthFactors = DoubleArray(slotCapacity)
        for (i in 0 until hitCount) {
            val slot = hitSlots[i]
            lengthFactors[slot] = bm25LengthFactor(docLengths[slot], averageLength)
        }
        val scores = DoubleArray(slotCapacity)
        for (t in terms.indices) {
            val entries = termPostings[t] ?: continue
            val weight = bm25Weight(activeCount, entries.slots.size, isStrong[t])
            val slots = entries.slots
            val counts = entries.counts
            for (i in slots.indices) {
                if ((i and 1023) == 0 && Thread.currentThread().isInterrupted) return emptyList()
                val slot = slots[i]
                if (strongMask[slot]) {
                    scores[slot] += bm25TermScore(weight, counts[i], lengthFactors[slot])
                }
            }
        }

        val topIds = LongArray(ROUTE_LIMIT)
        val topScores = DoubleArray(ROUTE_LIMIT)
        var topSize = 0
        for (i in 0 until hitCount) {
            if ((i and 1023) == 0 && Thread.currentThread().isInterrupted) return emptyList()
            val slot = hitSlots[i]
            topSize = insertTopRank(topIds, topScores, topSize, docIds[slot], scores[slot])
        }
        return List(topSize) { rank -> FactRank(topIds[rank], rank + 1, topScores[rank]) }
    }

    companion object {
        val EMPTY = Bm25Index(emptyMap(), LongArray(0), IntArray(0), emptyMap(), 0, 0L)

        /**
         * 为事实列表构建倒排索引（提取阶段兜底复用）。
         * @param facts 全部可召回事实。
         * @return 包含全库词项及文档统计的索引。
         */
        fun buildFromFacts(facts: Collection<StoredFact>): Bm25Index {
            val builder = Builder(facts.size)
            for (fact in facts.sortedBy { it.id }) {
                if (fact.status != FactStatus.CORRECTED) {
                    builder.addDocument(fact.id, factTerms(fact.text), fact.time)
                }
            }
            return builder.build()
        }
    }
}

/**
 * 计算查询词项的逆文档频率及其关键词权重。
 * @param documents 全库可召回文档数。
 * @param frequency 包含词项的文档数。
 * @param strong 词项是否足以构成词面命中。
 * @return 加权后的逆文档频率。
 */
private fun bm25Weight(documents: Int, frequency: Int, strong: Boolean): Double {
    val inverseFrequency = ln(1 + (documents - frequency + 0.5) / (frequency + 0.5))
    return if (strong) inverseFrequency else inverseFrequency * 0.15
}

/**
 * 计算当前文档的词频饱和和长度归一项。
 * @param length 文档词项数。
 * @param averageLength 全库平均文档词项数。
 * @return 评分公式中的长度归一项。
 */
private fun bm25LengthFactor(length: Int, averageLength: Double): Double =
    1.2 * (0.25 + 0.75 * length / averageLength)

/**
 * 计算单个词项对 BM25 总分的贡献。
 * @param weight 查询词项权重。
 * @param count 词项在文档内的出现次数。
 * @param lengthFactor 文档长度归一项。
 * @return 此词项的分值。
 */
private fun bm25TermScore(weight: Double, count: Int, lengthFactor: Double): Double =
    weight * (count * 2.2) / (count + lengthFactor)

/**
 * 融合候选名次，按查询所指时间筛选并优先采用适用的事实。
 * @param query 本次设备端查询。
 * @param facts 按事实 ID 索引的已提交事实表。
 * @param bm25 BM25 实际返回的候选。
 * @param vector 向量检索实际返回的候选。
 * @param recordDropReasons 是否为调试诊断记录每条未入选候选的具体淘汰原因。
 * @param input 本轮用户原输入，用于明示意图和日期裁决。
 * @return 保留原始排名的合并结果；同一 ID 或相同正文仅入选一次。
 */
internal fun mergeFactRanks(
    query: String,
    facts: Map<Long, StoredFact>,
    bm25: List<FactRank>,
    vector: List<FactRank>,
    recordDropReasons: Boolean = false,
    input: String = query,
): RankedFacts {
    val current = takeCodePoints(input.trim(), 512)
    val asksCurrent = CURRENT_CUES.containsMatchIn(current)
    val requestedTime = timeRange(current) ?: if (asksCurrent) null else timeRange(query)
    val historical = !asksCurrent && HISTORY_CUES.containsMatchIn(query)
    val compareVersions = CHANGE_QUERY.containsMatchIn(current)
    val requestsVersion = asksCurrent || historical || requestedTime != null || compareVersions
    val dropped = if (recordDropReasons) mutableMapOf<Long, String>() else null
    val lexicalRanks = bm25.associateBy { it.id }
    val vectorRanks = vector.associateBy { it.id }
    val queryTerms = lexicalQueryTerms(query).filterNotTo(hashSetOf(), ::isSingleHan)
    val normalizedQuery = normalizeText(query)
    val currentSurface = surfaceForm(current)
    val questionEnd = current.indexOfFirst { it == '?' || it == '？' }
    val entityQuestion = if (questionEnd >= 0) surfaceForm(current.substring(0, questionEnd)) else currentSurface
    val exactEntity = (ENTITY_QUESTION.matchEntire(entityQuestion)?.groupValues?.get(1)
        ?: currentSurface.takeIf { it.length in 2..6 })?.takeUnless { it in GENERIC_TERMS }
    val dateMatched = hashSetOf<Long>()
    val eligibleFacts = (lexicalRanks.keys + vectorRanks.keys).mapNotNull { id ->
        val fact = facts[id]?.takeIf { it.status != FactStatus.CORRECTED } ?: return@mapNotNull null
        val documentedTime = if (requestedTime != null) timeRange(fact.time.orEmpty()) else null
        if (requestedTime != null && documentedTime != null) {
            if (requestedTime.last < documentedTime.first || documentedTime.last < requestedTime.first) {
                dropped?.put(id, "时间范围不匹配")
                return@mapNotNull null
            }
            dateMatched.add(id)
        }
        id to fact
    }.toMap()
    val lexicalLeaders = bm25.asSequence().filter { it.id in eligibleFacts }.take(2).toList()
    val semanticLeaders = vector.asSequence().filter { it.id in eligibleFacts }.take(2).toList()
    val lexicalLeader = lexicalLeaders.firstOrNull()
    val lexicalRunnerUp = lexicalLeaders.getOrNull(1)
    val semanticLeader = semanticLeaders.firstOrNull()
    val topSimilarity = semanticLeader?.score ?: 0.0
    val runnerUp = semanticLeaders.getOrNull(1)?.score ?: VECTOR_SIMILARITY_MIN
    val supportingVectorScore = STRONG_VECTOR_SCORE - VECTOR_SCORE_MARGIN
    val ranked = eligibleFacts.mapNotNull { (id, fact) ->
        val lexical = lexicalRanks[id]
        val semantic = vectorRanks[id]
        val shared = if (lexical == null) emptySet() else factTerms(fact.text + " " + fact.time.orEmpty())
            .filterTo(hashSetOf()) { it in queryTerms }
        val leadsLexical = id == lexicalLeader?.id
        val leadsSemantic = id == semanticLeader?.id
        val distinctLexicalLead = leadsLexical && lexical != null && lexicalRunnerUp != null &&
            lexical.score >= lexicalRunnerUp.score * LEXICAL_LEAD_RATIO
        val lexicalEligible = lexical != null && (hasIndependentLexicalEvidence(normalizedQuery, shared) ||
            shared.isNotEmpty() && (distinctLexicalLead || requestsVersion && fact.lineage != null) ||
            exactEntity != null && surfaceForm(fact.text).contains(exactEntity))
        val semanticEligible = semantic != null &&
            (semantic.score >= STRONG_VECTOR_SCORE && topSimilarity - semantic.score <= VECTOR_SCORE_MARGIN ||
                leadsSemantic && semantic.score >= supportingVectorScore && topSimilarity - runnerUp >= VECTOR_SCORE_MARGIN)
        val corroborated = leadsLexical && leadsSemantic && semantic != null && shared.isNotEmpty() &&
            semantic.score >= supportingVectorScore
        if (!lexicalEligible && !semanticEligible && !corroborated) {
            dropped?.put(id, "候选相关性不足")
            return@mapNotNull null
        }
        val lexicalWeight = if (lexical != null && lexicalLeader != null && (lexicalEligible || corroborated)) {
            lexical.score / lexicalLeader.score / (60 + lexical.rank)
        } else 0.0
        val semanticWeight = if (semantic != null && (semanticEligible || corroborated)) {
            semantic.score / topSimilarity / (60 + semantic.rank)
        } else 0.0
        val isHistorical = fact.status == FactStatus.HISTORICAL
        val timeWeight = when {
            id in dateMatched -> 1.2
            isHistorical == historical -> 1.15
            else -> 1.0
        }
        fact to (lexicalWeight + semanticWeight) * timeWeight
    }.sortedWith(compareByDescending<Pair<StoredFact, Double>> { it.second }.thenBy { it.first.id })
    val selected = if (compareVersions) ranked else {
        val chosen = ranked.groupBy { (fact, _) -> fact.lineage ?: fact.id }.values.mapTo(hashSetOf()) { options ->
            val dated = options.firstOrNull { (fact, _) -> fact.id in dateMatched }
            (dated ?: options.firstOrNull { (fact, _) -> (fact.status == FactStatus.HISTORICAL) == historical }
                ?: options.first()).first.id
        }
        ranked.filter { (fact, _) ->
            val keep = fact.id in chosen
            if (!keep) dropped?.put(fact.id, "同系事实已有更优版本")
            keep
        }
    }
    val seenKeys = HashSet<String>(selected.size * 2)
    val ids = buildList(selected.size) {
        for ((fact, _) in selected) {
            if (seenKeys.add(factContentKey(fact.text))) {
                add(fact.id)
            } else {
                dropped?.put(fact.id, "与更高排名事实正文重复")
            }
        }
    }
    return RankedFacts(bm25, vector, ids, dropped.orEmpty())
}

/**
 * 判断查询中是否存在两处不同且互不重叠的有效词面命中。
 * @param normalizedQuery 正规化后的检索文本。
 * @param shared 候选与检索文本共享的有效词项。
 * @return 两个词项可作为独立证据时为真。
 */
private fun hasIndependentLexicalEvidence(normalizedQuery: String, shared: Set<String>): Boolean {
    if (shared.size < 2) return false
    var first: String? = null
    for (segment in TERM_SEGMENTS.findAll(normalizedQuery)) {
        val text = segment.value
        if (!isHan(text.codePointAt(0))) {
            if (text !in shared) continue
            if (first != null && text != first) return true
            first = text
            continue
        }
        val characters = text.codePoints().toArray()
        var index = 0
        while (index < characters.lastIndex) {
            val term = String(characters, index, 2)
            if (term in shared) {
                if (first != null && term != first) return true
                if (first == null) {
                    first = term
                    index += 2
                    continue
                }
            }
            index++
        }
    }
    return false
}

/**
 * 正规化字母大小写、全角字符和兼容字符。
 * @param text 待正规化的文本。
 * @return 与设备的区域设置无关的文本。
 */
internal fun normalizeText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

/**
 * 提取保留完整 Unicode 字母和数字的正文形式。
 * @param text 待正规化的文本。
 * @return 适用于简短查询判断的形式。
 */
private fun surfaceForm(text: String): String {
    val characters = normalizeText(text).codePoints().filter(Character::isLetterOrDigit).toArray()
    return String(characters, 0, characters.size)
}

/**
 * 生成用于正文去重的键，保留句内标点和符号承载的含义。
 * @param text 一条事实的正文。
 * @return 统一大小写、空白及句末标点后的正文。
 */
private fun factContentKey(text: String): String = normalizeText(text).trim().replace(WHITESPACE, " ")
    .trimEnd('。', '.', '!', '?', '…').ifEmpty { text }

/**
 * 判断 Unicode 码点是否属于汉字书写系统。
 * @param codePoint Unicode 码点。
 * @return 属于汉字书写系统时为真。
 */
private fun isHan(codePoint: Int): Boolean = Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN

/**
 * 判断词项是否只有一个汉字。
 * @param term 待判断的非空词项。
 * @return 恰好为一个汉字时为真。
 */
private fun isSingleHan(term: String): Boolean = term.codePointCount(0, term.length) == 1 && isHan(term.codePointAt(0))

/**
 * 截取查询文本开头的完整 Unicode 码点。
 * @param text 待限制的文本。
 * @param limit 最多保留的码点数量。
 * @return 截取后的文本。
 */
private fun takeCodePoints(text: String, limit: Int): String =
    if (text.codePointCount(0, text.length) <= limit) text else text.substring(0, text.offsetByCodePoints(0, limit))

/**
 * 从查询或事实时间中读取明确的日期、月份或年份范围。
 * @param text 待读取的查询或事实时间。
 * @return 首尾日期的 epoch day 范围，无明确日期时返回 null。
 */
private fun timeRange(text: String): LongRange? {
    val dates = DATE.findAll(normalizeText(text)).mapNotNull { match ->
        val year = match.groupValues[1].toInt()
        val month = match.groupValues[2].toIntOrNull()
        val day = match.groupValues[3].toIntOrNull()
        when {
            month == null -> LocalDate.of(year, 1, 1).toEpochDay()..LocalDate.of(year, 12, 31).toEpochDay()
            month !in 1..12 -> null
            else -> {
                val period = YearMonth.of(year, month)
                when (day) {
                    null -> period.atDay(1).toEpochDay()..period.atEndOfMonth().toEpochDay()
                    in 1..period.lengthOfMonth() -> period.atDay(day).toEpochDay().let { it..it }
                    else -> null
                }
            }
        }
    }.toList()
    return dates.takeIf { it.isNotEmpty() }?.let { it.minOf(LongRange::first)..it.maxOf(LongRange::last) }
}
