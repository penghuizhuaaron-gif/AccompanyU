package com.duoravens.charactermemory.fact

import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import com.duoravens.charactermemory.DatabaseExclusiveGate
import com.duoravens.charactermemory.REPLY_CHARACTER_BUDGET
import com.duoravens.charactermemory.db.FactTable
import com.duoravens.charactermemory.db.FactWrite
import com.duoravens.charactermemory.db.MessageTable
import com.duoravens.charactermemory.db.PendingVectorFact
import com.duoravens.charactermemory.embedding.FactEmbedder
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.FactRecallObservation
import com.duoravens.charactermemory.model.FactVectorStatus
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallPhaseOutcome
import com.duoravens.charactermemory.model.RecallSkipReason
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** 维护角色的事实提取、交接和本地召回。 */
internal class FactMemory(
    private val table: FactTable,
    private val messages: MessageTable,
    private val databasePath: String,
    private val client: ILlmClient,
    private val embedder: FactEmbedder?,
    private val onCommitted: () -> Unit,
    private val onVectorStatus: ((FactVectorStatus) -> Unit)?,
) : AutoCloseable {
    private val lock = Any()
    private val cancellation = CancellationSignal()
    private val lexicalExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fact-lexical-recall").apply { isDaemon = true }
    }
    private val vectorExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fact-vector-recall").apply { isDaemon = true }
    }
    private val backfillExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fact-vector-backfill").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private var closed = false
    private var extraction: CompletableFuture<Boolean>? = null
    private var worker: Thread? = null
    private var backfilling = false
    private var corpus: RecallCorpus? = null
    private var loadingCorpus: CompletableFuture<RecallCorpus?>? = null
    private var minimumCorpusThrough = 0L
    private val savedVectors = mutableMapOf<Long, SavedVector>()
    private var checkedVectorsThrough: Long? = null
    private var backfillAfterId = 0L

    /** 一次事实提取所依据的连续原文、已提交事实及可复用的倒排索引。 */
    private data class Batch(
        val from: Long,
        val messages: List<SavedMessage>,
        val facts: List<StoredFact>,
        val bm25: Bm25Index?,
    )

    /** 打开会话时后台预加载可召回事实，并预热所需的设备端模型。 */
    fun prepareRecall(): Unit = synchronized(lock) {
        if (closed) return@synchronized
        loadCorpus()
        val engine = embedder ?: return@synchronized
        backfillExecutor.execute {
            synchronized(lock) {
                if (closed) return@execute
                val hasFacts = table.hasSearchableFacts().getOrNull()
                if (hasFacts != true) {
                    onVectorStatus?.invoke(if (hasFacts == false) FactVectorStatus.READY else FactVectorStatus.UNAVAILABLE)
                    return@execute
                }
            }
            if (!engine.warmUp()) {
                onVectorStatus?.invoke(FactVectorStatus.UNAVAILABLE)
            } else if (onVectorStatus != null) {
                backfill(checkStatus = true)
            }
        }
    }

    /**
     * 读取当前已交接的边界。
     * @return 已交接的最后一条原文标识或数据库失败。
     */
    fun boundary(): Result<Long> = synchronized(lock) { table.snapshot { Result.success(it) } }

    /**
     * 超过阈值时启动提取，合并同一会话的重复调度。
     * @param urgent 已超过内部软预算或模型容量时为真。
     * @return 当前批次的完成结果。暂时没有候选时为空。
     */
    fun schedule(urgent: Boolean = false): CompletableFuture<Boolean>? = synchronized(lock) {
        if (closed) return@synchronized null
        extraction?.let { return@synchronized it }
        val ready = table.snapshot { through ->
            messages.allAfter(through).map { raw ->
                val pending = completeMessages(raw)
                pending.isNotEmpty() && (urgent || pending.sumOf { it.content.value.length.toLong() } >= FACT_TRIGGER)
            }
        }.getOrDefault(false)
        if (!ready) return@synchronized null
        val completion = CompletableFuture<Boolean>()
        extraction = completion
        worker = thread(name = "fact-extraction", isDaemon = true, start = false) {
            var committed = false
            try {
                committed = extractExclusively(urgent)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                synchronized(lock) {
                    worker = null
                    extraction = null
                    completion.complete(committed)
                }
            }
            if (committed) {
                onCommitted()
                backfill()
                schedule()
            }
        }.also(Thread::start)
        completion
    }

    /**
     * 等到至少一批原文交接。服务确认容量不足后才调用。
     * @param previousThrough 发送请求时使用的交接边界。
     * @param onWaiting 等待开始时可观察的事实边界。
     * @param onWaited 等待结束时可观察的事实边界。
     * @return 边界是否前进。
     */
    fun advance(previousThrough: Long, onWaiting: ((Long) -> Unit)?, onWaited: ((Long?) -> Unit)?): Boolean {
        val pending = synchronized(lock) {
            if (closed) return false
            val through = table.snapshot { Result.success(it) }.getOrDefault(previousThrough)
            if (through > previousThrough) return true
            schedule(urgent = true)?.also { onWaiting?.invoke(through) }
        } ?: return false
        val committed = try {
            pending.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            onWaited?.invoke(null)
            return false
        } catch (_: ExecutionException) {
            false
        }
        val after = if (onWaited != null || !committed) synchronized(lock) {
            if (closed) null else table.snapshot { Result.success(it) }.getOrNull()
        } else null
        onWaited?.invoke(after)
        return committed || (after ?: previousThrough) > previousThrough
    }

    /**
     * 取得全部必带原文，并在内部软预算中安排选用的历史资料。
     * @param input 本轮用户输入。
     * @param reserved 本轮输入及固定请求内容使用的字符数。
     * @param observe 是否返回本轮召回诊断。
     * @param fits 判断必带内容是否超出模型的实际容量。
     * @param waitForCompleteRecall 是否等待两条检索支路完成。
     * @return 本轮上下文或读取失败。
     */
    fun context(
        input: String,
        reserved: Int,
        observe: Boolean,
        fits: ((ReplyContext) -> Boolean?)? = null,
        waitForCompleteRecall: Boolean = false,
    ): Result<ReplyContext> {
        val reservedCost = reserved.coerceAtLeast(0)
        val dbStart = if (observe) System.nanoTime() else 0L
        val snapshot = readContextSnapshot(reservedCost).getOrElse { return Result.failure(it) }
        val dbReadNanos = if (observe) System.nanoTime() - dbStart else null
        val requiredCost = messageCost(snapshot.pending) + reservedCost
        val remaining = (REPLY_CHARACTER_BUDGET - requiredCost).coerceAtLeast(0).toInt()
        if (requiredCost > REPLY_CHARACTER_BUDGET) schedule(urgent = true)
        val required = ReplyContext(
            summary = null,
            messages = snapshot.pending,
            budgetLimited = true,
            handoffThrough = snapshot.through,
            recall = if (observe) {
                FactRecallObservation("", null, null, emptyMap(), skipReason = RecallSkipReason.REQUIRED_EXCEEDS_CAPACITY)
            } else null,
            dbReadNanos = dbReadNanos,
        )
        if (fits?.invoke(required) == false) return Result.success(required)
        val result = recall(input, snapshot, observe, waitForCompleteRecall)
        return Result.success(
            selectReplyContext(snapshot, remaining, result, observe, MAX_FACTS, FACT_CONTEXT_BUDGET, dbReadNanos),
        )
    }

    /** 在单一 SQLite 快照事务内读取本轮回复所需的原文、摘要与近期查询历史。 */
    private fun readContextSnapshot(reservedCost: Int): Result<FactContextSnapshot> = synchronized(lock) {
        if (closed) return Result.failure(IllegalStateException("记忆库已关闭"))
        table.snapshot { through ->
            val rawPending = messages.allAfter(through).getOrElse { return@snapshot Result.failure(it) }
            val pending = completeMessages(rawPending)
            val optional = messageCost(pending) + reservedCost <= REPLY_CHARACTER_BUDGET
            val summary = if (optional) messages.summary().getOrNull()?.takeIf { it.through <= through } else null
            val recent = if (optional) {
                messages.after(summary?.through ?: 0, REPLY_CHARACTER_BUDGET, true, through)
                    .getOrElse { return@snapshot Result.failure(it) }
            } else null
            val queryHistory = messages.latest(2).getOrElse { return@snapshot Result.failure(it) }
            Result.success(
                FactContextSnapshot(
                    through = through,
                    pending = pending,
                    recent = completeMessages(recent?.messages.orEmpty()),
                    recentLimited = recent?.budgetLimited == true || !optional && through > 0,
                    queryHistory = queryHistory,
                    summary = summary,
                ),
            )
        }
    }

    /**
     * 合并重复的语料加载请求。调用时须持有会话锁，且会话仍处于打开状态。
     * @return 各轮查询共享的加载结果。
     */
    private fun loadCorpus(): CompletableFuture<RecallCorpus?> {
        loadingCorpus?.let { return it }
        val pending = CompletableFuture<RecallCorpus?>()
        val requestedThrough = minimumCorpusThrough
        loadingCorpus = pending
        lexicalExecutor.execute {
            val loaded = try {
                readCorpus()
            } catch (_: SQLiteException) {
                null
            }
            synchronized(lock) {
                loadingCorpus = null
                val ready = loaded?.takeIf { !closed && it.through >= minimumCorpusThrough }
                if (ready != null) corpus = ready
                pending.complete(ready)
                if (!closed && ready == null && minimumCorpusThrough > requestedThrough) loadCorpus()
            }
            backfill()
        }
        return pending
    }

    /**
     * 在后台流式读取并构建语料快照，只在取得数据库引用时持有会话锁。
     * @return 已读取的快照，或读库失败、取消、会话关闭时为空。
     */
    private fun readCorpus(): RecallCorpus? {
        val database = synchronized(lock) { if (closed) return null else table.retainReader() }
        return try {
            table.readRecallCorpus(database, embedder?.version).getOrNull()
        } finally {
            database.releaseReference()
        }
    }

    /**
     * 取得当前边界的语料，合入后台已经持久化的向量。调用时须持有会话锁。
     * @param through 本轮可见的事实交接边界。
     * @return 已加载的快照，尚未就绪时为空。
     */
    private fun cachedCorpus(through: Long): RecallCorpus? {
        val current = corpus?.takeIf { it.through >= through } ?: return null
        if (savedVectors.isEmpty()) return current
        val updated = current.withVectors(savedVectors)
        savedVectors.clear()
        corpus = updated
        return updated
    }

    /**
     * 并行执行关键词和向量检索，融合本轮取得的候选。
     * @param input 本轮输入。
     * @param snapshot 本轮已提交的事实和语境。
     * @param observe 是否采集本轮召回的性能数据。
     * @param waitForCompleteRecall 是否等待检索完成。
     * @return 实际查询及候选排名。
     */
    private fun recall(input: String, snapshot: FactContextSnapshot, observe: Boolean, waitForCompleteRecall: Boolean): FactRecallResult {
        val started = if (observe) System.nanoTime() else null
        val query = factQuery(input, snapshot.queryHistory)
        if (query.isBlank()) return FactRecallResult(query, skipReason = RecallSkipReason.BLANK_QUERY)
        val budgetStart = System.nanoTime()
        val end = if (waitForCompleteRecall) null else budgetStart + TimeUnit.MILLISECONDS.toNanos(RECALL_MILLIS)
        val timing = started?.let { start ->
            RecallTimingRecorder(start, end).also {
                it.begin(RecallLane.SHARED, RecallStage.QUERY, atNanos = start)?.finish(atNanos = budgetStart)
            }
        }
        val readyCorpus = acquireCorpus(snapshot.through, budgetStart, end, timing)
            ?: return FactRecallResult(query, timing = timing)
        if (readyCorpus.searchableCount == 0) {
            return FactRecallResult(query, timing = timing, skipReason = RecallSkipReason.EMPTY_CORPUS)
        }
        val routes = launchRecallRoutes(query, readyCorpus, end, timing)
            ?: return FactRecallResult(query, timing = timing)
        val bm25 = until(routes.lexical, end, routes.bm25Phase)
        val vector = until(routes.semantic, end, routes.vectorPhase)
        backfill()
        val fusionPhase = timing?.begin(RecallLane.SHARED, RecallStage.FUSION)
        val ranked = mergeFactRanks(
            query, readyCorpus.facts, bm25.orEmpty(), vector.orEmpty(), recordDropReasons = observe, input = input,
        )
        fusionPhase?.finish(count = ranked.ids.size)
        return FactRecallResult(query, ranked, bm25 != null, vector != null, readyCorpus.facts, timing)
    }

    /**
     * 获取或等待当前边界的语料快照。
     * @param through 当前已交接到的消息 ID。
     * @param budgetStart 召回起点的单调时钟纳秒值。
     * @param end 可选的共同截止时间。
     * @param timing 可选的诊断记录器。
     * @return 可读的语料快照，获取失败时为空。
     */
    private fun acquireCorpus(
        through: Long,
        budgetStart: Long,
        end: Long?,
        timing: RecallTimingRecorder?,
    ): RecallCorpus? {
        val corpusPhase = timing?.begin(RecallLane.SHARED, RecallStage.CORPUS, atNanos = budgetStart, timeBound = true)
        var cacheHit = false
        val load = synchronized(lock) {
            if (closed) return null
            minimumCorpusThrough = maxOf(minimumCorpusThrough, through)
            cachedCorpus(minimumCorpusThrough)?.let {
                cacheHit = true
                CompletableFuture.completedFuture<RecallCorpus?>(it)
            } ?: loadCorpus()
        }
        val ready = until(load, end, corpusPhase, cancelOnTimeout = false)
        val acquiredAt = System.nanoTime()
        val expired = end != null && acquiredAt - end > 0
        if (ready == null || expired) {
            if (!load.isDone || expired || Thread.currentThread().isInterrupted) {
                corpusPhase?.discard()
                timing?.recordBlockedRoutes()
            } else {
                corpusPhase?.finish(acquiredAt, outcome = RecallPhaseOutcome.FAILED)
            }
            return null
        }
        timing?.recordCorpusInfo(ready.vectorCount, cacheHit)
        corpusPhase?.finish(acquiredAt, count = ready.searchableCount)
        return ready
    }

    private data class RecallRoutes(
        val lexical: Future<List<FactRank>?>,
        val semantic: Future<List<FactRank>?>?,
        val bm25Phase: RecallPhase?,
        val vectorPhase: RecallPhase?,
    )

    /**
     * 并行提交 BM25 与向量两条检索支路。
     * @param query 补全后的检索文本。
     * @param corpus 已就绪的语料快照。
     * @param end 可选的共同截止时间。
     * @param timing 可选的诊断记录器。
     * @return 支路任务及诊断记录，无法启动时为空。
     */
    private fun launchRecallRoutes(
        query: String,
        corpus: RecallCorpus,
        end: Long?,
        timing: RecallTimingRecorder?,
    ): RecallRoutes? = synchronized(lock) {
        if (closed) return null
        if (end != null && System.nanoTime() - end > 0) {
            timing?.recordBlockedRoutes()
            return null
        }
        val useShortlist = embedder != null && corpus.vectorCount > VECTOR_SHORTLIST_THRESHOLD
        val bm25Phase = timing?.begin(RecallLane.BM25, RecallStage.ROUTE, timeBound = true)
        val bm25 = lexicalExecutor.submit<List<FactRank>?> {
            beforeDeadline(end, bm25Phase, { it.size }) {
                val scorePhase = timing?.begin(RecallLane.BM25, RecallStage.SCORE, timeBound = true)
                corpus.bm25.ranks(query).also { scorePhase?.finish(count = it.size) }
            }
        }
        val engine = embedder?.takeIf { corpus.hasVectors }
        val vectorPhase: RecallPhase?
        val vector = if (engine == null) {
            vectorPhase = null
            timing?.recordUnstartedRoute(RecallLane.VECTOR, RecallPhaseOutcome.SKIPPED)
            null
        } else {
            timing?.recordVectorShortlist(useShortlist)
            vectorPhase = timing?.begin(RecallLane.VECTOR, RecallStage.ROUTE, timeBound = true)
            vectorExecutor.submit<List<FactRank>?> {
                beforeDeadline(end, vectorPhase, { it.size }) {
                    val encodePhase = timing?.begin(RecallLane.VECTOR, RecallStage.ENCODE, timeBound = true)
                    val encoded = engine.embed(query, true, limitLockWait = end != null)?.let(SearchVector::build)
                    encodePhase?.finish(outcome = if (encoded == null) RecallPhaseOutcome.FAILED else RecallPhaseOutcome.COMPLETE)
                    if (encoded == null) return@beforeDeadline null
                    val shortlist = if (useShortlist) {
                        val phase = timing?.begin(RecallLane.VECTOR, RecallStage.CANDIDATES, timeBound = true)
                        val selected = hammingCandidates(encoded, corpus.vectors, VECTOR_SHORTLIST_LIMIT)
                            ?: return@beforeDeadline null
                        phase?.finish(count = selected.size)
                        selected
                    } else null
                    val scorePhase = timing?.begin(RecallLane.VECTOR, RecallStage.SCORE, timeBound = true)
                    vectorRanks(encoded, corpus.vectors, shortlist).also { ranked -> scorePhase?.finish(count = ranked.size) }
                }
            }
        }
        RecallRoutes(bm25, vector, bm25Phase, vectorPhase)
    }

    /** 标记共享语料超过截止时间而未能启动的两条支路。 */
    private fun RecallTimingRecorder.recordBlockedRoutes() {
        recordUnstartedRoute(RecallLane.BM25, RecallPhaseOutcome.NOT_READY)
        recordUnstartedRoute(RecallLane.VECTOR, RecallPhaseOutcome.NOT_READY)
    }

    /**
     * 执行检索并记录可交付的结果。
     * @param end 可选的共同截止时间。
     * @param phase 开启诊断时记录实际完成时刻。
     * @param count 获取阶段产出的条数。
     * @param operation 后台检索工作。
     * @return 检索结果，不可用或超过指定截止时间时为空。
     */
    private inline fun <T : Any> beforeDeadline(end: Long?, phase: RecallPhase?, count: (T) -> Int, operation: () -> T?): T? {
        if (end != null && System.nanoTime() - end > 0) return null
        val result = try {
            operation()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (error: Exception) {
            phase?.finish(outcome = RecallPhaseOutcome.FAILED)
            throw error
        }
        val completedAt = System.nanoTime()
        if (end != null && completedAt - end > 0 || Thread.currentThread().isInterrupted) return null
        phase?.finish(completedAt, result?.let(count),
            if (result == null) RecallPhaseOutcome.FAILED else RecallPhaseOutcome.COMPLETE)
        return result
    }

    /**
     * 等待检索任务产出结果。
     * @param future 检索任务。
     * @param end 可选的单调时钟截止时间，单位为纳秒。
     * @param phase 跟踪未被本轮消费的超时或取消结果。
     * @param cancelOnTimeout 超时或调用线程中断时是否取消该任务。
     * @return 已完成的结果，或检索不可用时为空。
     */
    private fun <T> until(future: Future<T>?, end: Long?, phase: RecallPhase?, cancelOnTimeout: Boolean = true): T? {
        if (future == null) return null
        return try {
            if (end == null) future.get() else future.get((end - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            phase?.discard()
            if (cancelOnTimeout) future.cancel(true)
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: java.util.concurrent.CancellationException) {
            phase?.discard()
            null
        } catch (_: InterruptedException) {
            phase?.discard()
            if (cancelOnTimeout) future.cancel(true)
            Thread.currentThread().interrupt()
            null
        }
    }

    /**
     * 串行提取同一角色的下一批原文并原子提交。
     * @param urgent 是否已超过请求的调度阈值。
     * @return 是否推进交接边界。
     */
    private fun extractExclusively(urgent: Boolean): Boolean = extractionGate.withExclusive(databasePath) {
        val batch = readExtractionBatch(urgent) ?: return@withExclusive false
        if (batch.messages.isEmpty()) return@withExclusive false
        val updated = runExtractionSections(batch) ?: return@withExclusive false
        val previous = batch.facts.associateBy { it.id }
        val writes = updated.mapNotNull { fact ->
            val old = previous[fact.id]
            if (old == fact) null else FactWrite(old, fact)
        }
        commitExtraction(batch.from, batch.messages.last().id.value, writes)
    }

    /** 在单一快照中读取下一批待提取原文及对应的既有事实。 */
    private fun readExtractionBatch(urgent: Boolean): Batch? = synchronized(lock) {
        if (closed) return null
        table.snapshot { through ->
            val rawPending = messages.allAfter(through).getOrElse { return@snapshot Result.failure(it) }
            val pending = completeMessages(rawPending).chunked(2)
            if (!urgent && pending.sumOf { turn -> turn.sumOf { it.content.value.length.toLong() } } < FACT_TRIGGER) {
                return@snapshot Result.success(Batch(through, emptyList(), emptyList(), null))
            }
            var size = 0L
            val turns = pending.takeWhile { turn ->
                val chars = messageCost(turn)
                if (size > 0 && size + chars > BATCH_CHARS) false else {
                    size += chars
                    true
                }
            }.flatten()
            val matchedCorpus = corpus?.takeIf { it.through == through }
            val facts = matchedCorpus?.facts?.values?.toList()
                ?: table.readAllFacts().getOrElse { return@snapshot Result.failure(it) }
            Result.success(Batch(through, turns, facts, matchedCorpus?.bm25))
        }.getOrNull()
    }

    /** 对一个提取批次逐段检索相关旧事实、请求模型并累计事实状态。 */
    private fun runExtractionSections(batch: Batch): List<StoredFact>? {
        var updated = batch.facts
        val sections = extractionSections(batch.messages, BATCH_CHARS)
        var index = batch.bm25 ?: Bm25Index.buildFromFacts(updated)
        var factsById = updated.associateBy { it.id }
        for ((sectionIndex, section) in sections.withIndex()) {
            if (cancellation.isCanceled || Thread.currentThread().isInterrupted) return null
            val query = section.joinToString("\n") { it.content.value }
            val relatedIds = index.ranks(query).take(8).mapTo(hashSetOf()) { it.id }
            val related = relatedIds.mapNotNull { id ->
                factsById[id]?.takeIf { it.status != FactStatus.CORRECTED }
            }.sortedBy { it.id }
            val completion = client.complete(factExtractionRequest(section, related), cancellation) as? LlmCompletion.Text
                ?: return null
            val changes = parseFactChanges(completion.content.value, section, related) ?: return null
            if (changes.isNotEmpty()) {
                val next = applyFactChanges(updated, changes)
                if (sectionIndex < sections.lastIndex) {
                    index = index.withFactDiff(next.map { fact -> factsById[fact.id] to fact })
                    factsById = next.associateBy { it.id }
                }
                updated = next
            }
        }
        return updated
    }

    /** 提交本批提取结果并同步推进内存语料快照。 */
    private fun commitExtraction(from: Long, through: Long, writes: List<FactWrite>): Boolean = synchronized(lock) {
        if (closed || Thread.currentThread().isInterrupted) return false
        val committed = table.commit(from, through, writes).getOrDefault(false)
        if (committed) {
            val base = cachedCorpus(from)?.takeIf { it.through == from }
            minimumCorpusThrough = maxOf(minimumCorpusThrough, through)
            backfillAfterId = 0L
            corpus = base?.withFacts(through, writes)
            if (corpus == null) {
                savedVectors.clear()
                loadCorpus()
            }
        }
        committed
    }

    /**
     * 在独立的低优先级后台线程分批补齐向量，与前台召回解耦并在查询活跃时主动让路。
     * @param checkStatus 即使内存中没有待构建的事实，也检查库并发布准备状态。
     */
    private fun backfill(checkStatus: Boolean = false): Unit = synchronized(lock) {
        val engine = embedder ?: return@synchronized
        if (closed || backfilling || !checkStatus && corpus?.needsVectors != true) return@synchronized
        backfilling = true
        backfillExecutor.execute {
            val batch = synchronized(lock) {
                if (closed) return@execute
                var pending = table.pendingVectors(engine.version, BACKFILL_BATCH_SIZE, backfillAfterId).getOrNull()
                if (pending != null && pending.isEmpty() && backfillAfterId > 0L) {
                    backfillAfterId = 0L
                    pending = table.pendingVectors(engine.version, BACKFILL_BATCH_SIZE, 0L).getOrNull()
                }
                if (pending.isNullOrEmpty()) {
                    if (pending != null) {
                        val current = cachedCorpus(minimumCorpusThrough)
                        if (current?.needsVectors == true && current.through != checkedVectorsThrough) {
                            checkedVectorsThrough = current.through
                            loadCorpus()
                        }
                    }
                    backfilling = false
                    onVectorStatus?.invoke(if (pending == null) FactVectorStatus.UNAVAILABLE else FactVectorStatus.READY)
                    return@execute
                }
                onVectorStatus?.invoke(FactVectorStatus.BUILDING)
                pending
            }
            var shouldContinue = false
            try {
                val encoded = ArrayList<Pair<PendingVectorFact, FloatArray>>(batch.size)
                var failed = false
                for (fact in batch) {
                    if (Thread.currentThread().isInterrupted || synchronized(lock) { closed }) return@execute
                    if (encoded.isNotEmpty() && engine.isQueryPending) break
                    val vector = engine.embed(fact.text, false)
                    if (vector == null) {
                        failed = true
                        break
                    }
                    encoded.add(fact to vector)
                }
                synchronized(lock) {
                    if (closed) return@execute
                    if (encoded.isNotEmpty()) {
                        val saved = table.saveVectors(engine.version, encoded).getOrNull()
                        if (saved == null) {
                            onVectorStatus?.invoke(FactVectorStatus.UNAVAILABLE)
                            return@execute
                        }
                        val vectorsById = encoded.associate { (fact, vector) -> fact.id to vector }
                        for (fact in saved) {
                            vectorsById[fact.id]?.let { savedVectors[fact.id] = SavedVector(fact.text, it) }
                        }
                        backfillAfterId = encoded.last().first.id
                    }
                    if (failed) {
                        onVectorStatus?.invoke(FactVectorStatus.UNAVAILABLE)
                        return@execute
                    }
                    shouldContinue = true
                }
            } finally {
                synchronized(lock) { backfilling = false }
            }
            if (shouldContinue) backfill(checkStatus = onVectorStatus != null)
        }
    }

    /** 等待会话打开时触发的后台语料预加载结束，供模块内性能探针使用。 */
    fun awaitPreloadedCorpus(timeoutMillis: Long): Boolean {
        val pending = synchronized(lock) { loadingCorpus }
        pending?.get(timeoutMillis, TimeUnit.MILLISECONDS)
        return synchronized(lock) { corpus != null }
    }

    /** 关闭会话的事实任务、检索线程和本地推理资源。 */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            worker?.interrupt()
            extraction?.complete(false)
            loadingCorpus?.cancel(false)
            corpus = null
            savedVectors.clear()
            lexicalExecutor.shutdownNow()
            vectorExecutor.shutdownNow()
            backfillExecutor.shutdownNow()
            embedder?.close()
        }
        cancellation.cancel()
    }

    private companion object {
        const val FACT_TRIGGER = 8_000L
        const val BATCH_CHARS = 18_000
        const val FACT_CONTEXT_BUDGET = 2_000
        const val MAX_FACTS = 5
        const val RECALL_MILLIS = 200L
        const val BACKFILL_BATCH_SIZE = 16
        val extractionGate = DatabaseExclusiveGate()
    }
}
