package com.example.scanocr.ai

import android.content.Context
import java.util.Locale

/**
 * User-selectable and benchmark-selectable LiteRT-LM hardware acceleration policy.
 */
enum class AiGpuExecutionMode(
    val id: String,
    val displayName: String,
    val shortBadge: String,
    val description: String
) {
    AUTO_SAFE(
        id = "auto_safe",
        displayName = "Auto Safe",
        shortBadge = "Auto",
        description = "Uses GPU on Qualcomm Snapdragon Adreno and deterministic CPU (XNNPACK) on Samsung Exynos / ARM Mali / Tensor."
    ),
    MALI_SPLIT_GPU_PROBED(
        id = "mali_split_gpu_probed",
        displayName = "Mali GPU (Option 1)",
        shortBadge = "Mali GPU",
        description = "Experimental Option 1: FP16 GPU decoder + CPU vision with Android <uses-native-library> OpenCL access and a 15s 1-token warmup probe (auto-falls back to CPU on hang/error)."
    ),
    FORCE_CPU(
        id = "force_cpu",
        displayName = "Force CPU",
        shortBadge = "CPU Only",
        description = "Always runs multi-threaded CPU XNNPACK (useful as a stability fallback or throughput comparison baseline)."
    );

    companion object {
        fun fromId(id: String?): AiGpuExecutionMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO_SAFE
    }
}

/**
 * Persisted outcome of the Option 1 1-token Mali/Exynos GPU warmup probe for a specific
 * `(deviceFingerprint, modelId, fileSizeBytes)` combination.
 */
data class AiGpuProbeRecord(
    val passed: Boolean,
    val latencyMs: Long,
    val prefillTokPerSec: Double = 0.0,
    val decodeTokPerSec: Double = 0.0,
    val backendSummary: String = "",
    val detail: String = "",
    val timestampMs: Long = 0L
)

/**
 * Structured throughput telemetry returned by [AiInferenceService.runThroughputBenchmark]
 * for apples-to-apples side-by-side GPU vs CPU comparisons against llama.cpp Vulkan and MNN.
 */
data class AiThroughputBenchmarkResult(
    val runtimeName: String,
    val backendLabel: String,
    val modelDisplayName: String,
    val isMultimodal: Boolean,
    val initTimeSec: Double,
    val ttftSec: Double,
    val prefillTokens: Int,
    val decodeTokens: Int,
    val prefillTokPerSec: Double,
    val decodeTokPerSec: Double,
    val wallTimeMs: Long,
    val outputPreview: String,
    val error: String? = null
) {
    fun toCompactJson(): String {
        fun esc(s: String): String = s
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "")
        return buildString {
            append("{")
            append("\"runtime\":\"").append(esc(runtimeName)).append("\",")
            append("\"backend\":\"").append(esc(backendLabel)).append("\",")
            append("\"model\":\"").append(esc(modelDisplayName)).append("\",")
            append("\"multimodal\":").append(isMultimodal).append(",")
            append("\"initTimeSec\":").append(String.format(Locale.US, "%.3f", initTimeSec)).append(",")
            append("\"ttftSec\":").append(String.format(Locale.US, "%.3f", ttftSec)).append(",")
            append("\"prefillTokens\":").append(prefillTokens).append(",")
            append("\"decodeTokens\":").append(decodeTokens).append(",")
            append("\"prefillTokPerSec\":").append(String.format(Locale.US, "%.2f", prefillTokPerSec)).append(",")
            append("\"decodeTokPerSec\":").append(String.format(Locale.US, "%.2f", decodeTokPerSec)).append(",")
            append("\"wallTimeMs\":").append(wallTimeMs).append(",")
            append("\"outputPreview\":\"").append(esc(outputPreview.take(120))).append("\",")
            append("\"error\":").append(if (error == null) "null" else "\"${esc(error)}\"")
            append("}")
        }
    }
}

/**
 * Pure-JVM deterministic backend router deciding which LiteRT-LM backend configuration to initialize
 * (100% unit-testable without Android runtime dependencies).
 */
object AiGpuBackendPlanner {

    enum class PlannedBackendRoute {
        FULL_GPU_VISION,
        SPLIT_GPU_CPU_VISION,
        SPLIT_GPU_FP16_CPU_VISION_PROBED,
        CPU_ONLY
    }

    fun probeCacheKey(deviceFingerprint: String, modelId: String, fileSizeBytes: Long): String {
        val cleanFp = deviceFingerprint.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]"), "_")
            .take(64)
        return "probe_${cleanFp}_${modelId.lowercase(Locale.ROOT)}_${fileSizeBytes}"
    }

    fun decideBackendRoute(
        mode: AiGpuExecutionMode,
        isEmulator: Boolean,
        isExynosOrMali: Boolean,
        preferCpuVisionBackend: Boolean,
        cachedMaliProbe: AiGpuProbeRecord?,
        bypassProbeCache: Boolean = false
    ): PlannedBackendRoute {
        if (isEmulator) return PlannedBackendRoute.CPU_ONLY
        return when (mode) {
            AiGpuExecutionMode.FORCE_CPU -> PlannedBackendRoute.CPU_ONLY
            AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED -> {
                if (!bypassProbeCache && cachedMaliProbe != null && !cachedMaliProbe.passed) {
                    PlannedBackendRoute.CPU_ONLY
                } else {
                    PlannedBackendRoute.SPLIT_GPU_FP16_CPU_VISION_PROBED
                }
            }
            AiGpuExecutionMode.AUTO_SAFE -> {
                when {
                    isExynosOrMali -> PlannedBackendRoute.CPU_ONLY
                    preferCpuVisionBackend -> PlannedBackendRoute.SPLIT_GPU_CPU_VISION
                    else -> PlannedBackendRoute.FULL_GPU_VISION
                }
            }
        }
    }
}

/**
 * SharedPreferences-backed persistence for Option 1 Mali/Exynos 1-token GPU warmup probe verdicts
 * so a failed driver probe never stalls subsequent launches, and a passing probe is remembered.
 */
class AiGpuProbeStore(context: Context) {

    companion object {
        private const val PREF_NAME = "scanocr_ai_gpu_probe_store"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun read(key: String): AiGpuProbeRecord? {
        if (!prefs.contains("${key}_passed")) return null
        return AiGpuProbeRecord(
            passed = prefs.getBoolean("${key}_passed", false),
            latencyMs = prefs.getLong("${key}_latency_ms", 0L),
            prefillTokPerSec = java.lang.Double.longBitsToDouble(prefs.getLong("${key}_prefill_tps", 0L)),
            decodeTokPerSec = java.lang.Double.longBitsToDouble(prefs.getLong("${key}_decode_tps", 0L)),
            backendSummary = prefs.getString("${key}_backend", "").orEmpty(),
            detail = prefs.getString("${key}_detail", "").orEmpty(),
            timestampMs = prefs.getLong("${key}_ts", 0L)
        )
    }

    fun write(key: String, record: AiGpuProbeRecord) {
        prefs.edit()
            .putBoolean("${key}_passed", record.passed)
            .putLong("${key}_latency_ms", record.latencyMs)
            .putLong("${key}_prefill_tps", java.lang.Double.doubleToRawLongBits(record.prefillTokPerSec))
            .putLong("${key}_decode_tps", java.lang.Double.doubleToRawLongBits(record.decodeTokPerSec))
            .putString("${key}_backend", record.backendSummary)
            .putString("${key}_detail", record.detail)
            .putLong("${key}_ts", record.timestampMs)
            .apply()
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }
}
