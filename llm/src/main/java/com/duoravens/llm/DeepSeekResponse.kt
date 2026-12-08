package com.duoravens.llm

import com.duoravens.text.NonBlankText
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/**
 * 解码 DeepSeek 的补全响应，取首个候选中的字符串正文。
 * @param text 接口返回的 JSON 响应体。
 * @param requireComplete 是否拒绝达到长度上限的回复。
 * @param metrics 请求已采集的指标，为空时仅解析补全结果。
 * @return 已验证的非空正文，或响应无效时的失败说明。
 */
internal fun parseDeepSeekResponse(
    text: String,
    requireComplete: Boolean = false,
    metrics: LlmRequestMetrics? = null,
): LlmCompletion {
    val root = try {
        JSONObject(text)
    } catch (error: JSONException) {
        return LlmCompletion.Failed(error.message ?: "响应不是 JSON", metrics = metrics)
    }
    val observed = metrics?.let { withProviderUsage(it, root.optJSONObject("usage")) }
    val choices = root.optJSONArray("choices")
    if (choices == null || choices.length() == 0) {
        return LlmCompletion.Failed("响应没有候选", metrics = observed)
    }
    val choice = choices.optJSONObject(0)
    if (requireComplete && choice?.optString("finish_reason") == "length") {
        return LlmCompletion.Failed("结构化响应达到长度上限", metrics = observed)
    }
    val message = choice?.optJSONObject("message")
        ?: return LlmCompletion.Failed("响应没有 message", metrics = observed)
    val content = NonBlankText.parse(message.opt("content") as? String)
        ?: return LlmCompletion.Failed("模型没有回复", metrics = observed)
    return LlmCompletion.Text(content, observed)
}

/**
 * 解码 HTTP 失败类别与已观测指标。
 * @param status HTTP 响应状态。
 * @param text 服务返回的错误响应正文。
 * @param metrics 请求已采集的指标，为空时只判断失败类别。
 * @return 可显示的失败原因、类别和可用指标。
 */
internal fun parseDeepSeekHttpFailure(
    status: Int,
    text: String,
    metrics: LlmRequestMetrics? = null,
): LlmCompletion.Failed {
    val mayExceedContext = status == 400 || status == 413 || status == 422
    val root = if (mayExceedContext || metrics != null) {
        try {
            JSONObject(text)
        } catch (_: JSONException) {
            null
        }
    } else null
    val error = if (mayExceedContext) root?.optJSONObject("error") else null
    val observed = metrics?.let { withProviderUsage(it, root?.optJSONObject("usage")) }
    if (error == null) return LlmCompletion.Failed("HTTP $status", LlmFailureKind.SERVICE, observed)
    val code = error.optString("code").lowercase(Locale.ROOT)
    val message = error.optString("message").lowercase(Locale.ROOT)
    return if (code in setOf("context_length_exceeded", "context_window_exceeded", "max_context_length_exceeded") ||
        ("context length" in message || "context window" in message) &&
        ("exceed" in message || "maximum" in message && "requested" in message)) {
        LlmCompletion.Failed("超出模型上下文容量", LlmFailureKind.CONTEXT_LENGTH, observed)
    } else {
        LlmCompletion.Failed("HTTP $status", LlmFailureKind.SERVICE, observed)
    }
}

/**
 * 合并服务返回的用量，服务端提供合法输入量时优先采用，缺失时回退到本地计算值。
 * @param metrics 已采集的请求指标。
 * @param usage 服务的用量对象。
 * @return 附带有效 token 用量的请求指标。
 */
private fun withProviderUsage(metrics: LlmRequestMetrics, usage: JSONObject?): LlmRequestMetrics {
    if (usage == null) return metrics
    val completionDetails = usage.optJSONObject("completion_tokens_details")
    return metrics.copy(
        inputTokens = usage.tokenCount("prompt_tokens") ?: metrics.inputTokens,
        outputTokens = usage.tokenCount("completion_tokens"),
        cacheHitTokens = usage.tokenCount("prompt_cache_hit_tokens"),
        reasoningTokens = completionDetails?.tokenCount("reasoning_tokens"),
    )
}

/**
 * 按服务的整数 token 格式读取用量。
 * @param name 用量字段名。
 * @return 合法的非负 token 数，字段缺失或类型无效时为空。
 */
private fun JSONObject.tokenCount(name: String): Int? {
    val value = opt(name)
    return when {
        value is Int && value >= 0 -> value
        value is Long && value in 0L..Int.MAX_VALUE.toLong() -> value.toInt()
        else -> null
    }
}
