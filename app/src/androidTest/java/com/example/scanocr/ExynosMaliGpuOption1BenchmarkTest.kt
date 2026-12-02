package com.example.scanocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.scanocr.ai.AiGpuExecutionMode
import com.example.scanocr.ai.AiInferenceService
import com.example.scanocr.ai.AiModelType
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Side-by-side LiteRT-LM throughput benchmark comparing:
 * 1. **CPU XNNPACK** (`AiGpuExecutionMode.FORCE_CPU`)
 * 2. **Option 1 Mali/Exynos Split GPU (FP16 Decoder + CPU Vision + <uses-native-library> OpenCL + 15s Warmup Probe)**
 *    (`AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED`, bypassing cached probe verdict so every run measures real init + probe).
 *
 * Emits structured `GPU_BENCH_JSON:` log lines consumed directly by
 * `gpu-benchmarks/run_s21_ultra_gpu_comparison.ps1` alongside `llama.cpp` Vulkan and `MNN` OpenCL/Vulkan.
 *
 * Launch when Samsung S21 Ultra (`SM-G998B`) is connected:
 * ```
 * adb shell am instrument -w -e runOption1Bench true -e modelId qwen2_vl_2b -e maxTokens 64 \
 *   -e class com.example.scanocr.ExynosMaliGpuOption1BenchmarkTest \
 *   com.example.scanocr.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
@RunWith(AndroidJUnit4::class)
class ExynosMaliGpuOption1BenchmarkTest {

    companion object {
        private const val TAG = "ScanOCR_GpuBench"

        private const val TEXT_BENCH_PROMPT =
            "Transcribe and normalize this Indian High Court header verbatim without commentary: " +
                "IN THE HIGH COURT OF JUDICATURE AT ALLAHABAD, Civil Misc. Writ Petition No. 14289 of 2024, " +
                "प्रतिशपथ पत्र, जिला फर्रखाबाद, Circle Rate Schedule Rs. 18,500 per sq.m., Hon'ble another judge. " +
                "Repeat the structured fields cleanly line by line."

        private const val VISION_BENCH_PROMPT =
            "Read all printed text in this cropped document image verbatim. Output ONLY the text."
    }

    @Test
    fun benchmarkLiteRtCpuVsOption1MaliSplitGpu() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val runFlag = args.getString("runOption1Bench")?.equals("true", ignoreCase = true) == true
        Assume.assumeTrue(
            "Skipping Exynos/Mali Option 1 GPU benchmark unless -e runOption1Bench true is passed.",
            runFlag
        )

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelId = args.getString("modelId") ?: AiModelType.QWEN2_VL_2B.id
        val maxTokens = args.getString("maxTokens")?.toIntOrNull()?.coerceIn(16, 128) ?: 64
        val modelType = AiModelType.fromId(modelId)

        val modelFile = locateModelFile(context, modelType)
        Assume.assumeTrue(
            "Model file for ${modelType.displayName} (${modelType.defaultFilename}) not found on device.",
            modelFile != null && modelFile.exists() && modelFile.length() > 10_000_000L
        )

        val socMfg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else "n/a"
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "n/a"
        Log.i(
            TAG,
            "DEVICE_INFO model=${Build.MODEL} hw=${Build.HARDWARE} board=${Build.BOARD} " +
                "socMfg=$socMfg socModel=$socModel sdk=${Build.VERSION.SDK_INT} " +
                "modelFile=${modelFile!!.name} bytes=${modelFile.length()}"
        )

        // Probe vendor OpenCL library visibility directly via dlopen/System.loadLibrary check
        val vendorLibs = listOf("OpenCL", "GLES_mali", "vulkan")
        for (lib in vendorLibs) {
            val loaded = try {
                System.loadLibrary(lib)
                "LOADED"
            } catch (t: Throwable) {
                "ERR(${t.message?.take(60)})"
            }
            Log.i(TAG, "VENDOR_LIB lib$lib.so -> $loaded")
        }

        val testCrop = createSyntheticOcrCrop()
        try {
            // 1. Baseline: LiteRT-LM CPU XNNPACK
            AiInferenceService(
                context = context,
                modelFile = modelFile,
                modelType = modelType,
                gpuExecutionMode = AiGpuExecutionMode.FORCE_CPU,
                bypassProbeCache = true
            ).use { cpuSvc ->
                val textRes = cpuSvc.runThroughputBenchmark(
                    prompt = TEXT_BENCH_PROMPT,
                    cropBitmap = null,
                    maxOutputTokens = maxTokens,
                    timeoutMs = 90_000L
                )
                Log.i(TAG, "GPU_BENCH_JSON:${textRes.toCompactJson()}")

                val visRes = cpuSvc.runThroughputBenchmark(
                    prompt = VISION_BENCH_PROMPT,
                    cropBitmap = testCrop,
                    maxOutputTokens = 32,
                    timeoutMs = 90_000L
                )
                Log.i(TAG, "GPU_BENCH_JSON:${visRes.toCompactJson()}")
            }

            // 2. Option 1: LiteRT-LM Mali Split GPU (FP16 Decoder + CPU Vision + 15s Warmup Probe)
            AiInferenceService(
                context = context,
                modelFile = modelFile,
                modelType = modelType,
                gpuExecutionMode = AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                bypassProbeCache = true
            ).use { gpuSvc ->
                val probe = gpuSvc.lastMaliProbeRecord
                Log.i(
                    TAG,
                    "OPTION1_PROBE passed=${probe?.passed} latencyMs=${probe?.latencyMs} " +
                        "prefillTps=${probe?.prefillTokPerSec} decodeTps=${probe?.decodeTokPerSec} " +
                        "backend=${gpuSvc.activeBackend} detail=${probe?.detail}"
                )

                val textRes = gpuSvc.runThroughputBenchmark(
                    prompt = TEXT_BENCH_PROMPT,
                    cropBitmap = null,
                    maxOutputTokens = maxTokens,
                    timeoutMs = 90_000L
                )
                Log.i(TAG, "GPU_BENCH_JSON:${textRes.toCompactJson()}")

                val visRes = gpuSvc.runThroughputBenchmark(
                    prompt = VISION_BENCH_PROMPT,
                    cropBitmap = testCrop,
                    maxOutputTokens = 32,
                    timeoutMs = 90_000L
                )
                Log.i(TAG, "GPU_BENCH_JSON:${visRes.toCompactJson()}")
            }
        } finally {
            if (!testCrop.isRecycled) testCrop.recycle()
        }
    }

    private fun locateModelFile(context: android.content.Context, type: AiModelType): File? {
        val searchDirs = listOfNotNull(
            File(context.filesDir, "models"),
            context.getExternalFilesDir(null)?.let { File(it, "models") },
            File("/sdcard/Download/ScanOCR_Models"),
            File("/sdcard/Download"),
            File("/data/local/tmp/scanocr_bench")
        )
        for (dir in searchDirs) {
            for (name in type.candidateFilenames) {
                val cand = File(dir, name)
                if (cand.exists() && cand.length() > 10_000_000L) return cand
            }
        }
        return null
    }

    private fun createSyntheticOcrCrop(): Bitmap {
        val bmp = Bitmap.createBitmap(640, 140, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 36f
        }
        canvas.drawText("Hon'ble another judge", 24f, 56f, paint)
        canvas.drawText("Writ Petition No. 14289 / 2024", 24f, 112f, paint)
        return bmp
    }
}
