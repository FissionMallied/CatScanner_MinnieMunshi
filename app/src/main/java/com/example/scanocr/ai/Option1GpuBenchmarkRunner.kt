package com.example.scanocr.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Log
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Debug-only in-app runner executing side-by-side LiteRT-LM **CPU XNNPACK** vs. **Option 1 Mali-G78
 * Split GPU (FP16 Decoder + CPU Vision + <uses-native-library> OpenCL + 15s Warmup Probe)**
 * directly inside the real `com.example.scanocr` process.
 */
object Option1GpuBenchmarkRunner {

    private const val TAG = "ScanOCR_GpuBench"

    @Volatile
    var isBenchmarkActive: Boolean = false
        private set

    private const val TEXT_PROMPT =
        "Transcribe and normalize this Indian High Court header verbatim without commentary: " +
            "IN THE HIGH COURT OF JUDICATURE AT ALLAHABAD, Civil Misc. Writ Petition No. 14289 of 2024, " +
            "प्रतिशपथ पत्र, जिला फर्रखाबाद, Circle Rate Schedule Rs. 18,500 per sq.m., Hon'ble another judge. " +
            "Repeat the structured fields cleanly line by line."

    private const val VISION_PROMPT =
        "Read all printed text in this cropped document image verbatim. Output ONLY the text."

    @OptIn(ExperimentalApi::class)
    suspend fun runAndWriteReport(
        context: Context,
        modelIds: List<String> = listOf(AiModelType.QWEN2_VL_2B.id, AiModelType.QWEN3_5_0_8B_VL.id),
        maxTokens: Int = 64
    ): File = withContext(Dispatchers.IO) {
        val outFile = File(context.getExternalFilesDir(null) ?: context.filesDir, "option1_gpu_bench_report.txt")
        val sb = StringBuilder()

        fun emit(line: String) {
            Log.i(TAG, line)
            sb.appendLine(line)
            try { outFile.writeText(sb.toString()) } catch (_: Throwable) {}
        }

        // Enable native LiteRT-LM BenchmarkInfo telemetry BEFORE Engine.initialize() so prefill/decode tok/s & TTFT populate!
        isBenchmarkActive = true
        val prevBenchFlag = try { ExperimentalFlags.enableBenchmark } catch (_: Throwable) { false }
        try { ExperimentalFlags.enableBenchmark = true } catch (_: Throwable) {}

        // Unload any active AiModelManager engine first so benchmark has full RAM & exclusive GPU access
        try {
            AiModelManager.getInstance(context).unloadInference()
            kotlinx.coroutines.delay(500L)
            AiModelManager.getInstance(context).unloadInference()
        } catch (_: Throwable) {}

        val socMfg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER else "n/a"
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "n/a"
        emit("BENCH_START model=${Build.MODEL} hw=${Build.HARDWARE} board=${Build.BOARD} socMfg=$socMfg socModel=$socModel sdk=${Build.VERSION.SDK_INT}")

        for (lib in listOf("OpenCL", "GLES_mali", "vulkan")) {
            val status = try {
                System.loadLibrary(lib)
                "LOADED"
            } catch (t: Throwable) {
                "ERR(${t.message?.take(80)})"
            }
            emit("VENDOR_LIB lib$lib.so -> $status")
        }

        val testCrop = createSyntheticOcrCrop()
        // Save the exact same test OCR crop PNG to external files so llama-mtmd-cli & MNN llm_demo can test the identical image!
        try {
            val cropFile = File(context.getExternalFilesDir(null) ?: context.filesDir, "bench_ocr_crop.png")
            cropFile.outputStream().use { testCrop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {}
        try {
            for (modelId in modelIds) {
                val modelType = AiModelType.fromId(modelId)
                val modelFile = locateModelFile(context, modelType)
                if (modelFile == null) {
                    emit("MODEL_SKIP id=${modelType.id} reason=not_found")
                    continue
                }
                emit("MODEL_BEGIN id=${modelType.id} file=${modelFile.name} bytes=${modelFile.length()}")

                // Run Option 1 Mali GPU directly (CPU baseline already measured; skip CPU if modelId starts with "gpuonly:")
                val gpuOnly = modelId.startsWith("gpuonly:")
                val resolvedType = if (gpuOnly) AiModelType.fromId(modelId.removePrefix("gpuonly:")) else modelType
                val resolvedFile = locateModelFile(context, resolvedType) ?: modelFile

                if (!gpuOnly) {
                    // 1. LiteRT-LM CPU XNNPACK baseline
                    AiInferenceService(
                        context = context,
                        modelFile = resolvedFile,
                        modelType = resolvedType,
                        gpuExecutionMode = AiGpuExecutionMode.FORCE_CPU,
                        bypassProbeCache = true
                    ).use { cpuSvc ->
                        emit("CPU_INIT backend=${cpuSvc.activeBackend} initMs=${cpuSvc.initDurationMs} ready=${cpuSvc.isReady}")
                        val tRes = cpuSvc.runThroughputBenchmark(TEXT_PROMPT, null, maxTokens, 90_000L)
                        emit("GPU_BENCH_JSON:${tRes.toCompactJson()}")
                        val vRes = cpuSvc.runThroughputBenchmark(VISION_PROMPT, testCrop, 32, 90_000L)
                        emit("GPU_BENCH_JSON:${vRes.toCompactJson()}")
                    }
                }

                // 2. LiteRT-LM Option 1 Mali GPU (FP16 Decoder + GPU/CPU Vision + Probe)
                AiInferenceService(
                    context = context,
                    modelFile = resolvedFile,
                    modelType = resolvedType,
                    gpuExecutionMode = AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED,
                    bypassProbeCache = true
                ).use { gpuSvc ->
                    val probe = gpuSvc.lastMaliProbeRecord
                    emit(
                        "OPTION1_PROBE id=${resolvedType.id} passed=${probe?.passed} latencyMs=${probe?.latencyMs} " +
                            "prefillTps=${probe?.prefillTokPerSec} decodeTps=${probe?.decodeTokPerSec} " +
                            "initMs=${gpuSvc.initDurationMs} backend=${gpuSvc.activeBackend} detail=${probe?.detail}"
                    )
                    val tRes = gpuSvc.runThroughputBenchmark(TEXT_PROMPT, null, maxTokens, 90_000L)
                    emit("GPU_BENCH_JSON:${tRes.toCompactJson()}")
                    val vRes = gpuSvc.runThroughputBenchmark(VISION_PROMPT, testCrop, 32, 90_000L)
                    emit("GPU_BENCH_JSON:${vRes.toCompactJson()}")
                }
            }
        } finally {
            isBenchmarkActive = false
            try { ExperimentalFlags.enableBenchmark = prevBenchFlag } catch (_: Throwable) {}
            if (!testCrop.isRecycled) testCrop.recycle()
        }

        emit("BENCH_DONE")
        outFile
    }

    private fun locateModelFile(context: Context, type: AiModelType): File? {
        val searchDirs = listOfNotNull(
            context.getExternalFilesDir(null)?.let { File(it, "models") },
            File(context.filesDir, "models"),
            File("/sdcard/Download/ScanOCR_Models"),
            File("/sdcard/Download")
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
