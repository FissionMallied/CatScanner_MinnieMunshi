@file:Suppress("DEPRECATION") // Suppress MediaPipe Tasks GenAI LlmInference deprecation notice for legacy .task fallback

package com.example.scanocr.ai // Declare on-device AI inference engine package

import android.app.ActivityManager // Inspect device RAM before allocating LiteRT-LM weights
import android.content.Context // Android Context for initializing LiteRT-LM and MediaPipe runtime sessions
import android.graphics.Bitmap // Android Bitmap for cropping low-confidence regions for VLM Vision
import android.graphics.Rect // Pixel-space bounding boxes of OCR blocks and lines
import android.os.Build // Android Build properties to detect emulator vs physical GPU/NPU hardware
import android.util.Log // Diagnostic logging for on-device multimodal OCR pipeline
import com.example.scanocr.DetectedLanguage // Detected document language/script
import com.example.scanocr.ImageProcessor // Local illumination flattening and framing for VLM crops
import com.example.scanocr.OcrResult // Structured OCR output with spatial layout blocks and pipeline trace
import com.example.scanocr.conversion.IndicOrthographicCorrector // Confidence-gated Devanagari orthographic corrector
import com.example.scanocr.data.OcrBlockData // Spatial paragraph block layout model
import com.example.scanocr.data.OcrLineData // Line-level text, bounding box, confidence, and provenance model
import com.example.scanocr.data.TextAlignmentType // Paragraph horizontal alignment enum
import com.example.scanocr.ocr.BoxBounds // Platform-independent bounding box geometry
import com.example.scanocr.ocr.CropEscalationPlanner // Low-confidence strip grouping & VLM output validator
import com.example.scanocr.ocr.OcrEngineSource // Canonical engine provenance constants
import com.example.scanocr.ocr.OcrLineCandidate // Line descriptor mapped to parent ML Kit block & line indices
import com.example.scanocr.ocr.OcrPipelineTrace // Per-page pipeline trace counters
import com.google.ai.edge.litertlm.Backend // LiteRT-LM hardware backend selector (GPU / CPU)
import com.google.ai.edge.litertlm.Content // LiteRT-LM multimodal content primitives (ImageBytes / Text)
import com.google.ai.edge.litertlm.Contents // LiteRT-LM multimodal message content list
import com.google.ai.edge.litertlm.ConversationConfig // LiteRT-LM conversation configuration
import com.google.ai.edge.litertlm.Engine // LiteRT-LM on-device multimodal engine
import com.google.ai.edge.litertlm.EngineConfig // LiteRT-LM engine configuration
import com.google.ai.edge.litertlm.SamplerConfig // LiteRT-LM deterministic decoding sampler configuration
import com.google.ai.edge.litertlm.ThinkingConfig // LiteRT-LM thinking toggle for models that expose thinking channels
import com.google.mediapipe.tasks.genai.llminference.LlmInference // Legacy MediaPipe GenAI runtime for <2 GB .task bundles
import kotlinx.coroutines.Dispatchers // Coroutine Dispatchers for background compute offloading
import kotlinx.coroutines.sync.Mutex // Coroutine Mutex to serialize concurrent native inference calls
import kotlinx.coroutines.sync.withLock // Exception-safe mutex acquisition
import kotlinx.coroutines.withContext // Offload generation off the main UI thread
import java.io.ByteArrayOutputStream // In-memory PNG encoder for LiteRT-LM Content.ImageBytes
import java.io.File // Verified local model bundle file on disk
import java.util.Locale // Locale-invariant string normalization
import kotlin.math.max // Coordinate clamping
import kotlin.math.roundToInt // Coordinate rescaling

/**
 * AiInferenceService coordinates 100% on-device multimodal inference with compact (<2 GB)
 * Vision-Language Models (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B) via Google
 * LiteRT-LM (`.litertlm`) with legacy MediaPipe GenAI (`.task`) support.
 *
 * Structure-Preserving On-Device Hybrid OCR Architecture (Zero Cloud, Zero PaddleOCR):
 * - Stage 1: Google ML Kit (Devanagari + Latin) preserving native spatial paragraph blocks,
 *   alignment, justification, and real per-line confidence scores.
 * - Stage 2: Compact (<2 GB) LiteRT-LM Vision escalation ONLY on low-confidence / malformed /
 *   handwritten line strips (grouped 1..5 lines per strip), patched IN-PLACE inside ML Kit's
 *   original paragraph blocks so Word document formatting stays completely intact.
 * - Stage 3: Confidence-gated IndicOrthographicCorrector + expanded Hindi/Marathi lexicon polish.
 */
class AiInferenceService( // AutoCloseable multimodal inference wrapper around local <2 GB VLM weights
    private val context: Context, // Application context for cache directory and LiteRT-LM delegates
    private val modelFile: File, // Validated local .litertlm or .task weights file on disk
    val modelType: AiModelType = AiModelType.QWEN2_VL_2B // Active compact (<2 GB) VLM configuration
) : AutoCloseable { // Implement AutoCloseable for deterministic native memory cleanup

    companion object { // Process-wide hardware flags, prompt constants, and pure sanitization helpers
        private const val TAG = "ScanOCR_Pipeline"

        private const val SYSTEM_OCR_INSTRUCTION =
            "You are a precise optical character recognition (OCR) engine for scanned Indian documents " +
                "written in Devanagari (Hindi, Marathi, Sanskrit) and English. " +
                "Transcribe every printed or handwritten word verbatim in its original script. " +
                "Preserve all Devanagari matras, nuktas, half-consonants (conjuncts), numerals, and punctuation. " +
                "Never translate, summarize, explain, or apologize. Output ONLY the exact transcribed text."

        private val IS_EMULATOR: Boolean by lazy { // Evaluate emulator hardware fingerprint once per app process
            Build.HARDWARE.contains("goldfish") ||
                Build.HARDWARE.contains("ranchu") ||
                Build.MODEL.contains("google_sdk") ||
                Build.MODEL.contains("Emulator") ||
                Build.PRODUCT.contains("sdk") ||
                Build.FINGERPRINT.startsWith("generic")
        }

        /** Checks if a script is compatible with AI OCR (English and Devanagari Hindi, Marathi, Sanskrit). */
        fun isAiOcrCompatibleScript(detectedLang: String?): Boolean {
            if (detectedLang.isNullOrBlank()) return true
            val lower = detectedLang.lowercase(Locale.ROOT)
            val hasDevanagari = detectedLang.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.DEVANAGARI }
            return lower.contains("english") || lower.contains("hindi") || lower.contains("marathi") ||
                lower.contains("sanskrit") || lower.contains("unknown") ||
                lower.contains("en") || lower.contains("hi") || lower.contains("mr") || hasDevanagari
        }

        /** Identifies non-compatible Indic scripts (Gujarati, Bangla, Kannada, Tamil, Telugu). */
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

        /**
         * Sanitizes raw output generated by local AI models:
         * strips `<thought>` blocks, ChatML markers, prompt echoes, markdown fences, and label prefixes.
         */
        fun sanitizeAiOutput(rawResponse: String?): String {
            if (rawResponse.isNullOrBlank()) return ""
            var text = rawResponse.trim()

            // Strip thinking tags (<thought> or Qwen3/InternVL <think>) if any leaked into text output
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

            if (text.startsWith("```")) {
                text = text.substringAfter("\n", text.removePrefix("```")).trim()
            }
            if (text.endsWith("```")) {
                text = text.removeSuffix("```").trim()
            }

            val prefixesToStrip = listOf(
                "Reconciled Format-Accurate Output:",
                "Reconciled Output:",
                "Here is the transcription:",
                "Here is the transcribed text:",
                "Transcribed text:",
                "Transcription:",
                "OCR Output:",
                "Text:",
                "Output:",
                "OCR:"
            )
            for (prefix in prefixesToStrip) {
                if (text.startsWith(prefix, ignoreCase = true)) {
                    text = text.substring(prefix.length).trim()
                }
            }
            return text
        }

        /**
         * Pure-JVM helper that patches VLM-upgraded line candidates IN-PLACE inside ML Kit's
         * original [sourceBlocks] so paragraph boundaries, alignment, justification, headings,
         * and calibrated font sizes stay 100% intact (eliminating text-box fragmentation).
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
                    if (patch == null) {
                        patchedLines.add(origLine)
                    } else if (patch.text.isNotBlank()) {
                        val polished = IndicOrthographicCorrector.correctText(patch.text, patch.confidence)
                        val lastCh = if (polished.isNotEmpty()) polished[polished.length - 1] else '\u0000'
                        val endsPunc = lastCh == '.' || lastCh == '?' || lastCh == '!' ||
                            lastCh == '।' || lastCh == '॥' || lastCh == ':' || lastCh == ';' || lastCh == ','
                        patchedLines.add(
                            origLine.copy(
                                text = polished,
                                endsWithPunctuation = endsPunc,
                                confidence = patch.confidence,
                                engineSource = OcrEngineSource.VLM_VISION
                            )
                        )
                    }
                    // When patch.text is blank (VLM collapsed two fragmented sub-lines into one), drop the surplus empty slot cleanly
                }
                if (patchedLines.isEmpty()) block else block.copy(lines = patchedLines)
            }
        }
    } // Close companion object

    private val imageProcessor = ImageProcessor() // Reusable helper for VLM crop shadow-flattening & padding
    private var liteRtEngine: Engine? = null // Active Google LiteRT-LM multimodal engine (.litertlm)
    private var llmInference: LlmInference? = null // Legacy MediaPipe GenAI session handle (<2 GB .task)
    private var hasVisionCapability: Boolean = false // True when active backend accepts multimodal image crops
    private val inferenceMutex = Mutex() // Serialize native engine access safely across coroutines
    var activeBackend: String = "Initializing" // Human-readable hardware backend status string
        private set

    init {
        initEngine()
    }

    private fun initEngine() { // Inspect binary header once and initialize LiteRT-LM or legacy MediaPipe backend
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

        val isTaskZip = bytesRead >= 4 &&
            header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() && header[3] == 0x04.toByte() &&
            fileLength < 2_147_483_648L

        if (!isLitertLm && !isTaskZip) {
            activeBackend = "Unsupported Format (Requires .litertlm or <2 GB .task)"
            return
        }

        if (isLitertLm) {
            initLiteRtLmEngine()
            return
        }

        initLegacyMediaPipeTaskEngine()
    } // Close initEngine

    private fun resolveLiteRtCacheDir(): String { // Guard against XNNPACK disk-cache ENOSPC SIGABRT on low-storage devices
        val cacheDirFile = context.cacheDir
        val requiredFreeBytes = max(modelFile.length() + 1_073_741_824L, 2_147_483_648L) // Model size + 1 GiB safety margin
        val hasExistingCache = cacheDirFile.listFiles()?.any { file ->
            file.name.startsWith(modelFile.name) && file.name.endsWith(".xnnpack_cache") && file.length() > 100_000_000L
        } == true
        val usableBytes = try {
            cacheDirFile.usableSpace
        } catch (_: Exception) {
            0L
        }
        return if (hasExistingCache || usableBytes >= requiredFreeBytes) {
            cacheDirFile.absolutePath
        } else {
            // Reclaim any partial stale XNNPACK cache files and run in-memory without writing multi-GB cache to disk
            cacheDirFile.listFiles()?.forEach { file ->
                if (file.name.endsWith(".xnnpack_cache")) {
                    file.delete()
                }
            }
            Log.i(
                TAG,
                "LiteRT-LM low free storage (${usableBytes / (1024 * 1024)} MB free < " +
                    "${requiredFreeBytes / (1024 * 1024)} MB required); using cacheDir=\":nocache\""
            )
            ":nocache"
        }
    } // Close resolveLiteRtCacheDir

    private fun checkRamHeadroomForLiteRt(cachePath: String): String? { // Prevent Android lmkd SIGKILL on low-RAM devices
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val noDiskCache = cachePath == ":nocache"
        // Compact (<2 GB) LiteRT-LM VLMs measured on Galaxy S26 / Pixel devices:
        // e.g. Qwen2-VL 2B (1.78 GB) peaks at 0.77 GB GPU / 1.97 GB CPU; InternVL3.5 1B (820 MB) peaks ~1.2 GB.
        val estimatedPeakRss = (modelFile.length() * if (noDiskCache) 1.55 else 1.20).toLong()
        val requiredTotalRam = estimatedPeakRss + 1_932_735_283L // +1.8 GiB Android OS + lmkd reserve
        val requiredAvailRam = estimatedPeakRss + 536_870_912L // +512 MiB live allocation margin
        if (memInfo.totalMem < requiredTotalRam || memInfo.availMem < requiredAvailRam) {
            val totalGb = String.format(Locale.US, "%.1f", memInfo.totalMem / 1_073_741_824.0)
            val availGb = String.format(Locale.US, "%.1f", memInfo.availMem / 1_073_741_824.0)
            val neededGb = String.format(Locale.US, "%.1f", requiredTotalRam / 1_073_741_824.0)
            val hint = "try InternVL3.5 1B (782 MB) or close background apps"
            Log.w(
                TAG,
                "Skipping ${modelType.displayName} LiteRT-LM init to avoid lmkd OOM: " +
                    "total=${totalGb}GiB avail=${availGb}GiB need>=${neededGb}GiB (cachePath=$cachePath)"
            )
            return "Needs ≥${neededGb} GB RAM (${totalGb} GB device, ${availGb} GB free) — $hint"
        }
        return null
    } // Close checkRamHeadroomForLiteRt

    private fun initLiteRtLmEngine() { // Initialize official Google LiteRT-LM multimodal Engine (.litertlm)
        val cachePath = resolveLiteRtCacheDir()
        val ramError = checkRamHeadroomForLiteRt(cachePath)
        if (ramError != null) {
            liteRtEngine = null
            hasVisionCapability = false
            activeBackend = ramError
            return
        }

        val maxTokens = modelType.recommendedMaxTokens

        if (!IS_EMULATOR) { // Try GPU acceleration first on physical ARM64 Android devices
            // Models like InternVL3.5 have vision ops (BROADCAST_TO/GATHER_ND) that must run on CPU vision backend
            if (!modelType.preferCpuVisionBackend) {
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
                    activeBackend = "${modelType.displayName} • LiteRT-LM GPU (Vision)"
                    Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
                    return
                } catch (e: Exception) {
                    Log.w(TAG, "LiteRT-LM GPU vision init failed; retrying GPU text + CPU vision: ${e.message}")
                }
            }

            try {
                val mixedConfig = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.GPU(),
                    visionBackend = Backend.CPU(),
                    maxNumTokens = maxTokens,
                    maxNumImages = 1,
                    cacheDir = cachePath
                )
                val engine = Engine(mixedConfig)
                engine.initialize()
                liteRtEngine = engine
                hasVisionCapability = true
                activeBackend = "${modelType.displayName} • LiteRT-LM GPU/CPU (Vision)"
                Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
                return
            } catch (e2: Exception) {
                Log.w(TAG, "LiteRT-LM mixed backend failed; falling back to XNNPACK CPU: ${e2.message}")
            }
        }

        try { // Universal XNNPACK CPU multimodal fallback (works on all ARM64 devices and x86_64 emulators)
            val cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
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
            activeBackend = "${modelType.displayName} • LiteRT-LM CPU (Vision)"
            Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
        } catch (cpuEx: Exception) {
            Log.e(TAG, "LiteRT-LM CPU init failed", cpuEx)
            liteRtEngine = null
            hasVisionCapability = false
            val cleanErr = cpuEx.localizedMessage?.lines()?.firstOrNull()?.trim() ?: "LiteRT-LM initialization failed"
            activeBackend = "Engine Error: $cleanErr"
        }
    } // Close initLiteRtLmEngine

    private fun initLegacyMediaPipeTaskEngine() { // Fallback loader for <2 GB .task bundles
        if (!IS_EMULATOR) {
            try {
                val gpuOptions = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(modelFile.absolutePath)
                    .setPreferredBackend(LlmInference.Backend.GPU)
                    .setMaxTokens(2048)
                    .build()
                llmInference = LlmInference.createFromOptions(context, gpuOptions)
                hasVisionCapability = false
                activeBackend = "${modelType.displayName} • MediaPipe GPU (.task)"
                return
            } catch (e: Exception) {
                Log.w(TAG, "MediaPipe GPU .task init failed: ${e.message}")
            }
        }

        try {
            val cpuOptions = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelFile.absolutePath)
                .setPreferredBackend(LlmInference.Backend.CPU)
                .setMaxTokens(2048)
                .build()
            llmInference = LlmInference.createFromOptions(context, cpuOptions)
            hasVisionCapability = false
            activeBackend = "${modelType.displayName} • MediaPipe CPU (.task)"
        } catch (cpuException: Exception) {
            cpuException.printStackTrace()
            llmInference = null
            hasVisionCapability = false
            val cleanError = cpuException.localizedMessage
                ?.replace("%s", "")
                ?.replace("UNKNOWN:", "")
                ?.lines()?.firstOrNull()
                ?.trim() ?: "Engine initialization failed"
            activeBackend = "Engine Error: $cleanError"
        }
    } // Close initLegacyMediaPipeTaskEngine

    /** True when either the LiteRT-LM multimodal engine or legacy MediaPipe engine is actively loaded. */
    val isReady: Boolean
        get() = liteRtEngine != null || llmInference != null

    /** True when the active on-device Gemma engine can directly inspect cropped document images. */
    val isVisionReady: Boolean
        get() = liteRtEngine != null && hasVisionCapability

    /**
     * Executes serialized on-device text generation (supports both LiteRT-LM and legacy MediaPipe).
     */
    suspend fun generate(prompt: String): String = withContext(Dispatchers.Default) {
        inferenceMutex.withLock {
            val rtEngine = liteRtEngine
            if (rtEngine != null) {
                return@withLock try {
                    val convConfig = ConversationConfig(
                        systemInstruction = Contents.of(SYSTEM_OCR_INSTRUCTION),
                        samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.0),
                        maxOutputToken = 512,
                        thinkingConfig = if (modelType.supportsThinkingToggle) ThinkingConfig(enableThinking = false) else null
                    )
                    rtEngine.createConversation(convConfig).use { conv ->
                        val reply = conv.sendMessage(prompt)
                        reply.contents.contents
                            .filterIsInstance<Content.Text>()
                            .joinToString("") { it.text }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "LiteRT-LM text generation failed: ${e.message}")
                    ""
                }
            }

            val mpEngine = llmInference
            if (mpEngine != null) {
                return@withLock try {
                    mpEngine.generateResponse(prompt)
                } catch (e: Exception) {
                    e.printStackTrace()
                    ""
                }
            }
            ""
        }
    } // Close generate

    /**
     * Executes genuine multimodal Vision-to-Text OCR on a cropped low-confidence line or multi-line
     * strip using on-device Gemma 4 / Gemma 3n via Google LiteRT-LM.
     *
     * @param cropBitmap Tight cropped region from the high-resolution document image.
     * @param ocrHint Optional moderate-confidence draft from fast OCR (null for messy handwriting).
     * @param detectedLang Detected document language hint (Hindi / Marathi / English / Unknown).
     * @param expectedLineCount Number of source text lines grouped inside this strip.
     * @return Validated verbatim transcription, or `null` if vision is unavailable or output was rejected.
     */
    suspend fun transcribeImageCrop( // Real multimodal Gemma Vision OCR on a cropped strip
        cropBitmap: Bitmap,
        ocrHint: String? = null,
        detectedLang: DetectedLanguage = DetectedLanguage.HINDI,
        expectedLineCount: Int = 1
    ): String? = withContext(Dispatchers.Default) {
        val rtEngine = liteRtEngine
        if (rtEngine == null || !hasVisionCapability || cropBitmap.isRecycled) return@withContext null

        val preparedCrop = try {
            imageProcessor.prepareCropForVlm(cropBitmap) // Local shadow flatten + upscale tiny glyphs + 12px white border
        } catch (_: Exception) {
            cropBitmap
        }

        val pngBytes = try {
            ByteArrayOutputStream(32_768).use { bos ->
                preparedCrop.compress(Bitmap.CompressFormat.PNG, 100, bos)
                bos.toByteArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to PNG-encode crop for Gemma Vision: ${e.message}")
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
            append("Transcribe all printed and handwritten text in this cropped document image verbatim, line by line, in ")
            append(langLabel)
            append(". Keep exact Devanagari matras, half-letters, numbers, and punctuation. ")
            append("Do NOT translate, explain, or add extra words. Output ONLY the exact transcribed text.")
            if (!ocrHint.isNullOrBlank()) {
                append("\nRough OCR draft (trust the image pixels wherever the draft is wrong):\n")
                append(ocrHint)
            }
        }

        val maxOutTokens = (expectedLineCount * 64).coerceIn(96, 384)

        inferenceMutex.withLock {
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
                    val message = conv.sendMessage(multimodalContents)
                    message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                }
                CropEscalationPlanner.sanitizeAndValidateVlmOutput(rawReply, expectedLineCount)
            } catch (e: Exception) {
                Log.w(TAG, "${modelType.displayName} Vision crop inference failed: ${e.message}")
                null
            }
        }
    } // Close transcribeImageCrop

    fun sanitizeAiOutput(rawResponse: String?): String = Companion.sanitizeAiOutput(rawResponse)
    fun isAiOcrCompatibleScript(detectedLang: String?): Boolean = Companion.isAiOcrCompatibleScript(detectedLang)
    fun isNonCompatibleScript(detectedLang: String?): Boolean = Companion.isNonCompatibleScript(detectedLang)

    /**
     * Structure-Preserving On-Device Hybrid OCR Pipeline (Zero PaddleOCR, Zero Cloud):
     * 1. Keeps Google ML Kit's native [OcrBlockData] paragraph blocks, alignment, justification,
     *    headings, and calibrated typography intact (zero text-box fragmentation).
     * 2. Identifies low-confidence / malformed-Devanagari / cursive-handwritten line crops via
     *    [CropEscalationPlanner] and groups adjacent weak lines into 1..5 line strips.
     * 3. Sends ONLY those cropped strips to the active <2 GB LiteRT-LM Vision model
     *    (Qwen2-VL 2B, InternVL3.5 2B / 1B, or Apple FastVLM 0.5B).
     * 4. Patches validated transcriptions IN-PLACE inside ML Kit's original blocks via
     *    [patchEscalatedLinesInPlace] with confidence-gated [IndicOrthographicCorrector] polish.
     */
    suspend fun processTwoStageHybridOcr(
        bitmap: Bitmap,
        mlKitResult: OcrResult,
        detectedLang: DetectedLanguage = DetectedLanguage.UNKNOWN,
        pageIndex: Int = 1
    ): OcrResult = withContext(Dispatchers.Default) {
        val startMs = System.currentTimeMillis()
        val imgW = bitmap.width.coerceAtLeast(1)
        val imgH = bitmap.height.coerceAtLeast(1)

        // Coordinate scale factor from Stage 1 preprocessed image space back into source bitmap space
        val srcW = if (mlKitResult.imageWidth > 0) mlKitResult.imageWidth else imgW
        val srcH = if (mlKitResult.imageHeight > 0) mlKitResult.imageHeight else imgH
        val scaleX = imgW.toFloat() / srcW.toFloat()
        val scaleY = imgH.toFloat() / srcH.toFloat()

        // 1. Collect ML Kit line candidates linked to their exact (blockIndex, lineIndex) slots
        val candidates = ArrayList<OcrLineCandidate>()
        for ((bIdx, block) in mlKitResult.blocks.withIndex()) {
            for ((lIdx, line) in block.lines.withIndex()) {
                val rect = line.boundingBox ?: block.boundingBox ?: continue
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
            }
        }

        val baseTrace = mlKitResult.trace ?: OcrPipelineTrace(
            mlKitLineCount = candidates.size,
            meanConfidence = if (candidates.isNotEmpty()) candidates.map { it.confidence }.average().toFloat() else 0f
        )

        if (candidates.isEmpty()) {
            val rawText = mlKitResult.fullText?.trim()
            if (rawText.isNullOrBlank()) return@withContext mlKitResult
            return@withContext OcrResult(
                fullText = IndicOrthographicCorrector.correctText(rawText),
                blocks = mlKitResult.blocks,
                imageWidth = srcW,
                imageHeight = srcH,
                trace = baseTrace
            )
        }

        // 2. Stage 2: Compact (<2 GB) LiteRT-LM Vision escalation on low-confidence crops
        val mutableCandidates = candidates.toMutableList()
        var regionsAttempted = 0
        var regionsAccepted = 0

        if (isVisionReady && isAiOcrCompatibleScript(detectedLang.displayName)) {
            val strips = CropEscalationPlanner.planStrips(mutableCandidates, imgW, imgH)
            Log.i(TAG, "Stage 2 (${modelType.displayName} Vision): planned ${strips.size} crop strip(s) from ${mutableCandidates.size} ML Kit lines")
            for ((stripIdx, strip) in strips.withIndex()) {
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
                        expectedLineCount = strip.lineIndices.size
                    )
                } finally {
                    if (!cropBmp.isRecycled) cropBmp.recycle()
                }
                val elapsedMs = System.currentTimeMillis() - t0

                val accepted = !vlmText.isNullOrBlank() &&
                    vlmText.lines().any { it.trim().isNotEmpty() }
                Log.i(
                    TAG,
                    "Stage 2 strip ${stripIdx + 1}/${strips.size}: lines=${strip.lineIndices.size}, " +
                        "crop=${b.width}x${b.height}, meanConf=${String.format(Locale.US, "%.2f", strip.meanConfidence)}, " +
                        "accepted=$accepted, chars=${vlmText?.length ?: 0}, ms=$elapsedMs"
                )
                if (accepted) {
                    val vlmLines = vlmText!!.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    if (vlmLines.isNotEmpty()) {
                        regionsAccepted++
                        applyVlmLinesToStrip(mutableCandidates, strip.lineIndices, vlmLines)
                    }
                }
            }
        }

        // 3. Patch ONLY accepted VLM lines IN-PLACE inside ML Kit's original blocks (zero text-box fragmentation!)
        val finalBlocks = if (regionsAccepted > 0) {
            patchEscalatedLinesInPlace(mlKitResult.blocks, mutableCandidates)
        } else {
            mlKitResult.blocks
        }
        val fullText = if (regionsAccepted > 0) {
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
                "meanConf=${String.format(Locale.US, "%.2f", finalTrace.meanConfidence)}"
        )

        OcrResult(
            fullText = fullText.ifBlank { null },
            blocks = finalBlocks,
            imageWidth = srcW,
            imageHeight = srcH,
            trace = finalTrace
        )
    } // Close processTwoStageHybridOcr

    /**
     * Maps the VLM's transcribed lines back onto the strip's constituent line slots while preserving
     * bounding box geometry and parent ML Kit block indices.
     */
    private fun applyVlmLinesToStrip(
        lines: MutableList<OcrLineCandidate>,
        slotIndices: List<Int>,
        vlmLines: List<String>
    ) {
        if (slotIndices.isEmpty() || vlmLines.isEmpty()) return
        val vlmConf = 0.93f

        if (vlmLines.size == slotIndices.size) {
            for (k in slotIndices.indices) {
                val idx = slotIndices[k]
                val polished = IndicOrthographicCorrector.correctText(vlmLines[k], vlmConf)
                lines[idx] = lines[idx].copy(
                    text = polished,
                    confidence = vlmConf,
                    engineSource = OcrEngineSource.VLM_VISION
                )
            }
            return
        }

        if (vlmLines.size < slotIndices.size) {
            for (k in slotIndices.indices) {
                val idx = slotIndices[k]
                if (k < vlmLines.size) {
                    val polished = IndicOrthographicCorrector.correctText(vlmLines[k], vlmConf)
                    lines[idx] = lines[idx].copy(
                        text = polished,
                        confidence = vlmConf,
                        engineSource = OcrEngineSource.VLM_VISION
                    )
                } else {
                    lines[idx] = lines[idx].copy(
                        text = "",
                        confidence = vlmConf,
                        engineSource = OcrEngineSource.VLM_VISION
                    )
                }
            }
            return
        }

        for (k in 0 until slotIndices.size - 1) {
            val idx = slotIndices[k]
            val polished = IndicOrthographicCorrector.correctText(vlmLines[k], vlmConf)
            lines[idx] = lines[idx].copy(
                text = polished,
                confidence = vlmConf,
                engineSource = OcrEngineSource.VLM_VISION
            )
        }
        val lastIdx = slotIndices.last()
        val tailJoined = vlmLines.subList(slotIndices.size - 1, vlmLines.size).joinToString("\n")
        lines[lastIdx] = lines[lastIdx].copy(
            text = IndicOrthographicCorrector.correctText(tailJoined, vlmConf),
            confidence = vlmConf,
            engineSource = OcrEngineSource.VLM_VISION
        )
    } // Close applyVlmLinesToStrip

    fun buildFormatAccurateBlocks(
        fusedText: String,
        sourceBlocks: List<OcrBlockData>,
        imageWidth: Int,
        imageHeight: Int
    ): List<OcrBlockData> {
        return buildFormatAccurateBlocksFromFusedText(fusedText, sourceBlocks, imageWidth, imageHeight)
    }

    /**
     * Text-based PDF format reconstruction using on-device Gemma when only extracted text is available.
     */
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
            buildFormatAccurateBlocksFromFusedText(
                fusedText = reconstructedText,
                sourceBlocks = mlKitResult.blocks,
                imageWidth = pageWidth,
                imageHeight = pageHeight
            )
        }

        OcrResult(fullText = reconstructedText, blocks = structuredBlocks, imageWidth = pageWidth, imageHeight = pageHeight)
    } // Close processPdfMlKitOutputToFormatAccurate

    /**
     * Text refinement method using on-device Gemma for English and Devanagari text.
     * Non-compatible Indic scripts are preserved untouched from Google ML Kit.
     */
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

            val blockTop = matchingSourceBlock?.boundingBox?.top ?: ((pIdx.toFloat() / paragraphs.size.coerceAtLeast(1)) * safeH).toInt()
            val blockBottom = matchingSourceBlock?.boundingBox?.bottom ?: (blockTop + (rawLines.size * 28)).coerceAtMost(safeH)
            val blockLeft = matchingSourceBlock?.boundingBox?.left ?: (safeW * 0.05f).toInt()
            val blockRight = matchingSourceBlock?.boundingBox?.right ?: (safeW * 0.95f).toInt()
            val lineHeight = ((blockBottom - blockTop) / rawLines.size.coerceAtLeast(1)).coerceAtLeast(12)

            for ((lIdx, lineStr) in rawLines.withIndex()) {
                val lTop = blockTop + (lIdx * lineHeight)
                val lBottom = (lTop + lineHeight).coerceAtMost(safeH)
                val lineRect = Rect(blockLeft, lTop, blockRight, lBottom)
                val isHeading = lineStr.length < 50 && (pIdx == 0 || lineStr.all { it.isUpperCase() || !it.isLetter() })
                ocrLines.add(
                    OcrLineData(
                        text = lineStr,
                        boundingBox = lineRect,
                        isTitleOrHeading = isHeading,
                        endsWithPunctuation = lineStr.endsWith(".") || lineStr.endsWith("?") || lineStr.endsWith("!") || lineStr.endsWith("।")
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

    override fun close() { // Release LiteRT-LM and legacy MediaPipe native memory deterministically
        hasVisionCapability = false
        try {
            liteRtEngine?.close()
            liteRtEngine = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            llmInference?.close()
            llmInference = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
    } // Close close()
} // Close AiInferenceService class
