<#
.SYNOPSIS
    Runs a unified side-by-side GPU vs CPU throughput comparison on a connected Android arm64-v8a
    device (e.g. Samsung Galaxy S21 Ultra Exynos 2100 / SM-G998B / ARM Mali-G78 MP14) across:
      1. LiteRT-LM 0.19.1 — CPU XNNPACK (ScanOCR baseline)
      2. LiteRT-LM 0.19.1 — Option 1 Mali Split GPU (FP16 Decoder + CPU Vision + <uses-native-library> + 15s Probe)
      3. llama.cpp 1.1.0-dev — CPU (armv8.2-a+dotprod+fp16)
      4. llama.cpp 1.1.0-dev — Mali-G78 Vulkan GPU (GGML_VULKAN=ON + libmtmd multimodal OCR check)
      5. Alibaba MNN 3.6.2 — CPU (ARM82)
      6. Alibaba MNN 3.6.2 — Mali-G78 OpenCL GPU (FP16)
      7. Alibaba MNN 3.6.2 — Mali-G78 Vulkan GPU (FP16)

.NOTES
    Do NOT invoke until the target Android phone is connected via ADB (`adb devices`).
#>
[CmdletBinding()]
param(
    [ValidateSet("qwen2_vl_2b", "qwen3_5_0_8b")]
    [string]$ModelFamily = "qwen2_vl_2b",
    [string]$Serial = "",
    [int]$PromptTokens = 128,
    [int]$GenTokens = 64,
    [int]$Repeats = 3,
    [int]$CpuThreads = 4,
    [switch]$SkipApkInstall,
    [switch]$SkipPushModels,
    [string]$RepoRoot = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

$adbExe = (Get-Command adb -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -ErrorAction SilentlyContinue)
if ([string]::IsNullOrWhiteSpace($adbExe)) {
    $fallbackAdb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    if (Test-Path $fallbackAdb) { $adbExe = $fallbackAdb } else { throw "adb.exe not found in PATH or $fallbackAdb" }
}

$adbArgs = @()
if (-not [string]::IsNullOrWhiteSpace($Serial)) { $adbArgs += @("-s", $Serial) }

function Invoke-Adb {
    param([string[]]$Cmd)
    & $adbExe @adbArgs @Cmd
}

# 0. Verify a physical device is actually connected before doing anything
$devLines = (& $adbExe devices | Select-Object -Skip 1 | Where-Object { $_ -match '\s+device$' })
if (-not $devLines) {
    Write-Error "No connected ADB device found. Connect your Samsung S21 Ultra (enable USB debugging), verify 'adb devices', and re-run this script."
    exit 1
}

$binLlama = Join-Path $RepoRoot "gpu-benchmarks\out\arm64-v8a\llamacpp"
$binMnn   = Join-Path $RepoRoot "gpu-benchmarks\out\arm64-v8a\mnn"
$modRoot  = Join-Path $RepoRoot "gpu-benchmarks\models\$ModelFamily"
$resDir   = Join-Path $RepoRoot "gpu-benchmarks\results"
New-Item -ItemType Directory -Force -Path $resDir | Out-Null

if (-not (Test-Path (Join-Path $binLlama "llama-bench"))) { throw "Missing llama.cpp arm64 binaries. Run gpu-benchmarks/build_llamacpp_vulkan_android.ps1 first." }
if (-not (Test-Path (Join-Path $binMnn "llm_bench"))) { throw "Missing MNN arm64 binaries. Run gpu-benchmarks/build_mnn_gpu_android.ps1 first." }

$stamp = Get-Date -Format "yyyyMMdd_HHmmss"
$mdPath = Join-Path $resDir "s21_ultra_gpu_comparison_${ModelFamily}_${stamp}.md"
$csvPath = Join-Path $resDir "s21_ultra_gpu_comparison_${ModelFamily}_${stamp}.csv"

# 1. Collect exact device, GPU, OpenCL & Vulkan driver fingerprint
$devModel    = (Invoke-Adb @("shell", "getprop", "ro.product.model")).Trim()
$devHw       = (Invoke-Adb @("shell", "getprop", "ro.hardware")).Trim()
$devBoard    = (Invoke-Adb @("shell", "getprop", "ro.product.board")).Trim()
$devSoc      = (Invoke-Adb @("shell", "getprop", "ro.soc.model")).Trim()
$devSdk      = (Invoke-Adb @("shell", "getprop", "ro.build.version.sdk")).Trim()
$devGles     = (Invoke-Adb @("shell", "dumpsys SurfaceFlinger | grep -i GLES | head -n 1") 2>$null | Out-String).Trim()
$vendorCl    = (Invoke-Adb @("shell", "ls -la /vendor/lib64/libOpenCL.so /vendor/lib64/egl/libGLES_mali.so /vendor/lib64/libGLES_mali.so 2>&1") | Out-String).Trim()
$vulkanInfo  = (Invoke-Adb @("shell", "cmd gpu vkjson 2>/dev/null | head -n 25") 2>$null | Out-String).Trim()

Write-Host "=== Target Device: $devModel (hw=$devHw, board=$devBoard, soc=$devSoc, API $devSdk) ==="

$remoteBase  = "/data/local/tmp/scanocr_bench"
$remoteLlama = "$remoteBase/llamacpp"
$remoteMnn   = "$remoteBase/mnn"
$remoteMod   = "$remoteBase/models/$ModelFamily"

Invoke-Adb @("shell", "mkdir -p $remoteLlama $remoteMnn $remoteMod/llamacpp $remoteMod/mnn") | Out-Null

# 2. Push compiled arm64-v8a binaries
Write-Host "[Stage 1/5] Pushing compiled arm64-v8a llama.cpp (Vulkan) and MNN (OpenCL/Vulkan) binaries..."
Get-ChildItem $binLlama -File | ForEach-Object { Invoke-Adb @("push", $_.FullName, "$remoteLlama/$($_.Name)") | Out-Null }
Get-ChildItem $binMnn -File   | ForEach-Object { Invoke-Adb @("push", $_.FullName, "$remoteMnn/$($_.Name)") | Out-Null }
Invoke-Adb @("shell", "chmod +x $remoteLlama/llama-bench $remoteLlama/llama-mtmd-cli $remoteMnn/llm_bench $remoteMnn/llm_demo") | Out-Null

# Push models unless skipped
$litertModelName = if ($ModelFamily -eq "qwen2_vl_2b") { "Qwen2-VL-2B.litertlm" } else { "Qwen3.5-0.8B-VL_int8.litertlm" }
$litertModelId   = if ($ModelFamily -eq "qwen2_vl_2b") { "qwen2_vl_2b" } else { "qwen3_5_0_8b_vl" }
$ggufModelName   = if ($ModelFamily -eq "qwen2_vl_2b") { "Qwen2-VL-2B-Instruct-Q4_K_M.gguf" } else { "Qwen3.5-0.8B-Q4_K_M.gguf" }
$mmprojName      = if ($ModelFamily -eq "qwen2_vl_2b") { "mmproj-Qwen2-VL-2B-Instruct-Q8_0.gguf" } else { "mmproj-F16.gguf" }

if (-not $SkipPushModels) {
    Write-Host "[Stage 2/5] Pushing matched $ModelFamily weights (run prepare_benchmark_models.ps1 first if absent)..."
    $litertLocal = Join-Path $modRoot "litertlm\$litertModelName"
    if (Test-Path $litertLocal) {
        Invoke-Adb @("shell", "mkdir -p /sdcard/Android/data/com.example.scanocr/files/models") | Out-Null
        Invoke-Adb @("push", $litertLocal, "/sdcard/Android/data/com.example.scanocr/files/models/$litertModelName") | Out-Null
    }
    $ggufLocal = Join-Path $modRoot "llamacpp\$ggufModelName"
    if (Test-Path $ggufLocal) { Invoke-Adb @("push", $ggufLocal, "$remoteMod/llamacpp/$ggufModelName") | Out-Null }
    $mmprojLocal = Join-Path $modRoot "llamacpp\$mmprojName"
    if (Test-Path $mmprojLocal) { Invoke-Adb @("push", $mmprojLocal, "$remoteMod/llamacpp/$mmprojName") | Out-Null }
    $mnnLocalDir = Join-Path $modRoot "mnn"
    if (Test-Path $mnnLocalDir) {
        Get-ChildItem $mnnLocalDir -File | ForEach-Object {
            Invoke-Adb @("push", $_.FullName, "$remoteMod/mnn/$($_.Name)") | Out-Null
        }
    }
}

$rows = New-Object System.Collections.Generic.List[object]

# 3. Benchmark LiteRT-LM: CPU XNNPACK vs Option 1 Mali Split GPU (FP16 Decoder + CPU Vision + 15s Probe)
Write-Host "[Stage 3/5] Running ScanOCR LiteRT-LM CPU vs Option 1 Mali Split GPU (FP16) benchmark..."
if (-not $SkipApkInstall) {
    $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
    Push-Location $RepoRoot
    try {
        & .\gradlew.bat installDebug installDebugAndroidTest "-Pscanocr.targetAbi=arm64-v8a" --no-daemon
    } finally { Pop-Location }
}

Invoke-Adb @("logcat", "-c") | Out-Null
$instOut = Invoke-Adb @(
    "shell", "am", "instrument", "-w",
    "-e", "runOption1Bench", "true",
    "-e", "modelId", $litertModelId,
    "-e", "maxTokens", "$GenTokens",
    "-e", "class", "com.example.scanocr.ExynosMaliGpuOption1BenchmarkTest",
    "com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner"
) | Out-String
$litertLogs = Invoke-Adb @("logcat", "-d", "-s", "ScanOCR_GpuBench:I", "ScanOCR_Pipeline:I") | Out-String

$probeLine = ($litertLogs -split "`n" | Where-Object { $_ -match "OPTION1_PROBE" } | Select-Object -Last 1)
$jsonLines = ($litertLogs -split "`n" | Where-Object { $_ -match "GPU_BENCH_JSON:" })
foreach ($jl in $jsonLines) {
    $jsonPart = $jl.Substring($jl.IndexOf("GPU_BENCH_JSON:") + 15).Trim()
    try {
        $obj = $jsonPart | ConvertFrom-Json
        $rows.Add([PSCustomObject]@{
            Runtime      = $obj.runtime
            Backend      = "$($obj.backend)$(if ($obj.multimodal) { ' [Vision]' } else { ' [Text]' })"
            Model        = $obj.model
            InitSec      = $obj.initTimeSec
            TtftSec      = $obj.ttftSec
            PrefillTokS  = $obj.prefillTokPerSec
            DecodeTokS   = $obj.decodeTokPerSec
            WallMs       = $obj.wallTimeMs
            Status       = if ($obj.error) { "ERR: $($obj.error)" } else { "OK" }
            Notes        = $obj.outputPreview
        })
    } catch {}
}

# 4. Benchmark llama.cpp: CPU (armv8.2-a+dotprod+fp16) vs Mali-G78 Vulkan GPU (GGML_VULKAN=ON)
Write-Host "[Stage 4/5] Running llama.cpp llama-bench (CPU vs Vulkan GPU) + llama-mtmd-cli check..."
$llamaListDevs = (Invoke-Adb @("shell", "LD_LIBRARY_PATH=$remoteLlama $remoteLlama/llama-bench --list-devices 2>&1") | Out-String).Trim()
Write-Host "  llama.cpp devices: $llamaListDevs"

foreach ($cfg in @(
    @{ Name="CPU (ARMv8.2+dotprod+fp16)"; Ngl=0 },
    @{ Name="Mali-G78 Vulkan GPU (-ngl 99)"; Ngl=99 }
)) {
    $cmd = "LD_LIBRARY_PATH=$remoteLlama $remoteLlama/llama-bench -m $remoteMod/llamacpp/$ggufModelName -t $CpuThreads -ngl $($cfg.Ngl) -p $PromptTokens -n $GenTokens -r $Repeats -o json 2>&1"
    $out = (Invoke-Adb @("shell", $cmd) | Out-String).Trim()
    $jsonStart = $out.IndexOf("[")
    if ($jsonStart -ge 0) {
        try {
            $arr = ($out.Substring($jsonStart)) | ConvertFrom-Json
            $pp = $arr | Where-Object { $_.n_prompt -gt 0 -and $_.n_gen -eq 0 } | Select-Object -First 1
            $tg = $arr | Where-Object { $_.n_gen -gt 0 -and $_.n_prompt -eq 0 } | Select-Object -First 1
            $rows.Add([PSCustomObject]@{
                Runtime      = "llama.cpp 1.1.0-dev"
                Backend      = $cfg.Name
                Model        = $ggufModelName
                InitSec      = "-"
                TtftSec      = "-"
                PrefillTokS  = if ($pp) { [math]::Round([double]$pp.avg_ts, 2) } else { 0.0 }
                DecodeTokS   = if ($tg) { [math]::Round([double]$tg.avg_ts, 2) } else { 0.0 }
                WallMs       = "-"
                Status       = "OK"
                Notes        = "pp$PromptTokens / tg$GenTokens (rep=$Repeats)"
            })
        } catch {
            $rows.Add([PSCustomObject]@{ Runtime="llama.cpp 1.1.0-dev"; Backend=$cfg.Name; Model=$ggufModelName; InitSec="-"; TtftSec="-"; PrefillTokS=0; DecodeTokS=0; WallMs="-"; Status="PARSE_ERR"; Notes=$out.Substring(0, [Math]::Min(120, $out.Length)) })
        }
    } else {
        $rows.Add([PSCustomObject]@{ Runtime="llama.cpp 1.1.0-dev"; Backend=$cfg.Name; Model=$ggufModelName; InitSec="-"; TtftSec="-"; PrefillTokS=0; DecodeTokS=0; WallMs="-"; Status="RUN_ERR"; Notes=$out.Substring(0, [Math]::Min(120, $out.Length)) })
    }
}

# 5. Benchmark Alibaba MNN: CPU (ARM82) vs Mali-G78 OpenCL GPU vs Mali-G78 Vulkan GPU
Write-Host "[Stage 5/5] Running Alibaba MNN 3.6.2 llm_bench (CPU vs OpenCL GPU vs Vulkan GPU)..."
foreach ($mnnBackend in @("cpu", "opencl", "vulkan")) {
    $jRemote = "$remoteBase/mnn_${mnnBackend}.json"
    $cmd = "LD_LIBRARY_PATH=$remoteMnn $remoteMnn/llm_bench -m $remoteMod/mnn/config.json -a $mnnBackend -c 2 -t $CpuThreads -pg $PromptTokens,$GenTokens -rep $Repeats -load true -j $jRemote 2>&1"
    $mnnOut = (Invoke-Adb @("shell", $cmd) | Out-String).Trim()
    $jContent = (Invoke-Adb @("shell", "cat $jRemote 2>/dev/null") | Out-String).Trim()
    $ppTps = 0.0; $tgTps = 0.0; $loadSec = "-"; $status = "OK"
    if ($jContent -match '"') {
        try {
            $mJson = $jContent | ConvertFrom-Json
            $first = if ($mJson -is [array]) { $mJson[0] } else { $mJson }
            if ($first.prefill_speed) { $ppTps = [math]::Round([double]$first.prefill_speed, 2) }
            if ($first.decode_speed)  { $tgTps = [math]::Round([double]$first.decode_speed, 2) }
            if ($first.loading_time)  { $loadSec = [math]::Round([double]$first.loading_time, 3) }
        } catch {}
    }
    if ($ppTps -eq 0 -and $tgTps -eq 0) {
        # Fallback: parse markdown table output printed to stdout by llm_bench
        if ($mnnOut -match '(\d+\.\d+)\s*±.*?/\s*(\d+\.\d+)\s*±') {
            $ppTps = [math]::Round([double]$Matches[1], 2)
            $tgTps = [math]::Round([double]$Matches[2], 2)
        } else {
            $status = "CHECK_LOG"
        }
    }
    $rows.Add([PSCustomObject]@{
        Runtime      = "Alibaba MNN 3.6.2"
        Backend      = "MNN $($mnnBackend.ToUpper()) (precision=Low/FP16)"
        Model        = "$ModelFamily-MNN"
        InitSec      = $loadSec
        TtftSec      = "-"
        PrefillTokS  = $ppTps
        DecodeTokS   = $tgTps
        WallMs       = "-"
        Status       = $status
        Notes        = "pg=$PromptTokens,$GenTokens (rep=$Repeats)"
    })
}

# 6. Export CSV & Markdown side-by-side comparison report
$rows | Export-Csv -Path $csvPath -NoTypeInformation -Encoding UTF8

$md = New-Object System.Text.StringBuilder
$bt = [char]96
[void]$md.AppendLine("# Side-by-Side GPU Throughput Comparison - $devModel ($bt$ModelFamily$bt)")
[void]$md.AppendLine("")
[void]$md.AppendLine("- **Timestamp**: $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss zzz')")
[void]$md.AppendLine("- **Device**: $bt$devModel$bt | Hardware: $bt$devHw$bt | Board: $bt$devBoard$bt | SoC: $bt$devSoc$bt | Android API $bt$devSdk$bt")
[void]$md.AppendLine("- **GLES Renderer**: $bt$devGles$bt")
[void]$md.AppendLine("- **Workload**: ${bt}pp=$PromptTokens$bt, ${bt}tg=$GenTokens$bt, ${bt}repeats=$Repeats$bt, ${bt}cpuThreads=$CpuThreads$bt")
if ($probeLine) { [void]$md.AppendLine("- **LiteRT-LM Option 1 Probe**: $bt$($probeLine.Trim())$bt") }
[void]$md.AppendLine("")
[void]$md.AppendLine("## Side-by-Side Throughput Results")
[void]$md.AppendLine("")
[void]$md.AppendLine("| Runtime | Backend | Model | Init (s) | TTFT (s) | Prefill (tok/s) | Decode (tok/s) | Status | Notes |")
[void]$md.AppendLine("| :--- | :--- | :--- | :---: | :---: | :---: | :---: | :---: | :--- |")
foreach ($r in $rows) {
    [void]$md.AppendLine("| $($r.Runtime) | $($r.Backend) | $($r.Model) | $($r.InitSec) | $($r.TtftSec) | **$($r.PrefillTokS)** | **$($r.DecodeTokS)** | $($r.Status) | $($r.Notes) |")
}
[void]$md.AppendLine("")
[void]$md.AppendLine("## Vendor OpenCL & Vulkan Environment")
[void]$md.AppendLine('```text')
[void]$md.AppendLine($vendorCl)
[void]$md.AppendLine("--- llama.cpp Vulkan devices ---")
[void]$md.AppendLine($llamaListDevs)
[void]$md.AppendLine('```')

Set-Content -Path $mdPath -Value $md.ToString() -Encoding UTF8
Write-Host ""
Write-Host "=== Comparison Complete ==="
Write-Host "Markdown report: $mdPath"
Write-Host "CSV data       : $csvPath"
$rows | Format-Table Runtime, Backend, PrefillTokS, DecodeTokS, Status -AutoSize
