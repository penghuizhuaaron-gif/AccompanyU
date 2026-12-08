package com.duoravens.llm

import android.content.Context
import android.os.CancellationSignal
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 调用 DeepSeek 的 chat/completions 接口，使用 [apiKey] 进行身份验证。
 *
 * @param initialApiKey 初始 Bearer 令牌，会去掉首尾空白。
 * @param context 用于读取设备端 tokenizer 的应用上下文。
 */
class DeepSeekClient(
    initialApiKey: String,
    context: Context? = null,
) : ILlmClient {
    /** 向 DeepSeek 发送请求时使用的 Bearer 令牌。 */
    @Volatile var apiKey: String = initialApiKey.trim()

    private val tokenCounter = context?.let { app ->
        val assets = (app.applicationContext ?: app).assets
        DeepSeekTokenCounter { assets.open("deepseek-tokenizer/flash-1017.bin") }
    }

    /**
     * 核算模型容量，并在需要时复用核算过程中获得的精确 token 计数。
     * @param request 将发送的补全输入。
     * @param collectMetrics 是否返回精确输入 token 指标。
     * @return 容量判断与可用的精确输入量。
     */
    override fun checkContext(request: LlmRequest, collectMetrics: Boolean): LlmContextCheck {
        if (request.model != null && request.model != DEFAULT_MODEL) return LlmContextCheck(null)
        val started = if (collectMetrics) System.nanoTime() else 0L
        val available = FLASH_CONTEXT_TOKENS - (request.maxTokens ?: DEFAULT_THINKING_OUTPUT_TOKENS)
        val byteUpperBound = 256L + request.messages.sumOf { 3L * it.content.length + 16L }
        if (byteUpperBound <= available) {
            return LlmContextCheck(true, elapsedNanos = if (collectMetrics) System.nanoTime() - started else null)
        }
        val counted = try {
            tokenCounter?.count(request.messages)
        } catch (_: IOException) {
            null
        } ?: return LlmContextCheck(null, elapsedNanos = if (collectMetrics) System.nanoTime() - started else null)
        return LlmContextCheck(
            fits = counted <= available,
            inputTokens = counted.takeIf { collectMetrics },
            elapsedNanos = if (collectMetrics) System.nanoTime() - started else null,
            usedTokenizer = collectMetrics,
        )
    }

    /**
     * 执行一次 HTTP 补全请求，在收到取消信号时关闭网络连接。
     * @param request 将发送的补全请求。
     * @param cancellation 用于取消当前网络请求的信号。
     * @param collectMetrics 是否记录实际观测到的网络和 token 指标。
     * @param checkedInputTokens 此请求容量核算已经得到的精确输入量。
     * @return 正文或调用失败。会阻塞当前线程，不要在主线程调用。
     */
    override fun complete(
        request: LlmRequest,
        cancellation: CancellationSignal?,
        collectMetrics: Boolean,
        checkedInputTokens: Int?,
    ): LlmCompletion {
        if (cancellation?.isCanceled == true) return LlmCompletion.Failed("请求已取消")
        val prepared = prepareRequest(request)
        if (prepared is PreparedRequest.Invalid) return prepared.failure
        val ready = prepared as PreparedRequest.Ready
        val connection = open(ready.token)
            ?: return LlmCompletion.Failed("无法连接接口", LlmFailureKind.CONNECTION)
        return executeHttp(connection, ready.body, request.jsonResponse, cancellation, collectMetrics, checkedInputTokens)
    }

    private sealed interface PreparedRequest {
        data class Ready(val token: String, val body: String) : PreparedRequest
        data class Invalid(val failure: LlmCompletion.Failed) : PreparedRequest
    }

    /** 校验凭据、生成参数并序列化请求体。 */
    private fun prepareRequest(request: LlmRequest): PreparedRequest {
        val token = apiKey.trim()
        if (token.isBlank()) {
            Log.e(TAG, "缺少 API Key")
            return PreparedRequest.Invalid(LlmCompletion.Failed("缺少 API Key", LlmFailureKind.CONFIGURATION))
        }
        if (request.temperature?.isFinite() == false) {
            return PreparedRequest.Invalid(LlmCompletion.Failed("采样温度必须是有限数值", LlmFailureKind.CONFIGURATION))
        }
        val body = try {
            requestBody(request)
        } catch (e: JSONException) {
            Log.e(TAG, "请求体不合法：${e.message}")
            return PreparedRequest.Invalid(LlmCompletion.Failed(e.message ?: "请求体不合法", LlmFailureKind.CONFIGURATION))
        }
        return PreparedRequest.Ready(token, body)
    }

    /** 发送已准备好的 HTTP 请求、读取响应并解码结果或失败原因。 */
    private fun executeHttp(
        connection: HttpURLConnection,
        body: String,
        jsonResponse: Boolean,
        cancellation: CancellationSignal?,
        collectMetrics: Boolean,
        checkedInputTokens: Int?,
    ): LlmCompletion {
        cancellation?.setOnCancelListener(connection::disconnect)
        var written = false
        var observedStatus = 0
        val transportStart = if (collectMetrics) System.nanoTime() else 0L
        return try {
            if (cancellation?.isCanceled == true) return LlmCompletion.Failed("请求已取消")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            written = true
            val code = connection.responseCode
            if (collectMetrics) observedStatus = code
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val metrics = if (collectMetrics) requestMetrics(transportStart, code, checkedInputTokens) else null
            if (code !in 200..299) {
                parseDeepSeekHttpFailure(code, text, metrics).also { failure ->
                    Log.e(TAG, "HTTP $code (${failure.kind})")
                }
            } else {
                when (val completion = parseDeepSeekResponse(text, requireComplete = jsonResponse, metrics = metrics)) {
                    is LlmCompletion.Text -> completion
                    is LlmCompletion.Failed -> {
                        Log.e(TAG, completion.message)
                        completion.copy(kind = LlmFailureKind.INVALID_REPLY)
                    }
                }
            }
        } catch (e: IOException) {
            val metrics = if (collectMetrics) {
                requestMetrics(transportStart, observedStatus, checkedInputTokens.takeIf { written })
            } else null
            if (cancellation?.isCanceled == true) return LlmCompletion.Failed("请求已取消", metrics = metrics)
            Log.e(TAG, "补全请求失败：${e.message}")
            val kind = if (written) LlmFailureKind.READING_RESPONSE else LlmFailureKind.CONNECTION
            LlmCompletion.Failed(e.message ?: "读取响应失败", kind, metrics)
        } finally {
            cancellation?.setOnCancelListener(null)
            connection.disconnect()
        }
    }

    /**
     * 记录实际网络调用的耗时及已观察到的状态。
     * @param start HTTP 调用开始的单调时钟时间。
     * @param status 已获得的 HTTP 状态码，未获得时使用 0。
     * @param inputTokens 实际发出请求后可用的本地输入 token 数。
     * @return 交给诊断观察器的请求指标。
     */
    private fun requestMetrics(start: Long, status: Int, inputTokens: Int?): LlmRequestMetrics = LlmRequestMetrics(
        inputTokens = inputTokens,
        httpStatus = status.takeIf { it in 100..599 },
        httpElapsedNanos = System.nanoTime() - start,
    )

    /**
     * 配置发送补全请求所需的 HTTP 连接。
     * @param token 用于身份验证的 Bearer 令牌。
     * @return 配置好的连接，由调用方关闭。配置失败时返回 null。
     */
    private fun open(token: String): HttpURLConnection? {
        return try {
            val url = URL(BASE_URL.trimEnd('/') + "/chat/completions")
            (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        } catch (e: IOException) {
            Log.e(TAG, "无法连接接口：${e.message}")
            null
        }
    }

    /**
     * 按 DeepSeek 接口的格式序列化补全请求。
     *
     * @param request 消息及可选生成参数。
     * @return 请求体的 JSON 文本。
     */
    private fun requestBody(request: LlmRequest): String {
        val root = JSONObject()
        root.put("model", request.model ?: DEFAULT_MODEL)
        val messageArray = JSONArray()
        request.messages.forEach { message ->
            val item = JSONObject()
            item.put("role", message.role.name.lowercase(Locale.ROOT))
            item.put("content", message.content)
            messageArray.put(item)
        }
        root.put("messages", messageArray)
        request.temperature?.let { root.put("temperature", it) }
        request.maxTokens?.let { root.put("max_tokens", it) }
        if (request.jsonResponse) root.put("response_format", JSONObject().put("type", "json_object"))
        return root.toString()
    }

    companion object {
        /** 请求未指定模型时提交给接口的模型名。 */
        const val DEFAULT_MODEL: String = "deepseek-flash"

        private const val FLASH_CONTEXT_TOKENS = 1_048_576
        private const val DEFAULT_THINKING_OUTPUT_TOKENS = 65_536

        /** OpenAI 兼容根地址。请求时再拼上 /chat/completions。 */
        private const val BASE_URL: String = "https://api.deepseek.com"

        /** 建立连接的超时（毫秒）。 */
        private const val CONNECT_TIMEOUT_MS: Int = 30_000

        /** 读取响应的超时（毫秒）。 */
        private const val READ_TIMEOUT_MS: Int = 60_000

        /** Logcat 过滤用的标签。 */
        private const val TAG: String = "DeepSeekClient"
    }
}
