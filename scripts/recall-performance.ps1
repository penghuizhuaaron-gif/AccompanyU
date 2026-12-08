<#
.SYNOPSIS
在已连接的 Android 设备上压测角色记忆召回并生成独立的 HTML 报告。
.PARAMETER Counts
逗号分隔的正整数，用于设定各档合成事实的规模。
.PARAMETER Samples
每档规模上预热后执行的查询次数。
.PARAMETER DeviceSerial
指定 ADB 设备序列号；仅连接一台设备时自动选择。
.PARAMETER AdbPath
指定 adb 可执行文件。省略时从 Android SDK 或 PATH 查找。
.PARAMETER OutputPath
HTML 报告的路径，相对路径以仓库根目录为基准。
.PARAMETER Offline
仅使用本机 Gradle 缓存构建压测 APK。
.EXAMPLE
pwsh -File .\scripts\recall-performance.ps1 -Counts '500,3000,20000' -Samples 7
#>
[CmdletBinding()]
param(
    [string] $Counts = '50,500,2000,3000,5000,10000,20000',
    [int] $Samples = 7,
    [string] $DeviceSerial,
    [string] $AdbPath,
    [string] $OutputPath = 'build/reports/recall-performance.html',
    [switch] $Offline
)

$ErrorActionPreference = 'Stop'
$invariant = [System.Globalization.CultureInfo]::InvariantCulture
$repositoryRoot = Split-Path -Parent $PSScriptRoot

<#
.SYNOPSIS
查找可执行的 adb。
.PARAMETER SpecifiedPath
用户传入的 adb 路径。
.PARAMETER Workspace
用于读取 local.properties 的仓库根目录。
.OUTPUTS
adb 可执行文件的绝对路径。
#>
function Find-Adb($SpecifiedPath, $Workspace) {
    if ($SpecifiedPath) { return (Resolve-Path -LiteralPath $SpecifiedPath).Path }
    $sdk = @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME)
    $properties = Join-Path $Workspace 'local.properties'
    if (Test-Path -LiteralPath $properties) {
        $sdkProperty = Get-Content -LiteralPath $properties | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($sdkProperty) {
            $sdk += ($sdkProperty -replace '^\s*sdk\.dir\s*=\s*', '' -replace '\\([:\\ ])', '$1').Trim()
        }
    }
    foreach ($root in $sdk) {
        if (-not $root) { continue }
        $location = Join-Path $root 'platform-tools/adb.exe'
        if (Test-Path -LiteralPath $location -PathType Leaf) { return (Resolve-Path -LiteralPath $location).Path }
    }
    $command = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($command) { return $command.Source }
    throw '找不到 adb。请配置 Android SDK，或用 -AdbPath 指定可执行文件。'
}

<#
.SYNOPSIS
选择已连接且可运行测试的设备。
.PARAMETER Adb
ADB 可执行文件的路径。
.PARAMETER Requested
用户指定的设备序列号。
.OUTPUTS
选中的设备序列号。
#>
function Select-Device($Adb, $Requested) {
    $list = & $Adb devices
    if ($LASTEXITCODE -ne 0) { throw 'ADB 无法列出设备。' }
    $online = @(foreach ($line in $list) {
        if ($line -match '^(\S+)\s+device\s*$') { $Matches[1] }
    })
    if ($Requested) {
        if ($Requested -notin $online) { throw "设备 $Requested 不在线。请检查 adb devices。" }
        return $Requested
    }
    if ($online.Count -eq 1) { return $online[0] }
    if ($online.Count -eq 0) { throw '请先启动 Android 模拟器或连接已授权 USB 调试的设备。' }
    throw "有多台设备在线，请用 -DeviceSerial 指定一台。可用设备为 $($online -join '、')。"
}

<#
.SYNOPSIS
校验仪器测试结果并解码各档耗时。
.PARAMETER Lines
AndroidJUnitRunner 的输出行。
.PARAMETER Sizes
按升序排列的预期语料规模。
.PARAMETER SamplesPerSize
每档应完成的查询次数。
.OUTPUTS
各档解析后的性能记录。
#>
function Parse-Measurements($Lines, $Sizes, $SamplesPerSize) {
    if (-not ($Lines -match '^OK \(1 test\)\s*$')) {
        throw "Android 基准测试未完成。`n$($Lines -join "`n")"
    }

    $records = @(foreach ($line in $Lines) {
        if (-not $line.StartsWith("RECALL_PERFORMANCE`t")) { continue }
        $fields = $line -split "`t"
        if ($fields.Count -ne 10 -or $fields[1] -notmatch '^\d+$' -or $fields[2] -notmatch '^\d+$') {
            throw "出现无法识别的基准测试记录 $line"
        }
        $stages = @(foreach ($field in $fields[3..9]) {
            if ($field -notmatch '^\d+(\.\d+)?$') { throw "无效的耗时字段 $field" }
            [double]::Parse($field, $invariant)
        })
        [pscustomobject]@{
            Count = [int] $fields[1]
            Samples = [int] $fields[2]
            Read = $stages[0]
            Bm25 = $stages[1]
            Encode = $stages[2]
            Score = $stages[3]
            Vector = $stages[4]
            Parallel = $stages[5]
            Slowest = $stages[6]
        }
    })
    if ($records.Count -ne $Sizes.Count) { throw '压测返回的规模数量与请求不一致。' }
    for ($i = 0; $i -lt $Sizes.Count; $i++) {
        if ($records[$i].Count -ne $Sizes[$i] -or $records[$i].Samples -ne $SamplesPerSize) {
            throw "规模 $($Sizes[$i]) 的压测样本不完整。"
        }
    }
    return $records
}

<#
.SYNOPSIS
读取生产召回策略的耗时、完成次数与参考候选保留率。
.PARAMETER Lines
AndroidJUnitRunner 的输出行。
.PARAMETER Sizes
各档预期语料规模。
.PARAMETER SamplesPerSize
每档采样数。
.OUTPUTS
经过校验的策略记录。
#>
function Parse-Strategies($Lines, $Sizes, $SamplesPerSize) {
    $modes = [ordered]@{ FULL_CORPUS_BM25 = '全库 BM25' }
    $records = @{}
    foreach ($line in $Lines) {
        if (-not $line.StartsWith("RECALL_STRATEGY`t")) { continue }
        $fields = $line -split "`t"
        if ($fields.Count -ne 21 -or $fields[1] -notmatch '^\d+$' -or -not $modes.Contains($fields[2]) -or
            $fields[3] -ne "$SamplesPerSize" -or ($fields[4..11] -notmatch '^(?:-|\d+(?:\.\d+)?)$').Count -ne 0 -or
            ($fields[12..14] -notmatch '^\d+$').Count -ne 0 -or ($fields[15..19] -notmatch '^(?:-|\d+/\d+)$').Count -ne 0 -or
            $fields[20] -notmatch '^\d+(\.\d+)?$') {
            throw "出现无法识别的策略记录 $line"
        }
        $count = [int] $fields[1]
        $key = "$count/$($fields[2])"
        if ($count -notin $Sizes -or $records.ContainsKey($key)) { throw "策略记录重复或规模无效 $key" }
        $records[$key] = [pscustomobject]@{
            Count = $count
            Label = $modes[$fields[2]]
            Times = @($fields[20]) + $fields[4..11]
            Completion = @($fields[12..14] | ForEach-Object { "$_/$SamplesPerSize" })
            Retention = $fields[15..19]
        }
    }
    foreach ($count in $Sizes) {
        foreach ($mode in $modes.Keys) {
            $key = "$count/$mode"
            if (-not $records.ContainsKey($key)) { throw "缺少策略记录 $key" }
            $records[$key]
        }
    }
}

<#
.SYNOPSIS
生成可离线浏览的单文件 HTML 报告。
.PARAMETER Records
全部经过验证的压测记录。
.PARAMETER Strategies
生产召回策略的实测记录。
.PARAMETER DeviceLabel
设备型号及平台说明。
.PARAMETER Destination
HTML 输出文件的绝对路径。
#>
function Write-Report($Records, $Strategies, $DeviceLabel, $Destination) {
    $device = [System.Net.WebUtility]::HtmlEncode($DeviceLabel)
    $now = [DateTimeOffset]::Now.ToString('yyyy-MM-dd HH:mm:ss zzz', $invariant)
    $count = ($Records[-1].Count).ToString('N0', $invariant)
    $parallel = ($Records[-1].Parallel).ToString('N1', $invariant)
    $samples = ($Records | Measure-Object -Property Samples -Sum).Sum
    $axis = [Math]::Max(200, ($Records | ForEach-Object { [Math]::Max($_.Bm25, $_.Vector) } | Measure-Object -Maximum).Maximum)
    $reference = (20000 / $axis).ToString('0.###', $invariant)

    $chart = foreach ($record in $Records) {
        $label = $record.Count.ToString('N0', $invariant)
        $keyword = $record.Bm25.ToString('N1', $invariant)
        $semantic = $record.Vector.ToString('N1', $invariant)
        $keywordWidth = (100 * $record.Bm25 / $axis).ToString('0.###', $invariant)
        $semanticWidth = (100 * $record.Vector / $axis).ToString('0.###', $invariant)
        @"
<div class="chart-row">
  <h3>$label 条</h3>
  <div class="tracks">
    <div class="track"><span class="fill bm25" style="width:$keywordWidth%"></span><span class="reference" style="left:$reference%"></span></div>
    <div class="track"><span class="fill vector" style="width:$semanticWidth%"></span><span class="reference" style="left:$reference%"></span></div>
  </div>
  <div class="bar-values"><span aria-label="BM25 $keyword 毫秒">$keyword</span><span aria-label="向量 $semantic 毫秒">$semantic</span></div>
</div>
"@
    }
    $rows = foreach ($record in $Records) {
        $columns = @($record.Read, $record.Bm25, $record.Encode, $record.Score, $record.Vector, $record.Parallel, $record.Slowest)
        $cells = foreach ($value in $columns) { '<td>' + $value.ToString('N1', $invariant) + '</td>' }
        '<tr><th scope="row">' + $record.Count.ToString('N0', $invariant) + '</th><td>' + $record.Samples + '</td>' + ($cells -join '') + '</tr>'
    }
    $sessionRows = foreach ($record in $Strategies) {
        $cells = foreach ($value in $record.Times) { "<td>$value</td>" }
        '<tr><th scope="row">' + $record.Count.ToString('N0', $invariant) + "</th><td>$($record.Label)</td>" +
            ($cells -join '') + '</tr>'
    }
    $qualityRows = foreach ($record in $Strategies) {
        $cells = foreach ($value in ($record.Completion + $record.Retention)) { "<td>$value</td>" }
        '<tr><th scope="row">' + $record.Count.ToString('N0', $invariant) + "</th><td>$($record.Label)</td>" +
            ($cells -join '') + '</tr>'
    }
    $html = @"
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>长期记忆召回性能</title>
<style>
:root { color-scheme: light dark; --bg:#f1f5f3; --surface:#fff; --ink:#182922; --quiet:#4d655d; --line:#cbd8d1; --bm25:#136558; --vector:#285696; --track:#e9efec; --reference:#6a4b19; }
@media (prefers-color-scheme: dark) { :root { --bg:#14201b; --surface:#1b2a23; --ink:#edf6ef; --quiet:#b1c2b8; --line:#40544a; --bm25:#7ed9c0; --vector:#a8caff; --track:#2a3d34; --reference:#ffd48b; } }
* { box-sizing:border-box; }
body { margin:0; background:var(--bg); color:var(--ink); font:16px/1.55 system-ui,"Microsoft YaHei",sans-serif; }
main { width:min(1100px,calc(100% - 36px)); margin:42px auto; }
h1,h2,h3,p { margin:0; }
h1 { font-size:clamp(1.9rem,5vw,2.85rem); line-height:1.2; }
h2 { font-size:1.25rem; margin-bottom:13px; }
h3 { font-size:.95rem; }
.meta,.note { color:var(--quiet); font-size:.88rem; }
.meta { margin-top:12px; }
.summary { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:12px; margin:24px 0; }
.metric,section { border:1px solid var(--line); background:var(--surface); border-radius:10px; }
.metric { padding:14px 16px; }
.metric span { display:block; color:var(--quiet); font-size:.86rem; }
.metric strong { display:block; font-size:1.6rem; font-variant-numeric:tabular-nums; }
section { padding:19px; margin-bottom:16px; }
.legend { display:flex; flex-wrap:wrap; gap:8px 18px; color:var(--quiet); font-size:.88rem; margin-bottom:14px; }
.dot { display:inline-block; width:.7rem; height:.7rem; border-radius:3px; margin-right:.35rem; }
.bm25 { background:var(--bm25); } .vector { background:var(--vector); }
.chart-row { display:grid; grid-template-columns:76px minmax(0,1fr) 78px; gap:12px; align-items:center; padding:7px 0; border-top:1px solid var(--line); }
.tracks,.bar-values { display:grid; gap:5px; grid-template-rows:17px 17px; }
.track { position:relative; border-radius:3px; background:var(--track); }
.fill { display:block; height:100%; border-radius:3px; }
.reference { position:absolute; top:0; bottom:0; border-left:2px dashed var(--reference); }
.bar-values { text-align:right; line-height:17px; font-size:.85rem; font-variant-numeric:tabular-nums; }
.scroll { overflow-x:auto; }
table { border-collapse:collapse; width:100%; font-size:.89rem; font-variant-numeric:tabular-nums; }
th,td { padding:9px 11px; text-align:right; white-space:nowrap; border-bottom:1px solid var(--line); }
thead th { color:var(--quiet); font-weight:650; }
th:first-child { text-align:left; }
tbody tr:last-child th,tbody tr:last-child td { border-bottom:0; }
.note { margin-top:13px; max-width:78ch; }
@media (max-width:600px) { main { width:calc(100% - 24px); margin:24px auto; } .summary { grid-template-columns:1fr; gap:7px; } .metric,section { padding:13px; } .metric strong { font-size:1.3rem; } .chart-row { grid-template-columns:60px minmax(0,1fr) 62px; gap:7px; } }
@media print { main { width:100%; margin:0; } .scroll { overflow:visible; } section { break-inside:avoid; } }
</style>
</head>
<body><main>
<header><h1>长期记忆召回性能</h1><p class="meta">$device · $now · 合成事实</p></header>
<div class="summary">
  <div class="metric"><span>最大事实规模</span><strong>$count 条</strong></div>
  <div class="metric"><span>最大规模并行召回中位数</span><strong>$parallel ms</strong></div>
  <div class="metric"><span>全量参考查询</span><strong>$samples 次</strong></div>
</div>
<section aria-labelledby="branches">
  <h2 id="branches">全量精确参考耗时</h2>
  <div class="legend"><span><i class="dot bm25"></i>BM25</span><span><i class="dot vector"></i>向量</span><span>虚线为 200 ms</span></div>
  <div>$($chart -join "`n")</div>
  <p class="note">单位为毫秒。每档两条横条使用相同刻度，向量耗时包含 BGE 查询编码和精确评分。</p>
</section>
<section aria-labelledby="measurements">
  <h2 id="measurements">各阶段明细</h2>
  <div class="scroll" tabindex="0"><table>
    <thead><tr><th scope="col">事实条数</th><th scope="col">样本数</th><th scope="col">读库＋解码</th><th scope="col">BM25</th><th scope="col">BGE 编码</th><th scope="col">精确评分</th><th scope="col">向量合计</th><th scope="col">并行＋融合</th><th scope="col">并行最慢</th></tr></thead>
    <tbody>$($rows -join "`n")</tbody>
  </table></div>
  <p class="note">单位为毫秒。除「并行最慢」外均为中位数。读库独立执行 3 次，表中可与并行召回分别比较。每档预热 2 轮，采样时等待两个支路自然完成。测试使用本地模拟事实和真实 BGE 查询编码，覆盖本地召回流程。</p>
</section>
<section aria-labelledby="session">
  <h2 id="session">实际会话的策略耗时</h2>
  <div class="scroll" tabindex="0"><table>
    <thead><tr><th scope="col">事实条数</th><th scope="col">策略</th><th scope="col">冷预加载</th><th scope="col">热语料</th><th scope="col">BGE 编码</th><th scope="col">1-bit 初筛</th><th scope="col">BM25 评分</th><th scope="col">余弦精排</th><th scope="col">融合</th><th scope="col">回复上下文 P50</th><th scope="col">回复上下文 P95</th></tr></thead>
    <tbody>$($sessionRows -join "`n")</tbody>
  </table></div>
  <p class="note">单位为毫秒。冷预加载从打开会话算到语料实际就绪。实际热会话走生产入口，保留 200 ms 召回预算，每档先预热全部查询再采样。各阶段仅统计已完成的样本并显示中位数。横线表示该阶段没有执行或完成。可用向量超过 2,000 条时开启初筛。</p>
</section>
<section aria-labelledby="quality">
  <h2 id="quality">按时返回与候选保留</h2>
  <div class="scroll" tabindex="0"><table>
    <thead><tr><th scope="col">事实条数</th><th scope="col">策略</th><th scope="col">语料就绪</th><th scope="col">BM25 返回</th><th scope="col">向量返回</th><th scope="col">BM25 保留</th><th scope="col">向量保留</th><th scope="col">采纳事实保留</th><th scope="col">反向向量姓名</th><th scope="col">正常 BGE 姓名</th></tr></thead>
    <tbody>$($qualityRows -join "`n")</tbody>
  </table></div>
  <p class="note">完成率按实际会话查询计数。保留率以全量精确参考候选为分母，包含召回截止时间的影响。「反向向量姓名」把目标事实的向量设为查询向量的反方向，用来验证可构造的漏召回。「正常 BGE 姓名」沿用 BGE 生成查询和事实向量。前 2,100 条内除反向用例外使用真实 BGE 编码生成向量，其余使用固定随机向量扩容。</p>
</section>
</main></body></html>
"@
    [System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($Destination)) | Out-Null
    [System.IO.File]::WriteAllText($Destination, $html, [System.Text.UTF8Encoding]::new($false))
}

$sizes = @($Counts -split ',' | ForEach-Object {
    $item = $_.Trim()
    $parsed = 0
    if ($item -notmatch '^[0-9]+$' -or -not [int]::TryParse($item, [ref] $parsed) -or $parsed -le 0) {
        throw "事实条数必须是正整数，收到 $item"
    }
    $parsed
} | Sort-Object -Unique)
if ($Samples -lt 1) { throw '-Samples 至少为 1。' }
$adb = Find-Adb $AdbPath $repositoryRoot
$serial = Select-Device $adb $DeviceSerial
$destination = if ([System.IO.Path]::IsPathRooted($OutputPath)) { [System.IO.Path]::GetFullPath($OutputPath) }
    else { [System.IO.Path]::GetFullPath((Join-Path $repositoryRoot $OutputPath)) }

Push-Location -LiteralPath $repositoryRoot
try {
    $gradleArguments = @(':character-memory:assembleDebugAndroidTest', '--console=plain')
    if ($Offline) { $gradleArguments += '--offline' }
    & (Join-Path $repositoryRoot 'gradlew.bat') @gradleArguments
    if ($LASTEXITCODE -ne 0) { throw '构建压测 APK 失败。' }
    $apk = Join-Path $repositoryRoot 'character-memory/build/outputs/apk/androidTest/debug/character-memory-debug-androidTest.apk'
    & $adb -s $serial install -r -t $apk
    if ($LASTEXITCODE -ne 0) { throw '安装压测 APK 失败。' }

    $model = (& $adb -s $serial shell getprop ro.product.model) -join ' '
    $android = (& $adb -s $serial shell getprop ro.build.version.release) -join ' '
    $abi = (& $adb -s $serial shell getprop ro.product.cpu.abi) -join ' '
    $device = "$model · Android $android · $abi".Trim()
    $testArguments = @('-s', $serial, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'counts', ($sizes -join ','),
        '-e', 'samples', "$Samples", '-e', 'class', 'com.duoravens.charactermemory.perf.RecallPerformanceProbeTest',
        'com.duoravens.charactermemory.test/androidx.test.runner.AndroidJUnitRunner')
    $output = & $adb @testArguments | ForEach-Object {
        if ($_ -match '^RECALL_(PERFORMANCE|STRATEGY)\t') { Write-Host $_ }
        $_
    }
    if ($LASTEXITCODE -ne 0) { throw "运行压测失败。`n$($output -join "`n")" }
    $results = @(Parse-Measurements $output $sizes $Samples)
    $strategies = @(Parse-Strategies $output $sizes $Samples)
    Write-Report $results $strategies $device $destination
    Write-Output $destination
} finally {
    Pop-Location
}
