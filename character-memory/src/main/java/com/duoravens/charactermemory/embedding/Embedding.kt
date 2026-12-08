package com.duoravens.charactermemory.embedding

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.LongBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.sqrt

private const val MODEL_VERSION = "bge-base-zh-v1.5-xenova-71e50dc-int8-wp1-cls256"
private const val MAX_TOKENS = 256
private const val QUERY_INSTRUCTION = "为这个句子生成表示以用于检索相关文章："

/** 从本地模型取得可比较的记忆或查询向量。 */
internal interface FactEmbedder : AutoCloseable {
    val version: String

    /** 是否有前台查询正在等待或执行向量推理，供后台补建让路。 */
    val isQueryPending: Boolean get() = false

    /**
     * 在后台加载模型与词表，为后续查询准备推理会话。
     * @return 本地推理模型已就绪时为真。
     */
    fun warmUp(): Boolean

    /**
     * 编码文本并返回单位长度向量。查询在模型指令下编码。
     * @param text 需要编码的正文。
     * @param query 正文是检索查询时为真。
     * @param limitLockWait 是否限制前台查询等待推理锁的时间。
     * @return 语义向量；输入为空、设备端模型不可用或查询执行资源繁忙时返回 null。
     */
    fun embed(text: String, query: Boolean, limitLockWait: Boolean = true): FloatArray?

    /** 释放本会话持有的嵌入器句柄。 */
    override fun close()
}

/**
 * 为角色会话创建本地嵌入器句柄，进程内复用已加载的只读模型与词表。
 * @param context 提供应用内模型资产及私有缓存目录的上下文。
 * @return 供本会话使用的嵌入器。
 */
internal fun openFactEmbedder(context: Context): FactEmbedder =
    BgeFactEmbedder(context.applicationContext ?: context)

/**
 * 会话级嵌入器句柄，复用进程级只读 BGE 模型，关闭会话时不销毁共享推理会话。
 * @param appContext 应用上下文。
 */
private class BgeFactEmbedder(private val appContext: Context) : FactEmbedder {
    override val version = MODEL_VERSION
    override val isQueryPending: Boolean get() = SharedBgeModel.hasWaitingQuery()
    @Volatile private var closed = false

    /**
     * 在后台预加载共享模型与词表。模型已就绪时立即返回。
     * @return 本地推理模型已就绪时为真。
     */
    override fun warmUp(): Boolean {
        if (closed || Thread.currentThread().isInterrupted) return false
        return SharedBgeModel.acquire(appContext) != null
    }

    /**
     * 运行一次本地推理。查询优先抢占推理锁，后台补建在查询繁忙时可让路。
     * @param text 需要编码的正文。
     * @param query 正文是检索查询时为真。
     * @param limitLockWait 是否限制前台查询等待推理锁的时间。
     * @return 单位长度的向量，或此次无法生成向量时的空值。
     */
    override fun embed(text: String, query: Boolean, limitLockWait: Boolean): FloatArray? {
        if (closed || text.isBlank() || Thread.currentThread().isInterrupted) return null
        val ready = SharedBgeModel.acquire(appContext) ?: return null
        if (closed || Thread.currentThread().isInterrupted) return null
        val sentence = if (query) QUERY_INSTRUCTION + text else text
        val ids = ready.tokenizer.encode(sentence, MAX_TOKENS)
        if (closed || Thread.currentThread().isInterrupted) return null
        return SharedBgeModel.runInference(ready, ids, query, limitLockWait)
    }

    /** 标记当前会话句柄关闭，重复调用安全。 */
    override fun close() {
        closed = true
    }
}

/** 进程级懒加载的只读 BGE 模型与分词器缓存。 */
private object SharedBgeModel {
    private const val QUERY_LOCK_WAIT_MS = 100L
    private val loadLock = Any()
    private val inferenceLock = ReentrantLock(true)
    private val activeQueries = AtomicInteger(0)
    @Volatile private var cached: BgeModel? = null
    @Volatile private var unavailable = false

    /** 判断当前是否有前台查询正在等待或执行向量推理。 */
    fun hasWaitingQuery(): Boolean = activeQueries.get() > 0

    /**
     * 获取已初始化的共享模型，首次调用时从应用资产加载并缓存到无备份目录。
     * @param context 应用上下文。
     * @return 已初始化的模型，或本地运行时不可用时的空值。
     */
    fun acquire(context: Context): BgeModel? {
        cached?.let { return it }
        if (unavailable) return null
        synchronized(loadLock) {
            cached?.let { return it }
            if (unavailable) return null
            val loaded = load(context)
            if (loaded == null) unavailable = true else cached = loaded
            return loaded
        }
    }

    /**
     * 在公平推理锁保护下执行 ONNX 推理，为前台查询提供可选的限时等待。
     * @param model 已加载的共享模型。
     * @param ids 已编码的词元序列。
     * @param query 是否为前台查询。
     * @param limitLockWait 是否限制前台查询等待推理锁的时间。
     * @return 单位长度句向量，或中断、超时、推理失败时为空。
     */
    fun runInference(model: BgeModel, ids: LongArray, query: Boolean, limitLockWait: Boolean): FloatArray? {
        if (query) activeQueries.incrementAndGet()
        var acquired = false
        try {
            acquired = try {
                if (query && limitLockWait) {
                    inferenceLock.tryLock(QUERY_LOCK_WAIT_MS, TimeUnit.MILLISECONDS)
                } else {
                    inferenceLock.lockInterruptibly()
                    true
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!acquired || Thread.currentThread().isInterrupted) return null
            return try {
                model.embed(ids)
            } catch (_: OrtException) {
                null
            }
        } finally {
            if (acquired) inferenceLock.unlock()
            if (query) activeQueries.decrementAndGet()
        }
    }

    /**
     * 读取随应用分发的模型和词表，优先以本地文件路径创建 ONNX 会话，避免将模型权重读入堆数组。
     * @param context 应用上下文。
     * @return 已初始化的模型，或资产与本地运行时不可加载时的空值。
     */
    private fun load(context: Context): BgeModel? = try {
        val assets = context.assets
        val vocab = assets.open("embedding/vocab.txt").bufferedReader(Charsets.UTF_8).use { it.readLines() }
        val tokenizer = WordPiece(vocab)
        val env = OrtEnvironment.getEnvironment()
        val modelFile = materializeModelFile(context)
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            val session = if (modelFile != null) {
                env.createSession(modelFile.absolutePath, options)
            } else {
                val bytes = assets.open("embedding/model.onnx").use { it.readBytes() }
                env.createSession(bytes, options)
            }
            BgeModel(tokenizer, env, session)
        }
    } catch (_: IOException) {
        null
    } catch (_: OrtException) {
        null
    } catch (_: LinkageError) {
        null
    } catch (_: NoSuchElementException) {
        null
    }

    /**
     * 将只读模型资产原子落盘到无备份目录，供 ONNX Runtime 直接按路径映射读取。
     * @param context 应用上下文。
     * @return 可读的本地模型文件，落盘失败时回退返回空。
     */
    private fun materializeModelFile(context: Context): File? = try {
        val dir = File(context.noBackupFilesDir, "embedding").apply { mkdirs() }
        val target = File(dir, "$MODEL_VERSION.onnx")
        if (target.isFile && target.length() > 0L) return target
        val temp = File.createTempFile("$MODEL_VERSION.", ".tmp", dir)
        try {
            context.assets.open("embedding/model.onnx").use { input ->
                temp.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
            }
            if (temp.renameTo(target) || (target.isFile && target.length() > 0L)) target else null
        } finally {
            if (temp.exists()) temp.delete()
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/**
 * 持有模型词表、运行时环境和推理会话。
 * @param tokenizer 与模型匹配的分词器。
 * @param env 分配输入张量的运行时环境。
 * @param session 已加载模型的本地会话。
 */
private class BgeModel(val tokenizer: WordPiece, private val env: OrtEnvironment, val session: OrtSession) {
    private val attentionMask = LongArray(MAX_TOKENS) { 1L }
    private val tokenTypeIds = LongArray(MAX_TOKENS)

    /**
     * 对单句推理并从输出 FloatBuffer 直接读取首词元 [CLS] 向量后就地归一化。
     * @param ids 已编码并带有起止标识的词元序列。
     * @return 单位长度的句向量，或模型未给出有效向量时的空值。
     */
    fun embed(ids: LongArray): FloatArray? {
        val length = ids.size
        val shape = longArrayOf(1, length.toLong())
        val maskBuffer = if (length <= attentionMask.size) {
            LongBuffer.wrap(attentionMask, 0, length)
        } else {
            LongBuffer.wrap(LongArray(length) { 1L })
        }
        val typeBuffer = if (length <= tokenTypeIds.size) {
            LongBuffer.wrap(tokenTypeIds, 0, length)
        } else {
            LongBuffer.wrap(LongArray(length))
        }
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape).use { input ->
            OnnxTensor.createTensor(env, maskBuffer, shape).use { attention ->
                OnnxTensor.createTensor(env, typeBuffer, shape).use { types ->
                    val inputs = mapOf("input_ids" to input, "attention_mask" to attention, "token_type_ids" to types)
                    return session.run(inputs).use result@{ output ->
                        val tensor = output[0] as? OnnxTensor ?: return@result null
                        val infoShape = tensor.info.shape
                        if (infoShape.size != 3 || infoShape[0] < 1L || infoShape[1] < 1L || infoShape[2] <= 0L) {
                            return@result null
                        }
                        val hiddenSize = infoShape[2].toInt()
                        val buffer = tensor.floatBuffer ?: return@result null
                        if (buffer.remaining() < hiddenSize) return@result null
                        val cls = FloatArray(hiddenSize)
                        buffer.get(cls, 0, hiddenSize)
                        var sumSquared = 0.0
                        for (index in 0 until hiddenSize) {
                            val value = cls[index].toDouble()
                            sumSquared += value * value
                        }
                        val norm = sqrt(sumSquared)
                        if (norm <= 0.0 || !norm.isFinite()) return@result null
                        val invNorm = 1.0 / norm
                        for (index in 0 until hiddenSize) cls[index] = (cls[index] * invNorm).toFloat()
                        cls
                    }
                }
            }
        }
    }
}
