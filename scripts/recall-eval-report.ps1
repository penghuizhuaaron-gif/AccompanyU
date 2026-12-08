$qualityMetrics = [ordered]@{
    hitAt5 = 'Hit@5'; fullHitAt5 = 'FullHit@5'; recallAt5 = 'Recall@5'; mrrAt5 = 'MRR@5'; precisionAt5 = 'Precision@5'
    bm25RecallAt12 = 'BM25 Recall@12'; vectorRecallAt12 = 'Vector Recall@12'; unionRecallAt12 = 'Union Recall@12'
    forbiddenLeakRate = '禁用事实泄漏率'; negativeFpr = '负样本误召回率'; allEmptyFpr = '全体空期望误采纳率'
    emptyExpectationFpr = '分类空期望误采纳率'
    rawDedupConfirmedRate = '原文去重确认率'; rawDedupExtraRate = '去重用例额外采纳率'
    vectorExactRecallAt12 = '全量余弦 Recall@12'; vectorShortlistRecallAt12 = '1-bit 初筛后 Recall@12'
}
$remainingMetrics = [ordered]@{
    caseCount = '用例数'; passedCount = '通过数'; positiveCount = '有期望用例'; emptyCount = '空期望用例'
    forbiddenCaseCount = '有禁用项用例'; p50Ms = 'P50（毫秒）'; p95Ms = 'P95（毫秒）'
    bm25NotReturnedCount = 'BM25 未返回'; vectorNotReturnedCount = '向量未返回'
    bm25P50Ms = 'BM25 P50（毫秒）'; bm25P95Ms = 'BM25 P95（毫秒）'
    vectorP50Ms = '向量 P50（毫秒）'; vectorP95Ms = '向量 P95（毫秒）'
    skippedCount = '跳过数'; vectorShortlistCount = '触发 1-bit 初筛数'
    avgSelected = '平均采纳条数'; sourceDedupCount = '按来源去重的事实数'
    vectorReferenceCaseCount = '向量对照用例数'; vectorShortlistMissedCount = '初筛后丢失的期望事实数'
}
$labels = [ordered]@{} + $qualityMetrics + $remainingMetrics
$nullableTimes = @('bm25P50Ms', 'bm25P95Ms', 'vectorP50Ms', 'vectorP95Ms')

<#
.SYNOPSIS
验证基线中用于比较的元信息、汇总和逐条通过结果。
.PARAMETER Reference
解析后的基线报告。
.PARAMETER Path
基线文件路径。
#>
function Test-Baseline($Reference, $Path) {
    if ($Reference.meta -isnot [System.Collections.IDictionary] -or
        $Reference.summary -isnot [System.Collections.IDictionary] -or $Reference.cases -isnot [array] -or !$Reference.cases.Count) {
        throw "基线结构非法 $Path，须包含 meta、summary 和非空 cases。"
    }
    foreach ($field in @('datasetPath', 'deviceModel')) {
        if ($Reference.meta[$field] -isnot [string] -or [string]::IsNullOrWhiteSpace($Reference.meta[$field])) {
            throw "基线结构非法 $Path，meta.$field 须为非空字符串。"
        }
    }
    $noise = $Reference.meta.noiseCount
    if (($noise -isnot [int] -and $noise -isnot [long]) -or $noise -lt 0) {
        throw "基线结构非法 $Path，meta.noiseCount 须为非负整数。"
    }
    $required = @('hitAt5', 'fullHitAt5', 'recallAt5', 'mrrAt5', 'precisionAt5', 'bm25RecallAt12', 'vectorRecallAt12',
        'unionRecallAt12', 'forbiddenLeakRate', 'negativeFpr', 'allEmptyFpr', 'p50Ms', 'p95Ms')
    Test-MetricSummary $Reference.summary $required "$Path summary"
    if ($Reference.Contains('byCategory')) {
        if ($Reference.byCategory -isnot [System.Collections.IDictionary]) { throw "基线结构非法 $Path，byCategory 须为对象。" }
        foreach ($category in $Reference.byCategory.Keys) {
            Test-MetricSummary $Reference.byCategory[$category] @() "$Path byCategory.$category"
        }
    }
    $ids = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($case in $Reference.cases) {
        if ($case.id -isnot [string] -or [string]::IsNullOrWhiteSpace($case.id) -or !$ids.Add($case.id) -or $case.passed -isnot [bool]) {
            throw "基线结构非法 $Path，cases 须具有唯一的非空 id 和布尔 passed。"
        }
    }
}

<#
.SYNOPSIS
验证参与基线比较的指标形状和取值。
.PARAMETER Stats
全局或单场景指标。
.PARAMETER Required
该层级必需的指标键。
.PARAMETER Location
出错时显示的报告路径和层级。
#>
function Test-MetricSummary($Stats, $Required, $Location) {
    if ($Stats -isnot [System.Collections.IDictionary]) { throw "基线结构非法 $Location 须为对象。" }
    $keys = @($Required) + @($Stats.Keys | Where-Object { $labels.Contains($_) })
    foreach ($field in $keys | Select-Object -Unique) {
        $value = $Stats[$field]
        if (!$Stats.Contains($field) -or ($null -ne $value -and
            ($value -isnot [ValueType] -or $value -is [bool] -or $value -is [datetime] -or ![double]::IsFinite($value) -or $value -lt 0)) -or
            ($null -eq $value -and !$qualityMetrics.Contains($field) -and $field -notin $nullableTimes) -or
            ($qualityMetrics.Contains($field) -and $value -gt 1)) {
            throw "基线结构非法 $Location.$field 缺失或不是有效指标。"
        }
    }
}

<#
.SYNOPSIS
计算比例并保留无分母状态。
.PARAMETER Numerator
命中数量或宏平均的分数之和。
.PARAMETER Denominator
参与统计的用例数。
.OUTPUTS
浮点比例，分母为零时输出空值。
#>
function Get-Ratio($Numerator, $Denominator) {
    if ($Denominator -eq 0) { return $null }
    return $Numerator / [double] $Denominator
}

<#
.SYNOPSIS
计算实际记录的耗时分位数。
.PARAMETER Values
成功测得的耗时和未执行时的空值，单位为毫秒。
.PARAMETER Fraction
分位在零至一之间的比例。
.OUTPUTS
向上取整秩对应的耗时，无观测时为空值。
#>
function Get-RecallPercentile($Values, $Fraction) {
    $times = @($Values | Where-Object { $null -ne $_ } | Sort-Object)
    if (!$times.Count) { return $null }
    return $times[[int][Math]::Ceiling($Fraction * $times.Count) - 1]
}

<#
.SYNOPSIS
聚合指定范围内的质量、时延和支路返回指标。
.PARAMETER Cases
已计算期望命中的逐条用例。
.PARAMETER Global
是否统计全局两种误采纳率。
.OUTPUTS
当前用例范围的结构化指标。
#>
function Get-RecallSummary($Cases, [switch] $Global) {
    $positive = 0
    $empty = 0
    $emptyLeak = 0
    $negative = 0
    $negativeLeak = 0
    $forbidden = 0
    $forbiddenLeak = 0
    $hits = 0
    $full = 0
    $recall = 0.0
    $reciprocal = 0.0
    $precision = 0.0
    $bm25 = 0.0
    $vector = 0.0
    $union = 0.0
    $selected = 0
    $rawCases = 0
    $rawForbidden = 0
    $rawConfirmed = 0
    $rawExtra = 0
    $sourceDedup = 0
    $referenceCases = 0
    $exact = 0.0
    $shortlist = 0.0
    $shortlistMissed = 0
    foreach ($case in $Cases) {
        $selected += $case.selectedFactIds.Count
        if ($case.category -ceq 'raw_dedup') {
            $rawCases++
            $rawForbidden += $case.forbiddenFactIds.Count
            $rawConfirmed += $case.rawDedupFactIds.Count
            $sourceDedup += $case.sourceRawDedupFactIds.Count
            if ($case.unexpectedFactIds.Count) { $rawExtra++ }
        }
        if ($case.forbiddenFactIds.Count) { $forbidden++; if ($case.forbiddenHitIds.Count) { $forbiddenLeak++ } }
        $expected = $case.expectedFactIds.Count
        if (!$expected) {
            $empty++
            $adopted = $case.selectedFactIds.Count -gt 0
            if ($adopted) { $emptyLeak++ }
            if ($case.category -ceq 'negative') { $negative++; if ($adopted) { $negativeLeak++ } }
            continue
        }
        $positive++
        $matched = $case.matchedFactIds.Count
        if ($matched) {
            $hits++
            $reciprocal += 1.0 / (1 + [Array]::IndexOf($case.selectedFactIds, $case.matchedFactIds[0]))
            $precision += $matched / [double] $case.selectedFactIds.Count
        }
        if ($matched -eq $expected) { $full++ }
        $recall += $matched / [double] $expected
        $bm25 += @($case.expectedFactIds | Where-Object { $_ -in $case.bm25.id }).Count / [double] $expected
        $vector += @($case.expectedFactIds | Where-Object { $_ -in $case.vector.id }).Count / [double] $expected
        $union += @($case.expectedFactIds | Where-Object { $_ -in $case.bm25.id -or $_ -in $case.vector.id }).Count / [double] $expected
        if ($case.vectorReference) {
            $referenceCases++
            $exactHits = @($case.expectedFactIds | Where-Object { $_ -in $case.vectorReference.exact.id })
            $shortlistHits = @($case.expectedFactIds | Where-Object { $_ -in $case.vectorReference.shortlist.id })
            $exact += $exactHits.Count / [double] $expected
            $shortlist += $shortlistHits.Count / [double] $expected
            $shortlistMissed += @($exactHits | Where-Object { $_ -notin $shortlistHits }).Count
        }
    }
    $times = @($Cases.elapsedMs)
    $bm25Times = @($Cases | ForEach-Object { $_.bm25ElapsedMs })
    $vectorTimes = @($Cases | ForEach-Object { $_.vectorElapsedMs })
    $summary = [ordered]@{
        caseCount = $Cases.Count; passedCount = @($Cases | Where-Object passed).Count
        positiveCount = $positive; emptyCount = $empty; forbiddenCaseCount = $forbidden
        hitAt5 = Get-Ratio $hits $positive; fullHitAt5 = Get-Ratio $full $positive; recallAt5 = Get-Ratio $recall $positive
        mrrAt5 = Get-Ratio $reciprocal $positive; precisionAt5 = Get-Ratio $precision $positive
        bm25RecallAt12 = Get-Ratio $bm25 $positive; vectorRecallAt12 = Get-Ratio $vector $positive; unionRecallAt12 = Get-Ratio $union $positive
        forbiddenLeakRate = Get-Ratio $forbiddenLeak $forbidden
        p50Ms = Get-RecallPercentile $times .5; p95Ms = Get-RecallPercentile $times .95
        bm25P50Ms = Get-RecallPercentile $bm25Times .5; bm25P95Ms = Get-RecallPercentile $bm25Times .95
        vectorP50Ms = Get-RecallPercentile $vectorTimes .5; vectorP95Ms = Get-RecallPercentile $vectorTimes .95
        skippedCount = @($Cases | Where-Object skipReason).Count
        vectorShortlistCount = @($Cases | Where-Object usedVectorShortlist).Count
        avgSelected = Get-Ratio $selected $Cases.Count
        rawDedupConfirmedRate = Get-Ratio $rawConfirmed $rawForbidden
        rawDedupExtraRate = Get-Ratio $rawExtra $rawCases
        sourceDedupCount = $sourceDedup
        vectorReferenceCaseCount = $referenceCases
        vectorExactRecallAt12 = Get-Ratio $exact $referenceCases
        vectorShortlistRecallAt12 = Get-Ratio $shortlist $referenceCases
        vectorShortlistMissedCount = $shortlistMissed
    }
    if ($Global) {
        $summary.negativeFpr = Get-Ratio $negativeLeak $negative
        $summary.allEmptyFpr = Get-Ratio $emptyLeak $empty
    } else { $summary.emptyExpectationFpr = Get-Ratio $emptyLeak $empty }
    return $summary
}

<#
.SYNOPSIS
计算同一范围的新旧指标差值。
.PARAMETER Current
当前范围指标。
.PARAMETER Previous
基线中的同一范围指标。
.OUTPUTS
按当前指标顺序排列的差值，任一侧缺失值时保留空值。
#>
function Get-MetricDeltas($Current, $Previous) {
    $deltas = [ordered]@{}
    foreach ($key in $Current.Keys) {
        $before = $Previous[$key]
        $after = $Current[$key]
        $deltas[$key] = if ($null -ne $before -and $null -ne $after) { $after - $before } else { $null }
    }
    return $deltas
}

<#
.SYNOPSIS
逐项计算全局与分场景指标变化，按用例标识对齐通过状态。
.PARAMETER Report
本次运行报告。
.PARAMETER Reference
已校验的基线报告。
.OUTPUTS
运行条件、指标增量、回归、改善、新增和移除清单。
#>
function Compare-RecallReport($Report, $Reference) {
    $conditions = [ordered]@{}
    foreach ($key in @('datasetPath', 'noiseCount', 'deviceModel', 'android', 'abi', 'embeddingVersion', 'vectorDimensions')) {
        if ($Reference.meta.Contains($key) -and $Report.meta[$key] -cne $Reference.meta[$key]) {
            $conditions[$key] = [ordered]@{ baseline = $Reference.meta[$key]; current = $Report.meta[$key] }
        }
    }
    $previousWait = $Reference.meta.recallWaitPolicy
    if (!$previousWait) { $previousWait = 'deadline200ms' }
    $currentWait = $Report.meta.recallWaitPolicy
    if (!$currentWait) { $currentWait = 'deadline200ms' }
    if ($previousWait -cne $currentWait) {
        $conditions.recallWaitPolicy = [ordered]@{ baseline = $previousWait; current = $currentWait }
    }
    $categoryDeltas = [System.Collections.Specialized.OrderedDictionary]::new([StringComparer]::Ordinal)
    foreach ($category in $Report.byCategory.Keys) {
        if ($Reference.byCategory -and $Reference.byCategory.Contains($category)) {
            $categoryDeltas[$category] = Get-MetricDeltas $Report.byCategory[$category] $Reference.byCategory[$category]
        }
    }
    $old = [System.Collections.Generic.Dictionary[string, object]]::new([StringComparer]::Ordinal)
    $new = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($case in $Reference.cases) { $old.Add($case.id, $case) }
    $regressed = [System.Collections.Generic.List[string]]::new()
    $improved = [System.Collections.Generic.List[string]]::new()
    $added = [System.Collections.Generic.List[string]]::new()
    foreach ($case in $Report.cases) {
        [void] $new.Add($case.id)
        if (!$old.ContainsKey($case.id)) { $added.Add($case.id) }
        elseif ($old[$case.id].passed -and !$case.passed) { $regressed.Add($case.id) }
        elseif (!$old[$case.id].passed -and $case.passed) { $improved.Add($case.id) }
    }
    return [ordered]@{
        baselineRunAt = $Reference.meta.runAt; conditionDifferences = $conditions
        metricDeltas = Get-MetricDeltas $Report.summary $Reference.summary
        byCategoryDeltas = $categoryDeltas
        regressions = $regressed.ToArray(); improvements = $improved.ToArray(); added = $added.ToArray()
        removed = @($Reference.cases | Where-Object { !$new.Contains($_.id) } | ForEach-Object id)
    }
}

<#
.SYNOPSIS
计算单用例判定、闭合漏召回归因和全部报告指标。
.PARAMETER Raw
设备输出的逐条原始观测。
.PARAMETER Facts
黄金集或自定义语料的基础事实。
.PARAMETER Reference
可选的历史报告。
.OUTPUTS
可用于 HTML 及历史基线的报告对象。
#>
function New-RecallReport($Raw, $Facts, $Reference) {
    $attribution = [ordered]@{ totalMissed = 0; noCandidate = 0; candidateDropped = 0; dropReasons = [ordered]@{} }
    $factsById = @{}
    foreach ($fact in $Facts) { $factsById[[string] $fact.id] = $fact }
    $cases = foreach ($case in $Raw.cases) {
        $case.forbiddenFactIds = @($case.forbiddenFactIds | Where-Object { $null -ne $_ })
        $case.matchedFactIds = @($case.selectedFactIds | Where-Object { $_ -in $case.expectedFactIds })
        $case.missedFactIds = @($case.expectedFactIds | Where-Object { $_ -notin $case.selectedFactIds })
        $case.forbiddenHitIds = @($case.forbiddenFactIds | Where-Object { $_ -in $case.selectedFactIds })
        $case.unexpectedFactIds = @($case.selectedFactIds | Where-Object { $_ -notin $case.expectedFactIds })
        $case.rawDedupFactIds = @($case.forbiddenFactIds | Where-Object { $case.omitted["$_"] -ceq '近期原文已包含' })
        $case.sourceRawDedupFactIds = @(foreach ($id in $case.rawDedupFactIds) {
            $sources = $factsById["$id"].sourceIds
            if ($sources.Count -gt 0 -and !@($sources | Where-Object { $_ -notin $case.rawMessageIds }).Count) { $id }
        })
        $case.passed = !$case.forbiddenHitIds.Count -and !$case.missedFactIds.Count -and
            ($case.expectedFactIds.Count -gt 0 -or !$case.selectedFactIds.Count)
        $case.missReasons = [ordered]@{}
        foreach ($id in $case.missedFactIds) {
            $attribution.totalMissed++
            if ($id -notin $case.bm25.id -and $id -notin $case.vector.id) {
                $attribution.noCandidate++
                $case.missReasons["$id"] = '未进入任一路候选'
                continue
            }
            $attribution.candidateDropped++
            $reason = if ($case.omitted["$id"]) { $case.omitted["$id"] } else { '未知淘汰原因' }
            $case.missReasons["$id"] = $reason
            $attribution.dropReasons[$reason] = 1 + $attribution.dropReasons[$reason]
        }
        $case
    }
    $byCategory = [System.Collections.Specialized.OrderedDictionary]::new([StringComparer]::Ordinal)
    foreach ($group in @($cases) | Group-Object -Property { $_.category } -CaseSensitive) {
        $byCategory[$group.Name] = Get-RecallSummary $group.Group
    }
    $report = [ordered]@{
        meta = $Raw.meta; summary = Get-RecallSummary @($cases) -Global; byCategory = $byCategory
        missAttribution = $attribution; cases = @($cases); facts = @($Facts)
    }
    if ($Reference) { $report.diff = Compare-RecallReport $report $Reference }
    return $report
}

<#
.SYNOPSIS
编码可能来自测试数据的 HTML 文本。
.PARAMETER Value
需放入 HTML 文本节点的值。
.OUTPUTS
转义后的字符串。
#>
function Protect-Html($Value) { return [System.Net.WebUtility]::HtmlEncode([string] $Value) }

<#
.SYNOPSIS
按指标单位格式化报告数值。
.PARAMETER Key
指标键名。
.PARAMETER Value
数值或空值。
.PARAMETER Delta
是否显示带正负号的变化值。
.OUTPUTS
百分数、百分点、毫秒、数量或缺失占位符。
#>
function Format-RecallMetric($Key, $Value, [switch] $Delta) {
    if ($null -eq $Value) { return '-' }
    $culture = [Globalization.CultureInfo]::InvariantCulture
    if ($qualityMetrics.Contains($Key)) {
        $number = ($Value * 100).ToString('0.0', $culture)
        if ($Delta) { $unit = ' 个百分点' } else { $unit = '%' }
    } elseif ($Key -eq 'avgSelected') { $number = $Value.ToString('0.00', $culture); $unit = '' }
    elseif ($Key.EndsWith('Ms')) { $number = $Value.ToString('0.0', $culture); $unit = '' }
    else { $number = $Value.ToString('0', $culture); $unit = '' }
    if ($Delta -and $Value -gt 0) { return "+$number$unit" }
    return "$number$unit"
}

<#
.SYNOPSIS
生成可离线打开、支持浅色及深色主题的评测报告。
.PARAMETER Report
已包含聚合指标和诊断的报告对象。
.OUTPUTS
完整的单文件 HTML 正文。
#>
function ConvertTo-RecallHtml($Report) {
    $meta = $Report.meta
    $summary = $Report.summary
    $conditionLabels = @{ datasetPath = '数据集路径'; noiseCount = '干扰事实'; deviceModel = '设备型号'; android = 'Android 版本'
        abi = 'ABI'; embeddingVersion = '嵌入模型'; vectorDimensions = '向量维度'; recallWaitPolicy = '召回评测口径' }
    $waitLabels = @{ complete = '等待两路完成'; deadline200ms = '200 ms 截止' }
    $alerts = @()
    $diffSection = ''
    if ($Report.diff) {
        $diff = $Report.diff
        if ($diff.added.Count -or $diff.removed.Count) {
            $alerts += '<p class="alert">用例集有变化，汇总增量采用新旧各自的全部用例。</p>'
        }
        if ($diff.conditionDifferences.Count) {
            $changes = foreach ($key in $diff.conditionDifferences.Keys) {
                $change = $diff.conditionDifferences[$key]
                $before = if ($key -eq 'recallWaitPolicy') { $waitLabels[$change.baseline] } else { $change.baseline }
                $after = if ($key -eq 'recallWaitPolicy') { $waitLabels[$change.current] } else { $change.current }
                '<li>' + (Protect-Html "$($conditionLabels[$key]) $before → $after") + '</li>'
            }
            $alerts += '<div class="alert"><strong>运行条件有变化</strong><ul>' + ($changes -join '') + '</ul></div>'
        }
        $deltaRows = foreach ($key in $diff.metricDeltas.Keys) {
            "<tr><th scope='row'>$($labels[$key])</th><td>$(Format-RecallMetric $key $diff.metricDeltas[$key] -Delta)</td></tr>"
        }
        $caseChanges = foreach ($entry in ([ordered]@{ regressions = '回归'; improvements = '改善'; added = '新增'; removed = '移除' }).GetEnumerator()) {
            $list = $diff[$entry.Key]
            $value = if ($list.Count) { Protect-Html ($list -join '、') } else { '无' }
            "<dt>$($entry.Value) ($($list.Count))</dt><dd>$value</dd>"
        }
        $baselineTime = Protect-Html $diff.baselineRunAt
        $categoryDeltaSection = ''
        if ($diff.byCategoryDeltas.Count) {
            $deltaKeys = @('passedCount', 'recallAt5', 'precisionAt5', 'avgSelected', 'bm25RecallAt12', 'vectorRecallAt12',
                'emptyExpectationFpr', 'forbiddenLeakRate', 'rawDedupConfirmedRate', 'rawDedupExtraRate', 'p95Ms')
            $deltaHeaders = foreach ($key in $deltaKeys) { "<th scope='col'>$($labels[$key])</th>" }
            $categoryDeltaRows = foreach ($category in $diff.byCategoryDeltas.Keys) {
                $cells = foreach ($key in $deltaKeys) {
                    "<td>$(Format-RecallMetric $key $diff.byCategoryDeltas[$category][$key] -Delta)</td>"
                }
                "<tr><th scope='row'>$(Protect-Html $category)</th>$($cells -join '')</tr>"
            }
            $categoryDeltaSection = "<h3>分场景指标增量</h3><div class='table' tabindex='0'><table><thead><tr>" +
                "<th scope='col'>场景</th>$($deltaHeaders -join '')</tr></thead><tbody>$($categoryDeltaRows -join '')</tbody></table></div>"
        }
        $diffSection = "<section><h2>基线对比</h2><p class='muted'>基线时间 $baselineTime</p><dl>$($caseChanges -join '')</dl>" +
            "<div class='table' tabindex='0'><table><thead><tr><th scope='col'>指标</th><th scope='col'>当前减基线</th></tr></thead>" +
            "<tbody>$($deltaRows -join '')</tbody></table></div>$categoryDeltaSection</section>"
    }

    $cards = foreach ($key in @('hitAt5', 'fullHitAt5', 'recallAt5', 'precisionAt5', 'avgSelected', 'negativeFpr', 'forbiddenLeakRate', 'p50Ms', 'p95Ms')) {
        "<div class='card'><span>$($labels[$key])</span><strong>$(Format-RecallMetric $key $summary[$key])</strong></div>"
    }
    $globalRows = foreach ($key in $summary.Keys) {
        "<tr><th scope='row'>$($labels[$key])</th><td>$(Format-RecallMetric $key $summary[$key])</td></tr>"
    }
    $categoryKeys = @('passedCount', 'caseCount', 'hitAt5', 'fullHitAt5', 'recallAt5', 'precisionAt5', 'avgSelected', 'mrrAt5',
        'bm25RecallAt12', 'vectorRecallAt12', 'unionRecallAt12', 'emptyExpectationFpr', 'forbiddenLeakRate', 'p50Ms', 'p95Ms',
        'bm25P95Ms', 'vectorP95Ms', 'vectorExactRecallAt12', 'vectorShortlistRecallAt12')
    $categoryHeaders = foreach ($key in $categoryKeys) { "<th scope='col'>$($labels[$key])</th>" }
    $categoryRows = foreach ($category in $Report.byCategory.Keys) {
        $stats = $Report.byCategory[$category]
        $cells = foreach ($key in $categoryKeys) { "<td>$(Format-RecallMetric $key $stats[$key])</td>" }
        "<tr><th scope='row'>$(Protect-Html $category)</th>$($cells -join '')</tr>"
    }

    $miss = $Report.missAttribution
    $attributionRows = foreach ($reason in $miss.dropReasons.Keys) {
        "<tr><th scope='row'>$(Protect-Html $reason)</th><td>$($miss.dropReasons[$reason])</td></tr>"
    }
    $factsById = @{}
    foreach ($fact in $Report.facts) { $factsById[[string] $fact.id] = $fact.text }
    $dedupRows = foreach ($case in $Report.cases | Where-Object { $_.category -ceq 'raw_dedup' }) {
        "<tr><th scope='row'>$(Protect-Html $case.id)</th><td>$($case.forbiddenFactIds -join ', ')</td>" +
            "<td>$($case.rawDedupFactIds -join ', ')</td><td>$($case.sourceRawDedupFactIds -join ', ')</td>" +
            "<td>$($case.forbiddenHitIds -join ', ')</td><td>$($case.unexpectedFactIds -join ', ')</td></tr>"
    }
    $dedupSection = if ($dedupRows) {
        "<section><h2>近期原文去重</h2><div class='table' tabindex='0'><table><thead><tr><th scope='col'>用例</th>" +
            "<th scope='col'>禁用事实</th><th scope='col'>确认去重</th><th scope='col'>按来源去重</th>" +
            "<th scope='col'>违规采纳</th><th scope='col'>期望之外的采纳</th></tr></thead><tbody>$($dedupRows -join '')</tbody></table></div></section>"
    }
    $vectorSection = if ($summary.vectorReferenceCaseCount) {
        "<section><h2>全量余弦与 1-bit 初筛</h2>" +
            "<p>同一语料与查询向量对照 $($summary.vectorReferenceCaseCount) 条有期望用例，参考检索在召回计时结束后执行。</p>" +
            "<p>全量 Recall@12 $(Format-RecallMetric 'vectorExactRecallAt12' $summary.vectorExactRecallAt12)，" +
            "初筛后 Recall@12 $(Format-RecallMetric 'vectorShortlistRecallAt12' $summary.vectorShortlistRecallAt12)，" +
            "初筛后丢失 $($summary.vectorShortlistMissedCount) 个全量命中的期望事实实例。</p></section>"
    }
    $failures = @($Report.cases | Where-Object { !$_.passed })
    $details = foreach ($case in $failures) {
        $factRows = foreach ($id in @($case.expectedFactIds + $case.selectedFactIds + $case.forbiddenFactIds) | Select-Object -Unique) {
            $description = $factsById["$id"]
            if ($description) { '<li>#' + $id + ' ' + (Protect-Html $description) + '</li>' }
        }
        $rankLists = foreach ($lane in @('bm25', 'vector')) {
            $candidates = foreach ($candidate in $case[$lane]) {
                '<li>#' + $candidate.id + ' · ' + $candidate.score.ToString('0.00000', [Globalization.CultureInfo]::InvariantCulture) + '</li>'
            }
            if ($case.skipReason) { $status = '已跳过' }
            elseif (!$case["${lane}Returned"]) { $status = '未返回' }
            else { $status = "$(@($candidates).Count) 条候选" }
            "<div><h4>$($lane.ToUpperInvariant()) · $status</h4><ol>$($candidates -join '')</ol></div>"
        }
        $omitted = foreach ($key in $case.omitted.Keys) { '<li>#' + (Protect-Html $key) + ' ' + (Protect-Html $case.omitted[$key]) + '</li>' }
        $missed = foreach ($key in $case.missReasons.Keys) { '<li>#' + (Protect-Html $key) + ' ' + (Protect-Html $case.missReasons[$key]) + '</li>' }
        "<details><summary>$(Protect-Html $case.id) · $(Protect-Html $case.query)</summary><p>$(Protect-Html $case.note)</p>" +
            "<dl><dt>期望 / 禁用</dt><dd>[$($case.expectedFactIds -join ', ')] / [$($case.forbiddenFactIds -join ', ')]</dd>" +
            "<dt>实际采纳 / 违规命中</dt><dd>[$($case.selectedFactIds -join ', ')] / [$($case.forbiddenHitIds -join ', ')]</dd>" +
            "<dt>实际检索词</dt><dd class='query'>$(Protect-Html $case.effectiveQuery)</dd>" +
            "<dt>耗时 / 跳过原因</dt><dd>$(Format-RecallMetric 'elapsedMs' $case.elapsedMs) ms / $(Protect-Html $case.skipReason)</dd></dl>" +
            "<div class='ranks'>$($rankLists -join '')</div><h4>相关基础事实</h4><ul>$($factRows -join '')</ul>" +
            "<h4>期望事实漏召回归因</h4><ul>$($missed -join '')</ul><h4>候选淘汰记录</h4><ul>$($omitted -join '')</ul></details>"
    }
    $runTime = Protect-Html $meta.runAt
    $device = Protect-Html "$($meta.deviceModel) · Android $($meta.android) · $($meta.abi) · $($meta.deviceSerial)"
    $dataset = Protect-Html $meta.datasetPath
    $model = if ($meta.embeddingVersion) { "<p>嵌入模型 $(Protect-Html $meta.embeddingVersion) · $($meta.vectorDimensions) 维</p>" }
    $wait = if ($meta.recallWaitPolicy -ceq 'complete') { '<p>等待两路检索完成后计算质量指标，单独记录耗时。</p>' }
    $timingRows = foreach ($case in $Report.cases) {
        "<tr><th scope='row'>$(Protect-Html $case.id)</th><td>$(Format-RecallMetric 'elapsedMs' $case.elapsedMs)</td>" +
            "<td>$(Format-RecallMetric 'bm25ElapsedMs' $case.bm25ElapsedMs)</td><td>$(Format-RecallMetric 'vectorElapsedMs' $case.vectorElapsedMs)</td></tr>"
    }
    return @"
<!doctype html>
<html lang="zh-CN">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>记忆召回质量评测</title>
<style>
:root{color-scheme:light dark;--bg:#f2f5f9;--surface:#fff;--ink:#202838;--muted:#4a596d;--line:#ced7e3;--accent:#185387;--alert:#fff3d9}
@media(prefers-color-scheme:dark){:root{--bg:#141a25;--surface:#1c2533;--ink:#e9eef5;--muted:#b9c7d7;--line:#455267;--accent:#a9d5ff;--alert:#393122}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.6 system-ui,"Microsoft YaHei",sans-serif}
main{width:min(1240px,calc(100% - 36px));margin:36px auto}h1,h2,h3,h4,p{margin:0}h1{font-size:clamp(1.8rem,5vw,2.7rem)}h2{font-size:1.25rem;margin-bottom:12px}h3,h4{font-size:1rem;margin:12px 0 5px}
header p,.muted{color:var(--muted)}.alert{border:1px solid var(--line);border-radius:8px;background:var(--alert);padding:9px 13px;margin-top:12px}.alert ul{margin:4px 0}
.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(145px,100%),1fr));gap:10px;margin:18px 0}.card,section{background:var(--surface);border:1px solid var(--line);border-radius:10px;padding:14px}.card span{display:block;color:var(--muted);font-size:.85rem}.card strong{font-size:1.48rem;color:var(--accent)}section{margin:15px 0}
.table{overflow:auto}table{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums;font-size:.87rem}th,td{text-align:right;white-space:nowrap;padding:8px;border-bottom:1px solid var(--line)}th:first-child{text-align:left}tbody tr:last-child>*{border-bottom:0}
details{border-top:1px solid var(--line);padding:10px 0}summary{cursor:pointer;font-weight:650}dl{display:grid;grid-template-columns:max-content 1fr;gap:4px 14px;margin:12px 0}dd{margin:0;overflow-wrap:anywhere}.query{white-space:pre-line}.ranks{display:grid;grid-template-columns:repeat(2,minmax(0,1fr))}ul,ol{margin:4px 0 12px;padding-inline-start:24px}
@media(max-width:550px){main{width:calc(100% - 24px);margin:20px auto}dl{grid-template-columns:1fr}dd{margin-bottom:8px}}
</style>
<body><main>
<header><h1>记忆召回质量评测</h1>
<p>$device · $runTime</p><p>$dataset · 通过 $($summary.passedCount)/$($summary.caseCount) 条</p>
$model
$wait
<p>基础事实 $($meta.baseFactCount) 条，追加 $($meta.noiseCount) 条，可检索 $($meta.searchableFactCount) 条，向量就绪 $($meta.readyVectorCount) 条。</p>
<p>向量准备 $(Format-RecallMetric 'vectorBuildMs' $meta.vectorBuildMs) ms，热语料预加载 $(Format-RecallMetric 'preloadMs' $meta.preloadMs) ms，1-bit 初筛触发 $($summary.vectorShortlistCount) 次。</p>
$($alerts -join '')</header>
<div class="cards">$($cards -join '')</div>
<section><h2>全局指标</h2><div class="table" tabindex="0"><table><thead><tr><th scope="col">指标</th><th scope="col">结果</th></tr></thead><tbody>$($globalRows -join '')</tbody></table></div></section>
<section><h2>分场景指标</h2><div class="table" tabindex="0"><table><thead><tr><th scope="col">场景</th>$($categoryHeaders -join '')</tr></thead><tbody>$($categoryRows -join '')</tbody></table></div></section>
<section><h2>漏召回归因</h2><div class="table" tabindex="0"><table><thead><tr><th scope="col">归因</th><th scope="col">期望事实实例</th></tr></thead><tbody>
<tr><th scope="row">漏召回合计</th><td>$($miss.totalMissed)</td></tr><tr><th scope="row">未进入任何候选</th><td>$($miss.noCandidate)</td></tr>
<tr><th scope="row">进入候选后被淘汰</th><td>$($miss.candidateDropped)</td></tr>$($attributionRows -join '')</tbody></table></div></section>
$diffSection
$dedupSection
$vectorSection
<section><h2>逐条耗时</h2><details><summary>查看全部用例（毫秒）</summary><div class="table" tabindex="0"><table>
<thead><tr><th scope="col">用例</th><th scope="col">整轮</th><th scope="col">BM25</th><th scope="col">向量</th></tr></thead>
<tbody>$($timingRows -join '')</tbody></table></div></details></section>
<section><h2>失败用例 ($($failures.Count))</h2>$($details -join '')</section>
</main></body></html>
"@
}
