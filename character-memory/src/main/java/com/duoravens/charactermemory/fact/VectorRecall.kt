package com.duoravens.charactermemory.fact

import com.duoravens.charactermemory.model.FactRank
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

internal const val VECTOR_SHORTLIST_THRESHOLD = 2_000
internal const val VECTOR_SHORTLIST_LIMIT = 1_000
internal const val VECTOR_SIMILARITY_MIN = 0.35
private const val COMPACT_BLOCK_LIMIT = 8

/** 一个有限、非零向量的原始值、精确范数和符号签名。 */
internal class SearchVector private constructor(
    val values: FloatArray,
    val norm: Double,
    val signature: LongArray,
) {
    companion object {
        /**
         * 预计算精确余弦和汉明距离所需的数据。
         * @param values 保持原精度、调用方不再修改的向量。
         * @return 有效向量的检索表示，空、非有限或零向量返回 null。
         */
        fun build(values: FloatArray): SearchVector? {
            if (values.isEmpty()) return null
            val signature = LongArray((values.size + Long.SIZE_BITS - 1) / Long.SIZE_BITS)
            var squared = 0.0
            for (index in values.indices) {
                val value = values[index]
                if (!value.isFinite()) return null
                squared += value.toDouble() * value
                if (value >= 0f) {
                    val word = index ushr 6
                    signature[word] = signature[word] or (1L shl (index and 63))
                }
            }
            return if (squared == 0.0) null else SearchVector(values, sqrt(squared), signature)
        }
    }
}

/** 按事实 ID 升序连续排布的一段扁平向量数据。 */
internal class VectorBlock(
    val ids: LongArray,
    val signatures: LongArray,
    val values: FloatArray,
    val norms: DoubleArray,
    val dimensions: Int,
    val signatureWords: Int,
) {
    val size: Int get() = ids.size
}

/** 1-bit 初筛产出的紧凑候选位置索引。 */
internal class VectorShortlist(
    val blockIndices: IntArray,
    val localIndices: IntArray,
    val size: Int,
)

/** 不可变的扁平向量索引快照，支持 O(批次) 增量追加与按需压实。 */
internal class VectorIndex private constructor(
    val blocks: List<VectorBlock>,
    val count: Int,
    val dimensions: Int,
    val signatureWords: Int,
) {
    /** 判断指定事实是否已有可用向量。 */
    fun contains(id: Long): Boolean {
        for (block in blocks) {
            if (block.ids.binarySearch(id) >= 0) return true
        }
        return false
    }

    /**
     * 将后台新补建的一批向量合入快照，常规情况下无需拷贝既有全量数组。
     * @param updates 事实 ID 与原始向量的列表。
     * @return 合入新向量后的不可变快照。
     */
    fun withAppended(updates: List<Pair<Long, FloatArray>>): VectorIndex {
        if (updates.isEmpty()) return this
        val sorted = updates.sortedBy { it.first }
        val builder = Builder(sorted.size, expectedDimensions = dimensions)
        for ((id, vector) in sorted) {
            if (!contains(id)) builder.add(id, vector)
        }
        val appended = builder.buildBlock() ?: return this
        val combined = blocks + appended
        val total = count + appended.size
        return if (combined.size <= COMPACT_BLOCK_LIMIT) {
            VectorIndex(combined, total, appended.dimensions, appended.signatureWords)
        } else {
            compact(combined, total, appended.dimensions, appended.signatureWords)
        }
    }

    /**
     * 从索引中移除被更正或正文发生变化的事实向量，其余有效事实零重算保留。
     * @param removedIds 需要剔除的事实 ID 集合。
     * @return 剔除后的不可变快照。
     */
    fun withoutIds(removedIds: Set<Long>): VectorIndex {
        if (removedIds.isEmpty() || count == 0) return this
        var anyPresent = false
        for (id in removedIds) {
            if (contains(id)) {
                anyPresent = true
                break
            }
        }
        if (!anyPresent) return this
        val remaining = count - removedIds.size
        if (remaining <= 0) {
            val checked = blocks.sumOf { block -> block.ids.count { it !in removedIds } }
            if (checked == 0) return EMPTY
        }
        val kept = ArrayList<VectorBlock>(blocks.size)
        var total = 0
        for (block in blocks) {
            var keepCount = 0
            for (i in 0 until block.size) {
                if (block.ids[i] !in removedIds) keepCount++
            }
            when (keepCount) {
                0 -> continue
                block.size -> {
                    kept.add(block)
                    total += keepCount
                }
                else -> {
                    val newIds = LongArray(keepCount)
                    val newNorms = DoubleArray(keepCount)
                    val newSigs = LongArray(keepCount * signatureWords)
                    val newVals = FloatArray(keepCount * dimensions)
                    var out = 0
                    for (i in 0 until block.size) {
                        if (block.ids[i] in removedIds) continue
                        newIds[out] = block.ids[i]
                        newNorms[out] = block.norms[i]
                        System.arraycopy(block.signatures, i * signatureWords, newSigs, out * signatureWords, signatureWords)
                        System.arraycopy(block.values, i * dimensions, newVals, out * dimensions, dimensions)
                        out++
                    }
                    kept.add(VectorBlock(newIds, newSigs, newVals, newNorms, dimensions, signatureWords))
                    total += keepCount
                }
            }
        }
        return if (total == 0) EMPTY else VectorIndex(kept, total, dimensions, signatureWords)
    }

    /** 流式写入原始字节或浮点数组，直接构建单块扁平向量索引。 */
    class Builder(initialCapacity: Int = 64, expectedDimensions: Int = 0) {
        private var capacity = initialCapacity.coerceAtLeast(16)
        private var ids = LongArray(capacity)
        private var norms = DoubleArray(capacity)
        private var dimensions = expectedDimensions
        private var signatureWords = if (expectedDimensions > 0) (expectedDimensions + 63) ushr 6 else 0
        private var signatures = if (signatureWords > 0) LongArray(capacity * signatureWords) else LongArray(0)
        private var values = if (dimensions > 0) FloatArray(capacity * dimensions) else FloatArray(0)
        private var size = 0

        /**
         * 直接将 SQLite 小端 Float32 BLOB 解码到连续数组，避免逐行分配 FloatArray。
         * @param id 事实 ID（调用方按升序写入）。
         * @param bytes 数据库中的向量字节。
         * @return 校验有效并写入成功时为真。
         */
        fun addFromLittleEndianBytes(id: Long, bytes: ByteArray): Boolean {
            if (bytes.isEmpty() || bytes.size % Float.SIZE_BYTES != 0) return false
            val dim = bytes.size / Float.SIZE_BYTES
            if (!prepareDimension(dim)) return false
            ensureCapacity(size + 1)
            val valOffset = size * dim
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values, valOffset, dim)
            return finishCurrent(id, valOffset)
        }

        /**
         * 校验并写入一条 FloatArray 向量。
         * @param id 事实 ID（调用方按升序写入）。
         * @param vector 原始浮点向量。
         * @return 校验有效并写入成功时为真。
         */
        fun add(id: Long, vector: FloatArray): Boolean {
            val dim = vector.size
            if (dim == 0 || !prepareDimension(dim)) return false
            ensureCapacity(size + 1)
            val valOffset = size * dim
            System.arraycopy(vector, 0, values, valOffset, dim)
            return finishCurrent(id, valOffset)
        }

        /** 生成单个扁平块，无有效向量时返回空。 */
        fun buildBlock(): VectorBlock? {
            if (size == 0) return null
            val finalIds = if (size == ids.size) ids else ids.copyOf(size)
            val finalNorms = if (size == norms.size) norms else norms.copyOf(size)
            val finalSigs = if (size * signatureWords == signatures.size) signatures else signatures.copyOf(size * signatureWords)
            val finalVals = if (size * dimensions == values.size) values else values.copyOf(size * dimensions)
            return VectorBlock(finalIds, finalSigs, finalVals, finalNorms, dimensions, signatureWords)
        }

        /** 生成完整的不可变向量索引。 */
        fun build(): VectorIndex {
            val block = buildBlock() ?: return EMPTY
            return VectorIndex(listOf(block), block.size, block.dimensions, block.signatureWords)
        }

        /** 初始化或核对向量维度。 */
        private fun prepareDimension(dim: Int): Boolean {
            if (dimensions == 0) {
                dimensions = dim
                signatureWords = (dim + 63) ushr 6
                signatures = LongArray(capacity * signatureWords)
                values = FloatArray(capacity * dimensions)
                return true
            }
            return dimensions == dim
        }

        /** 校验刚写入的槽位是否有限非零，并计算范数与 1-bit 符号签名。 */
        private fun finishCurrent(id: Long, valOffset: Int): Boolean {
            val sigOffset = size * signatureWords
            for (w in 0 until signatureWords) signatures[sigOffset + w] = 0L
            var squared = 0.0
            for (i in 0 until dimensions) {
                val value = values[valOffset + i]
                if (!value.isFinite()) return false
                squared += value.toDouble() * value
                if (value >= 0f) {
                    val word = sigOffset + (i ushr 6)
                    signatures[word] = signatures[word] or (1L shl (i and 63))
                }
            }
            if (squared == 0.0) return false
            ids[size] = id
            norms[size] = sqrt(squared)
            size++
            return true
        }

        /** 成倍扩容扁平缓冲区。 */
        private fun ensureCapacity(required: Int) {
            if (required <= capacity) return
            val next = maxOf(required, capacity * 2)
            ids = ids.copyOf(next)
            norms = norms.copyOf(next)
            signatures = signatures.copyOf(next * signatureWords)
            values = values.copyOf(next * dimensions)
            capacity = next
        }
    }

    companion object {
        val EMPTY = VectorIndex(emptyList(), 0, 0, 0)

        /** 将多块增量向量按事实 ID 升序压实为单一连续块。 */
        private fun compact(blocks: List<VectorBlock>, total: Int, dimensions: Int, signatureWords: Int): VectorIndex {
            val ids = LongArray(total)
            val norms = DoubleArray(total)
            val sigs = LongArray(total * signatureWords)
            val vals = FloatArray(total * dimensions)
            val cursors = IntArray(blocks.size)
            for (out in 0 until total) {
                var bestBlock = -1
                var bestId = Long.MAX_VALUE
                for (b in blocks.indices) {
                    val pos = cursors[b]
                    val block = blocks[b]
                    if (pos < block.size) {
                        val candidateId = block.ids[pos]
                        if (bestBlock == -1 || candidateId < bestId) {
                            bestBlock = b
                            bestId = candidateId
                        }
                    }
                }
                val block = blocks[bestBlock]
                val pos = cursors[bestBlock]++
                ids[out] = block.ids[pos]
                norms[out] = block.norms[pos]
                System.arraycopy(block.signatures, pos * signatureWords, sigs, out * signatureWords, signatureWords)
                System.arraycopy(block.values, pos * dimensions, vals, out * dimensions, dimensions)
            }
            return VectorIndex(listOf(VectorBlock(ids, sigs, vals, norms, dimensions, signatureWords)), total, dimensions, signatureWords)
        }
    }
}

/**
 * 在扁平向量索引上用 O(N) 桶计数完成 1-bit 汉明初筛，相同距离按事实 ID 升序截断。
 * @param query 具有符号签名的查询向量。
 * @param index 扁平向量索引。
 * @param limit 保留的最大候选数，须为正整数。
 * @return 初筛候选的位置索引；维度不匹配返回空结果，任务中断返回 null。
 */
internal fun hammingCandidates(
    query: SearchVector,
    index: VectorIndex,
    limit: Int,
): VectorShortlist? {
    if (index.count == 0 || limit <= 0 || query.values.size != index.dimensions) {
        return VectorShortlist(IntArray(0), IntArray(0), 0)
    }
    val blocks = index.blocks
    val qSig = query.signature
    val words = index.signatureWords
    val maxDist = words * Long.SIZE_BITS
    val counts = IntArray(maxDist + 1)

    if (blocks.size == 1) {
        val block = blocks[0]
        val n = block.size
        val distances = ShortArray(n)
        if (!computeBlockDistances(block, qSig, words, distances, 0, counts)) return null
        val target = minOf(limit, n)
        var strict = 0
        var cutoff = 0
        for (d in 0..maxDist) {
            if (strict + counts[d] >= target) {
                cutoff = d
                break
            }
            strict += counts[d]
        }
        var boundaryRemaining = target - strict
        val outBlocks = IntArray(target)
        val outLocals = IntArray(target)
        var outSize = 0
        for (i in 0 until n) {
            val d = distances[i].toInt()
            if (d < cutoff) {
                outLocals[outSize++] = i
            } else if (d == cutoff && boundaryRemaining > 0) {
                outLocals[outSize++] = i
                boundaryRemaining--
            }
        }
        return VectorShortlist(outBlocks, outLocals, outSize)
    }

    val total = index.count
    val distances = ShortArray(total)
    var base = 0
    for (block in blocks) {
        if (!computeBlockDistances(block, qSig, words, distances, base, counts)) return null
        base += block.size
    }
    val target = minOf(limit, total)
    var strict = 0
    var cutoff = 0
    for (d in 0..maxDist) {
        if (strict + counts[d] >= target) {
            cutoff = d
            break
        }
        strict += counts[d]
    }
    val boundaryCount = counts[cutoff]
    val boundaryNeed = target - strict
    val outBlocks = IntArray(target)
    val outLocals = IntArray(target)
    var outSize = 0
    val tieIds = LongArray(boundaryCount)
    val tieBlocks = IntArray(boundaryCount)
    val tieLocals = IntArray(boundaryCount)
    var tieSize = 0
    base = 0
    for (b in blocks.indices) {
        val block = blocks[b]
        for (i in 0 until block.size) {
            val d = distances[base + i].toInt()
            if (d < cutoff) {
                outBlocks[outSize] = b
                outLocals[outSize] = i
                outSize++
            } else if (d == cutoff) {
                tieIds[tieSize] = block.ids[i]
                tieBlocks[tieSize] = b
                tieLocals[tieSize] = i
                tieSize++
            }
        }
        base += block.size
    }
    if (boundaryNeed > 0 && tieSize > 0) {
        val order = IntArray(tieSize) { it }
        sortIndicesById(order, tieIds, 0, tieSize - 1)
        val take = minOf(boundaryNeed, tieSize)
        for (k in 0 until take) {
            val idx = order[k]
            outBlocks[outSize] = tieBlocks[idx]
            outLocals[outSize] = tieLocals[idx]
            outSize++
        }
    }
    return VectorShortlist(outBlocks, outLocals, outSize)
}

/**
 * 计算单个连续块中每条向量与查询签名的汉明距离并累加直方图。
 * @return 完成计算返回真，线程中断时提前返回假。
 */
private fun computeBlockDistances(
    block: VectorBlock,
    qSig: LongArray,
    words: Int,
    distances: ShortArray,
    distOffset: Int,
    counts: IntArray,
): Boolean {
    val n = block.size
    val sigs = block.signatures
    if (words == 8) {
        val q0 = qSig[0]
        val q1 = qSig[1]
        val q2 = qSig[2]
        val q3 = qSig[3]
        val q4 = qSig[4]
        val q5 = qSig[5]
        val q6 = qSig[6]
        val q7 = qSig[7]
        var offset = 0
        for (i in 0 until n) {
            if ((i and 1023) == 0 && Thread.currentThread().isInterrupted) return false
            val d = java.lang.Long.bitCount(q0 xor sigs[offset]) +
                java.lang.Long.bitCount(q1 xor sigs[offset + 1]) +
                java.lang.Long.bitCount(q2 xor sigs[offset + 2]) +
                java.lang.Long.bitCount(q3 xor sigs[offset + 3]) +
                java.lang.Long.bitCount(q4 xor sigs[offset + 4]) +
                java.lang.Long.bitCount(q5 xor sigs[offset + 5]) +
                java.lang.Long.bitCount(q6 xor sigs[offset + 6]) +
                java.lang.Long.bitCount(q7 xor sigs[offset + 7])
            distances[distOffset + i] = d.toShort()
            counts[d]++
            offset += 8
        }
        return true
    }
    var offset = 0
    for (i in 0 until n) {
        if ((i and 1023) == 0 && Thread.currentThread().isInterrupted) return false
        var d = 0
        for (w in 0 until words) d += java.lang.Long.bitCount(qSig[w] xor sigs[offset + w])
        distances[distOffset + i] = d.toShort()
        counts[d]++
        offset += words
    }
    return true
}

/** 原地按对应 ID 升序排列边界并列项索引。 */
private fun sortIndicesById(order: IntArray, ids: LongArray, left: Int, right: Int) {
    if (left >= right) return
    val pivot = ids[order[(left + right) ushr 1]]
    var i = left
    var j = right
    while (i <= j) {
        while (ids[order[i]] < pivot) i++
        while (ids[order[j]] > pivot) j--
        if (i <= j) {
            val tmp = order[i]
            order[i] = order[j]
            order[j] = tmp
            i++
            j--
        }
    }
    if (left < j) sortIndicesById(order, ids, left, j)
    if (i < right) sortIndicesById(order, ids, i, right)
}

/**
 * 在扁平向量索引上用 4 路展开的 Float32 点积计算余弦精排，仅保留前 12 条。
 * @param query 通过校验的查询向量。
 * @param index 扁平向量索引。
 * @param shortlist 可选的初筛候选位置；为空时精确扫描全部向量。
 * @return 通过相似度门槛且按原始分数降序、ID 升序排列的有限候选。
 */
internal fun vectorRanks(
    query: SearchVector,
    index: VectorIndex,
    shortlist: VectorShortlist? = null,
): List<FactRank> {
    if (index.count == 0 || query.values.size != index.dimensions) return emptyList()
    val qValues = query.values
    val qNorm = query.norm
    val dim = index.dimensions
    val limit4 = dim - 3
    val topIds = LongArray(ROUTE_LIMIT)
    val topScores = DoubleArray(ROUTE_LIMIT)
    var topSize = 0
    val blocks = index.blocks

    if (shortlist != null) {
        val blockIndices = shortlist.blockIndices
        val localIndices = shortlist.localIndices
        val count = shortlist.size
        for (idx in 0 until count) {
            if ((idx and 255) == 0 && Thread.currentThread().isInterrupted) return emptyList()
            val block = blocks[blockIndices[idx]]
            val local = localIndices[idx]
            val score = cosineScore(qValues, qNorm, block.values, local * dim, dim, limit4, block.norms[local])
            if (score >= VECTOR_SIMILARITY_MIN) {
                topSize = insertTopRank(topIds, topScores, topSize, block.ids[local], score)
            }
        }
    } else {
        for (block in blocks) {
            val values = block.values
            val norms = block.norms
            val ids = block.ids
            var base = 0
            for (local in 0 until block.size) {
                if ((local and 255) == 0 && Thread.currentThread().isInterrupted) return emptyList()
                val score = cosineScore(qValues, qNorm, values, base, dim, limit4, norms[local])
                if (score >= VECTOR_SIMILARITY_MIN) {
                    topSize = insertTopRank(topIds, topScores, topSize, ids[local], score)
                }
                base += dim
            }
        }
    }
    return List(topSize) { rank -> FactRank(topIds[rank], rank + 1, topScores[rank]) }
}

/** 4 路展开的 Float32 点积与精确余弦归一化。 */
private fun cosineScore(
    q: FloatArray,
    qNorm: Double,
    values: FloatArray,
    base: Int,
    dim: Int,
    limit4: Int,
    docNorm: Double,
): Double {
    var s0 = 0f
    var s1 = 0f
    var s2 = 0f
    var s3 = 0f
    var k = 0
    while (k < limit4) {
        s0 += q[k] * values[base + k]
        s1 += q[k + 1] * values[base + k + 1]
        s2 += q[k + 2] * values[base + k + 2]
        s3 += q[k + 3] * values[base + k + 3]
        k += 4
    }
    var dot = s0 + s1 + s2 + s3
    while (k < dim) {
        dot += q[k] * values[base + k]
        k++
    }
    return (dot.toDouble() / (docNorm * qNorm)).coerceIn(-1.0, 1.0)
}

/** 将候选插入固定长度有序前 K 数组（按分数降序、ID 升序）。 */
internal fun insertTopRank(
    topIds: LongArray,
    topScores: DoubleArray,
    currentSize: Int,
    id: Long,
    score: Double,
): Int {
    val capacity = topIds.size
    if (currentSize == capacity) {
        val lastScore = topScores[capacity - 1]
        if (score < lastScore || (score == lastScore && id >= topIds[capacity - 1])) return currentSize
    }
    val nextSize = if (currentSize < capacity) currentSize + 1 else capacity
    var pos = nextSize - 1
    while (pos > 0) {
        val prevScore = topScores[pos - 1]
        if (score < prevScore || (score == prevScore && id > topIds[pos - 1])) break
        topScores[pos] = prevScore
        topIds[pos] = topIds[pos - 1]
        pos--
    }
    topIds[pos] = id
    topScores[pos] = score
    return nextSize
}
