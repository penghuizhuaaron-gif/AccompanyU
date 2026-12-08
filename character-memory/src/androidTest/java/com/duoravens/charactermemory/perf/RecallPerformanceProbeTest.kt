package com.duoravens.charactermemory.perf

import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.db.CharacterDb
import com.duoravens.charactermemory.db.FactTable
import com.duoravens.charactermemory.embedding.openFactEmbedder
import com.duoravens.charactermemory.fact.Bm25Index
import com.duoravens.charactermemory.fact.RecallCorpus
import com.duoravens.charactermemory.fact.SearchVector
import com.duoravens.charactermemory.fact.StoredFact
import com.duoravens.charactermemory.fact.VectorIndex
import com.duoravens.charactermemory.fact.factTerms
import com.duoravens.charactermemory.fact.mergeFactRanks
import com.duoravens.charactermemory.fact.vectorRanks
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseObservation
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.ceil
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在 Android 上测量已预热的实际召回函数，等待两路自然完成。仅在压测脚本传入参数时运行。 */
@RunWith(AndroidJUnit4::class)
class RecallPerformanceProbeTest {
    /** 使用独立的合成角色库，按规模输出完整的阶段耗时。 */
    @Test
    fun measuresRecall() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        val countsArg = arguments.getString("counts")
        val samplesArg = arguments.getString("samples")
        assumeTrue("仅在压测脚本传入 counts 与 samples 参数时执行", countsArg != null && samplesArg != null)

        val counts = countsArg!!.split(',').map(String::toInt)
        val sampleCount = samplesArg!!.toInt()
        require(counts.isNotEmpty() && counts.all { it > 0 } && counts.zipWithNext().all { (a, b) -> a < b })
        require(sampleCount > 0)

        val name = "recall-perf-${UUID.randomUUID()}.db"
        try {
            Bench(context, name).use { bench ->
                bench.warmUp()
                val random = Random(8)
                var seeded = 0
                for (count in counts) {
                    bench.seedFacts(seeded, count, random)
                    seeded = count
                    val (readMedian, results) = bench.referenceSamples(count, sampleCount)
                    val values = listOf(
                        count.toString(), sampleCount.toString(), fmt(readMedian),
                        fmt(percentile(results.map { it.bm25 }, 0.5)), fmt(percentile(results.map { it.encode }, 0.5)),
                        fmt(percentile(results.map { it.score }, 0.5)), fmt(percentile(results.map { it.vector }, 0.5)),
                        fmt(percentile(results.map { it.parallel }, 0.5)), fmt(results.maxOf { it.parallel }),
                    )
                    runner.sendStatus(0, Bundle().apply { putString("stream", "\nRECALL_PERFORMANCE\t${values.joinToString("\t")}\n") })
                    val session = sessionSamples(context, name, count, 0, sampleCount)
                    val comparisons = session.samples.zip(results.map { it.hits })
                    val comparison = listOf(
                        count.toString(), "FULL_CORPUS_BM25", sampleCount.toString(),
                        median(session.samples.mapNotNull { it.corpus }, 3),
                        median(session.samples.mapNotNull { it.encode }),
                        median(session.samples.mapNotNull { it.candidates }),
                        median(session.samples.mapNotNull { it.bm25 }),
                        median(session.samples.mapNotNull { it.vector }),
                        median(session.samples.mapNotNull { it.fusion }),
                        median(session.samples.map { it.total }),
                        fmt(percentile(session.samples.map { it.total }, 0.95)),
                        session.samples.count { it.corpus != null }.toString(),
                        session.samples.count { it.keywordReturned }.toString(),
                        session.samples.count { it.vectorReturned }.toString(),
                        retention(comparisons.map { (actual, exact) -> actual.hits.bm25 to exact.bm25 }),
                        retention(comparisons.map { (actual, exact) -> actual.hits.vector to exact.vector }),
                        retention(comparisons.map { (actual, exact) -> actual.hits.selected to exact.selected }),
                        entityRetention(comparisons, ENTITY_QUERY, ENTITY_ID),
                        entityRetention(comparisons, NATURAL_ENTITY_QUERY, NATURAL_ENTITY_ID),
                        median(listOf(session.preload)),
                    )
                    runner.sendStatus(0, Bundle().apply { putString("stream", "\nRECALL_STRATEGY\t${comparison.joinToString("\t")}\n") })
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    /** 一组完整的并行召回阶段耗时，单位是纳秒。 */
    private data class Sample(
        val bm25: Long, val encode: Long, val score: Long, val vector: Long, val parallel: Long, val hits: Hits,
    )

    /** 独立读库和全量精确路径的参考样本。 */
    private data class ReferenceRun(val readMedian: Long, val samples: List<Sample>)

    /** 用于和全量精确路径比较的两路 ID 及最终采纳事实。 */
    private data class Hits(val bm25: Set<Long>, val vector: Set<Long>, val selected: Set<Long>)

    /** 向量支路的查询编码、精确评分及候选。 */
    private data class SemanticRun(val encode: Long, val score: Long, val total: Long, val hits: List<FactRank>)

    /** 一次真实会话查询的语料耗时、整体耗时以及返回的检索支路。 */
    private data class SessionSample(
        val corpus: Long?, val total: Long, val encode: Long?, val candidates: Long?, val bm25: Long?,
        val vector: Long?, val fusion: Long?, val keywordReturned: Boolean, val vectorReturned: Boolean, val hits: Hits,
    )

    /** 一次会话打开后的预加载耗时和一批热查询。 */
    private data class SessionBatch(val preload: Long, val samples: List<SessionSample>)

    /**
     * 通过生产会话入口采样，保留实际的检索截止时间。
     * @param context 仪器测试的应用上下文。
     * @param name 已写入合成事实的角色库。
     * @param count 预期语料规模。
     * @param start 此批查询在完整样本中的起始位置。
     * @param samples 预热后采集的查询次数。
     * @return 冷预加载耗时及每次热查询的结果和耗时。
     */
    private fun sessionSamples(
        context: Context,
        name: String,
        count: Int,
        start: Int,
        samples: Int,
    ): SessionBatch {
        val client = object : ILlmClient {
            override fun complete(
                request: LlmRequest,
                cancellation: CancellationSignal?,
                collectMetrics: Boolean,
                checkedInputTokens: Int?,
            ): LlmCompletion = error("基准测试没有待提取的对话")
        }
        val openedAt = System.nanoTime()
        return CharacterMemory.open(context, name, factClient = client).getOrThrow().use { memory ->
            check(memory.awaitPreloadedCorpus()) { "实际会话预加载未成功" }
            val preload = System.nanoTime() - openedAt
            for (query in QUERIES) {
                memory.getReplyContext(requireNotNull(NonBlankText.parse(query)), 0, observe = true).getOrThrow()
            }
            val results = List(samples) { index ->
                val query = requireNotNull(NonBlankText.parse(QUERIES[(start + index) % QUERIES.size]))
                val started = System.nanoTime()
                val reply = memory.getReplyContext(query, 0, observe = true).getOrThrow()
                val elapsed = System.nanoTime() - started
                val recall = requireNotNull(reply.recall)
                val timing = requireNotNull(recall.timing)
                val corpus = duration(timing.phases, RecallLane.SHARED, RecallStage.CORPUS)
                check(corpus == null || timing.corpusSize == count)
                SessionSample(
                    corpus,
                    elapsed,
                    duration(timing.phases, RecallLane.VECTOR, RecallStage.ENCODE),
                    duration(timing.phases, RecallLane.VECTOR, RecallStage.CANDIDATES),
                    duration(timing.phases, RecallLane.BM25, RecallStage.SCORE),
                    duration(timing.phases, RecallLane.VECTOR, RecallStage.SCORE),
                    duration(timing.phases, RecallLane.SHARED, RecallStage.FUSION),
                    recall.bm25 != null,
                    recall.vector != null,
                    Hits(
                        recall.bm25.orEmpty().mapTo(hashSetOf()) { it.id },
                        recall.vector.orEmpty().mapTo(hashSetOf()) { it.id },
                        reply.facts.mapTo(hashSetOf()) { it.id },
                    ),
                )
            }
            SessionBatch(preload, results)
        }
    }

    private fun duration(
        phases: List<RecallPhaseObservation>,
        lane: RecallLane,
        stage: RecallStage,
    ): Long? = phases.firstOrNull { it.lane == lane && it.stage == stage && it.outcome == RecallPhaseOutcome.COMPLETE }
        ?.let { requireNotNull(it.endedNanos) - requireNotNull(it.startedNanos) }

    private fun retention(comparisons: List<Pair<Set<Long>, Set<Long>>>): String {
        val expected = comparisons.sumOf { (_, reference) -> reference.size }
        val retained = comparisons.sumOf { (actual, reference) -> actual.count { it in reference } }
        return if (expected == 0) "-" else "$retained/$expected"
    }

    private fun entityRetention(comparisons: List<Pair<SessionSample, Hits>>, query: String, id: Long): String {
        val target = setOf(id)
        return retention(
            comparisons.filterIndexed { index, _ -> QUERIES[index % QUERIES.size] == query }
                .map { (actual, exact) -> actual.hits.bm25.intersect(target) to exact.bm25.intersect(target) },
        )
    }

    private fun median(times: List<Long>, decimals: Int = 1): String = if (times.isEmpty()) "-" else
        String.format(Locale.ROOT, "%.${decimals}f", percentile(times, 0.5) / 1_000_000.0)

    /** 使用真实的角色库、嵌入模型和排名函数测量全量精确参考。 */
    private inner class Bench(context: Context, name: String) : AutoCloseable {
        private val database = CharacterDb(context, name)
        private val factTable = FactTable(database)
        private val embedder = openFactEmbedder(context)
        private val lexicalExecutor = Executors.newSingleThreadExecutor()
        private val semanticExecutor = Executors.newSingleThreadExecutor()
        private lateinit var opposingVector: FloatArray

        /** 加载本地模型并预热查询。 */
        fun warmUp() {
            embedder.warmUp()
            checkNotNull(embedder.embed(QUERIES.first(), true)) { "设备端嵌入模型不可用" }
            opposingVector = checkNotNull(embedder.embed(ENTITY_QUERY, true)).map { -it }.toFloatArray()
        }

        /** 向独立测试库补齐合成事实、生产分词词项和已生成的确定性测试向量。 */
        fun seedFacts(from: Int, to: Int, random: Random) {
            val db = database.writableDatabase
            val version = embedder.version
            db.beginTransaction()
            try {
                db.compileStatement(
                    "INSERT INTO memory_facts(id, content, status, source_ids, terms, vector_version, vector) VALUES (?, ?, 'CURRENT', '', ?, ?, ?)",
                ).use { statement ->
                    val dimensions = opposingVector.size
                    val raw = ByteArray(dimensions * Float.SIZE_BYTES)
                    val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    for (index in from until to) {
                        val topic = TOPICS[index % TOPICS.size]
                        val text = when {
                            index == 0 -> "用户的猫叫乌桕团子，住在鹭桥镇。"
                            index == 1 -> "用户的邻居陈小栀住在春芽镇，周三会带狗去散步。"
                            index < SEMANTIC_FACTS.size + 2 -> SEMANTIC_FACTS[index - 2]
                            index < BGE_CORPUS_LIMIT -> "用户的朋友${NAMES[index % NAMES.size]}住在${PLACES[(index / NAMES.size) % PLACES.size]}，平时喜欢聊${topic}。编号 $index。"
                            else -> "用户提过${topic}方面的习惯和安排，这条记录的编号是 $index。"
                        }
                        buffer.clear()
                        val sample = when {
                            index == 0 -> opposingVector
                            index < BGE_CORPUS_LIMIT -> checkNotNull(embedder.embed(text, false))
                            else -> null
                        }
                        if (sample != null) sample.forEach { buffer.putFloat(it) }
                        else repeat(dimensions) { buffer.putFloat(random.nextFloat() - 0.5f) }
                        statement.bindLong(1, index + 1L)
                        statement.bindString(2, text)
                        statement.bindString(3, factTerms(text).joinToString(" "))
                        statement.bindString(4, version)
                        statement.bindBlob(5, raw)
                        statement.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        /** 独立测量读库与完整精确召回，返回前释放中间语料和索引的局部引用。 */
        fun referenceSamples(count: Int, sampleCount: Int): ReferenceRun {
            val reads = LongArray(3)
            repeat(reads.lastIndex) { reads[it] = readCorpus(count).first }
            val (elapsed, corpus) = readCorpus(count)
            reads[reads.lastIndex] = elapsed
            repeat(2) { sample(QUERIES[it], corpus.facts, corpus.bm25, corpus.vectors) }
            val measurements = List(sampleCount) { sample(QUERIES[it % QUERIES.size], corpus.facts, corpus.bm25, corpus.vectors) }
            return ReferenceRun(percentile(reads.toList(), 0.5), measurements)
        }

        /** 调用生产流式语料读取函数，测量 SQLite 读取、解码与索引构建。 */
        fun readCorpus(expected: Int): Pair<Long, RecallCorpus> {
            val start = System.nanoTime()
            val corpus = factTable.readRecallCorpus(database.readableDatabase, embedder.version).getOrThrow()
                ?: error("语料读取失败")
            val elapsed = System.nanoTime() - start
            check(corpus.searchableCount == expected) { "读取 ${corpus.searchableCount} 条，预期 $expected 条" }
            return elapsed to corpus
        }

        /** 并行运行两条检索支路，等待结果并完成排名融合。 */
        fun sample(query: String, facts: Map<Long, StoredFact>, index: Bm25Index, vectors: VectorIndex): Sample {
            val started = System.nanoTime()
            val lexical = lexicalExecutor.submit<Pair<Long, List<FactRank>>> {
                val start = System.nanoTime()
                val hits = index.ranks(query)
                System.nanoTime() - start to hits
            }
            val semantic = semanticExecutor.submit<SemanticRun> {
                val start = System.nanoTime()
                val queryVector = checkNotNull(embedder.embed(query, true))
                val searchVector = requireNotNull(SearchVector.build(queryVector))
                val encodedAt = System.nanoTime()
                val hits = vectorRanks(searchVector, vectors, shortlist = null)
                val finished = System.nanoTime()
                SemanticRun(encodedAt - start, finished - encodedAt, finished - start, hits)
            }
            val keyword = lexical.get()
            val similarity = semantic.get()
            val fused = mergeFactRanks(query, facts, keyword.second, similarity.hits)
            val elapsed = System.nanoTime() - started
            val selected = fused.ids.take(5).toHashSet()
            return Sample(
                keyword.first,
                similarity.encode,
                similarity.score,
                similarity.total,
                elapsed,
                Hits(keyword.second.mapTo(hashSetOf()) { it.id }, similarity.hits.mapTo(hashSetOf()) { it.id }, selected),
            )
        }

        /** 释放本次基准的线程、模型和数据库连接。 */
        override fun close() {
            lexicalExecutor.shutdownNow()
            semanticExecutor.shutdownNow()
            try {
                embedder.close()
            } finally {
                database.close()
            }
        }
    }

    private fun percentile(values: List<Long>, ratio: Double): Long =
        values.sorted()[ceil(values.size * ratio).toInt() - 1]

    private fun fmt(nanos: Long): String = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)

    private companion object {
        const val ENTITY_ID = 1L
        const val ENTITY_QUERY = "鹭桥镇 乌桕团子"
        const val NATURAL_ENTITY_ID = 2L
        const val NATURAL_ENTITY_QUERY = "春芽镇 陈小栀"
        const val BGE_CORPUS_LIMIT = 2_100
        val TOPICS = listOf("咖啡", "运动", "工作", "旅行", "宠物", "饮食", "音乐", "阅读", "健康", "购物")
        val NAMES = listOf("陈妮", "陈栀栀", "程小栀", "陈小青", "小栀子", "严小希", "谭小雨", "韩云", "胡培南", "吕芷")
        val PLACES = listOf("春桥镇", "春芽村", "清芽镇", "西竹镇", "鹭桥村", "豆芽巷", "百花城", "西桥镇", "鹿桥镇", "清池镇")
        val QUERIES = listOf(
            ENTITY_QUERY,
            NATURAL_ENTITY_QUERY,
            "今晚喝点什么比较好？",
            "你记得我上次聊过的咖啡吗？",
            "以前说过哪些饮食偏好？",
        )
        val SEMANTIC_FACTS = listOf("用户晚上喝咖啡会睡不着。", "用户喜欢浅烘的拿铁咖啡。", "用户对花生过敏，聚餐时避免花生。")
    }
}
