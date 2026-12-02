# Samsung Galaxy S21 Ultra (Exynos 2100 / ARM Mali-G78 MP14) GPU Throughput Benchmark Suite

This directory contains the complete, reproducible build and side-by-side GPU benchmarking toolchain comparing **three on-device VLM runtimes** on ARM Mali-G78 (`SM-G998B` Exynos 2100) and other Android `arm64-v8a` devices:

1. **Google LiteRT-LM `0.19.1` (Option 1 — In-App)**
   - Adds `<uses-native-library>` declarations in [`AndroidManifest.xml`](../app/src/main/AndroidManifest.xml) (`libOpenCL.so`, `libGLES_mali.so`, `libOpenCL-pixel.so`, `libOpenCL-car.so`, `libvndksupport.so`) — verified live on `SM-G998B` Android 15 to unlock `libOpenCL.so -> LOADED` inside `com.example.scanocr`.
   - Adds [`AiGpuBackendPolicy.kt`](../app/src/main/java/com/example/scanocr/ai/AiGpuBackendPolicy.kt) (`AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED`) configuring **FP16 Mali OpenCL GPU decoder (`Backend.GPU()`, `ActivationDataType.FLOAT16`) + GPU Vision (`Qwen2-VL 2B`) / CPU Vision (`preferCpuVisionBackend = true`)** with a **90 s cold OpenCL compile watchdog**, a **25 s 1-token async warmup probe (`sendMessageAsync` + `cancelProcess`)**, persistent pass/fail caching (`AiGpuProbeStore`), 5-minute safe `litertlm_cache` retention, and automatic CPU XNNPACK fallback on driver timeout or failure.
   - Exposes a 3-mode **Hardware Backend** selector (`Auto` | `Mali GPU` | `CPU Only`) + **Re-test GPU** control inside [`AiModelSetupDialog.kt`](../app/src/main/java/com/example/scanocr/ui/AiModelSetupDialog.kt), plus live `tok/s` benchmarking via [`ExynosMaliGpuOption1BenchmarkTest.kt`](../app/src/androidTest/java/com/example/scanocr/ExynosMaliGpuOption1BenchmarkTest.kt) and debug-only foreground service runner [`Option1GpuBenchmarkRunner.kt`](../app/src/main/java/com/example/scanocr/ai/Option1GpuBenchmarkRunner.kt) (immune to One UI `FreecessController` screen-off freezing).

2. **`llama.cpp` `1.1.0-dev` (`GGML_VULKAN=ON` + `libmtmd` Multimodal Vision + Mali Vulkan 1.1 KHR Shim)**
   - Cross-compiled for `arm64-v8a` (API 31, `armv8.2-a+dotprod+fp16`, 16 KB ELF page-aligned) with full Vulkan SPIR-V compute shaders (`libggml-vulkan.so`) and multimodal vision (`libmtmd.so`, `llama-mtmd-cli`, `llama-bench`).
   - Automatically applies [`patches/llamacpp_mali_vk11_khr_shim.patch`](patches/llamacpp_mali_vk11_khr_shim.patch), fixing upstream `ggml-vulkan.cpp` `SIGSEGV` crashes (`0x0` in `vkGetBufferDeviceAddress` / `vkWaitSemaphores`) on Mali-G78 `r38p0` Vulkan `1.1.213` drivers by zero-initializing Vulkan feature structs, chaining Vulkan 1.1 KHR extensions (`VK_KHR_timeline_semaphore`, `VK_KHR_buffer_device_address`), and calling `VULKAN_HPP_DEFAULT_DISPATCHER.init(device->device)`.
   - Build script: [`build_llamacpp_vulkan_android.ps1`](build_llamacpp_vulkan_android.ps1).

3. **Alibaba `MNN 3.6.2` (`MNN_OPENCL=ON` + `MNN_VULKAN=ON` + `MNN_BUILD_LLM=ON` + Vision)**
   - Cross-compiled for `arm64-v8a` (API 31, `MNN_ARM82=ON`, 16 KB ELF page-aligned) with both Mali-G78 OpenCL (`libMNN_CL.so`) and Vulkan (`libMNN_Vulkan.so`) backends, MNN Vision/OpenCV (`libMNNOpenCV.so`), and native `llm_bench` / `llm_demo`.
   - Build script: [`build_mnn_gpu_android.ps1`](build_mnn_gpu_android.ps1).

---

## Live Samsung Galaxy S21 Ultra (`SM-G998B` Exynos 2100 / Mali-G78 MP14 `r38p0`) Results Summary

Full device tables, multimodal OCR outputs, driver telemetry, and architectural conclusions are documented in **[`../BENCHMARKS.md`](../BENCHMARKS.md#7-samsung-galaxy-s21-ultra-exynos-2100--arm-mali-g78-mp14-live-side-by-side-gpu-benchmark)**. Headline matched `Qwen2-VL-2B` numbers on Android 15 (4 CPU threads):

| Runtime & Backend | Text Prefill (`tok/s`) | Text Decode (`tok/s`) | Multimodal OCR Crop (`bench_ocr_crop.png`) | Verdict |
| :--- | :---: | :---: | :--- | :--- |
| **LiteRT-LM Option 1 — Mali-G78 Split OpenCL GPU** ★ | **`141.13`** | **`17.17`** | *(CPU ViT >90 s — use Full GPU)* | ✅ **#1 Fastest Text (7.53× decode vs LiteRT CPU)** |
| **LiteRT-LM Option 1 — Mali-G78 Full OpenCL GPU** ★ | **`129.98`** | **`13.77`** | **`157.35 / 11.31 tok/s`** (`4.55 s` TTFT, `18.07 s` cold / `~5.1 s` warm) | ✅ **Winner for ScanOCR** (zero extra SDK, >15× faster vision) |
| **Alibaba MNN `3.6.2` — Mali-G78 OpenCL GPU** | `132.24 ± 6.42` | `12.48 ± 2.55` | `44.99 s` cold (incl. OpenCL compile) | ✅ Clean (+47.5% prefill vs MNN CPU) |
| **Alibaba MNN `3.6.2` — ARMv8.2 CPU (4T)** | `89.67 ± 3.10` | **`16.61 ± 0.10`** | **`15.34 s` cold** | ✅ Fastest CPU runtime |
| **`llama.cpp` `1.1.0-dev` — ARMv8.2+dotprod CPU (4T)** | `51.91 ± 0.07` | `13.11 ± 0.08` | **`17.52 s` cold** (`6.84 s` vision, 100% verbatim) | ✅ Best verbatim standalone CLI |
| **`llama.cpp` `1.1.0-dev` — Mali-G78 Vulkan GPU (`-ngl 99`)** | `3.39` | `5.25` | `86.26 s` cold (`41.84 s` vision, 100% verbatim) | ⚠️ Works via Vulkan 1.1 KHR shim, 4.9×–15× slower than CPU |
| **LiteRT-LM `0.19.1` — CPU XNNPACK (`Qwen2-VL 2B`)** | `24.12` | `2.28` | Timed out (`>90 s` CPU ViT) | ✅ Safe fallback; Option 1 GPU recommended |
| **Alibaba MNN `3.6.2` — Mali-G78 Vulkan GPU** | — | — | — | ❌ Hung / timed out (`>45 s`) |

> **Note on `Qwen3.5 0.8B VL`**: On Mali-G78 OpenCL, its 25,703-node GatedDeltaNet `prefill_1024` subgraph took **4m 11s** just to compile; keep `Qwen3.5 0.8B VL` on CPU XNNPACK (`17.13 / 3.43 tok/s` text, `53.34 s` multimodal OCR) on Exynos/Mali-G78 devices.

---

## Pre-Built `arm64-v8a` Artifacts & Verification (Host-Side, No Device Required)

Run the build and 16 KB ELF alignment verification scripts on your Windows host:

```powershell
# 1. Cross-compile Alibaba MNN (OpenCL + Vulkan + ARM82 + LLM + Vision) for arm64-v8a
powershell -ExecutionPolicy Bypass -File gpu-benchmarks\build_mnn_gpu_android.ps1

# 2. Cross-compile llama.cpp (GGML_VULKAN=ON + libmtmd + armv8.2-a+dotprod+fp16) for arm64-v8a
powershell -ExecutionPolicy Bypass -File gpu-benchmarks\build_llamacpp_vulkan_android.ps1

# 3. Verify 16 KB ELF page alignment (align 2**14) on all compiled arm64-v8a binaries + APK
powershell -ExecutionPolicy Bypass -File gpu-benchmarks\verify_16kb_elf_alignment.ps1 -IncludeApk
```

---

## Running Side-by-Side Comparison Once Samsung S21 Ultra Is Connected

```powershell
# 1. Download matched Qwen2-VL-2B (or -ModelFamily qwen3_5_0_8b) weights for LiteRT-LM, GGUF, and MNN
powershell -ExecutionPolicy Bypass -File gpu-benchmarks\prepare_benchmark_models.ps1 -ModelFamily qwen2_vl_2b

# 2. Connect Samsung S21 Ultra via USB (confirm with 'adb devices'), then run all 7 backends side-by-side:
powershell -ExecutionPolicy Bypass -File gpu-benchmarks\run_s21_ultra_gpu_comparison.ps1 -ModelFamily qwen2_vl_2b
```

The runner writes a unified side-by-side Markdown + CSV throughput comparison report into `gpu-benchmarks/results/` covering:
- **LiteRT-LM 0.19.1**: CPU XNNPACK vs. Option 1 Mali Split GPU (`FP16` Decoder + CPU Vision)
- **`llama.cpp` 1.1.0-dev**: CPU (`armv8.2-a+dotprod+fp16`) vs. Mali-G78 Vulkan GPU (`-ngl 99`)
- **Alibaba MNN 3.6.2**: CPU (`ARM82`) vs. Mali-G78 OpenCL GPU vs. Mali-G78 Vulkan GPU
