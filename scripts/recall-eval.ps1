<#
.SYNOPSIS
在 Android 设备上运行离线记忆召回质量评测，输出 JSON 和单文件 HTML。
.PARAMETER DatasetDir
包含 message.json、facts.json 和 queries.json 的语料目录。
.PARAMETER NoiseCount
追加的确定性中文干扰事实条数。
.PARAMETER Baseline
用于比较的历史 JSON 报告。
.PARAMETER JsonOutputPath
JSON 报告输出路径。
.PARAMETER HtmlOutputPath
HTML 报告输出路径。
.PARAMETER DeviceSerial
需要运行评测的 ADB 设备序列号。
.PARAMETER AdbPath
ADB 可执行文件路径。
.PARAMETER Offline
使用本机 Gradle 缓存离线构建测试包。
#>
[CmdletBinding()]
param(
    [string] $DatasetDir = 'eval/recall-golden',
    [ValidateRange(0, [int]::MaxValue)] [int] $NoiseCount = 0,
    [string] $Baseline,
    [string] $JsonOutputPath = 'build/reports/recall-eval.json',
    [string] $HtmlOutputPath = 'build/reports/recall-eval.html',
    [string] $DeviceSerial,
    [string] $AdbPath,
    [switch] $Offline
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$utf8 = [System.Text.UTF8Encoding]::new($false, $true)
$OutputEncoding = $utf8
$repository = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'recall-eval-report.ps1')

<#
.SYNOPSIS
从环境变量、本地 Android SDK 配置及 PATH 定位 adb。
.PARAMETER Path
显式指定的 ADB 路径。
.OUTPUTS
ADB 可执行文件路径。
#>
function Find-Adb($Path) {
    if ($Path) {
        if (!(Test-Path -LiteralPath $Path -PathType Leaf)) { throw "ADB 文件不存在 $Path" }
        return (Resolve-Path -LiteralPath $Path).Path
    }
    $roots = @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME)
    $properties = Join-Path $repository 'local.properties'
    if (Test-Path -LiteralPath $properties -PathType Leaf) {
        $setting = Select-String -LiteralPath $properties -Pattern '^\s*sdk\.dir\s*=\s*(.+)$' | Select-Object -First 1
        if ($setting) { $roots += ($setting.Matches[0].Groups[1].Value -replace '\\([:\\ ])', '$1').Trim() }
    }
    $name = if ($IsWindows) { 'adb.exe' } else { 'adb' }
    foreach ($root in $roots) {
        if (!$root) { continue }
        $candidate = Join-Path $root "platform-tools/$name"
        if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
    }
    $command = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$command) { throw '找不到 adb，请配置本机 Android SDK 或传入 -AdbPath。' }
    return $command.Source
}

<#
.SYNOPSIS
将 JSON 值转换为 PowerShell 对象，保留数组及原始字符串类型。
.PARAMETER Element
已通过语法校验的 JSON 值。
.OUTPUTS
对应的字典、数组、字符串、数值、布尔值或空值。
#>
function ConvertFrom-RecallValue([System.Text.Json.JsonElement] $Element) {
    switch ($Element.ValueKind) {
        Object {
            $fields = [System.Collections.Specialized.OrderedDictionary]::new([StringComparer]::Ordinal)
            foreach ($field in $Element.EnumerateObject()) { $fields[$field.Name] = ConvertFrom-RecallValue $field.Value }
            return $fields
        }
        Array {
            $items = [System.Collections.Generic.List[object]]::new()
            foreach ($item in $Element.EnumerateArray()) { $items.Add((ConvertFrom-RecallValue $item)) }
            return ,($items.ToArray())
        }
        String { return $Element.GetString() }
        Number {
            $integer = 0L
            if ($Element.TryGetInt64([ref] $integer)) { return $integer }
            return $Element.GetDouble()
        }
        True { return $true }
        False { return $false }
        Null { return $null }
    }
}

<#
.SYNOPSIS
解析 JSON 正文及其顶层类型。
.PARAMETER Body
JSON 正文。
.PARAMETER Kind
所需的 JSON 顶层类型。
.OUTPUTS
解析后的对象或保留数组形状的 JSON 数组。
#>
function ConvertFrom-RecallJson([string] $Body, [System.Text.Json.JsonValueKind] $Kind) {
    $document = [System.Text.Json.JsonDocument]::Parse($Body)
    try {
        if ($document.RootElement.ValueKind -ne $Kind) { throw "顶层须为 $Kind" }
        $value = ConvertFrom-RecallValue $document.RootElement
        return ,$value
    } finally { $document.Dispose() }
}

<#
.SYNOPSIS
读取严格 UTF-8 JSON 并校验顶层形状。
.PARAMETER Path
待检查的文件路径。
.PARAMETER Kind
所需的 JSON 顶层类型。
.OUTPUTS
解析后的对象或保留数组形状的 JSON 数组。
#>
function Read-Json($Path, [System.Text.Json.JsonValueKind] $Kind) {
    try {
        $body = [System.IO.File]::ReadAllText($Path, $utf8)
        $value = ConvertFrom-RecallJson $body $Kind
        return ,$value
    } catch { throw "无法读取 $Path。$($_.Exception.Message)" }
}

<#
.SYNOPSIS
从设备私有缓存读取 UTF-8 观测文件，保留设备输出的原始字节。
.PARAMETER Adb
ADB 可执行文件路径。
.PARAMETER Serial
模拟器或设备序列号。
.PARAMETER Package
仪器测试包名。
.PARAMETER RemotePath
设备私有目录中的观测文件路径。
.OUTPUTS
原始 JSON 文本。
#>
function Read-DeviceFile($Adb, $Serial, $Package, $RemotePath) {
    $start = [System.Diagnostics.ProcessStartInfo]::new($Adb)
    $start.RedirectStandardOutput = $true
    $start.UseShellExecute = $false
    foreach ($item in @('-s', $Serial, 'exec-out', 'run-as', $Package, 'cat', $RemotePath)) {
        $start.ArgumentList.Add($item)
    }
    $start.StandardOutputEncoding = $utf8
    $process = [System.Diagnostics.Process]::Start($start)
    try {
        $body = $process.StandardOutput.ReadToEnd()
        $process.WaitForExit()
        if ($process.ExitCode -ne 0) { throw "读取设备观测文件失败，ADB 退出码 $($process.ExitCode)。" }
        return $body
    } finally { $process.Dispose() }
}

$dataset = [IO.Path]::GetFullPath($DatasetDir, $repository)
if (!(Test-Path -LiteralPath $dataset -PathType Container)) { throw "数据集目录不存在 $dataset" }
$names = @('message.json', 'facts.json', 'queries.json')
$inputRows = @{}
foreach ($name in $names) { $inputRows[$name] = Read-Json (Join-Path $dataset $name) Array }
$jsonPath = [IO.Path]::GetFullPath($JsonOutputPath, $repository)
$htmlPath = [IO.Path]::GetFullPath($HtmlOutputPath, $repository)
$inputPaths = @($names | ForEach-Object { Join-Path $dataset $_ })
$reference = $null
if ($Baseline) {
    $referencePath = [IO.Path]::GetFullPath($Baseline, $repository)
    $reference = Read-Json $referencePath Object
    Test-Baseline $reference $referencePath
}
if ($jsonPath -eq $htmlPath -or $jsonPath -in $inputPaths -or $htmlPath -in $inputPaths) {
    throw '报告需使用两个不同的输出路径，且须与数据集文件路径不同。'
}

$adb = Find-Adb $AdbPath
$devices = & $adb devices
if ($LASTEXITCODE -ne 0) { throw 'ADB 无法列出设备。' }
$online = @(foreach ($line in $devices) { if ($line -match '^(\S+)\s+device\s*$') { $Matches[1] } })
if ($DeviceSerial) {
    if ($DeviceSerial -notin $online) { throw "指定设备 $DeviceSerial 不在线。" }
} elseif ($online.Count -eq 1) { $DeviceSerial = $online[0] }
elseif ($online.Count -eq 0) { throw '未找到在线设备，请启动 Android 模拟器或连接已授权设备。' }
else { throw "多台设备在线，请传入 -DeviceSerial。可用设备 $($online -join '、')" }

Push-Location -LiteralPath $repository
try {
    $gradleArgs = @(':character-memory:assembleDebugAndroidTest', '--console=plain')
    if ($Offline) { $gradleArgs += '--offline' }
    $gradle = if ($IsWindows) { 'gradlew.bat' } else { 'gradlew' }
    & (Join-Path $repository $gradle) @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw '构建质量评测 APK 失败。' }
} finally { Pop-Location }

$package = 'com.duoravens.charactermemory.test'
$apk = Join-Path $repository 'character-memory/build/outputs/apk/androidTest/debug/character-memory-debug-androidTest.apk'
& $adb -s $DeviceSerial install -r -t $apk
if ($LASTEXITCODE -ne 0) { throw '安装质量评测 APK 失败。' }
$session = 'recall-eval-' + [Guid]::NewGuid().ToString('N')
$remote = "cache/$session"
try {
    & $adb -s $DeviceSerial shell run-as $package mkdir -p $remote
    if ($LASTEXITCODE -ne 0) { throw '创建设备评测目录失败。' }
    foreach ($name in $names) {
        Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $dataset $name) |
            & $adb -s $DeviceSerial shell -T "run-as $package sh -c 'cat > $remote/$name'"
        if ($LASTEXITCODE -ne 0) { throw "推送数据集文件失败 $name" }
    }
    Write-Host "正在 $DeviceSerial 离线构建向量并测量召回，干扰事实 $NoiseCount 条。"
    $instrument = @('-s', $DeviceSerial, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'recallEval', $session,
        '-e', 'noiseCount', "$NoiseCount", '-e', 'class', 'com.duoravens.charactermemory.perf.RecallEvalProbeTest',
        "$package/androidx.test.runner.AndroidJUnitRunner")
    $result = & $adb @instrument | ForEach-Object { Write-Host $_; $_ }
    if ($LASTEXITCODE -ne 0 -or !($result -match '^OK \(1 test\)\s*$')) { throw '设备端质量评测未完成，请查看仪器测试日志。' }
    $raw = ConvertFrom-RecallJson (Read-DeviceFile $adb $DeviceSerial $package "$remote/observations.json") Object
    if (!$raw.meta -or $raw.cases.Count -ne $inputRows['queries.json'].Count -or $raw.meta.noiseCount -ne $NoiseCount) {
        throw '设备返回的观测与请求不一致。'
    }
} finally {
    & $adb -s $DeviceSerial shell run-as $package rm -rf $remote
    if ($LASTEXITCODE -ne 0) { throw "设备临时目录清理失败 $remote" }
}

$raw.meta.datasetPath = [IO.Path]::GetRelativePath($repository, $dataset).Replace('\', '/')
if ($raw.meta.datasetPath.StartsWith('../')) { $raw.meta.datasetPath = $dataset }
$raw.meta.deviceSerial = $DeviceSerial
$raw.meta.runAt = [DateTimeOffset]::FromUnixTimeMilliseconds($raw.meta.runAtEpochMs).ToString('o')
$report = New-RecallReport $raw $inputRows['facts.json'] $reference
$html = ConvertTo-RecallHtml $report
$json = ConvertTo-Json -InputObject $report -Depth 40
foreach ($path in @($jsonPath, $htmlPath)) {
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
}
[IO.File]::WriteAllText($jsonPath, $json, $utf8)
[IO.File]::WriteAllText($htmlPath, $html, $utf8)
Write-Output $jsonPath, $htmlPath
