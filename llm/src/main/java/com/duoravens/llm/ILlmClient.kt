package com.duoravens.llm

import android.os.CancellationSignal

/**
 * 语言模型客户端。只负责把请求发到接口并取回正文。
 */
interface ILlmClient {
    /**
     * 检查模型容量，并在需要时返回精确输入 token 数。
     * @param request 包含消息与输出设置的请求。
     * @param collectMetrics 是否采集精确输入 token 指标。
     * @return 容量判断及可用的精确输入量。
     */
    fun checkContext(request: LlmRequest, collectMetrics: Boolean = false): LlmContextCheck =
        LlmContextCheck(null)

    /**
     * 完成一次补全。
     * @param request 一次补全的请求。
     * @param cancellation 调用方的取消信号，实现可用它中止网络操作。
     * @param collectMetrics 是否采集请求耗时与用量指标。
     * @param checkedInputTokens 此请求容量核算已计算的精确输入 token 数。
     * @return 正文，或调用失败。会阻塞当前线程。
     */
    fun complete(
        request: LlmRequest,
        cancellation: CancellationSignal? = null,
        collectMetrics: Boolean = false,
        checkedInputTokens: Int? = null,
    ): LlmCompletion
}
