package com.duoravens.charactermemory.perf

import android.content.Context
import android.os.Build
import android.os.CancellationSignal
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.duoravens.charactermemory.CharacterMemory
import com.duoravens.charactermemory.db.CharacterDb
import com.duoravens.charactermemory.db.FactTable
import com.duoravens.charactermemory.embedding.openFactEmbedder
import com.duoravens.charactermemory.fact.SearchVector
import com.duoravens.charactermemory.fact.VECTOR_SHORTLIST_LIMIT
import com.duoravens.charactermemory.fact.VECTOR_SHORTLIST_THRESHOLD
import com.duoravens.charactermemory.fact.hammingCandidates
import com.duoravens.charactermemory.fact.vectorRanks
import com.duoravens.charactermemory.initializeMemoryFixture
import com.duoravens.charactermemory.model.FactRank
import com.duoravens.charactermemory.model.FactVectorStatus
import com.duoravens.charactermemory.model.MessageContent
import com.duoravens.charactermemory.model.NewMessage
import com.duoravens.charactermemory.model.RecallLane
import com.duoravens.charactermemory.model.RecallStage
import com.duoravens.charactermemory.model.Role
import com.duoravens.llm.ILlmClient
import com.duoravens.llm.LlmCompletion
import com.duoravens.llm.LlmRequest
import com.duoravens.text.NonBlankText
import java.io.File
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val WARM_UP_QUERY = "我们聊聊平时记下来的那些事情。"

/** 在独立测试库中运行正式召回，将逐条观测写入宿主脚本指定的缓存目录。 */
@RunWith(AndroidJUnit4::class)
class RecallEvalProbeTest {
    /** 一次评测所需的查询与已校验的近期消息。 */
    private data class QueryCase(val row: JSONObject, val query: NonBlankText, val recent: List<NewMessage>)

    /** 仅在传入专用数据集目录时离线构建语料、预热并测量全部用例。 */
    @Test
    fun evaluatesRecall() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val arguments = InstrumentationRegistry.getArguments()
        val directory = arguments.getString("recallEval")
        assumeTrue("仅在传入 recallEval 数据集时执行", directory != null)
        require(directory != null && Regex("recall-eval-[a-f0-9]{32}").matches(directory))
        val noiseCount = requireNotNull(arguments.getString("noiseCount")).toInt()
        require(noiseCount >= 0)
        val workspace = File(context.cacheDir, directory)
        val messages = readArray(workspace, "message.json")
        val facts = readArray(workspace, "facts.json")
        val statuses = (0 until facts.length()).associate { index ->
            val location = "facts.json 第 ${index + 1} 条"
            val row = facts.optJSONObject(index) ?: error("$location 须为对象")
            val id = integer(row.opt("id") ?: JSONObject.NULL, "$location id")
            id to row.optString("status", "CURRENT")
        }
        val caseRows = readArray(workspace, "queries.json")
        require(caseRows.length() > 0) { "queries.json 必须包含至少一个用例" }
        val maxTime = (0 until messages.length()).maxOfOrNull { index ->
            val location = "message.json 第 ${index + 1} 条"
            val row = messages.optJSONObject(index) ?: error("$location 须为对象")
            integer(row.opt("createdAt") ?: JSONObject.NULL, "$location createdAt")
        } ?: 0L
        val ids = hashSetOf<String>()
        val queries = List(caseRows.length()) { index ->
            val row = caseRows.optJSONObject(index) ?: error("queries.json 第 ${index + 1} 条须为对象")
            parseCase(row, index, statuses, ids, maxTime)
        }
        val searchableCount = statuses.count { it.value != "CORRECTED" } + noiseCount
        val base = File(workspace, "base.db")
        val isolated = File(workspace, "case.db")
        val extraction = AtomicBoolean()
        val client = object : ILlmClient {
            /**
             * 拒绝评测中出现的模型请求，并标记整次运行失败。
             * @param request 触发的模型请求。
             * @param cancellation 请求取消信号。
             * @param collectMetrics 是否采集模型指标。
             * @param checkedInputTokens 已验证的输入 token 数。
             * @return 始终以异常终止，没有模型结果。
             */
            override fun complete(request: LlmRequest, cancellation: CancellationSignal?, collectMetrics: Boolean,
                                  checkedInputTokens: Int?): LlmCompletion {
                extraction.set(true)
                error("离线召回评测意外触发模型请求")
            }
        }

        try {
            addNoise(facts, statuses.keys.maxOrNull() ?: 0L, noiseCount)
            initializeMemoryFixture(context, base.path) { asset ->
                when (asset.substringAfterLast('/')) {
                    "message.json" -> messages.toString()
                    "facts.json" -> facts.toString()
                    else -> error("未知预置资产 $asset")
                }
            }.getOrThrow()
            val ready = CompletableFuture<FactVectorStatus>()
            val started = System.nanoTime()
            val vectorMs = CharacterMemory.open(context, base.path, factClient = client, onVectorStatus = { status ->
                if (status != FactVectorStatus.BUILDING) ready.complete(status)
            }).getOrThrow().use { memory ->
                val timeoutMs = maxOf(90_000L, 60_000L + searchableCount * 400L)
                val status = try {
                    ready.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (failure: TimeoutException) {
                    throw IllegalStateException("等待 $searchableCount 条端侧向量就绪超时（$timeoutMs 毫秒）", failure)
                }
                check(status == FactVectorStatus.READY) { "本地向量模型不可用或向量回填失败" }
                check(memory.awaitPreloadedCorpus()) { "向量回填后的语料未就绪" }
                (System.nanoTime() - started) / 1_000_000.0
            }
            val (embeddingVersion, vectorDimensions) = openFactEmbedder(context).use { embedder ->
                val vector = checkNotNull(embedder.embed(WARM_UP_QUERY, true, limitLockWait = false)) { "本地模型查询预热失败" }
                embedder.version to vector.size
            }
            CharacterDb(context, base.path).use { db ->
                db.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                    check(cursor.moveToFirst() && cursor.getInt(0) == 0) { "评测语料快照未就绪" }
                }
            }

            val observations = JSONArray()
            val openStarted = System.nanoTime()
            val preloadMs = CharacterMemory.open(context, base.path, factClient = client).getOrThrow().use { baseMemory ->
                val preload = warm(baseMemory, searchableCount, openStarted)
                for (case in queries) {
                    val observation = if (case.recent.isEmpty()) observe(baseMemory, case) else {
                        base.copyTo(isolated)
                        try {
                            CharacterMemory.open(context, isolated.path, factClient = client).getOrThrow().use { memory ->
                                memory.appendMessages(case.recent).getOrThrow()
                                warm(memory, searchableCount, System.nanoTime())
                                observe(memory, case)
                            }
                        } finally {
                            context.deleteDatabase(isolated.path)
                        }
                    }
                    check(!extraction.get()) { "用例 ${case.row.getString("id")} 意外触发模型请求" }
                    observations.put(observation)
                }
                preload
            }
            if (searchableCount > VECTOR_SHORTLIST_THRESHOLD) compareVectorSearch(context, base, observations)
            check(!extraction.get()) { "评测会话意外触发模型请求" }
            val meta = JSONObject().put("runAtEpochMs", System.currentTimeMillis())
                .put("deviceModel", Build.MODEL).put("android", Build.VERSION.RELEASE).put("apiLevel", Build.VERSION.SDK_INT)
                .put("abi", Build.SUPPORTED_ABIS.first()).put("baseFactCount", statuses.size).put("noiseCount", noiseCount)
                .put("totalFactCount", facts.length()).put("searchableFactCount", searchableCount)
                .put("readyVectorCount", searchableCount).put("preloadMs", preloadMs).put("vectorBuildMs", vectorMs)
                .put("embeddingVersion", embeddingVersion).put("vectorDimensions", vectorDimensions)
                .put("recallWaitPolicy", "complete")
            File(workspace, "observations.json").writeText(JSONObject().put("meta", meta).put("cases", observations).toString())
        } finally {
            context.deleteDatabase(isolated.path)
            context.deleteDatabase(base.path)
        }
    }

    /**
     * 打开预先通过宿主机语法校验的输入数组。
     * @param workspace 本次运行的设备缓存目录。
     * @param name 输入文件名。
     * @return 输入数组。
     */
    private fun readArray(workspace: File, name: String): JSONArray = try {
        JSONArray(File(workspace, name).readText())
    } catch (failure: Exception) {
        throw IllegalArgumentException("$name 无法读取为 JSON 数组", failure)
    }

    /**
     * 验证单个用例的标识、事实引用和上下文轮次。
     * @param row 用例输入对象。
     * @param index 用例在文件中的零基位置。
     * @param statuses 基础事实 ID 与状态。
     * @param ids 已使用的用例标识。
     * @param maxTime 基础历史的最大时间戳。
     * @return 可供正式召回的用例及上下文。
     */
    private fun parseCase(row: JSONObject, index: Int, statuses: Map<Long, String>, ids: MutableSet<String>,
                          maxTime: Long): QueryCase {
        val label = "queries.json 第 ${index + 1} 条"
        val id = requiredText(row, "id", label)
        val location = "queries.json [$id]"
        require(ids.add(id)) { "$location 用例标识重复" }
        requiredText(row, "category", location)
        val query = requireNotNull(NonBlankText.parse(requiredText(row, "query", location)))
        val expected = factIds(row, "expectedFactIds", location)
        val forbidden = if (row.has("forbiddenFactIds")) factIds(row, "forbiddenFactIds", location) else emptySet()
        for (factId in expected + forbidden) require(factId in statuses) { "$location 引用了不存在的事实 $factId" }
        for (factId in expected) require(statuses[factId] != "CORRECTED") { "$location 期望事实 $factId 已纠正" }
        require(expected.intersect(forbidden).isEmpty()) { "$location 期望与禁用事实重叠" }
        require(!row.has("note") || row.get("note") is String) { "$location note 须为字符串" }
        val recent = if (row.has("recentMessages")) row.optJSONArray("recentMessages")
            ?: error("$location recentMessages 须为数组") else JSONArray()
        require(recent.length() % 2 == 0) { "$location 近期上下文须为完整轮次" }
        var lastTime = maxTime
        val messages = List(recent.length()) { position ->
            val message = recent.optJSONObject(position) ?: error("$location 近期消息须为对象")
            val role = if (position % 2 == 0) Role.USER else Role.ASSISTANT
            require(message.opt("role") == role.name) { "$location 近期上下文须按 USER、ASSISTANT 交替" }
            val content = requireNotNull(NonBlankText.parse(requiredText(message, "text", location)))
            val at = if (message.has("createdAt")) integer(message.get("createdAt"), "$location createdAt") else {
                require(lastTime < Long.MAX_VALUE) { "$location 无法为近期消息递增补齐 createdAt" }
                lastTime + 1
            }
            lastTime = maxOf(lastTime, at)
            NewMessage(MessageContent(role, content, at))
        }
        require((0 until recent.length()).sumOf { recent.getJSONObject(it).getString("text").length + 32L } < 8_000L) {
            "$location 近期上下文字符开销须低于 8,000"
        }
        return QueryCase(row, query, messages)
    }

    /**
     * 读取必填正文。
     * @param row 来源对象。
     * @param field 字段名。
     * @param location 出错时显示的位置。
     * @return 非空白字符串。
     */
    private fun requiredText(row: JSONObject, field: String, location: String): String {
        val value = row.opt(field)
        require(value is String && value.isNotBlank()) { "$location $field 须为非空字符串" }
        return value
    }

    /**
     * 验证事实引用列表的形状及唯一性。
     * @param row 用例输入对象。
     * @param field 字段名。
     * @param location 出错时显示的位置。
     * @return 唯一正整数 ID 集合。
     */
    private fun factIds(row: JSONObject, field: String, location: String): Set<Long> {
        val values = row.optJSONArray(field) ?: error("$location $field 须为数组")
        return buildSet {
            for (index in 0 until values.length()) {
                val id = integer(values.get(index), "$location $field")
                require(id > 0 && add(id)) { "$location $field 须包含无重复的正整数" }
            }
        }
    }

    /**
     * 验证 JSON 字段为可表示的整数。
     * @param value JSON 字段的原始值。
     * @param location 出错时显示的位置。
     * @return 整数值。
     */
    private fun integer(value: Any, location: String): Long {
        require(value is Int || value is Long) { "$location 须为整数" }
        return (value as Number).toLong()
    }

    /**
     * 以固定种子追加无来源、无时间的中文干扰事实。
     * @param facts 可追加事实数组。
     * @param maxId 基础事实最大标识。
     * @param count 追加条数。
     */
    private fun addNoise(facts: JSONArray, maxId: Long, count: Int) {
        require(maxId < Long.MAX_VALUE - count) { "facts.json 的 ID 空间不足以追加 $count 条干扰事实" }
        if (count == 0) return
        val patterns = listOf(
            listOf("做{a}时，用户习惯用{b}{c}。",
                "木雕、竹编、蜡封、拓印、掐丝、装裱、皮雕、贝壳画", "尖锥、卡尺、米浆、软刷、木槌、砂纸、压板、细线",
                "先试一块样片、修平接缝、确认边缘形状、固定底座、清理残屑、测出宽度、给操作面做记号、把接头收齐"),
            listOf("出门观赏{a}前，用户会查{b}，再把{c}装进包。",
                "候鸟、海浪、晨雾、流星、沙丘、萤火、石窟、冰瀑", "潮位、开放时段、能见度、月相、天气预警、入口位置、云量、方位角",
                "三脚架、防水罩、测光表、望远镜、反光绳、密封盒、指南针、替换电池"),
            listOf("家里的{a}清理过后，用户通常把{b}放在{c}。",
                "纱窗、冰柜、浴缸、锅灶、门框、日历架、换气扇、洗衣槽", "黏尘滚筒、橡皮刮水器、旧抹布、窄柄刷、吸水海绵、棉手套、洗涤剂、备用滤芯",
                "小推车底层、洗衣台下面、铁架最底格、门后挂钩、洗手池左边、收纳桶盖上、壁柜第二层、储物箱右格"),
            listOf("用户觉得{a}配{b}吃起来{c}，点单时会确认这一搭配。",
                "荞麦饼、蒸芋头、莲子羹、炖冬瓜、黑麦包、烤茄子、青豌豆、米布丁", "烟熏盐、胡椒碎、迷迭香、酸梅汁、鲜薄荷、杏仁碎、白芝麻、陈醋",
                "清爽、层次分明、有一点回甘、咸味刚好、口感更丰富、不容易腻、香味特别、尾味柔和"),
            listOf("每逢{a}，用户会请同伴{b}，然后当面确认{c}。",
                "骑行集合、旧物交换、画展布置、球赛报名、楼栋义卖、周末桌游、公益剪发、室内攀岩", "做个记号、先问负责人、带一份备件、把电话转告其他人、留一个名额、查看群里的说明、提前清点物资、补一张登记表",
                "签到时间、借用数量、集合楼层、到场人数、器材归还方式、临时联络方式、入口编号、领用顺序"),
            listOf("听到{a}连续响起，用户会检查{b}，确认{c}再继续手头的事。",
                "门禁提示、洗碗机、快递柜提示音、耳机提示音、工作室蜂鸣器、电梯提示音、面包机提示音、自动浇水器", "开关面板、电源接头、侧面的灯、状态码、电量显示、计时器、周围有没有人、连接状态",
                "操作已结束、提示已经清除、设备仍在线、线路正常、周围有人接应、设定有保存、主机已经锁好、备用开关能用"),
            listOf("用户在{a}的练习记录里写下{b}，下次准备重点纠正{c}。",
                "跳绳、投壶、乒乓球、滑板、八段锦、踢毽子、短跑、单杠", "动作要点、热身次序、教练的手势、计数方法、练习强度、起手方向、站位距离、发力提醒",
                "重心不稳、换步太急、发力过猛、呼吸乱了、动作幅度太小、视线偏低、收尾拖长、站位过窄"),
        )
        val corpus = buildList {
            for ((template, first, second, third) in patterns) {
                for (a in first.split('、')) for (b in second.split('、')) for (c in third.split('、')) {
                    add(template.replace("{a}", a).replace("{b}", b).replace("{c}", c))
                }
            }
        }.shuffled(Random(813))
        for (position in 0 until count) {
            val sentence = corpus[position % corpus.size]
            val text = if (position < corpus.size) sentence else sentence + "这条记在第 ${position / corpus.size + 1} 本札记。"
            facts.put(JSONObject().put("id", maxId + position + 1).put("status", "CURRENT").put("text", text))
        }
    }

    /**
     * 用同一查询向量比较全量精确排名与 1-bit 初筛后的精排。
     * @param context 设备测试上下文。
     * @param base 已构建向量的基础库。
     * @param observations 已记录的生产召回观测，追加参考候选。
     */
    private fun compareVectorSearch(context: Context, base: File, observations: JSONArray) {
        openFactEmbedder(context).use { embedder ->
            val index = CharacterDb(context, base.path).use { db ->
                checkNotNull(FactTable(db).readRecallCorpus(db.readableDatabase, embedder.version).getOrThrow()).vectors
            }
            check(index.count > VECTOR_SHORTLIST_THRESHOLD)
            for (position in 0 until observations.length()) {
                val row = observations.getJSONObject(position)
                val query = row.getString("effectiveQuery")
                if (query.isBlank() || !row.isNull("skipReason")) continue
                val queryVector = checkNotNull(embedder.embed(query, true, limitLockWait = false)) { "向量对照查询编码失败" }
                val encoded = checkNotNull(SearchVector.build(queryVector))
                val shortlist = checkNotNull(hammingCandidates(encoded, index, VECTOR_SHORTLIST_LIMIT))
                row.put("vectorReference", JSONObject()
                    .put("exact", ranks(vectorRanks(encoded, index)))
                    .put("shortlist", ranks(vectorRanks(encoded, index, shortlist))))
            }
        }
    }

    /**
     * 等待热语料，预热正式路径并校验其能读取全部向量。
     * @param memory 正在评测的会话。
     * @param count 应可检索且有向量的事实数。
     * @param started 开始预加载时的单调时钟纳秒值。
     * @return 预加载耗时，单位为毫秒。
     */
    private fun warm(memory: CharacterMemory, count: Int, started: Long): Double {
        check(memory.awaitPreloadedCorpus()) { "召回语料预加载失败" }
        val preloadMs = (System.nanoTime() - started) / 1_000_000.0
        val probe = checkNotNull(NonBlankText.parse(WARM_UP_QUERY))
        var vectorReady = count == 0
        repeat(3) {
            val recall = memory.getReplyContextWithCompleteRecall(probe, probe.value.length).getOrThrow().recall
            vectorReady = vectorReady || (recall?.timing?.vectorCount == count && recall.vector != null)
        }
        check(vectorReady) { "预热阶段未观察到完整的 $count 条向量" }
        return preloadMs
    }

    /**
     * 在正式会话入口执行单轮召回并保留原始诊断。
     * @param memory 预热完成的隔离会话或基础会话。
     * @param case 待评测用例。
     * @return 可由宿主机聚合的观测记录。
     */
    private fun observe(memory: CharacterMemory, case: QueryCase): JSONObject {
        val started = System.nanoTime()
        val reply = memory.getReplyContextWithCompleteRecall(case.query, case.query.value.length).getOrThrow()
        val elapsed = (System.nanoTime() - started) / 1_000_000.0
        val recall = requireNotNull(reply.recall)
        check(recall.skipReason != null || recall.bm25 != null && recall.vector != null) {
            "用例 ${case.row.getString("id")} 的召回支路执行失败"
        }
        return JSONObject(case.row.toString())
            .put("effectiveQuery", recall.query).put("selectedFactIds", JSONArray(reply.facts.map { it.id }))
            .put("rawMessageIds", JSONArray(reply.messages.map { it.id.value }))
            .put("bm25", ranks(recall.bm25)).put("vector", ranks(recall.vector)).put("elapsedMs", elapsed)
            .put("bm25Returned", recall.bm25 != null).put("vectorReturned", recall.vector != null)
            .apply {
                recall.timing?.phases?.forEach { phase ->
                    val start = phase.startedNanos
                    val end = phase.endedNanos
                    if (phase.stage == RecallStage.ROUTE && start != null && end != null) {
                        val field = if (phase.lane == RecallLane.BM25) "bm25ElapsedMs" else "vectorElapsedMs"
                        put(field, (end - start) / 1_000_000.0)
                    }
                }
            }
            .put("skipReason", recall.skipReason?.name ?: JSONObject.NULL)
            .put("usedVectorShortlist", recall.timing?.usedVectorShortlist ?: JSONObject.NULL)
            .put("vectorCount", recall.timing?.vectorCount ?: JSONObject.NULL)
            .put("omitted", JSONObject().apply { recall.omitted.forEach { (id, reason) -> put(id.toString(), reason) } })
    }

    /**
     * 保留正式候选的原始排名和分数。
     * @param facts 及时返回的事实候选，未返回时为空值。
     * @return 候选数组。
     */
    private fun ranks(facts: List<FactRank>?): JSONArray = JSONArray().apply {
        facts.orEmpty().forEach { put(JSONObject().put("id", it.id).put("rank", it.rank).put("score", it.score)) }
    }
}
