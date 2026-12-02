package com.example.scanocr.ai // Declare on-device AI inference engine package

import android.app.ActivityManager // Inspect device RAM before allocating LiteRT-LM weights
import android.content.Context // Android Context for cache directory and LiteRT-LM delegates
import android.graphics.Bitmap // Android Bitmap for cropping low-confidence regions for VLM Vision
import android.graphics.Rect // Pixel-space bounding boxes of OCR blocks and lines
import android.os.Build // Android Build properties to detect emulator vs physical GPU/NPU hardware
import android.util.Log // Diagnostic logging for on-device multimodal OCR pipeline
import com.example.scanocr.DetectedLanguage // Detected document language/script
import com.example.scanocr.ImageProcessor // Fallback illumination helper
import com.example.scanocr.OcrResult // Structured OCR output with spatial layout blocks and pipeline trace
import com.example.scanocr.conversion.IndicOrthographicCorrector // Confidence-gated Devanagari orthographic corrector
import com.example.scanocr.conversion.PageLayoutModel // Shared single-pass layout IR (figure & table boundaries)
import com.example.scanocr.data.OcrBlockData // Spatial paragraph block layout model
import com.example.scanocr.data.OcrLineData // Line-level text, bounding box, confidence, and provenance model
import com.example.scanocr.data.TextAlignmentType // Paragraph horizontal alignment enum
import com.example.scanocr.ocr.BoxBounds // Platform-independent bounding box geometry
import com.example.scanocr.ocr.CropEscalationPlanner // Layout-aware strip planner & VLM output validator
import com.example.scanocr.ocr.MlKitGeometryMath // Composite hypothesis quality scorer for VLM acceptance gating
import com.example.scanocr.ocr.MlKitImageConditioner // Blue-ink VLM crop conditioner & missed-ink-zone detector
import com.example.scanocr.ocr.OcrEngineSource // Canonical engine provenance constants
import com.example.scanocr.ocr.OcrLineCandidate // Line descriptor mapped to parent ML Kit block & line indices
import com.example.scanocr.ocr.OcrPipelineTrace // Per-page pipeline trace counters
import com.google.ai.edge.litertlm.ActivationDataType // LiteRT-LM FP16 activation precision for Mali-G78 GPU option
import com.google.ai.edge.litertlm.Backend // LiteRT-LM hardware backend selector (GPU / CPU)
import com.google.ai.edge.litertlm.Content // LiteRT-LM multimodal content primitives (ImageBytes / Text)
import com.google.ai.edge.litertlm.Contents // LiteRT-LM multimodal message content list
import com.google.ai.edge.litertlm.Conversation // LiteRT-LM cancelable conversation session
import com.google.ai.edge.litertlm.ConversationConfig // LiteRT-LM conversation configuration
import com.google.ai.edge.litertlm.Engine // LiteRT-LM on-device multimodal engine
import com.google.ai.edge.litertlm.EngineConfig // LiteRT-LM engine configuration
import com.google.ai.edge.litertlm.ExperimentalApi // Opt-in for LiteRT-LM BenchmarkInfo / ExperimentalFlags
import com.google.ai.edge.litertlm.ExperimentalFlags // Native prefill/decode tokens-per-second telemetry flag
import com.google.ai.edge.litertlm.Message // LiteRT-LM streaming message chunk
import com.google.ai.edge.litertlm.MessageCallback // LiteRT-LM non-blocking streaming callback
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig // LiteRT-LM repetition penalty preventing token loops
import com.google.ai.edge.litertlm.SamplerConfig // LiteRT-LM deterministic decoding sampler configuration
import com.google.ai.edge.litertlm.ThinkingConfig // LiteRT-LM thinking toggle for models that expose thinking channels
import kotlinx.coroutines.Dispatchers // Coroutine Dispatchers for background compute offloading
import kotlinx.coroutines.runBlocking // Bounded probe invocation during synchronous engine init
import kotlinx.coroutines.suspendCancellableCoroutine // Bridge async LiteRT-LM callbacks with instant cancelProcess()
import kotlinx.coroutines.sync.Mutex // Coroutine Mutex to serialize concurrent native inference calls
import kotlinx.coroutines.sync.withLock // Exception-safe mutex acquisition
import kotlinx.coroutines.withContext // Offload generation off the main UI thread
import kotlinx.coroutines.withTimeoutOrNull // Hard timeout preventing infinite native hangs on Mali/Exynos GPUs
import java.io.ByteArrayOutputStream // In-memory PNG encoder for LiteRT-LM Content.ImageBytes
import java.io.File // Verified local .litertlm model bundle file on disk
import java.util.Locale // Locale-invariant string normalization
import java.util.concurrent.Executors // Watchdog thread for bounded Mali OpenCL init timeout
import java.util.concurrent.TimeUnit // Timeout unit for Mali GPU init watchdog
import java.util.concurrent.atomic.AtomicBoolean // Thread-safe single-completion guard for MessageCallback
import java.util.concurrent.atomic.AtomicInteger // Thread-safe consecutive timeout/failure circuit breaker
import kotlin.coroutines.resume // Resume cancellable coroutine cleanly
import kotlin.math.max // Coordinate clamping
import kotlin.math.roundToInt // Coordinate rescaling

/**
 * AiInferenceService coordinates 100% on-device multimodal inference with compact (<2 GB)
 * Vision-Language Models (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B) strictly via
 * **Google LiteRT-LM (`.litertlm`)** — zero cloud, zero PaddleOCR, zero legacy MediaPipe bloat.
 *
 * Structure-Preserving On-Device Hybrid OCR Architecture:
 * - Stage 1: Google ML Kit OCR Architecture preserving native `OcrBlockData` paragraphs, alignment,
 *   calibrated font sizes, and real per-line confidence scores.
 * - Stage 2: Layout-aware `<2 GB` Vision escalation on low-confidence / malformed / cursive strips
 *   (strictly skipping map/figure interiors & respecting table column boundaries!), plus **Missed
 *   Handwritten Ink Zone** recovery for cursive handwriting ML Kit failed to box at all.
 * - Stage 3: Quality-gated in-place patching (NEVER blanking trailing ML Kit lines or overwriting
 *   higher-quality ML Kit readings!) with single-pass orthographic polish.
 */
class AiInferenceService( // AutoCloseable multimodal LiteRT-LM inference wrapper
    private val context: Context,
    private val modelFile: File,
    val modelType: AiModelType = AiModelType.QWEN2_VL_2B,
    val gpuExecutionMode: AiGpuExecutionMode = AiGpuExecutionMode.AUTO_SAFE,
    private val bypassProbeCache: Boolean = false
) : AutoCloseable { // Open AiInferenceService

    companion object {
        private const val TAG = "ScanOCR_Pipeline"
        private const val HANDWRITING_TRUST_VLM_CUTOFF = 0.58f // Always trust validated VLM over <0.58 unreadable ML Kit handwriting
        private const val CROP_INFERENCE_TIMEOUT_MS = 22_000L // Hard per-crop timeout on physical phones (prevents infinite GPU/CPU hangs)
        private const val CROP_INFERENCE_TIMEOUT_EMULATOR_MS = 45_000L // Generous per-crop timeout on software x86_64 emulator
        private const val NUMERIC_INFERENCE_TIMEOUT_MS = 10_000L // Hard per-token numeric zoom timeout
        private const val NUMERIC_INFERENCE_TIMEOUT_EMULATOR_MS = 20_000L
        private const val TEXT_INFERENCE_TIMEOUT_MS = 25_000L
        private const val MALI_GPU_INIT_TIMEOUT_MS = 90_000L // Cold first-time Mali OpenCL shader + weight cache build (~40-60s once; warm load ~5s)
        private const val MALI_WARMUP_PROBE_TIMEOUT_MS = 25_000L // Option 1: 1-token warmup probe deadline before CPU fallback
        private const val MAX_VLM_BUDGET_PER_PAGE_MS = 45_000L // Bounded per-page VLM time budget so multi-page PDFs always finish promptly
        private const val MAX_VLM_BUDGET_PER_PAGE_EMULATOR_MS = 150_000L
        private const val MAX_CONSECUTIVE_VLM_FAILURES = 2 // Auto-trip circuit breaker if VLM hangs/stalls twice consecutively
        private const val MAX_STRIPS_PER_PAGE = 6 // Prioritized top low-confidence strips per page (prevents 18-call/page multi-hour stalls)
        private const val MAX_MISSED_ZONES_PER_PAGE = 2 // Bounded missed handwritten ink zones per page
        private const val MAX_NUMERIC_SUSPECTS_PER_PAGE = 2 // Bounded zoomed numeric verifications per page

        private const val SYSTEM_OCR_INSTRUCTION =
            "You are a precise optical character recognition (OCR) engine for scanned Indian documents " +
                "written in Devanagari (Hindi, Marathi, Sanskrit) and English. " +
                "Transcribe every printed or handwritten word verbatim in its original script. " +
                "Preserve all Devanagari matras, nuktas, half-consonants (conjuncts), numerals, and punctuation. " +
                "Never translate, summarize, explain, or apologize. Output ONLY the exact transcribed text."

        private val IS_EMULATOR: Boolean by lazy {
            isEmulatorDevice(
                hardware = Build.HARDWARE.orEmpty(),
                model = Build.MODEL.orEmpty(),
                product = Build.PRODUCT.orEmpty(),
                fingerprint = Build.FINGERPRINT.orEmpty()
            )
        }

        private val PREFER_CPU_ONLY_BACKEND: Boolean by lazy {
            val socMfg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.orEmpty() else ""
            val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.orEmpty() else ""
            shouldPreferCpuOnlyBackend(
                hardware = Build.HARDWARE.orEmpty(),
                board = Build.BOARD.orEmpty(),
                socManufacturer = socMfg,
                socModel = socModel,
                model = Build.MODEL.orEmpty(),
                product = Build.PRODUCT.orEmpty(),
                fingerprint = Build.FINGERPRINT.orEmpty()
            )
        }

        fun isEmulatorDevice(
            hardware: String,
            model: String,
            product: String,
            fingerprint: String
        ): Boolean {
            return hardware.contains("goldfish", ignoreCase = true) ||
                hardware.contains("ranchu", ignoreCase = true) ||
                model.contains("google_sdk", ignoreCase = true) ||
                model.contains("emulator", ignoreCase = true) ||
                product.contains("sdk", ignoreCase = true) ||
                fingerprint.startsWith("generic", ignoreCase = true)
        }

        /**
         * Pure-JVM hardware classifier routing Emulators and ARM Mali / Samsung Exynos / MediaTek /
         * Tensor SoCs straight to deterministic multi-threaded CPU (XNNPACK) instead of LiteRT-LM's
         * OpenCL `Backend.GPU()`, which is known to deadlock or hang indefinitely inside `libGLES_mali.so`
         * / `clFinish` on Exynos 2100 (Samsung S21 Ultra `SM-G998B` Mali-G78) and similar Mali GPUs.
         * Qualcomm Snapdragon Adreno devices continue using GPU acceleration.
         */
        fun shouldPreferCpuOnlyBackend(
            hardware: String,
            board: String,
            socManufacturer: String,
            socModel: String,
            model: String,
            product: String,
            fingerprint: String
        ): Boolean {
            if (isEmulatorDevice(hardware, model, product, fingerprint)) return true
            val combined = "$hardware $board $socManufacturer $socModel $model $product".lowercase(Locale.ROOT)
            // Explicit Qualcomm Snapdragon Adreno tokens keep GPU acceleration unless also tagged Exynos/Mali
            val isQualcomm = combined.contains("qcom") || combined.contains("qualcomm") ||
                combined.contains("lahaina") || combined.contains("taro") ||
                combined.contains("kalama") || combined.contains("pineapple") || combined.contains("adreno")
            val isExynosOrMali = combined.contains("exynos") ||
                combined.contains("s5e") ||
                combined.contains("slsi") ||
                combined.contains("universal") ||
                combined.contains("mali") ||
                combined.contains("xclipse") ||
                combined.contains("sm-g998b") || // Galaxy S21 Ultra Exynos 2100
                combined.contains("sm-g996b") || // Galaxy S21+ Exynos 2100
                combined.contains("sm-g991b") || // Galaxy S21 Exynos 2100
                combined.contains("sm-s908b") || // Galaxy S22 Ultra Exynos 2200
                combined.contains("sm-s906b") || // Galaxy S22+ Exynos 2200
                combined.contains("sm-s901b") || // Galaxy S22 Exynos 2200
                combined.contains("sm-s926b") || // Galaxy S24+ Exynos 2400
                combined.contains("sm-s921b") || // Galaxy S24 Exynos 2400
                combined.contains("tensor") ||
                combined.contains("gs101") ||
                combined.contains("gs201") ||
                combined.contains("zuma") ||
                combined.contains("mt6") ||
                combined.contains("mediatek")
            if (isExynosOrMali && !isQualcomm) return true
            return false
        }

        /**
         * Fast streaming-loop detector called on each streamed VLM token chunk so runaway `</think>`
         * loops, repeated underscores/digits (`111111111111...`), or repeated phrases are cancelled
         * immediately via `conv.cancelProcess()` instead of stalling until `maxOutputToken`.
         */
        fun detectEarlyLoopInStreamingText(text: String): Boolean {
            if (text.length < 32) return false
            // 1. Runaway Qwen3.5 thinking tags
            var thinkHits = 0
            var idx = 0
            while (true) {
                val found = text.indexOf("</think>", idx, ignoreCase = true)
                if (found < 0) break
                thinkHits++
                if (thinkHits >= 3) return true
                idx = found + 8
            }
            // 2. Single-character run >= 18 identical consecutive chars (e.g., "111111111111111111", "__________________")
            var run = 1
            for (i in 1 until text.length) {
                if (text[i] == text[i - 1] && !text[i].isWhitespace()) {
                    run++
                    if (run >= 18) return true
                } else {
                    run = 1
                }
            }
            // 3. Repeated 2-char unit like "\_\_\_\_\_\_\_\_\_" (>= 12 repeats)
            if (text.length >= 24) {
                val tail = text.takeLast(24)
                val unit = tail.substring(0, 2)
                if (unit.isNotBlank() && unit.repeat(12) == tail) return true
            }
            // 4. Repeated phrase tail (any 12..36 char window repeated 3 consecutive times)
            val len = text.length
            for (w in 12..minOf(36, len / 3)) {
                val a = text.substring(len - w, len)
                if (a.isBlank()) continue
                val b = text.substring(len - 2 * w, len - w)
                val c = text.substring(len - 3 * w, len - 2 * w)
                if (a == b && b == c) return true
            }
            return false
        }

        fun isAiOcrCompatibleScript(detectedLang: String?): Boolean {
            if (detectedLang.isNullOrBlank()) return true
            val lower = detectedLang.lowercase(Locale.ROOT)
            val hasDevanagari = detectedLang.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.DEVANAGARI }
            return lower.contains("english") || lower.contains("hindi") || lower.contains("marathi") ||
                lower.contains("sanskrit") || lower.contains("unknown") ||
                lower.contains("en") || lower.contains("hi") || lower.contains("mr") || hasDevanagari
        }

        fun isNonCompatibleScript(detectedLang: String?): Boolean {
            if (detectedLang.isNullOrBlank()) return false
            val lower = detectedLang.lowercase(Locale.ROOT)
            val hasNonCompatibleScript = detectedLang.any { ch ->
                val block = Character.UnicodeBlock.of(ch)
                block == Character.UnicodeBlock.GUJARATI || block == Character.UnicodeBlock.BENGALI ||
                    block == Character.UnicodeBlock.KANNADA || block == Character.UnicodeBlock.TAMIL ||
                    block == Character.UnicodeBlock.TELUGU
            }
            return lower.contains("gujarati") || lower.contains("bangla") || lower.contains("bengali") ||
                lower.contains("kannada") || lower.contains("tamil") || lower.contains("telugu") ||
                lower.contains("gu") || lower.contains("bn") || lower.contains("kn") ||
                lower.contains("ta") || lower.contains("te") || hasNonCompatibleScript
        }

        fun sanitizeAiOutput(rawResponse: String?): String {
            if (rawResponse.isNullOrBlank()) return ""
            var text = rawResponse.trim()

            text = text.replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "").trim()
            text = text.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
            text = text.replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>", RegexOption.IGNORE_CASE), "").trim()

            if (text.contains("<|im_start|>assistant")) {
                text = text.substringAfter("<|im_start|>assistant").trim()
            } else if (text.contains("<|assistant|>")) {
                text = text.substringAfter("<|assistant|>").trim()
            }
            if (text.contains("<|im_end|>")) {
                text = text.substringBefore("<|im_end|>").trim()
            }
            text = text.replace("<end_of_turn>", "").replace("<start_of_turn>", "").trim()

            val isPromptEcho = text.contains("<|im_start|>") ||
                text.contains("<|im_end|>") ||
                text.contains("<|system|>") ||
                text.contains("<|user|>") ||
                text.contains("<|assistant|>") ||
                text.startsWith("ocr\n", ignoreCase = true) ||
                text.startsWith("You are a high-precision", ignoreCase = true) ||
                text.startsWith("You are a precise optical", ignoreCase = true) ||
                text.startsWith("PDF Format-Accurate Reconstructor", ignoreCase = true)

            if (isPromptEcho) return ""

            if (text.startsWith("```")) text = text.substringAfter("\n", text.removePrefix("```")).trim()
            if (text.endsWith("```")) text = text.removeSuffix("```").trim()

            val prefixesToStrip = listOf(
                "Reconciled Format-Accurate Output:", "Reconciled Output:", "Here is the transcription:",
                "Here is the transcribed text:", "Transcribed text:", "Transcription:",
                "OCR Output:", "Text:", "Output:", "OCR:"
            )
            for (prefix in prefixesToStrip) {
                if (text.startsWith(prefix, ignoreCase = true)) {
                    text = text.substring(prefix.length).trim()
                }
            }
            return text
        }

        /**
         * Pure-JVM quality-gated VLM line applier (100% unit-testable!):
         * 1. **NEVER blanks out trailing ML Kit lines** (`text = ""`) when VLM emits fewer lines than
         *    `slotIndices` — unmatched trailing ML Kit lines stay safely preserved!
         * 2. **Quality-gates every line replacement**: accepts VLM text ONLY when ML Kit confidence was
         *    very weak (`< 0.58f`, unreadable handwriting) OR VLM's composite akshara + lexicon score
         *    beats ML Kit's score! Returns count of lines genuinely upgraded.
         */
        fun applyValidatedVlmLinesToStrip( // Quality-gated non-destructive VLM line merger
            lines: MutableList<OcrLineCandidate>,
            slotIndices: List<Int>,
            vlmLines: List<String>
        ): Int {
            if (slotIndices.isEmpty() || vlmLines.isEmpty()) return 0
            val vlmConf = 0.91f
            var acceptedCount = 0

            fun tryAcceptSlot(slotIdx: Int, rawVlmText: String) {
                val orig = lines[slotIdx]
                val polished = IndicOrthographicCorrector.correctText(rawVlmText.trim(), vlmConf)
                if (polished.isBlank()) return
                val origScore = MlKitGeometryMath.scoreLineHypothesis(orig.text, orig.confidence)
                val vlmScore = MlKitGeometryMath.scoreLineHypothesis(polished, vlmConf)
                val shouldAccept = orig.text.isBlank() ||
                    orig.confidence < HANDWRITING_TRUST_VLM_CUTOFF ||
                    vlmScore >= origScore - 0.01f
                if (shouldAccept) {
                    lines[slotIdx] = orig.copy(
                        text = polished,
                        confidence = max(orig.confidence, vlmConf),
                        engineSource = OcrEngineSource.VLM_VISION
                    )
                    acceptedCount++
                }
            }

            if (vlmLines.size == slotIndices.size) {
                for (k in slotIndices.indices) {
                    tryAcceptSlot(slotIndices[k], vlmLines[k])
                }
                return acceptedCount
            }

            if (vlmLines.size < slotIndices.size) {
                // SAFE NON-DESTRUCTIVE FIX: Apply matched prefix lines only and KEEP remaining ML Kit lines intact!
                // Never blank out (text = "") trailing slots!
                for (k in vlmLines.indices) {
                    tryAcceptSlot(slotIndices[k], vlmLines[k])
                }
                return acceptedCount
            }

            // More VLM lines than ML Kit slots: map 1-to-1 for prefix and join tail into last slot
            for (k in 0 until slotIndices.size - 1) {
                tryAcceptSlot(slotIndices[k], vlmLines[k])
            }
            val tailJoined = vlmLines.subList(slotIndices.size - 1, vlmLines.size).joinToString(" ")
            tryAcceptSlot(slotIndices.last(), tailJoined)
            return acceptedCount
        } // Close applyValidatedVlmLinesToStrip

        /**
         * Pure-JVM helper that patches VLM-upgraded line candidates IN-PLACE inside ML Kit's
         * original [sourceBlocks] preserving paragraph boundaries, alignment, justification,
         * headings, and calibrated font sizes (zero text-box fragmentation).
         */
        fun patchEscalatedLinesInPlace(
            sourceBlocks: List<OcrBlockData>,
            candidates: List<OcrLineCandidate>
        ): List<OcrBlockData> {
            if (sourceBlocks.isEmpty() || candidates.isEmpty()) return sourceBlocks

            val updatesByBlock = HashMap<Int, MutableMap<Int, OcrLineCandidate>>()
            for (cand in candidates) {
                if (cand.blockIndex >= 0 && cand.lineIndex >= 0 && cand.engineSource == OcrEngineSource.VLM_VISION) {
                    updatesByBlock.getOrPut(cand.blockIndex) { HashMap() }[cand.lineIndex] = cand
                }
            }
            if (updatesByBlock.isEmpty()) return sourceBlocks

            return sourceBlocks.mapIndexed { bIdx, block ->
                val linePatches = updatesByBlock[bIdx] ?: return@mapIndexed block
                val patchedLines = ArrayList<OcrLineData>(block.lines.size)
                for ((lIdx, origLine) in block.lines.withIndex()) {
                    val patch = linePatches[lIdx]
                    if (patch == null || patch.text.isBlank()) {
                        patchedLines.add(origLine)
                    } else {
                        val polished = IndicOrthographicCorrector.correctText(patch.text, patch.confidence)
                        val lastCh = if (polished.isNotEmpty()) polished[polished.length - 1] else '\u0000'
                        val endsPunc = lastCh == '.' || lastCh == '?' || lastCh == '!' ||
                            lastCh == '।' || lastCh == '॥' || lastCh == ':' || lastCh == ';' || lastCh == ','
                        patchedLines.add(
                            origLine.copy(
                                text = polished,
                                endsWithPunctuation = endsPunc,
                                confidence = patch.confidence,
                                engineSource = OcrEngineSource.VLM_VISION,
                                isOrthographicallyPolished = true
                            )
                        )
                    }
                }
                if (patchedLines.isEmpty()) block else block.copy(lines = patchedLines)
            }
        }
    } // Close companion object

    private val imageProcessor = ImageProcessor()
    private var liteRtEngine: Engine? = null
    private var hasVisionCapability: Boolean = false
    private val inferenceMutex = Mutex()
    private val consecutiveFailures = AtomicInteger(0)
    @Volatile
    private var vlmCircuitBroken: Boolean = false
    var activeBackend: String = "Initializing"
        private set
    var initDurationMs: Long = 0L
        private set
    var lastMaliProbeRecord: AiGpuProbeRecord? = null
        private set

    init {
        initEngine()
    }

    private fun initEngine() { // Validate 'LITERTLM' magic header and initialize LiteRT-LM multimodal engine
        val fileLength = if (modelFile.exists()) modelFile.length() else 0L
        if (fileLength < 1000L) {
            activeBackend = "File Not Found or Incomplete"
            return
        }

        val header = ByteArray(8)
        val bytesRead = try {
            modelFile.inputStream().use { stream -> stream.read(header) }
        } catch (_: Exception) {
            -1
        }

        val isLitertLm = bytesRead >= 8 &&
            header[0] == 'L'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'T'.code.toByte() && header[3] == 'E'.code.toByte() &&
            header[4] == 'R'.code.toByte() && header[5] == 'T'.code.toByte() &&
            header[6] == 'L'.code.toByte() && header[7] == 'M'.code.toByte()

        if (!isLitertLm) {
            activeBackend = "Unsupported Format (Requires .litertlm)"
            return
        }

        initLiteRtLmEngine()
    } // Close initEngine

    private fun initLiteRtLmEngine() {
        val (totalRamGb, availRamMb, isLowMemory) = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            Triple(
                memInfo.totalMem / (1024L * 1024L * 1024L),
                memInfo.availMem / (1024L * 1024L),
                memInfo.lowMemory
            )
        } catch (_: Throwable) {
            Triple(6L, 2048L, false)
        }
        val modelMb = (modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L)
        // Guard device stability: refuse to allocate a VLM if OS is in low-memory state or free RAM < 350 MB
        if (isLowMemory || availRamMb < 350L) {
            Log.w(TAG, "Skipping ${modelType.displayName} load to protect device stability (avail=${availRamMb}MB, lowMem=$isLowMemory)")
            liteRtEngine = null
            hasVisionCapability = false
            activeBackend = "Paused (Low Free RAM: ${availRamMb} MB) • Using ML Kit Fallback"
            return
        }
        val maxTokens = when {
            totalRamGb <= 4L || availRamMb < modelMb + 400L -> 768
            totalRamGb <= 6L -> 1024
            else -> minOf(1536, modelType.recommendedMaxTokens)
        }
        val cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val cacheDirFile = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }
        // Reclaim stale XNNPACK/GPU caches from previously loaded models (~0.6-1.4 GB each) only if idle >5 min
        // so concurrent/overlapping initializations never delete another active engine's cache directory!
        try {
            val staleCutoffMs = System.currentTimeMillis() - 5L * 60L * 1000L
            cacheDirFile.listFiles()?.forEach { cached ->
                val isCurrentModel = cached.name.startsWith(modelFile.name) ||
                    cached.name.startsWith("mali_fp16_${modelFile.name}") ||
                    cached.name.startsWith("mali_fp16_full_${modelFile.name}")
                if (!isCurrentModel && cached.lastModified() < staleCutoffMs) {
                    cached.deleteRecursively()
                }
            }
        } catch (_: Throwable) {}
        val cachePath = cacheDirFile.absolutePath
        val initStartMs = System.currentTimeMillis()
        val probeStore = AiGpuProbeStore(context)
        val probeKey = AiGpuBackendPlanner.probeCacheKey(
            deviceFingerprint = Build.FINGERPRINT.orEmpty(),
            modelId = modelType.id,
            fileSizeBytes = modelFile.length()
        )
        val cachedProbe = probeStore.read(probeKey)
        lastMaliProbeRecord = cachedProbe

        val plannedRoute = AiGpuBackendPlanner.decideBackendRoute(
            mode = gpuExecutionMode,
            isEmulator = IS_EMULATOR,
            isExynosOrMali = PREFER_CPU_ONLY_BACKEND,
            preferCpuVisionBackend = modelType.preferCpuVisionBackend,
            cachedMaliProbe = cachedProbe,
            bypassProbeCache = bypassProbeCache
        )

        Log.i(
            TAG,
            "LiteRT-LM backend plan for ${modelType.displayName}: route=$plannedRoute, mode=${gpuExecutionMode.id}, " +
                "exynosOrMali=$PREFER_CPU_ONLY_BACKEND, hw=${Build.HARDWARE}, board=${Build.BOARD}, model=${Build.MODEL}"
        )

        // Option 1 (Experimental Mali/Exynos GPU): FP16 GPU decoder (+ GPU vision when model supports it, else CPU vision) + warmup probe
        if (plannedRoute == AiGpuBackendPlanner.PlannedBackendRoute.SPLIT_GPU_FP16_CPU_VISION_PROBED) {
            val useGpuVision = !modelType.preferCpuVisionBackend
            val gpuCacheDir = File(
                cacheDirFile,
                if (useGpuVision) "mali_fp16_full_${modelFile.name}" else "mali_fp16_${modelFile.name}"
            ).apply { mkdirs() }
            val probeStartMs = System.currentTimeMillis()
            var probeEngine: Engine? = null
            var initWatchdogTimedOut = false
            val initExecutor = Executors.newSingleThreadExecutor()
            try {
                val maliSplitConfig = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.GPU(),
                    visionBackend = if (useGpuVision) Backend.GPU() else Backend.CPU(threadCount = cpuThreads),
                    maxNumTokens = maxTokens,
                    maxNumImages = 1,
                    cacheDir = gpuCacheDir.absolutePath,
                    activationDataType = ActivationDataType.FLOAT16
                )
                val engine = Engine(maliSplitConfig)
                probeEngine = engine
                val initFuture = initExecutor.submit { engine.initialize() }
                try {
                    initFuture.get(MALI_GPU_INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (te: java.util.concurrent.TimeoutException) {
                    initWatchdogTimedOut = true
                    initFuture.cancel(true)
                    throw IllegalStateException("Mali OpenCL GPU init exceeded ${MALI_GPU_INIT_TIMEOUT_MS / 1000}s watchdog")
                }

                // Run 1-token async warmup probe (25s deadline + cancelProcess) unless already passed and not bypassing cache
                val needsProbe = bypassProbeCache || cachedProbe == null || !cachedProbe.passed
                val probeOutcome: AiGpuProbeRecord = if (needsProbe) {
                    runMaliWarmupProbe(engine)
                } else {
                    cachedProbe
                }
                if (probeOutcome.passed) {
                    probeStore.write(probeKey, probeOutcome)
                    lastMaliProbeRecord = probeOutcome
                    liteRtEngine = engine
                    probeEngine = null
                    hasVisionCapability = true
                    initDurationMs = System.currentTimeMillis() - initStartMs
                    activeBackend = if (useGpuVision) {
                        "${modelType.displayName} • LiteRT-LM Mali Full GPU (FP16) + GPU Vision"
                    } else {
                        "${modelType.displayName} • LiteRT-LM Mali Split GPU (FP16) + CPU Vision"
                    }
                    Log.i(
                        TAG,
                        "Option 1 Mali GPU probe PASSED (${probeOutcome.latencyMs}ms, " +
                            "prefill=${String.format(Locale.US, "%.1f", probeOutcome.prefillTokPerSec)} tok/s, " +
                            "decode=${String.format(Locale.US, "%.1f", probeOutcome.decodeTokPerSec)} tok/s) -> $activeBackend"
                    )
                    return
                } else {
                    probeStore.write(probeKey, probeOutcome)
                    lastMaliProbeRecord = probeOutcome
                    Log.w(TAG, "Option 1 Mali GPU probe FAILED (${probeOutcome.detail}); falling back cleanly to CPU XNNPACK.")
                }
            } catch (e: Throwable) {
                val failRecord = AiGpuProbeRecord(
                    passed = false,
                    latencyMs = System.currentTimeMillis() - probeStartMs,
                    backendSummary = "Mali Split GPU (FP16) + CPU Vision",
                    detail = e.message?.lines()?.firstOrNull()?.take(140) ?: e.javaClass.simpleName,
                    timestampMs = System.currentTimeMillis()
                )
                probeStore.write(probeKey, failRecord)
                lastMaliProbeRecord = failRecord
                Log.w(TAG, "Option 1 Mali Split GPU failed (${failRecord.detail}); falling back to CPU XNNPACK.")
            } finally {
                if (!initWatchdogTimedOut) {
                    try { probeEngine?.close() } catch (_: Throwable) {}
                }
                initExecutor.shutdownNow()
            }
        }

        if (plannedRoute == AiGpuBackendPlanner.PlannedBackendRoute.FULL_GPU_VISION) {
            try {
                val gpuConfig = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.GPU(),
                    visionBackend = Backend.GPU(),
                    maxNumTokens = maxTokens,
                    maxNumImages = 1,
                    cacheDir = cachePath
                )
                val engine = Engine(gpuConfig)
                engine.initialize()
                liteRtEngine = engine
                hasVisionCapability = true
                initDurationMs = System.currentTimeMillis() - initStartMs
                activeBackend = "${modelType.displayName} • LiteRT-LM GPU (Vision)"
                Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
                return
            } catch (e: Throwable) {
                Log.w(TAG, "LiteRT-LM GPU+VisionGPU init failed, trying CPU vision backend: ${e.message}")
            }
        }

        if (plannedRoute == AiGpuBackendPlanner.PlannedBackendRoute.FULL_GPU_VISION ||
            plannedRoute == AiGpuBackendPlanner.PlannedBackendRoute.SPLIT_GPU_CPU_VISION
        ) {
            try {
                val mixedConfig = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.GPU(),
                    visionBackend = Backend.CPU(threadCount = cpuThreads),
                    maxNumTokens = maxTokens,
                    maxNumImages = 1,
                    cacheDir = cachePath
                )
                val engine = Engine(mixedConfig)
                engine.initialize()
                liteRtEngine = engine
                hasVisionCapability = true
                initDurationMs = System.currentTimeMillis() - initStartMs
                activeBackend = "${modelType.displayName} • LiteRT-LM GPU + CPU Vision"
                Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
                return
            } catch (e: Throwable) {
                Log.w(TAG, "LiteRT-LM mixed GPU/CPU init failed, falling back to CPU: ${e.message}")
            }
        }

        try {
            val cpuConfig = EngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.CPU(threadCount = cpuThreads),
                visionBackend = Backend.CPU(threadCount = cpuThreads),
                maxNumTokens = maxTokens,
                maxNumImages = 1,
                cacheDir = cachePath
            )
            val engine = Engine(cpuConfig)
            engine.initialize()
            liteRtEngine = engine
            hasVisionCapability = true
            initDurationMs = System.currentTimeMillis() - initStartMs
            activeBackend = if (gpuExecutionMode == AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED && lastMaliProbeRecord?.passed == false) {
                "${modelType.displayName} • LiteRT-LM CPU (Mali GPU Probe Fallback)"
            } else {
                "${modelType.displayName} • LiteRT-LM CPU (Vision)"
            }
            Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
        } catch (cpuEx: Throwable) {
            Log.e(TAG, "LiteRT-LM CPU init failed safely without crashing app", cpuEx)
            liteRtEngine = null
            hasVisionCapability = false
            initDurationMs = System.currentTimeMillis() - initStartMs
            val cleanErr = cpuEx.localizedMessage?.lines()?.firstOrNull()?.trim() ?: cpuEx.javaClass.simpleName
            activeBackend = "Engine Error: $cleanErr"
        }
    } // Close initLiteRtLmEngine

    /**
     * Option 1 Mali-G78 1-token warmup probe: runs a tiny non-blocking async decode on the candidate
     * FP16 GPU engine with a strict [MALI_WARMUP_PROBE_TIMEOUT_MS] deadline and immediate
     * [Conversation.cancelProcess] if OpenCL hangs or fails.
     */
    @OptIn(ExperimentalApi::class)
    private fun runMaliWarmupProbe(engine: Engine): AiGpuProbeRecord {
        val startMs = System.currentTimeMillis()
        val prevBenchFlag = try { ExperimentalFlags.enableBenchmark } catch (_: Throwable) { false }
        try {
            try { ExperimentalFlags.enableBenchmark = true } catch (_: Throwable) {}
            return runBlocking(Dispatchers.Default) {
                val convConfig = ConversationConfig(
                    samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
                    maxOutputToken = 4,
                    thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                )
                engine.createConversation(convConfig).use { conv ->
                    val probeText = withTimeoutOrNull(MALI_WARMUP_PROBE_TIMEOUT_MS) {
                        suspendCancellableCoroutine<String?> { cont ->
                            val done = AtomicBoolean(false)
                            val sb = StringBuilder()
                            fun finish(v: String?) {
                                if (done.compareAndSet(false, true) && cont.isActive) cont.resume(v)
                            }
                            cont.invokeOnCancellation {
                                try { conv.cancelProcess() } catch (_: Throwable) {}
                            }
                            try {
                                conv.sendMessageAsync(
                                    Contents.of(Content.Text("Reply with OK.")),
                                    object : MessageCallback {
                                        override fun onMessage(message: Message) {
                                            val chunk = message.contents.contents
                                                .filterIsInstance<Content.Text>()
                                                .joinToString("") { it.text }
                                            if (chunk.isNotEmpty()) sb.append(chunk)
                                        }
                                        override fun onDone() = finish(sb.toString())
                                        override fun onError(throwable: Throwable) = finish(null)
                                    }
                                )
                            } catch (_: Throwable) {
                                finish(null)
                            }
                        }
                    }
                    val elapsed = System.currentTimeMillis() - startMs
                    if (probeText == null) {
                        try { conv.cancelProcess() } catch (_: Throwable) {}
                        return@runBlocking AiGpuProbeRecord(
                            passed = false,
                            latencyMs = elapsed,
                            backendSummary = "Mali Split GPU (FP16) + CPU Vision",
                            detail = "1-token probe timed out after ${MALI_WARMUP_PROBE_TIMEOUT_MS / 1000}s or errored",
                            timestampMs = System.currentTimeMillis()
                        )
                    }
                    val bench = try { conv.getBenchmarkInfo() } catch (_: Throwable) { null }
                    AiGpuProbeRecord(
                        passed = true,
                        latencyMs = elapsed,
                        prefillTokPerSec = bench?.lastPrefillTokensPerSecond ?: 0.0,
                        decodeTokPerSec = bench?.lastDecodeTokensPerSecond ?: 0.0,
                        backendSummary = "Mali Split GPU (FP16) + CPU Vision",
                        detail = "Passed in ${elapsed}ms (reply='${probeText.trim().take(24)}')",
                        timestampMs = System.currentTimeMillis()
                    )
                }
            }
        } catch (t: Throwable) {
            return AiGpuProbeRecord(
                passed = false,
                latencyMs = System.currentTimeMillis() - startMs,
                backendSummary = "Mali Split GPU (FP16) + CPU Vision",
                detail = t.message?.lines()?.firstOrNull()?.take(140) ?: t.javaClass.simpleName,
                timestampMs = System.currentTimeMillis()
            )
        } finally {
            try { ExperimentalFlags.enableBenchmark = prevBenchFlag } catch (_: Throwable) {}
        }
    }

    val isReady: Boolean
        get() = liteRtEngine != null

    val isVisionReady: Boolean
        get() = liteRtEngine != null && hasVisionCapability && !vlmCircuitBroken

    private fun recordVlmSuccess() {
        consecutiveFailures.set(0)
    }

    private fun recordVlmTimeoutOrError(reason: String) {
        val count = consecutiveFailures.incrementAndGet()
        Log.w(TAG, "${modelType.displayName} VLM failure #$count/$MAX_CONSECUTIVE_VLM_FAILURES: $reason")
        if (count >= MAX_CONSECUTIVE_VLM_FAILURES && !vlmCircuitBroken) {
            vlmCircuitBroken = true
            activeBackend = "${modelType.displayName} • Auto-Paused ($reason) • Using ML Kit"
            Log.e(
                TAG,
                "Tripped VLM circuit breaker for ${modelType.displayName} after $count consecutive stalls/errors; " +
                    "remaining pages will complete via ML Kit + Tesseract so document export always finishes."
            )
        }
    }

    /**
     * Executes a LiteRT-LM conversation turn asynchronously via [Conversation.sendMessageAsync]
     * wrapped in a hard [withTimeoutOrNull] deadline that invokes [Conversation.cancelProcess]
     * immediately on timeout, cancellation, char ceiling, or streaming token repetition loops.
     * Prevents infinite hangs on Mali/Exynos GPUs or runaway `</think>` / repeated-char generation.
     */
    private suspend fun runConversationWithTimeout(
        conv: Conversation,
        contents: Contents,
        timeoutMs: Long,
        maxChars: Int,
        repetitionPenalty: Float = 1.15f
    ): String? {
        val repConfig = RepetitionPenaltyConfig(repetitionPenalty = repetitionPenalty)
        val abortedEarlyLoop = AtomicBoolean(false)
        val buffer = StringBuilder()

        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<String?> { cont ->
                val done = AtomicBoolean(false)
                fun finish(value: String?) {
                    if (done.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(value)
                    }
                }
                cont.invokeOnCancellation {
                    try { conv.cancelProcess() } catch (_: Throwable) {}
                }
                try {
                    conv.sendMessageAsync(
                        contents,
                        object : MessageCallback {
                            override fun onMessage(message: Message) {
                                val chunk = message.contents.contents
                                    .filterIsInstance<Content.Text>()
                                    .joinToString("") { it.text }
                                if (chunk.isEmpty()) return
                                synchronized(buffer) {
                                    buffer.append(chunk)
                                    val snap = buffer.toString()
                                    if (snap.length >= maxChars || detectEarlyLoopInStreamingText(snap)) {
                                        if (abortedEarlyLoop.compareAndSet(false, true)) {
                                            try { conv.cancelProcess() } catch (_: Throwable) {}
                                        }
                                    }
                                }
                            }

                            override fun onDone() {
                                val text = synchronized(buffer) { buffer.toString() }
                                finish(if (abortedEarlyLoop.get() && detectEarlyLoopInStreamingText(text)) "" else text)
                            }

                            override fun onError(throwable: Throwable) {
                                val text = synchronized(buffer) { buffer.toString() }
                                if (abortedEarlyLoop.get()) {
                                    // Cancellation triggered intentionally by our loop/char-cap guard
                                    finish(if (detectEarlyLoopInStreamingText(text)) "" else text)
                                } else {
                                    Log.w(TAG, "${modelType.displayName} streaming error: ${throwable.message}")
                                    finish(null)
                                }
                            }
                        },
                        emptyMap(),
                        repConfig
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "${modelType.displayName} sendMessageAsync threw: ${t.message}")
                    finish(null)
                }
            }
        }

        if (result == null) {
            // Hard timeout or native callback error: cancel native decode immediately!
            try { conv.cancelProcess() } catch (_: Throwable) {}
            recordVlmTimeoutOrError("Timed out after ${timeoutMs / 1000}s or native error")
            return null
        }

        recordVlmSuccess()
        return result
    }

    suspend fun generate(prompt: String): String = withContext(Dispatchers.Default) {
        if (vlmCircuitBroken) return@withContext ""
        inferenceMutex.withLock {
            val rtEngine = liteRtEngine ?: return@withLock ""
            try {
                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(SYSTEM_OCR_INSTRUCTION),
                    samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.0),
                    maxOutputToken = 512,
                    thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                )
                rtEngine.createConversation(convConfig).use { conv ->
                    runConversationWithTimeout(
                        conv = conv,
                        contents = Contents.of(Content.Text(prompt)),
                        timeoutMs = TEXT_INFERENCE_TIMEOUT_MS,
                        maxChars = 2048
                    ).orEmpty()
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "LiteRT-LM text generation failed safely: ${e.message}")
                ""
            }
        }
    } // Close generate

    /**
     * Executes genuine multimodal Vision-to-Text OCR on a blue-ink-conditioned, slant-deskewed crop
     * using the active compact (<2 GB) Google LiteRT-LM Vision model (`Qwen2-VL 2B`, `Qwen3.5 0.8B VL`,
     * `InternVL3.5 1B/2B`, or `Apple FastVLM 0.5B`).
     */
    suspend fun transcribeImageCrop( // Multimodal <2 GB LiteRT-LM Vision crop OCR
        cropBitmap: Bitmap,
        ocrHint: String? = null,
        detectedLang: DetectedLanguage = DetectedLanguage.HINDI,
        expectedLineCount: Int = 1,
        lineAngleDegrees: Float = 0f,
        previousPageContext: String = ""
    ): String? = withContext(Dispatchers.Default) {
        val rtEngine = liteRtEngine
        if (rtEngine == null || !hasVisionCapability || vlmCircuitBroken || cropBitmap.isRecycled) return@withContext null

        val preparedCrop = try {
            MlKitImageConditioner.prepareCropForVlm(cropBitmap, lineAngleDegrees, imageProcessor)
        } catch (_: Exception) {
            cropBitmap
        }

        val pngBytes = try {
            ByteArrayOutputStream(32_768).use { bos ->
                preparedCrop.compress(Bitmap.CompressFormat.PNG, 100, bos)
                bos.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to PNG-encode crop for ${modelType.displayName}: ${e.message}")
            return@withContext null
        } finally {
            if (preparedCrop !== cropBitmap && !preparedCrop.isRecycled) {
                preparedCrop.recycle()
            }
        }

        val langLabel = when (detectedLang) {
            DetectedLanguage.MARATHI -> "Marathi (Devanagari script)"
            DetectedLanguage.HINDI -> "Hindi (Devanagari script)"
            DetectedLanguage.ENGLISH -> "English and/or Hindi (Devanagari)"
            else -> "Devanagari (Hindi/Marathi) and any English/numerals shown"
        }

        val prompt = buildString {
            append("Transcribe all printed and handwritten text in this cropped document image verbatim in ")
            append(langLabel)
            append(". ")
            if (expectedLineCount >= 1) {
                append("This crop contains approximately $expectedLineCount text line(s); preserve line breaks accurately (one line per newline). ")
            }
            append("Keep exact Devanagari matras, half-letters, numbers, and punctuation. ")
            append("Do NOT translate, explain, or add extra words. Output ONLY the exact transcribed text.")
            // Only attach previousPageContext when an OCR draft already anchors the crop — avoids 0.5B–1B VLMs echoing prior-page footers onto blurry cursive strips!
            if (previousPageContext.isNotBlank() && !ocrHint.isNullOrBlank()) {
                append("\nRead-only previous page context (for consistent party names/table headers; do NOT re-transcribe):\n")
                append(previousPageContext.take(240))
            }
            if (!ocrHint.isNullOrBlank()) {
                append("\nRough OCR draft (trust the image pixels wherever the draft is wrong):\n")
                append(ocrHint)
            }
        }

        val maxOutTokens = (expectedLineCount * 48).coerceIn(64, 256)
        val timeoutMs = if (IS_EMULATOR) CROP_INFERENCE_TIMEOUT_EMULATOR_MS else CROP_INFERENCE_TIMEOUT_MS

        inferenceMutex.withLock {
            if (vlmCircuitBroken) return@withLock null
            try {
                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(SYSTEM_OCR_INSTRUCTION),
                    samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.0),
                    maxOutputToken = maxOutTokens,
                    thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                )
                val rawReply = rtEngine.createConversation(convConfig).use { conv ->
                    val multimodalContents = Contents.of(
                        Content.ImageBytes(pngBytes),
                        Content.Text(prompt)
                    )
                    runConversationWithTimeout(
                        conv = conv,
                        contents = multimodalContents,
                        timeoutMs = timeoutMs,
                        maxChars = (maxOutTokens * 6).coerceAtLeast(256)
                    )
                } ?: return@withLock null
                val validated = CropEscalationPlanner.sanitizeAndValidateVlmOutput(rawReply, expectedLineCount)
                if (validated == null && rawReply.isNotBlank()) {
                    Log.i(TAG, "${modelType.displayName} rawReply rejected by sanitizer (len=${rawReply.length}): '${rawReply.replace("\n", " / ").take(240)}'")
                }
                validated
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                recordVlmTimeoutOrError(e.message ?: e.javaClass.simpleName)
                null
            }
        }
    } // Close transcribeImageCrop

    /**
     * **Upgrade #1 (AI Mode)**: Ultra-concise 32-token zoomed numeric/date/citation verification
     * query sent to the compact `<2 GB` LiteRT-LM VLM on a `96 px+` zoomed word crop.
     */
    suspend fun verifyZoomedNumericCrop( // 32-token VLM numeric/date/citation zoom verification
        zoomCropBitmap: Bitmap,
        suspectToken: String
    ): String? = withContext(Dispatchers.Default) {
        val rtEngine = liteRtEngine
        if (rtEngine == null || !hasVisionCapability || vlmCircuitBroken || zoomCropBitmap.isRecycled) return@withContext null

        val pngBytes = try {
            ByteArrayOutputStream(16_384).use { bos ->
                zoomCropBitmap.compress(Bitmap.CompressFormat.PNG, 100, bos)
                bos.toByteArray()
            }
        } catch (_: Exception) {
            return@withContext null
        }

        val prompt = "Read ONLY the exact digits, date, amount, or case number shown in this zoomed document crop. " +
            "Initial OCR guessed: \"$suspectToken\". " +
            "Output ONLY the exact characters visible in the crop (no explanation, no quotes, no markdown)."

        val timeoutMs = if (IS_EMULATOR) NUMERIC_INFERENCE_TIMEOUT_EMULATOR_MS else NUMERIC_INFERENCE_TIMEOUT_MS

        inferenceMutex.withLock {
            if (vlmCircuitBroken) return@withLock null
            try {
                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(SYSTEM_OCR_INSTRUCTION),
                    samplerConfig = SamplerConfig(topK = 10, topP = 0.9, temperature = 0.0),
                    maxOutputToken = 32,
                    thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                )
                val rawReply = rtEngine.createConversation(convConfig).use { conv ->
                    val multimodalContents = Contents.of(
                        Content.ImageBytes(pngBytes),
                        Content.Text(prompt)
                    )
                    runConversationWithTimeout(
                        conv = conv,
                        contents = multimodalContents,
                        timeoutMs = timeoutMs,
                        maxChars = 128
                    )
                } ?: return@withLock null
                val cleaned = CropEscalationPlanner.sanitizeAndValidateVlmOutput(rawReply, expectedLineCount = 1)
                    ?: return@withLock null
                com.example.scanocr.ocr.NumericCitationVerifier.extractBestNumericToken(suspectToken, cleaned)
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                recordVlmTimeoutOrError("numeric '$suspectToken': ${e.message}")
                null
            }
        }
    } // Close verifyZoomedNumericCrop

    fun sanitizeAiOutput(rawResponse: String?): String = Companion.sanitizeAiOutput(rawResponse)
    fun isAiOcrCompatibleScript(detectedLang: String?): Boolean = Companion.isAiOcrCompatibleScript(detectedLang)
    fun isNonCompatibleScript(detectedLang: String?): Boolean = Companion.isNonCompatibleScript(detectedLang)

    /**
     * Structure-Preserving On-Device Hybrid OCR Pipeline (Zero PaddleOCR, Zero Cloud):
     * 1. Keeps Google ML Kit's native [OcrBlockData] blocks, alignment, headings, and calibrated sizes intact.
     * 2. Uses [pageLayout] (when provided) to skip map/figure interiors & respect table column cuts.
     * 3. Escalates weak/handwritten strips to `<2 GB` LiteRT-LM Vision with blue-ink + slant-deskewed crops,
     *    applying **quality-gated, non-destructive** in-place patching (never blanking trailing lines!).
     * 4. Detects **Missed Handwritten Ink Zones** where ML Kit produced zero boxes and recovers them via VLM!
     */
    suspend fun processTwoStageHybridOcr(
        bitmap: Bitmap,
        mlKitResult: OcrResult,
        detectedLang: DetectedLanguage = DetectedLanguage.UNKNOWN,
        pageIndex: Int = 1,
        pageLayout: PageLayoutModel? = null,
        previousPageContext: String = ""
    ): OcrResult = withContext(Dispatchers.Default) {
        val startMs = System.currentTimeMillis()
        val imgW = bitmap.width.coerceAtLeast(1)
        val imgH = bitmap.height.coerceAtLeast(1)

        val srcW = if (mlKitResult.imageWidth > 0) mlKitResult.imageWidth else imgW
        val srcH = if (mlKitResult.imageHeight > 0) mlKitResult.imageHeight else imgH
        val scaleX = imgW.toFloat() / srcW.toFloat()
        val scaleY = imgH.toFloat() / srcH.toFloat()

        val candidates = ArrayList<OcrLineCandidate>()
        val candidateAngles = ArrayList<Float>()
        for ((bIdx, block) in mlKitResult.blocks.withIndex()) {
            for ((lIdx, line) in block.lines.withIndex()) {
                val rect = line.boxBounds ?: block.boxBounds ?: continue
                val bounds = BoxBounds(
                    left = (rect.left * scaleX).roundToInt().coerceIn(0, imgW - 1),
                    top = (rect.top * scaleY).roundToInt().coerceIn(0, imgH - 1),
                    right = (rect.right * scaleX).roundToInt().coerceIn(1, imgW),
                    bottom = (rect.bottom * scaleY).roundToInt().coerceIn(1, imgH)
                )
                candidates.add(
                    OcrLineCandidate(
                        text = line.text.trim(),
                        confidence = line.confidence,
                        bounds = bounds,
                        engineSource = line.engineSource,
                        isHeading = line.isTitleOrHeading || block.isHeading,
                        blockIndex = bIdx,
                        lineIndex = lIdx
                    )
                )
                candidateAngles.add(line.angle)
            }
        }

        val baseTrace = mlKitResult.trace ?: OcrPipelineTrace(
            mlKitLineCount = candidates.size,
            meanConfidence = if (candidates.isNotEmpty()) candidates.map { it.confidence }.average().toFloat() else 0f
        )

        val figureBounds = pageLayout?.figureBoxes?.map { it.toBoxBounds() }.orEmpty()
        val tableBounds = pageLayout?.tableBoxes?.map { it.toBoxBounds() }.orEmpty()
        val ruledGrids = pageLayout?.ruledGrids.orEmpty()

        val mutableCandidates = candidates.toMutableList()
        var regionsAttempted = 0
        var regionsAccepted = 0
        val recoveredMissedBlocks = mutableListOf<OcrBlockData>()
        val pageVlmBudgetMs = if (IS_EMULATOR) MAX_VLM_BUDGET_PER_PAGE_EMULATOR_MS else MAX_VLM_BUDGET_PER_PAGE_MS
        val vlmStageStartMs = System.currentTimeMillis()
        fun hasVlmPageBudget(): Boolean =
            isVisionReady && !vlmCircuitBroken && (System.currentTimeMillis() - vlmStageStartMs) < pageVlmBudgetMs

        if (hasVlmPageBudget() && isAiOcrCompatibleScript(detectedLang.displayName)) {
            // Stage 2A: Layout-aware low-confidence strip escalation (skips figures, respects table columns!)
            val strips = CropEscalationPlanner.planStrips(
                lines = mutableCandidates,
                pageWidth = imgW,
                pageHeight = imgH,
                maxStripsPerPage = MAX_STRIPS_PER_PAGE,
                figureBoxes = figureBounds,
                tableBoxes = tableBounds,
                ruledGrids = ruledGrids,
                lineAngles = candidateAngles
            )
            Log.i(TAG, "Stage 2 (${modelType.displayName} Vision): planned ${strips.size} layout-safe strip(s) from ${mutableCandidates.size} ML Kit lines (pageBudget=${pageVlmBudgetMs / 1000}s)")
            for ((stripIdx, strip) in strips.withIndex()) {
                if (!hasVlmPageBudget()) {
                    Log.i(TAG, "Stage 2 page $pageIndex VLM budget/guard reached after $stripIdx/${strips.size} strips (${System.currentTimeMillis() - vlmStageStartMs}ms); keeping ML Kit for remainder")
                    break
                }
                val b = strip.cropBounds
                if (b.width < 16 || b.height < 12) continue
                val cropBmp = try {
                    Bitmap.createBitmap(bitmap, b.left, b.top, b.width, b.height)
                } catch (_: Exception) {
                    null
                } ?: continue

                regionsAttempted++
                val t0 = System.currentTimeMillis()
                val vlmText = try {
                    transcribeImageCrop(
                        cropBitmap = cropBmp,
                        ocrHint = strip.draftHint,
                        detectedLang = detectedLang,
                        expectedLineCount = strip.lineIndices.size,
                        lineAngleDegrees = strip.averageLineAngle,
                        previousPageContext = previousPageContext
                    )
                } finally {
                    if (!cropBmp.isRecycled) cropBmp.recycle()
                }
                val elapsedMs = System.currentTimeMillis() - t0

                val vlmLines = vlmText?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                val upgradedInStrip = if (vlmLines.isNotEmpty()) {
                    applyValidatedVlmLinesToStrip(mutableCandidates, strip.lineIndices, vlmLines)
                } else 0
                if (upgradedInStrip > 0) regionsAccepted++

                Log.i(
                    TAG,
                    "Stage 2 strip ${stripIdx + 1}/${strips.size}: lines=${strip.lineIndices.size}, " +
                        "crop=${b.width}x${b.height}, meanConf=${String.format(Locale.US, "%.2f", strip.meanConfidence)}, " +
                        "upgraded=$upgradedInStrip, ms=$elapsedMs"
                )
            }

            // Stage 2B: Missed Handwritten Ink Zone Recovery (recovers cursive handwriting ML Kit failed to box!)
            val missedZones = if (hasVlmPageBudget()) {
                MlKitImageConditioner.detectMissedInkZones(
                    pageBitmap = bitmap,
                    existingLineBoxes = mutableCandidates.map { it.bounds },
                    tableBoxes = tableBounds,
                    figureBoxes = figureBounds,
                    maxZones = MAX_MISSED_ZONES_PER_PAGE
                )
            } else {
                emptyList()
            }
            for (zone in missedZones) {
                if (!hasVlmPageBudget()) break
                if (zone.width < 48 || zone.height < 18) continue
                val zoneBmp = try {
                    Bitmap.createBitmap(bitmap, zone.left, zone.top, zone.width, zone.height)
                } catch (_: Exception) {
                    null
                } ?: continue
                regionsAttempted++
                val estLines = max(1, (zone.height / 48).coerceIn(1, 4))
                val vlmText = try {
                    transcribeImageCrop(
                        cropBitmap = zoneBmp,
                        ocrHint = null,
                        detectedLang = detectedLang,
                        expectedLineCount = estLines
                    )
                } finally {
                    if (!zoneBmp.isRecycled) zoneBmp.recycle()
                }
                val cleanLines = vlmText?.lines()?.map { IndicOrthographicCorrector.correctText(it.trim(), 0.90f) }
                    ?.filter { it.length >= 2 }.orEmpty()
                if (cleanLines.isNotEmpty()) {
                    regionsAccepted++
                    val lineH = max(16, zone.height / cleanLines.size)
                    val ocrLines = cleanLines.mapIndexed { idx, txt ->
                        val lt = zone.top + idx * lineH
                        val lb = minOf(zone.bottom, lt + lineH)
                        OcrLineData(
                            text = txt,
                            boundingBox = Rect(zone.left, lt, zone.right, lb),
                            isTitleOrHeading = false,
                            endsWithPunctuation = txt.endsWith(".") || txt.endsWith("।") || txt.endsWith("॥"),
                            confidence = 0.89f,
                            engineSource = OcrEngineSource.VLM_VISION,
                            isOrthographicallyPolished = true
                        )
                    }
                    recoveredMissedBlocks.add(
                        OcrBlockData(
                            lines = ocrLines,
                            boundingBox = zone.toRect(),
                            alignment = TextAlignmentType.LEFT,
                            isHeading = false,
                            fontSizePt = 11,
                            relativeTopPercent = zone.top.toFloat() / imgH.toFloat(),
                            relativeLeftPercent = zone.left.toFloat() / imgW.toFloat(),
                            relativeWidthPercent = zone.width.toFloat() / imgW.toFloat()
                        )
                    )
                }
            }
        }

        val patchedBase = if (regionsAccepted > 0) {
            patchEscalatedLinesInPlace(mlKitResult.blocks, mutableCandidates)
        } else {
            mlKitResult.blocks
        }
        var finalBlocks = if (recoveredMissedBlocks.isNotEmpty()) {
            (patchedBase + recoveredMissedBlocks).sortedWith(
                compareBy<OcrBlockData> { it.boxBounds?.top ?: 0 }.thenBy { it.boxBounds?.left ?: 0 }
            )
        } else {
            patchedBase
        }

        // Stage 2C: Upgrade #1 — Zoomed Numeric, Date & Citation Self-Verification via <2 GB VLM
        var numericPatchedCount = 0
        if (hasVlmPageBudget() && isAiOcrCompatibleScript(detectedLang.displayName)) {
            val suspects = com.example.scanocr.ocr.NumericCitationVerifier.findSuspectNumericWords(
                blocks = finalBlocks,
                confThreshold = com.example.scanocr.ocr.NumericCitationVerifier.VLM_WORD_CONF_THRESHOLD,
                maxSuspects = MAX_NUMERIC_SUSPECTS_PER_PAGE
            )
            if (suspects.isNotEmpty()) {
                val replacements = LinkedHashMap<com.example.scanocr.ocr.SuspectNumericWord, Pair<String, Float>>()
                for (suspect in suspects) {
                    if (!hasVlmPageBudget()) break
                    val cropBounds = com.example.scanocr.ocr.NumericCitationVerifier.computePaddedZoomCropBounds(suspect.bounds, imgW, imgH)
                    val zoomBmp = MlKitImageConditioner.prepareZoomedWordCrop(bitmap, cropBounds, minTargetHeightPx = 96, maxWidthPx = 640)
                        ?: continue
                    regionsAttempted++
                    val verified = try {
                        verifyZoomedNumericCrop(zoomBmp, suspect.text)
                    } finally {
                        if (!zoomBmp.isRecycled) zoomBmp.recycle()
                    }
                    if (verified != null && verified != suspect.text) {
                        replacements[suspect] = Pair(verified, 0.93f)
                        regionsAccepted++
                    }
                }
                if (replacements.isNotEmpty()) {
                    val (updated, cnt) = com.example.scanocr.ocr.NumericCitationVerifier.patchVerifiedNumericWordsInBlocks(finalBlocks, replacements)
                    finalBlocks = updated
                    numericPatchedCount = cnt
                }
            }
        }

        val fullText = if (regionsAccepted > 0 || recoveredMissedBlocks.isNotEmpty() || numericPatchedCount > 0) {
            finalBlocks
                .map { block -> block.lines.joinToString("\n") { it.text } }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
                .ifBlank { mlKitResult.fullText ?: "" }
        } else {
            mlKitResult.fullText ?: ""
        }

        val finalMeanConf = if (mutableCandidates.isNotEmpty()) {
            mutableCandidates.map { it.confidence }.average().toFloat()
        } else {
            baseTrace.meanConfidence
        }
        val finalTrace = baseTrace.copy(
            vlmRegionsAttempted = regionsAttempted,
            vlmRegionsAccepted = regionsAccepted,
            meanConfidence = finalMeanConf
        )
        val elapsed = System.currentTimeMillis() - startMs
        Log.i(
            TAG,
            "Page $pageIndex Hybrid OCR (${elapsed}ms): MLKit=${finalTrace.mlKitLineCount}, " +
                "VlmStrips(${modelType.displayName})=${finalTrace.vlmRegionsAccepted}/${finalTrace.vlmRegionsAttempted}, " +
                "missedRecovered=${recoveredMissedBlocks.size}, meanConf=${String.format(Locale.US, "%.2f", finalTrace.meanConfidence)}"
        )

        OcrResult(
            fullText = fullText.ifBlank { null },
            blocks = finalBlocks,
            imageWidth = srcW,
            imageHeight = srcH,
            trace = finalTrace
        )
    } // Close processTwoStageHybridOcr

    fun buildFormatAccurateBlocks(
        fusedText: String,
        sourceBlocks: List<OcrBlockData>,
        imageWidth: Int,
        imageHeight: Int
    ): List<OcrBlockData> {
        return buildFormatAccurateBlocksFromFusedText(fusedText, sourceBlocks, imageWidth, imageHeight)
    }

    suspend fun processPdfMlKitOutputToFormatAccurate(
        mlKitResult: OcrResult,
        pageIndex: Int,
        pageWidth: Int,
        pageHeight: Int
    ): OcrResult = withContext(Dispatchers.Default) {
        val rawText = mlKitResult.fullText ?: return@withContext mlKitResult
        val prompt = "Clean up obvious OCR spacing and Devanagari spelling errors in this scanned page " +
            "without changing meaning or translating. Output ONLY the corrected text:\n$rawText"

        val reconstructedText = try {
            val response = generate(prompt).trim()
            val cleaned = sanitizeAiOutput(response)
            if (cleaned.isNotBlank()) cleaned else rawText
        } catch (e: Exception) {
            e.printStackTrace()
            rawText
        }

        val structuredBlocks = if (reconstructedText == rawText && mlKitResult.blocks.isNotEmpty()) {
            mlKitResult.blocks
        } else {
            buildFormatAccurateBlocksFromFusedText(reconstructedText, mlKitResult.blocks, pageWidth, pageHeight)
        }
        OcrResult(fullText = reconstructedText, blocks = structuredBlocks, imageWidth = pageWidth, imageHeight = pageHeight)
    } // Close processPdfMlKitOutputToFormatAccurate

    suspend fun extractAndRefineText(rawCandidate: String, detectedLang: String?): String {
        if (!isAiOcrCompatibleScript(detectedLang)) return rawCandidate
        val prompt = "Fix obvious OCR character and matra errors in this Devanagari/English scanned text. " +
            "Do NOT translate or add commentary. Output ONLY the corrected text:\n$rawCandidate"
        return try {
            val response = generate(prompt).trim()
            val cleaned = sanitizeAiOutput(response)
            val candidateOutput = if (cleaned.isNotBlank()) cleaned else rawCandidate
            IndicOrthographicCorrector.correctText(candidateOutput)
        } catch (e: Exception) {
            e.printStackTrace()
            rawCandidate
        }
    } // Close extractAndRefineText

    private fun buildFormatAccurateBlocksFromFusedText(
        fusedText: String,
        sourceBlocks: List<OcrBlockData>,
        imageWidth: Int,
        imageHeight: Int
    ): List<OcrBlockData> {
        val paragraphs = fusedText.split("\n\n").filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return sourceBlocks

        val safeW = imageWidth.coerceAtLeast(1)
        val safeH = imageHeight.coerceAtLeast(1)
        val resultBlocks = mutableListOf<OcrBlockData>()

        for ((pIdx, paragraph) in paragraphs.withIndex()) {
            val matchingSourceBlock = sourceBlocks.getOrNull(pIdx)
            val rawLines = paragraph.lines().filter { it.isNotBlank() }
            val ocrLines = mutableListOf<OcrLineData>()

            val blockTop = matchingSourceBlock?.boxBounds?.top ?: ((pIdx.toFloat() / paragraphs.size.coerceAtLeast(1)) * safeH).toInt()
            val blockBottom = matchingSourceBlock?.boxBounds?.bottom ?: (blockTop + (rawLines.size * 28)).coerceAtMost(safeH)
            val blockLeft = matchingSourceBlock?.boxBounds?.left ?: (safeW * 0.05f).toInt()
            val blockRight = matchingSourceBlock?.boxBounds?.right ?: (safeW * 0.95f).toInt()
            val lineHeight = ((blockBottom - blockTop) / rawLines.size.coerceAtLeast(1)).coerceAtLeast(12)

            for ((lIdx, lineStr) in rawLines.withIndex()) {
                val lTop = blockTop + (lIdx * lineHeight)
                val lBottom = (lTop + lineHeight).coerceAtMost(safeH)
                val isHeading = lineStr.length < 50 && (pIdx == 0 || lineStr.all { it.isUpperCase() || !it.isLetter() })
                ocrLines.add(
                    OcrLineData(
                        text = lineStr,
                        boundingBox = Rect(blockLeft, lTop, blockRight, lBottom),
                        isTitleOrHeading = isHeading,
                        endsWithPunctuation = lineStr.endsWith(".") || lineStr.endsWith("?") || lineStr.endsWith("!") || lineStr.endsWith("।"),
                        isOrthographicallyPolished = true
                    )
                )
            }

            val isBlockHeading = ocrLines.any { it.isTitleOrHeading }
            val fontSize = if (isBlockHeading) 14 else 11
            val alignment = matchingSourceBlock?.alignment ?: TextAlignmentType.LEFT

            resultBlocks.add(
                OcrBlockData(
                    lines = ocrLines,
                    boundingBox = Rect(blockLeft, blockTop, blockRight, blockBottom),
                    alignment = alignment,
                    isHeading = isBlockHeading,
                    fontSizePt = fontSize,
                    relativeTopPercent = blockTop.toFloat() / safeH,
                    relativeLeftPercent = blockLeft.toFloat() / safeW,
                    relativeWidthPercent = (blockRight - blockLeft).toFloat() / safeW
                )
            )
        }
        return resultBlocks
    } // Close buildFormatAccurateBlocksFromFusedText

    /**
     * Measures true LiteRT-LM prefill & decode throughput (`tok/s`), Time-To-First-Token (TTFT),
     * and wall-clock latency via `ExperimentalFlags.enableBenchmark` + `Conversation.getBenchmarkInfo()`
     * for side-by-side GPU vs CPU comparisons against llama.cpp Vulkan and Alibaba MNN.
     */
    @OptIn(ExperimentalApi::class)
    suspend fun runThroughputBenchmark(
        prompt: String,
        cropBitmap: Bitmap? = null,
        maxOutputTokens: Int = 64,
        timeoutMs: Long = 60_000L
    ): AiThroughputBenchmarkResult = withContext(Dispatchers.Default) {
        val rtEngine = liteRtEngine ?: return@withContext AiThroughputBenchmarkResult(
            runtimeName = "LiteRT-LM 0.19.1",
            backendLabel = activeBackend,
            modelDisplayName = modelType.displayName,
            isMultimodal = cropBitmap != null,
            initTimeSec = initDurationMs / 1000.0,
            ttftSec = 0.0,
            prefillTokens = 0,
            decodeTokens = 0,
            prefillTokPerSec = 0.0,
            decodeTokPerSec = 0.0,
            wallTimeMs = 0L,
            outputPreview = "",
            error = "Engine not initialized: $activeBackend"
        )

        val pngBytes = cropBitmap?.let { bmp ->
            ByteArrayOutputStream(32_768).use { bos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
                bos.toByteArray()
            }
        }
        val contents = if (pngBytes != null) {
            Contents.of(Content.ImageBytes(pngBytes), Content.Text(prompt))
        } else {
            Contents.of(Content.Text(prompt))
        }

        inferenceMutex.withLock {
            val prevBench = try { ExperimentalFlags.enableBenchmark } catch (_: Throwable) { false }
            val wallStart = System.currentTimeMillis()
            try {
                try { ExperimentalFlags.enableBenchmark = true } catch (_: Throwable) {}
                val convConfig = ConversationConfig(
                    systemInstruction = Contents.of(SYSTEM_OCR_INSTRUCTION),
                    samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.0),
                    maxOutputToken = maxOutputTokens,
                    thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                )
                rtEngine.createConversation(convConfig).use { conv ->
                    val raw = runConversationWithTimeout(
                        conv = conv,
                        contents = contents,
                        timeoutMs = timeoutMs,
                        maxChars = (maxOutputTokens * 8).coerceAtLeast(256)
                    )
                    val wallMs = System.currentTimeMillis() - wallStart
                    val bench = try { conv.getBenchmarkInfo() } catch (_: Throwable) { null }
                    if (raw == null) {
                        return@withLock AiThroughputBenchmarkResult(
                            runtimeName = "LiteRT-LM 0.19.1",
                            backendLabel = activeBackend,
                            modelDisplayName = modelType.displayName,
                            isMultimodal = pngBytes != null,
                            initTimeSec = bench?.initTimeInSecond ?: (initDurationMs / 1000.0),
                            ttftSec = bench?.timeToFirstTokenInSecond ?: 0.0,
                            prefillTokens = bench?.lastPrefillTokenCount ?: 0,
                            decodeTokens = bench?.lastDecodeTokenCount ?: 0,
                            prefillTokPerSec = bench?.lastPrefillTokensPerSecond ?: 0.0,
                            decodeTokPerSec = bench?.lastDecodeTokensPerSecond ?: 0.0,
                            wallTimeMs = wallMs,
                            outputPreview = "",
                            error = "Timed out after ${timeoutMs / 1000}s or native error"
                        )
                    }
                    AiThroughputBenchmarkResult(
                        runtimeName = "LiteRT-LM 0.19.1",
                        backendLabel = activeBackend,
                        modelDisplayName = modelType.displayName,
                        isMultimodal = pngBytes != null,
                        initTimeSec = bench?.initTimeInSecond ?: (initDurationMs / 1000.0),
                        ttftSec = bench?.timeToFirstTokenInSecond ?: 0.0,
                        prefillTokens = bench?.lastPrefillTokenCount ?: 0,
                        decodeTokens = bench?.lastDecodeTokenCount ?: 0,
                        prefillTokPerSec = bench?.lastPrefillTokensPerSecond ?: 0.0,
                        decodeTokPerSec = bench?.lastDecodeTokensPerSecond ?: 0.0,
                        wallTimeMs = wallMs,
                        outputPreview = raw.trim().replace("\n", " / ").take(120)
                    )
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                AiThroughputBenchmarkResult(
                    runtimeName = "LiteRT-LM 0.19.1",
                    backendLabel = activeBackend,
                    modelDisplayName = modelType.displayName,
                    isMultimodal = pngBytes != null,
                    initTimeSec = initDurationMs / 1000.0,
                    ttftSec = 0.0,
                    prefillTokens = 0,
                    decodeTokens = 0,
                    prefillTokPerSec = 0.0,
                    decodeTokPerSec = 0.0,
                    wallTimeMs = System.currentTimeMillis() - wallStart,
                    outputPreview = "",
                    error = t.message ?: t.javaClass.simpleName
                )
            } finally {
                try { ExperimentalFlags.enableBenchmark = prevBench } catch (_: Throwable) {}
            }
        }
    } // Close runThroughputBenchmark

    override fun close() { // Release LiteRT-LM native memory deterministically
        hasVisionCapability = false
        try {
            liteRtEngine?.close()
            liteRtEngine = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
    } // Close close()
} // Close AiInferenceService class
