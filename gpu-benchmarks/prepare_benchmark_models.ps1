<#
.SYNOPSIS
    Downloads matched ungated model weights for apples-to-apples side-by-side GPU throughput
    benchmarking across LiteRT-LM, llama.cpp (Vulkan + libmtmd), and Alibaba MNN (OpenCL + Vulkan).
.PARAMETER ModelFamily
    Either `qwen2_vl_2b` (default, recommended OCR VLM) or `qwen3_5_0_8b` (compact fast VLM).
#>
[CmdletBinding()]
param(
    [ValidateSet("qwen2_vl_2b", "qwen3_5_0_8b")]
    [string]$ModelFamily = "qwen2_vl_2b",
    [string]$RepoRoot = ""
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

$modelsRoot = Join-Path $RepoRoot "gpu-benchmarks\models\$ModelFamily"
$litertDir  = Join-Path $modelsRoot "litertlm"
$ggufDir    = Join-Path $modelsRoot "llamacpp"
$mnnDir     = Join-Path $modelsRoot "mnn"
New-Item -ItemType Directory -Force -Path $litertDir, $ggufDir, $mnnDir | Out-Null

function Get-ResumableFile {
    param([string]$Url, [string]$DestPath)
    Write-Host "  -> $(Split-Path $DestPath -Leaf)"
    & curl.exe -fL -C - --retry 4 --retry-delay 2 -o $DestPath $Url
    if ($LASTEXITCODE -ne 0) { throw "Download failed for $Url (exit $LASTEXITCODE)" }
}

if ($ModelFamily -eq "qwen2_vl_2b") {
    Write-Host "=== Downloading matched Qwen2-VL-2B weights across LiteRT-LM, llama.cpp GGUF, and MNN ==="

    Write-Host "[1/3] LiteRT-LM (.litertlm, ~1.70 GiB):"
    Get-ResumableFile "https://huggingface.co/litert-community/Qwen2-VL-2B/resolve/main/Qwen2-VL-2B.litertlm" (Join-Path $litertDir "Qwen2-VL-2B.litertlm")

    Write-Host "[2/3] llama.cpp GGUF + mmproj (ggml-org/Qwen2-VL-2B-Instruct-GGUF):"
    Get-ResumableFile "https://huggingface.co/ggml-org/Qwen2-VL-2B-Instruct-GGUF/resolve/main/Qwen2-VL-2B-Instruct-Q4_K_M.gguf" (Join-Path $ggufDir "Qwen2-VL-2B-Instruct-Q4_K_M.gguf")
    Get-ResumableFile "https://huggingface.co/ggml-org/Qwen2-VL-2B-Instruct-GGUF/resolve/main/mmproj-Qwen2-VL-2B-Instruct-Q8_0.gguf" (Join-Path $ggufDir "mmproj-Qwen2-VL-2B-Instruct-Q8_0.gguf")

    Write-Host "[3/3] Alibaba MNN (taobao-mnn/Qwen2-VL-2B-Instruct-MNN):"
    $mnnFiles = @("config.json", "embeddings_bf16.bin", "llm.mnn", "llm.mnn.json", "llm.mnn.weight", "llm_config.json", "tokenizer.txt", "visual.mnn", "visual.mnn.weight")
    foreach ($f in $mnnFiles) {
        Get-ResumableFile "https://huggingface.co/taobao-mnn/Qwen2-VL-2B-Instruct-MNN/resolve/main/$f" (Join-Path $mnnDir $f)
    }
} else {
    Write-Host "=== Downloading matched Qwen3.5-0.8B weights across LiteRT-LM, llama.cpp GGUF, and MNN ==="

    Write-Host "[1/3] LiteRT-LM (.litertlm, ~1.24 GiB):"
    Get-ResumableFile "https://huggingface.co/litert-community/Qwen3.5-0.8B/resolve/main/Qwen3.5-0.8B-VL_int8.litertlm" (Join-Path $litertDir "Qwen3.5-0.8B-VL_int8.litertlm")

    Write-Host "[2/3] llama.cpp GGUF + mmproj (unsloth/Qwen3.5-0.8B-GGUF):"
    Get-ResumableFile "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_K_M.gguf" (Join-Path $ggufDir "Qwen3.5-0.8B-Q4_K_M.gguf")
    Get-ResumableFile "https://huggingface.co/unsloth/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-F16.gguf" (Join-Path $ggufDir "mmproj-F16.gguf")

    Write-Host "[3/3] Alibaba MNN (taobao-mnn/Qwen3.5-0.8B-MNN):"
    $mnnFiles = @("config.json", "export_args.json", "llm.mnn", "llm.mnn.json", "llm.mnn.weight", "llm_config.json", "tokenizer.txt", "visual.mnn", "visual.mnn.weight")
    foreach ($f in $mnnFiles) {
        Get-ResumableFile "https://huggingface.co/taobao-mnn/Qwen3.5-0.8B-MNN/resolve/main/$f" (Join-Path $mnnDir $f)
    }
}

Write-Host "All $ModelFamily benchmark weights ready under: $modelsRoot"
