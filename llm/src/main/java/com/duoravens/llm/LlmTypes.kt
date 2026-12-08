package com.duoravens.llm

import com.duoravens.text.NonBlankText

/** 一条发给模型的消息属于哪一方。 */
enum class LlmRole {
    SYSTEM,
    USER,
    ASSISTANT,
}

/**
 * 发给模型的一条消息。
 */
data class LlmMessage(
    /** 说话的一方。 */
    val role: LlmRole,

    /** 正文。 */
    val content: String,
)

/**
 * 一次补全的请求。除消息外，生成参数都可选，不填时由客户端用自己的默认值。
 */
data class LlmRequest(
    /** 按时间排列的消息。系统指令放在最前。 */
    val messages: List<LlmMessage>,

    /** 模型名。不填时用客户端默认模型。 */
    val model: String? = null,

    /** 采样温度。不填时用客户端默认值。 */
    val temperature: Double? = null,

    /** 回复的最大 token 数。不填时不限制。 */
    val maxTokens: Int? = null,

    /** 要求兼容的模型返回完整的 JSON 对象。 */
    val jsonResponse: Boolean = false,
)

/** 客户端能够判定的补全失败原因。 */
enum class LlmFailureKind {
    CONFIGURATION,
    CONNECTION,
    READING_RESPONSE,
    SERVICE,
    CONTEXT_LENGTH,
    INVALID_REPLY,
}

/** 一次请求实际观测到的用量与网络状态，未取得的值为空。 */
data class LlmRequestMetrics(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val httpStatus: Int? = null,
    val httpElapsedNanos: Long? = null,
    val cacheHitTokens: Int? = null,
    val reasoningTokens: Int? = null,
)

/** 模型容量检查结果及检查期间实际观测到的输入量与耗时。 */
data class LlmContextCheck(
    val fits: Boolean?,
    val inputTokens: Int? = null,
    val elapsedNanos: Long? = null,
    val usedTokenizer: Boolean = false,
)

/** 一次补全的结果。 */
sealed class LlmCompletion {
    /** 调用方请求采集时随响应返回的请求指标。 */
    abstract val metrics: LlmRequestMetrics?

    /**
     * 模型给出的正文。
     */
    data class Text(
        /** 已验证的非空回复正文。 */
        val content: NonBlankText,

        override val metrics: LlmRequestMetrics? = null,
    ) : LlmCompletion()

    /**
     * 请求没有完成。
     */
    data class Failed(
        /** 失败原因。 */
        val message: String,

        /** 可用于显示诊断信息的失败类型，客户端无法判定时为空。 */
        val kind: LlmFailureKind? = null,

        override val metrics: LlmRequestMetrics? = null,
    ) : LlmCompletion()
}
