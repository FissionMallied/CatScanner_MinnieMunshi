<#
.SYNOPSIS
    Cross-compiles Alibaba MNN (LLM + Vision + OpenCL + Vulkan + ARMv8.2 FP16/DotProd)
    for Android arm64-v8a (API 31, 16 KB ELF page-aligned) using Android NDK + CMake + Ninja.
.DESCRIPTION
    Outputs ready-to-push arm64-v8a binaries (`llm_bench`, `llm_demo`, `libMNN.so`,
    `libMNN_CL.so`, `libMNN_Vulkan.so`, `libllm.so`, `libMNNOpenCV.so`, `libc++_shared.so`)
    into `gpu-benchmarks/out/arm64-v8a/mnn/`.
#>
[CmdletBinding()]
param(
    [string]$NdkPath = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16248370",
    [string]$CmakeExe = "C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe",
    [string]$NinjaExe = "C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja\ninja.exe",
    [string]$RepoRoot = "",
    [int]$AndroidApi = 31
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

$protoRoot = Join-Path $RepoRoot "scratch\gpu_proto"
$mnnSrc = Join-Path $protoRoot "MNN"
$mnnBuild = Join-Path $protoRoot "build_mnn_arm64"
$outDir = Join-Path $RepoRoot "gpu-benchmarks\out\arm64-v8a\mnn"

if (-not (Test-Path $NdkPath)) { throw "Android NDK not found at: $NdkPath" }
if (-not (Test-Path $CmakeExe)) { throw "CMake not found at: $CmakeExe" }
if (-not (Test-Path $NinjaExe)) { throw "Ninja not found at: $NinjaExe" }

New-Item -ItemType Directory -Force -Path $protoRoot, $outDir | Out-Null
if (-not (Test-Path (Join-Path $mnnSrc ".git"))) {
    Write-Host "[MNN] Cloning alibaba/MNN (--depth 1)..."
    git clone --depth 1 https://github.com/alibaba/MNN.git $mnnSrc
}

$toolchain = Join-Path $NdkPath "build\cmake\android.toolchain.cmake"
$ndkBinDir = Split-Path $NinjaExe -Parent
$env:PATH = "$ndkBinDir;$env:PATH"

Write-Host "[MNN] Configuring arm64-v8a (API $AndroidApi, OpenCL + Vulkan + ARM82 + LLM + Vision)..."
& $CmakeExe `
    -G Ninja `
    -S $mnnSrc `
    -B $mnnBuild `
    "-DCMAKE_MAKE_PROGRAM=$NinjaExe" `
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" `
    "-DANDROID_ABI=arm64-v8a" `
    "-DANDROID_PLATFORM=android-$AndroidApi" `
    "-DANDROID_STL=c++_shared" `
    "-DCMAKE_BUILD_TYPE=Release" `
    "-DMNN_BUILD_FOR_ANDROID_COMMAND=ON" `
    "-DMNN_SEP_BUILD=ON" `
    "-DMNN_BUILD_SHARED_LIBS=ON" `
    "-DMNN_ARM82=ON" `
    "-DMNN_LOW_MEMORY=ON" `
    "-DMNN_CPU_WEIGHT_DEQUANT_GEMM=ON" `
    "-DMNN_SUPPORT_TRANSFORMER_FUSE=ON" `
    "-DMNN_OPENCL=ON" `
    "-DMNN_OPENCL_LWS_TUNE=ON" `
    "-DMNN_VULKAN=ON" `
    "-DMNN_USE_SYSTEM_LIB=OFF" `
    "-DMNN_BUILD_LLM=ON" `
    "-DMNN_LLM_BUILD_DEMO=ON" `
    "-DMNN_BUILD_OPENCV=ON" `
    "-DMNN_IMGCODECS=ON" `
    "-DMNN_BUILD_AUDIO=OFF" `
    "-DMNN_BUILD_TOOLS=OFF" `
    "-DMNN_BUILD_TEST=OFF" `
    "-DMNN_BUILD_BENCHMARK=OFF" `
    "-DMNN_BUILD_CONVERTER=OFF" `
    "-DLLM_SUPPORT_HTTP_RESOURCE=OFF" `
    "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384" `
    "-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384"

if ($LASTEXITCODE -ne 0) { throw "MNN CMake configure failed (exit $LASTEXITCODE)" }

Write-Host "[MNN] Building llm_bench, llm_demo, MNN, MNN_CL, MNN_Vulkan, llm..."
& $CmakeExe --build $mnnBuild --target llm_bench llm_demo MNN MNN_CL MNN_Vulkan llm -j ([Environment]::ProcessorCount)
if ($LASTEXITCODE -ne 0) { throw "MNN build failed (exit $LASTEXITCODE)" }

Write-Host "[MNN] Collecting arm64-v8a binaries into $outDir..."
$artifacts = Get-ChildItem -Path $mnnBuild -Recurse -File | Where-Object {
    $_.Name -in @("llm_bench", "llm_demo") -or $_.Extension -eq ".so"
}
foreach ($art in $artifacts) {
    Copy-Item -Path $art.FullName -Destination (Join-Path $outDir $art.Name) -Force
}

$cxxShared = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\libc++_shared.so"
if (Test-Path $cxxShared) {
    Copy-Item -Path $cxxShared -Destination (Join-Path $outDir "libc++_shared.so") -Force
}

Write-Host "[MNN] Build complete! Artifacts:"
Get-ChildItem $outDir | Select-Object Name, @{N='SizeMB';E={[math]::Round($_.Length/1MB,2)}} | Format-Table -AutoSize
