package com.duoravens.charactermemory

import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.CancellationSignal
import com.duoravens.charactermemory.db.CharacterDb
import com.duoravens.charactermemory.db.FactTable
import com.duoravens.charactermemory.db.MessageTable
import com.duoravens.charactermemory.embedding.FactEmbedder
import com.duoravens.charactermemory.embedding.openFactEmbedder
import com.duoravens.charactermemory.fact.FactMemory
import com.duoravens.charactermemory.model.FactVectorStatus
import com.duoravens.charactermemory.model.HistorySummaryUpdate
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.ReplyContext
import com.duoravens.charactermemory.model.Role
import com.duoravens.charactermemory.model.SavedMessage
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.text.NonBlankText
import java.io.Closeable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** 回复装配使用的内部字符预算。 */
internal const val REPLY_CHARACTER_BUDGET = 24_000

/** 按数据库路径串行化同一角色的后台长任务。 */
internal class DatabaseExclusiveGate {
    private val lock = ReentrantLock()
    private val released = lock.newCondition()
    private val active = mutableSetOf<String>()

    /**
     * 等待目标数据库空闲后执行操作，结束后释放占用并唤醒等待线程。
     * @param path 规范化后的角色数据库绝对路径。
     * @param block 在互斥窗口内执行的后台工作。
     * @return 操作返回值。
     */
    fun <T> withExclusive(path: String, block: () -> T): T {
        lock.withLock {
            while (!active.add(path)) released.await()
        }
        try {
            return block()
        } finally {
            lock.withLock {
                active.remove(path)
                released.signalAll()
            }
        }
    }
}

/** 一个角色的原始消息、滚动摘要和长期事实。 */
class CharacterMemory private constructor(
    private val db: CharacterDb,
    private val store: MessageTable,
    private val databasePath: String,
    private val summaryClient: ILlmClient?,
    factClient: ILlmClient?,
    embedder: FactEmbedder?,
    onVectorStatus: ((FactVectorStatus) -> Unit)?,
) : Closeable {

    private val lock = Any()
    private val summaryCancellation = CancellationSignal()
    private var closed = false
    private var summaryWorker: Thread? = null
    private var pendingSummary: SummaryCheck? = null
    private var latestSummary: SummaryCheck? = null
    private val facts = factClient?.let {
        FactMemory(FactTable(db), store, databasePath, it, embedder, ::checkSummaryAfterHandoff, onVectorStatus)
    }

    /** 尚待处理的检查及触发它的发送观察回调。 */
    private data class SummaryCheck(val keepFromId: Long, val observer: ((HistorySummaryUpdate) -> Unit)?)

    /**
     * 原子追加一批消息。成功保存完整轮次后评估后台提取和摘要。
     * @param batch 按顺序写入的消息。
     * @param onSummaryUpdate 完整轮次触发摘要检查后的可选回调，可在任一调用线程上执行，须快速返回。
     * @return 写入后的消息列表，或实例关闭、数据库写入失败的原因。
     */
    fun appendMessages(
        batch: List<NewMessage>,
        onSummaryUpdate: ((HistorySummaryUpdate) -> Unit)? = null,
    ): Result<List<SavedMessage>> = synchronized(lock) {
        if (closed) return@synchronized Result.failure(IllegalStateException("记忆库已关闭"))
        store.appendMessageList(batch).onSuccess { saved ->
            val user = saved.getOrNull(saved.lastIndex - 1)
            if (user?.role == Role.USER && saved.last().role == Role.ASSISTANT) {
                facts?.schedule()
                if (summaryClient == null) return@onSuccess
                pendingSummary?.observer?.invoke(HistorySummaryUpdate.Coalesced)
                val check = SummaryCheck(user.id.value, onSummaryUpdate)
                latestSummary = check
                pendingSummary = check
                onSummaryUpdate?.invoke(HistorySummaryUpdate.Queued)
                startSummaryWorker(summaryClient)
            }
        }
    }

    /**
     * 为本轮回复召回事实并读取符合交接条件的上下文。
     * @param input 本轮验证通过的用户输入。
     * @param reservedCharacters 本轮输入、角色设定及提示词所用字符预算。
     * @param observe 是否附上调试诊断。
     * @param fits 判断必带内容是否超出模型的实际容量。
     * @return 本轮上下文或数据库读取失败。
     */
    fun getReplyContext(
        input: NonBlankText,
        reservedCharacters: Int,
        observe: Boolean,
        fits: ((ReplyContext) -> Boolean?)? = null,
    ): Result<ReplyContext> = facts?.context(input.value, reservedCharacters, observe, fits)
        ?: contextWithSummary(reservedCharacters, observe)

    /**
     * 等待检索支路完成后组装正文与诊断。
     * @param input 本轮验证通过的用户输入。
     * @param reservedCharacters 本轮输入、角色和提示词占用的字符预算。
     * @return 本轮上下文或读取失败。
     */
    internal fun getReplyContextWithCompleteRecall(input: NonBlankText, reservedCharacters: Int): Result<ReplyContext> =
        facts?.context(input.value, reservedCharacters, observe = true, waitForCompleteRecall = true)
            ?: contextWithSummary(reservedCharacters, observe = true)

    /**
     * 在模型拒绝必带内容后等待原文向总容量内推进。
     * @param previousThrough 模型拒绝的请求使用的事实交接边界。
     * @param onWaiting 真正进入等待时收到当时已提交的边界。
     * @param onWaited 等待结束时收到可读的交接边界。
     * @return 是否成功推进了交接边界。
     */
    fun advanceFactHandoff(
        previousThrough: Long,
        onWaiting: ((Long) -> Unit)? = null,
        onWaited: ((Long?) -> Unit)? = null,
    ): Boolean = facts?.advance(previousThrough, onWaiting, onWaited) == true

    /**
     * 将滚动摘要及近期原文放入只使用摘要的会话上下文。
     * @param reservedCharacters 固定请求内容占用的字符数。
     * @return 上下文或数据库失败。
     */
    private fun contextWithSummary(reservedCharacters: Int, observe: Boolean): Result<ReplyContext> = synchronized(lock) {
        if (closed) return@synchronized Result.failure(IllegalStateException("记忆库已关闭"))
        val started = if (observe) System.nanoTime() else 0L
        fun dbReadNanos(): Long? = if (observe) System.nanoTime() - started else null
        val available = (REPLY_CHARACTER_BUDGET - reservedCharacters.coerceAtLeast(0)).coerceAtLeast(0)
        val summary = store.summary().getOrNull()
        val through = summary?.through ?: 0
        val summaryCost = summary?.let { it.text.value.length + MESSAGE_OVERHEAD } ?: 0
        if (summary == null || summaryCost > available) {
            return@synchronized store.after(through, available, newestFirst = true).map {
                ReplyContext(null, it.messages, budgetLimited = it.budgetLimited || summary != null, dbReadNanos = dbReadNanos())
            }
        }
        val recent = store.after(through, available - summaryCost, newestFirst = true)
            .getOrElse { return@synchronized Result.failure(it) }
        if (!hasCompleteTurn(recent.messages)) {
            val withFullBudget = store.after(through, available, newestFirst = true)
                .getOrElse { return@synchronized Result.failure(it) }
            if (hasCompleteTurn(withFullBudget.messages)) {
                return@synchronized Result.success(
                    ReplyContext(null, withFullBudget.messages, budgetLimited = true, dbReadNanos = dbReadNanos()),
                )
            }
        }
        Result.success(
            ReplyContext(summary.text, recent.messages, summary.through, recent.budgetLimited, dbReadNanos = dbReadNanos()),
        )
    }

    /**
     * 读取最近写入的原始消息。
     * @param limit 最多返回多少条。
     * @return 按 ID 升序排列的消息，或实例关闭、数据库读取失败的原因。
     */
    fun latest(limit: Int): Result<List<SavedMessage>> = synchronized(lock) {
        if (closed) return@synchronized Result.failure(IllegalStateException("记忆库已关闭"))
        store.latest(limit)
    }

    /** 供模块内压测等待后台语料预加载完成。 */
    internal fun awaitPreloadedCorpus(timeoutMillis: Long = 90_000L): Boolean =
        facts?.awaitPreloadedCorpus(timeoutMillis) == true

    /** 取消后台工作并关闭底层数据库。重复调用安全。 */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            pendingSummary = null
            latestSummary = null
            summaryWorker?.interrupt()
            facts?.close()
            db.close()
        }
        summaryCancellation.cancel()
    }

    /**
     * 判断对话是否包含连续的用户消息和助手回复。
     * @param messages 待检查的原文窗口。
     * @return 窗口内存在至少一个完整轮次时为真。
     */
    private fun hasCompleteTurn(messages: List<SavedMessage>): Boolean =
        messages.zipWithNext().any { (user, reply) -> user.role == Role.USER && reply.role == Role.ASSISTANT }

    /** 事实交接推进后重新评估最近一轮的摘要候选。 */
    private fun checkSummaryAfterHandoff() = synchronized(lock) {
        if (closed || pendingSummary != null) return@synchronized
        val client = summaryClient ?: return@synchronized
        val check = latestSummary ?: return@synchronized
        pendingSummary = check
        startSummaryWorker(client)
    }

    /**
     * 持有会话锁时启动摘要线程，每个会话合并尚未执行的检查。
     * @param client 后台摘要使用的模型客户端。
     */
    private fun startSummaryWorker(client: ILlmClient) {
        if (summaryWorker != null) return
        summaryWorker = thread(start = false, isDaemon = true, name = "history-summary") {
            try {
                runSummaryQueue(client)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                synchronized(lock) {
                    summaryWorker = null
                    if (!closed && pendingSummary != null) startSummaryWorker(client)
                }
            }
        }.also(Thread::start)
    }

    /**
     * 串行执行同一记忆库的后台任务，并处理当前会话收到的摘要检查。
     * @param client 后台摘要使用的模型客户端。
     */
    private fun runSummaryQueue(client: ILlmClient) {
        summaryGate.withExclusive(databasePath) {
            while (!Thread.currentThread().isInterrupted) {
                val check = synchronized(lock) {
                    pendingSummary.also { pendingSummary = null }
                } ?: break
                updateSummary(client, check)
            }
        }
    }

    /**
     * 读取候选、请求模型，并在会话仍有效时尝试原子推进覆盖边界。
     * @param client 后台摘要使用的模型客户端。
     * @param check 本次检查的触发轮及可选观察回调。
     */
    private fun updateSummary(client: ILlmClient, check: SummaryCheck) {
        val observer = check.observer
        val (previous, history) = synchronized(lock) {
            if (closed) return
            val previous = store.summary().getOrElse {
                observer?.invoke(HistorySummaryUpdate.ReadFailed)
                return
            }
            val through = previous?.through ?: 0
            val factThrough = if (facts == null) Long.MAX_VALUE else facts.boundary().getOrElse {
                observer?.invoke(HistorySummaryUpdate.ReadFailed)
                return
            }
            val history = store.after(through, SUMMARY_BUDGET, newestFirst = false, through = factThrough).getOrElse {
                observer?.invoke(HistorySummaryUpdate.ReadFailed)
                return
            }
            previous to history.messages
        }
        if (history.sumOf { it.content.value.length + MESSAGE_OVERHEAD } < SUMMARY_TRIGGER) {
            observer?.invoke(HistorySummaryUpdate.BelowThreshold)
            return
        }
        val boundaries = summaryBoundaries(history, check.keepFromId)
        if (Thread.currentThread().isInterrupted) return
        if (boundaries.isEmpty()) {
            observer?.invoke(HistorySummaryUpdate.NoCandidate)
            return
        }
        val request = summaryRequest(previous, history, boundaries)
        observer?.invoke(HistorySummaryUpdate.Running)
        val completion = client.complete(request, summaryCancellation) as? LlmCompletion.Text
        if (Thread.currentThread().isInterrupted) return
        if (completion == null) {
            observer?.invoke(HistorySummaryUpdate.RequestFailed)
            return
        }
        val updated = parseSummary(completion.content.value, boundaries) ?: run {
            observer?.invoke(HistorySummaryUpdate.NoUpdate)
            return
        }
        synchronized(lock) {
            if (!closed && !Thread.currentThread().isInterrupted) {
                val result = store.saveSummary(previous?.through ?: 0, updated)
                observer?.invoke(when (result.getOrNull()) {
                    true -> HistorySummaryUpdate.Committed(updated.through, updated.text)
                    false -> HistorySummaryUpdate.BoundaryChanged
                    null -> HistorySummaryUpdate.SaveFailed
                })
            }
        }
    }

    companion object {
        private const val SUMMARY_TRIGGER = 12_000
        private const val SUMMARY_BUDGET = 18_000
        private val summaryGate = DatabaseExclusiveGate()

        /**
         * 在后台线程打开角色记忆库，验证消息表可读并启动长期事实的预加载。
         * @param context 用于打开数据库的 Android 上下文。
         * @param dbName 数据库名称或路径，必须含有非空白字符。
         * @param summaryClient 后台摘要使用的客户端，缺失时只读取已提交的摘要。
         * @param factClient 事实提取客户端，提供时启用长期记忆。
         * @param onVectorStatus 可选的向量准备观察器，在后台线程调用，须快速返回。
         * @return 已打开的记忆库，或输入无效、数据库读取失败的原因。
         */
        fun open(
            context: Context,
            dbName: String,
            summaryClient: ILlmClient? = null,
            factClient: ILlmClient? = null,
            onVectorStatus: ((FactVectorStatus) -> Unit)? = null,
        ): Result<CharacterMemory> {
            if (dbName.isBlank()) return Result.failure(IllegalArgumentException("dbName 不能为空白"))
            val appContext = context.applicationContext ?: context
            val databasePath = appContext.getDatabasePath(dbName).absoluteFile.normalize().path
            val db = try {
                CharacterDb(appContext, dbName)
            } catch (error: IllegalArgumentException) {
                return Result.failure(error)
            } catch (error: SQLiteException) {
                return Result.failure(error)
            }
            val opened = try {
                val store = MessageTable(db)
                store.latest(1).map {
                    CharacterMemory(db, store, databasePath, summaryClient, factClient,
                        if (factClient == null) null else openFactEmbedder(appContext), onVectorStatus).also { memory ->
                        memory.facts?.prepareRecall()
                    }
                }
            } catch (failure: Throwable) {
                closeAfterFailure(db, failure)
                throw failure
            }
            opened.exceptionOrNull()?.let { closeAfterFailure(db, it) }
            return opened
        }

        /**
         * 关闭打开失败的数据库，将清理异常附加到原失败原因。
         * @param db 尚未交付给调用方的数据库。
         * @param failure 打开失败的原始原因。
         */
        private fun closeAfterFailure(db: AutoCloseable, failure: Throwable) {
            try {
                db.close()
            } catch (closeFailure: Throwable) {
                if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            }
        }
    }
}
