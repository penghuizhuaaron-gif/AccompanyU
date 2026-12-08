package com.duoravens.charactermemory.model

import com.duoravens.text.NonBlankText

/** 一次后台摘要检查的可观察进度或结果。 */
sealed interface HistorySummaryUpdate {
    data object Queued : HistorySummaryUpdate
    data object Running : HistorySummaryUpdate
    data object Coalesced : HistorySummaryUpdate
    data object BelowThreshold : HistorySummaryUpdate
    data object NoCandidate : HistorySummaryUpdate
    data object ReadFailed : HistorySummaryUpdate
    data object RequestFailed : HistorySummaryUpdate
    data object NoUpdate : HistorySummaryUpdate
    data object SaveFailed : HistorySummaryUpdate
    data object BoundaryChanged : HistorySummaryUpdate
    data class Committed(val through: Long, val text: NonBlankText) : HistorySummaryUpdate
}
