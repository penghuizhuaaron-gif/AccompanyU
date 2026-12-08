package com.duoravens.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepSeekResponseTest {
    /** 仅在调用方请求指标时读取响应中的 token、缓存命中与思考用量。 */
    @Test
    fun recordsProviderUsageOnlyForObservedRequests() {
        val response = """{"choices":[{"message":{"content":"你好"}}],"usage":{"prompt_tokens":17,"completion_tokens":5,"prompt_cache_hit_tokens":12,"completion_tokens_details":{"reasoning_tokens":3}}}"""
        assertNull(parseDeepSeekResponse(response).metrics)
        val observed = parseDeepSeekResponse(response, metrics = LlmRequestMetrics(inputTokens = 19, httpStatus = 200, httpElapsedNanos = 30))
        assertEquals(LlmRequestMetrics(17, 5, 200, 30, cacheHitTokens = 12, reasoningTokens = 3), observed.metrics)
    }

    /** 服务端用量缺失或类型无效时回退本地输入量，不推断伪造数据。 */
    @Test
    fun keepsExactLocalInputAndDoesNotGuessAtInvalidUsage() {
        val response = """{"choices":[{"message":{"content":"你好"}}],"usage":{"prompt_tokens":"17","completion_tokens":-5,"prompt_cache_hit_tokens":-1,"completion_tokens_details":{"reasoning_tokens":"3"}}}"""
        val observed = parseDeepSeekResponse(response, metrics = LlmRequestMetrics(19, httpStatus = 200))
        assertEquals(LlmRequestMetrics(19, httpStatus = 200), observed.metrics)
        assertEquals(LlmRequestMetrics(httpStatus = 200), parseDeepSeekResponse(response,
            metrics = LlmRequestMetrics(httpStatus = 200)).metrics)
    }

    /** HTTP 响应存在时，正文无效仍保留已观测的状态和时间。 */
    @Test
    fun retainsObservedTransportWhenResponseIsInvalid() {
        val observed = LlmRequestMetrics(httpStatus = 200, httpElapsedNanos = 470)
        val result = parseDeepSeekResponse("not JSON", metrics = observed)
        assertTrue(result is LlmCompletion.Failed)
        assertEquals(observed, result.metrics)
    }

    /** 本地请求配置无效时不产生网络指标，也不把容量估算当成 token 计数。 */
    @Test
    fun leavesPreflightOnlyRequestsWithoutTransportMetrics() {
        val client = DeepSeekClient("test-token")
        val request = LlmRequest(emptyList(), temperature = Double.NaN)
        val check = client.checkContext(request, collectMetrics = true)
        assertEquals(true, check.fits)
        assertNull(check.inputTokens)
        assertTrue((check.elapsedNanos ?: -1L) >= 0L)
        assertEquals(false, check.usedTokenizer)
        assertNull(client.complete(request, collectMetrics = true, checkedInputTokens = 17).metrics)
    }

    /** 只有服务确认的上下文容量错误会触发交接等待。 */
    @Test
    fun identifiesExplicitContextLengthErrors() {
        val reason = """{"error":{"message":"This model's maximum context length is 1000 tokens, but you requested 1400."}}"""
        val typed = """{"error":{"code":"context_length_exceeded","message":"Invalid request"}}"""
        assertEquals(LlmFailureKind.CONTEXT_LENGTH, parseDeepSeekHttpFailure(400, reason).kind)
        val denied = parseDeepSeekHttpFailure(422, typed, LlmRequestMetrics(18, httpStatus = 422, httpElapsedNanos = 50))
        assertEquals(LlmFailureKind.CONTEXT_LENGTH, denied.kind)
        assertEquals(LlmRequestMetrics(18, httpStatus = 422, httpElapsedNanos = 50), denied.metrics)
        assertEquals(LlmFailureKind.SERVICE, parseDeepSeekHttpFailure(429, reason).kind)
        assertEquals(LlmFailureKind.SERVICE,
            parseDeepSeekHttpFailure(400, """{"error":{"message":"max_tokens is invalid"}}""").kind)
    }

    /** 验证非有限采样温度在发出请求前返回失败值。 */
    @Test
    fun rejectsNonFiniteTemperatureBeforeSendingRequest() {
        val client = DeepSeekClient("test-token")
        for (temperature in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val result = client.complete(LlmRequest(emptyList(), temperature = temperature))
            assertEquals(LlmCompletion.Failed("采样温度必须是有限数值", LlmFailureKind.CONFIGURATION), result)
        }
    }

    /** 验证有效回复成为已验证的正文，并保留内部换行。 */
    @Test
    fun returnsValidatedText() {
        val result = parseDeepSeekResponse("""{"choices":[{"message":{"content":"  第一行\n第二行  "}}]}""")

        assertEquals("第一行\n第二行", (result as LlmCompletion.Text).content.value)
    }

    /** 验证缺失、空白及非字符串正文都作为补全失败返回。 */
    @Test
    fun rejectsInvalidContent() {
        val messages = listOf(
            """{}""",
            """{"content":""}""",
            """{"content":" \n\t "}""",
            """{"content":null}""",
            """{"content":123}""",
            """{"content":["正文"]}""",
        )

        for (message in messages) {
            val result = parseDeepSeekResponse("""{"choices":[{"message":$message}]}""")
            assertEquals(message, LlmCompletion.Failed("模型没有回复"), result)
        }
    }

    /** 验证无法解析的响应，以及缺少候选或消息结构的响应都会失败。 */
    @Test
    fun rejectsMalformedResponses() {
        assertTrue(parseDeepSeekResponse("not json") is LlmCompletion.Failed)
        assertEquals(LlmCompletion.Failed("响应没有候选"), parseDeepSeekResponse("""{"choices":[]}"""))
        assertEquals(LlmCompletion.Failed("响应没有 message"), parseDeepSeekResponse("""{"choices":[{}]}"""))
    }
}
