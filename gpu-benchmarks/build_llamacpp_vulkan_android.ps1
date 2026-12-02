<#
.SYNOPSIS
    Cross-compiles llama.cpp (GGML_VULKAN=ON + libmtmd multimodal vision + llama-bench + llama-mtmd-cli)
    for Android arm64-v8a (API 31, 16 KB ELF page-aligned) using Android NDK + CMake + Ninja + MSVC host shader-gen.
.DESCRIPTION
    Outputs ready-to-push arm64-v8a binaries (`llama-bench`, `llama-mtmd-cli`, `llama-cli`,
    `libggml-vulkan.so`, `libggml-cpu.so`, `libggml-base.so`, `libggml.so`, `libllama.so`,
    `libmtmd.so`, `libc++_shared.so`) into `gpu-benchmarks/out/arm64-v8a/llamacpp/`.
#>
[CmdletBinding()]
param(
    [string]$NdkPath = "$env:LOCALAPPDATA\Android\Sdk\ndk\30.0.16248370",
    [string]$CmakeExe = "C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe",
    [string]$NinjaExe = "C:\Program Files\Microsoft Visual Studio\2022\Community\Common7\IDE\CommonExtensions\Microsoft\CMake\Ninja\ninja.exe",
    [string]$VsVarsBat = "C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Auxiliary\Build\vcvars64.bat",
    [string]$RepoRoot = "",
    [int]$AndroidApi = 31
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($RepoRoot)) {
    $RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

$protoRoot = Join-Path $RepoRoot "scratch\gpu_proto"
$llamaSrc = Join-Path $protoRoot "llama.cpp"
$spirvSrc = Join-Path $protoRoot "SPIRV-Headers"
$spirvBuild = Join-Path $protoRoot "build_spirv_headers"
$spirvInstall = Join-Path $protoRoot "install_spirv_headers"
$vkHppSrc = Join-Path $protoRoot "Vulkan-Hpp"
$vkOverlay = Join-Path $protoRoot "vk_include"
# Use a short build path to avoid Windows MAX_PATH (260-char) overflow inside ExternalProject vulkan-shaders-gen
$llamaBuild = Join-Path $env:TEMP "lvk_arm64"
$outDir = Join-Path $RepoRoot "gpu-benchmarks\out\arm64-v8a\llamacpp"

if (-not (Test-Path $NdkPath)) { throw "Android NDK not found at: $NdkPath" }
if (-not (Test-Path $CmakeExe)) { throw "CMake not found at: $CmakeExe" }
if (-not (Test-Path $NinjaExe)) { throw "Ninja not found at: $NinjaExe" }
if (-not (Test-Path $VsVarsBat)) { throw "MSVC vcvars64.bat not found at: $VsVarsBat" }

$glslcExe = Join-Path $NdkPath "shader-tools\windows-x86_64\glslc.exe"
$ndkVkInc = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\include\vulkan"
$ndkVkVideoInc = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\include\vk_video"
$ndkVkLib = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\$AndroidApi\libvulkan.so"
$toolchain = Join-Path $NdkPath "build\cmake\android.toolchain.cmake"

if (-not (Test-Path $glslcExe)) { throw "glslc.exe not found at: $glslcExe" }
if (-not (Test-Path $ndkVkLib)) { throw "Android libvulkan.so stub not found at: $ndkVkLib" }

New-Item -ItemType Directory -Force -Path $protoRoot, $outDir | Out-Null

# 1. Ensure upstream header repos exist
if (-not (Test-Path (Join-Path $llamaSrc ".git"))) {
    Write-Host "[llama.cpp] Cloning ggml-org/llama.cpp (--depth 1)..."
    git clone --depth 1 https://github.com/ggml-org/llama.cpp.git $llamaSrc
}
# Apply Vulkan 1.1 KHR shim for ARM Mali-G78 (Vulkan 1.1.213 on Android 15 loader 1.3.0)
$vk11Patch = Join-Path $RepoRoot "gpu-benchmarks\patches\llamacpp_mali_vk11_khr_shim.patch"
if (Test-Path $vk11Patch) {
    Push-Location $llamaSrc
    try {
        git apply --check $vk11Patch 2>$null
        if ($LASTEXITCODE -eq 0) {
            Write-Host "[llama.cpp] Applying Mali-G78 Vulkan 1.1 KHR shim patch..."
            git apply $vk11Patch
        }
    } finally { Pop-Location }
}
if (-not (Test-Path (Join-Path $spirvSrc ".git"))) {
    Write-Host "[llama.cpp] Cloning KhronosGroup/SPIRV-Headers (--depth 1)..."
    git clone --depth 1 https://github.com/KhronosGroup/SPIRV-Headers.git $spirvSrc
}
if (-not (Test-Path (Join-Path $vkHppSrc ".git"))) {
    Write-Host "[llama.cpp] Cloning KhronosGroup/Vulkan-Hpp v1.4.335 (--depth 1)..."
    git clone --depth 1 --branch v1.4.335 https://github.com/KhronosGroup/Vulkan-Hpp.git $vkHppSrc
}

# 2. Install header-only SPIRV-Headers CMake config (inside MSVC env so project() compiler check passes)
if (-not (Test-Path (Join-Path $spirvInstall "share\cmake\SPIRV-Headers\SPIRV-HeadersConfig.cmake"))) {
    Write-Host "[llama.cpp] Installing SPIRV-Headers CMake package..."
    $spirvBat = Join-Path $protoRoot "install_spirv.cmd"
    $spirvCmd = @"
@echo off
call "$VsVarsBat"
if errorlevel 1 exit /b 1
set "PATH=$(Split-Path $NinjaExe -Parent);$(Split-Path $CmakeExe -Parent);%PATH%"
"$CmakeExe" -G Ninja -S "$spirvSrc" -B "$spirvBuild" -DCMAKE_MAKE_PROGRAM="$($NinjaExe.Replace('\','/'))" -DCMAKE_INSTALL_PREFIX="$($spirvInstall.Replace('\','/'))" -DSPIRV_HEADERS_ENABLE_TESTS=OFF -DSPIRV_HEADERS_ENABLE_INSTALL=ON
if errorlevel 1 exit /b 1
"$CmakeExe" --install "$spirvBuild"
exit /b %errorlevel%
"@
    Set-Content -Path $spirvBat -Value $spirvCmd -Encoding ASCII
    cmd /c "`"$spirvBat`""
    if ($LASTEXITCODE -ne 0) { throw "SPIRV-Headers install failed" }
}

# 3. Assemble clean Vulkan C + C++ (Vulkan-Hpp) include overlay matching NDK r30
Write-Host "[llama.cpp] Preparing Vulkan C + Vulkan-Hpp include overlay..."
$vkOutSub = Join-Path $vkOverlay "vulkan"
$vkVideoOutSub = Join-Path $vkOverlay "vk_video"
New-Item -ItemType Directory -Force -Path $vkOutSub, $vkVideoOutSub | Out-Null
Copy-Item -Path (Join-Path $ndkVkInc "*") -Destination $vkOutSub -Force -Recurse
if (Test-Path $ndkVkVideoInc) {
    Copy-Item -Path (Join-Path $ndkVkVideoInc "*") -Destination $vkVideoOutSub -Force -Recurse
}
Copy-Item -Path (Join-Path $vkHppSrc "vulkan\*.hpp") -Destination $vkOutSub -Force

# 4. Run CMake configure + Ninja build inside MSVC x64 Developer Environment so host vulkan-shaders-gen compiles cleanly
$spirvCfgDir = (Join-Path $spirvInstall "share\cmake\SPIRV-Headers").Replace("\", "/")
$vkOverlayUnix = $vkOverlay.Replace("\", "/")
$vkLibUnix = $ndkVkLib.Replace("\", "/")
$glslcUnix = $glslcExe.Replace("\", "/")
$toolchainUnix = $toolchain.Replace("\", "/")
$ninjaUnix = $NinjaExe.Replace("\", "/")
$spirvIncUnix = (Join-Path $spirvInstall "include").Replace("\", "/")
$jobs = [Environment]::ProcessorCount

# Normalize host toolchain paths via batch script inside vcvars64 so MSVC cl.exe + Windows SDK are available for host shader-gen
$batchFile = Join-Path $protoRoot "run_llamacpp_vulkan_build.cmd"
$batchContent = @"
@echo off
call "$VsVarsBat"
if errorlevel 1 exit /b 1
set "PATH=$(Split-Path $NinjaExe -Parent);$(Split-Path $CmakeExe -Parent);%PATH%"
"$CmakeExe" -G Ninja -S "$llamaSrc" -B "$llamaBuild" ^
  -DCMAKE_MAKE_PROGRAM="$ninjaUnix" ^
  -DCMAKE_TOOLCHAIN_FILE="$toolchainUnix" ^
  -DANDROID_ABI=arm64-v8a ^
  -DANDROID_PLATFORM=android-$AndroidApi ^
  -DANDROID_STL=c++_shared ^
  -DCMAKE_BUILD_TYPE=Release ^
  -DBUILD_SHARED_LIBS=ON ^
  -DGGML_VULKAN=ON ^
  -DGGML_OPENMP=OFF ^
  -DGGML_LLAMAFILE=OFF ^
  -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16 ^
  -DLLAMA_CURL=OFF ^
  -DLLAMA_HTTPLIB=OFF ^
  -DLLAMA_BUILD_TESTS=OFF ^
  -DLLAMA_BUILD_EXAMPLES=OFF ^
  -DLLAMA_BUILD_SERVER=OFF ^
  -DLLAMA_BUILD_TOOLS=ON ^
  -DMTMD_VIDEO=OFF ^
  -DVulkan_INCLUDE_DIR="$vkOverlayUnix" ^
  -DVulkan_LIBRARY="$vkLibUnix" ^
  -DVulkan_GLSLC_EXECUTABLE="$glslcUnix" ^
  -DSPIRV-Headers_DIR="$spirvCfgDir" ^
  -DGGML_VULKAN_SPIRV_INCLUDE_DIR="$spirvIncUnix" ^
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH ^
  -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH ^
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" ^
  -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
if errorlevel 1 exit /b 1
"$CmakeExe" --build "$llamaBuild" --target llama-bench llama-mtmd-cli -j $jobs
exit /b %errorlevel%
"@
Set-Content -Path $batchFile -Value $batchContent -Encoding ASCII

Write-Host "[llama.cpp] Configuring & building arm64-v8a (GGML_VULKAN=ON + libmtmd + armv8.2-a+dotprod+fp16)..."
cmd /c "`"$batchFile`""
if ($LASTEXITCODE -ne 0) { throw "llama.cpp Vulkan Android build failed (exit $LASTEXITCODE)" }

Write-Host "[llama.cpp] Collecting arm64-v8a binaries into $outDir..."
$artifacts = Get-ChildItem -Path (Join-Path $llamaBuild "bin") -File -ErrorAction SilentlyContinue
if (-not $artifacts) {
    $artifacts = Get-ChildItem -Path $llamaBuild -Recurse -File | Where-Object {
        $_.Name -in @("llama-bench", "llama-mtmd-cli") -or $_.Extension -eq ".so"
    }
}
foreach ($art in $artifacts) {
    if ($art.Name -notlike "*.exe") {
        Copy-Item -Path $art.FullName -Destination (Join-Path $outDir $art.Name) -Force
    }
}

$cxxShared = Join-Path $NdkPath "toolchains\llvm\prebuilt\windows-x86_64\sysroot\usr\lib\aarch64-linux-android\libc++_shared.so"
if (Test-Path $cxxShared) {
    Copy-Item -Path $cxxShared -Destination (Join-Path $outDir "libc++_shared.so") -Force
}

Write-Host "[llama.cpp] Build complete! Artifacts:"
Get-ChildItem $outDir | Select-Object Name, @{N='SizeMB';E={[math]::Round($_.Length/1MB,2)}} | Format-Table -AutoSize
