package com.duoravens.text

/** 去掉首尾空白且至少包含一个非空白字符的文本。 */
@JvmInline
value class NonBlankText private constructor(val value: String) {
    companion object {
        /**
         * 规范化外部输入并验证其非空。
         * @param raw 输入的原始文本，可以为空值。
         * @return 去掉首尾空白的文本。原文缺失、为空或全为空白时返回 null。
         */
        fun parse(raw: String?): NonBlankText? =
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let(::NonBlankText)
    }
}
