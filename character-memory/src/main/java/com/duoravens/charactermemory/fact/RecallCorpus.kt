package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.db.FactWrite

/** 已落库且等待合入下一份语料快照的向量。 */
internal data class SavedVector(val text: String, val values: FloatArray)

/** 与交接边界绑定的事实、紧凑倒排索引和扁平向量索引快照。 */
@ConsistentCopyVisibility
internal data class RecallCorpus private constructor(
    val through: Long,
    val facts: Map<Long, StoredFact>,
    val searchableCount: Int,
    val bm25: Bm25Index,
    val vectors: VectorIndex,
) {
    val vectorCount: Int get() = vectors.count
    val hasVectors: Boolean get() = vectors.count > 0
    val needsVectors: Boolean get() = vectors.count < searchableCount

    /**
     * 用成功提交的事实变更推进内存快照，不保留冗余的文档词项副本。
     * @param through 事务提交后的事实交接边界。
     * @param writes 该事务写入的事实变更。
     * @return 保留未变更索引与向量的新快照。
     */
    fun withFacts(through: Long, writes: List<FactWrite>): RecallCorpus {
        if (writes.isEmpty()) return copy(through = through)
        val updatedFacts = HashMap(facts)
        val removedVectors = hashSetOf<Long>()
        val termsById = HashMap<Long, List<String>>(writes.size * 2)
        val diffs = ArrayList<Pair<StoredFact?, StoredFact>>(writes.size)
        var updatedSearchable = searchableCount
        for ((_, fact, terms) in writes) {
            val old = facts[fact.id]
            updatedFacts[fact.id] = fact
            termsById[fact.id] = terms
            diffs.add(old to fact)
            val wasSearchable = old != null && old.status != FactStatus.CORRECTED
            val nowSearchable = fact.status != FactStatus.CORRECTED
            if (wasSearchable && !nowSearchable) updatedSearchable--
            if (!wasSearchable && nowSearchable) updatedSearchable++
            if (wasSearchable && (!nowSearchable || old.text != fact.text)) {
                removedVectors.add(fact.id)
            }
        }
        return RecallCorpus(
            through = through,
            facts = updatedFacts,
            searchableCount = updatedSearchable,
            bm25 = bm25.withFactDiff(diffs) { fact -> termsById[fact.id] ?: factTerms(fact.text) },
            vectors = vectors.withoutIds(removedVectors),
        )
    }

    /**
     * 合入已经写入数据库且仍与事实正文匹配的向量，O(批次) 增量追加而不拷贝全量映射。
     * @param updates 按事实 ID 记录的向量更新。
     * @return 保持原有词面索引和交接边界的快照。
     */
    fun withVectors(updates: Map<Long, SavedVector>): RecallCorpus {
        if (updates.isEmpty()) return this
        val valid = ArrayList<Pair<Long, FloatArray>>(updates.size)
        for ((id, saved) in updates) {
            val fact = facts[id] ?: continue
            if (fact.status != FactStatus.CORRECTED && fact.text == saved.text) {
                valid.add(id to saved.values)
            }
        }
        if (valid.isEmpty()) return this
        val nextVectors = vectors.withAppended(valid)
        return if (nextVectors === vectors) this else copy(vectors = nextVectors)
    }

    companion object {
        /**
         * 直接由流式读取阶段生成的索引组装不可变语料快照。
         * @param through 数据库快照对应的事实交接边界。
         * @param facts 按 ID 索引的全部事实。
         * @param searchableCount 可参与召回的事实条数。
         * @param bm25 已构建好的倒排索引。
         * @param vectors 已构建好的扁平向量索引。
         * @return 供检索与提取共用的内存语料。
         */
        fun create(
            through: Long,
            facts: Map<Long, StoredFact>,
            searchableCount: Int,
            bm25: Bm25Index,
            vectors: VectorIndex,
        ): RecallCorpus = RecallCorpus(through, facts, searchableCount, bm25, vectors)
    }
}
