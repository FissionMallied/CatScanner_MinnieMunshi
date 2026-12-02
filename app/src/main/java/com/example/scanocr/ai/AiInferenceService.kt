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
import com.google.ai.edge.litertlm.Backend // LiteRT-LM hardware backend selector (GPU / CPU)
import com.google.ai.edge.litertlm.Content // LiteRT-LM multimodal content primitives (ImageBytes / Text)
import com.google.ai.edge.litertlm.Contents // LiteRT-LM multimodal message content list
import com.google.ai.edge.litertlm.ConversationConfig // LiteRT-LM conversation configuration
import com.google.ai.edge.litertlm.Engine // LiteRT-LM on-device multimodal engine
import com.google.ai.edge.litertlm.EngineConfig // LiteRT-LM engine configuration
import com.google.ai.edge.litertlm.SamplerConfig // LiteRT-LM deterministic decoding sampler configuration
import com.google.ai.edge.litertlm.ThinkingConfig // LiteRT-LM thinking toggle for models that expose thinking channels
import kotlinx.coroutines.Dispatchers // Coroutine Dispatchers for background compute offloading
import kotlinx.coroutines.sync.Mutex // Coroutine Mutex to serialize concurrent native inference calls
import kotlinx.coroutines.sync.withLock // Exception-safe mutex acquisition
import kotlinx.coroutines.withContext // Offload generation off the main UI thread
import java.io.ByteArrayOutputStream // In-memory PNG encoder for LiteRT-LM Content.ImageBytes
import java.io.File // Verified local .litertlm model bundle file on disk
import java.util.Locale // Locale-invariant string normalization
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
    val modelType: AiModelType = AiModelType.QWEN2_VL_2B
) : AutoCloseable { // Open AiInferenceService

    companion object {
        private const val TAG = "ScanOCR_Pipeline"
        private const val HANDWRITING_TRUST_VLM_CUTOFF = 0.58f // Always trust validated VLM over <0.58 unreadable ML Kit handwriting

        private const val SYSTEM_OCR_INSTRUCTION =
            "You are a precise optical character recognition (OCR) engine for scanned Indian documents " +
                "written in Devanagari (Hindi, Marathi, Sanskrit) and English. " +
                "Transcribe every printed or handwritten word verbatim in its original script. " +
                "Preserve all Devanagari matras, nuktas, half-consonants (conjuncts), numerals, and punctuation. " +
                "Never translate, summarize, explain, or apologize. Output ONLY the exact transcribed text."

        private val IS_EMULATOR: Boolean by lazy {
            Build.HARDWARE.contains("goldfish") ||
                Build.HARDWARE.contains("ranchu") ||
                Build.MODEL.contains("google_sdk") ||
                Build.MODEL.contains("Emulator") ||
                Build.PRODUCT.contains("sdk") ||
                Build.FINGERPRINT.startsWith("generic")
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
    var activeBackend: String = "Initializing"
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
        val totalRamGb = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem / (1024L * 1024L * 1024L)
        } catch (_: Exception) {
            6L
        }
        val maxTokens = when {
            totalRamGb <= 4L -> 768
            totalRamGb <= 6L -> 1024
            else -> 1536
        }
        val cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val cacheDirFile = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }
        val cachePath = cacheDirFile.absolutePath

        if (!IS_EMULATOR && !modelType.preferCpuVisionBackend) {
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
                Log.w(TAG, "LiteRT-LM GPU+VisionGPU init failed, trying CPU vision backend: ${e.message}")
            }
        }

        if (!IS_EMULATOR) {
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
                activeBackend = "${modelType.displayName} • LiteRT-LM GPU + CPU Vision"
                Log.i(TAG, "Initialized $activeBackend from ${modelFile.name}")
                return
            } catch (e: Exception) {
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

    val isReady: Boolean
        get() = liteRtEngine != null

    val isVisionReady: Boolean
        get() = liteRtEngine != null && hasVisionCapability

    suspend fun generate(prompt: String): String = withContext(Dispatchers.Default) {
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
    } // Close generate

    /**
     * Executes genuine multimodal Vision-to-Text OCR on a blue-ink-conditioned, slant-deskewed crop
     * using the active compact (<2 GB) Google LiteRT-LM Vision model (`Qwen2-VL 2B`, `InternVL3.5 1B/2B`,
     * or `Apple FastVLM 0.5B`).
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
        if (rtEngine == null || !hasVisionCapability || cropBitmap.isRecycled) return@withContext null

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
            if (previousPageContext.isNotBlank()) {
                append("\nRead-only previous page context (for consistent party names/table headers; do NOT re-transcribe):\n")
                append(previousPageContext.take(300))
            }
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

    /**
     * **Upgrade #1 (AI Mode)**: Ultra-concise 32-token zoomed numeric/date/citation verification
     * query sent to the compact `<2 GB` LiteRT-LM VLM on a `96 px+` zoomed word crop.
     */
    suspend fun verifyZoomedNumericCrop( // 32-token VLM numeric/date/citation zoom verification
        zoomCropBitmap: Bitmap,
        suspectToken: String
    ): String? = withContext(Dispatchers.Default) {
        val rtEngine = liteRtEngine
        if (rtEngine == null || !hasVisionCapability || zoomCropBitmap.isRecycled) return@withContext null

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

        inferenceMutex.withLock {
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
                    val message = conv.sendMessage(multimodalContents)
                    message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                }
                val cleaned = CropEscalationPlanner.sanitizeAndValidateVlmOutput(rawReply, expectedLineCount = 1)
                    ?: return@withLock null
                com.example.scanocr.ocr.NumericCitationVerifier.extractBestNumericToken(suspectToken, cleaned)
            } catch (e: Exception) {
                Log.w(TAG, "Numeric zoom verification failed for '$suspectToken': ${e.message}")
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

        if (isVisionReady && isAiOcrCompatibleScript(detectedLang.displayName)) {
            // Stage 2A: Layout-aware low-confidence strip escalation (skips figures, respects table columns!)
            val strips = CropEscalationPlanner.planStrips(
                lines = mutableCandidates,
                pageWidth = imgW,
                pageHeight = imgH,
                figureBoxes = figureBounds,
                tableBoxes = tableBounds,
                ruledGrids = ruledGrids,
                lineAngles = candidateAngles
            )
            Log.i(TAG, "Stage 2 (${modelType.displayName} Vision): planned ${strips.size} layout-safe strip(s) from ${mutableCandidates.size} ML Kit lines")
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
            val missedZones = MlKitImageConditioner.detectMissedInkZones(
                pageBitmap = bitmap,
                existingLineBoxes = mutableCandidates.map { it.bounds },
                tableBoxes = tableBounds,
                figureBoxes = figureBounds,
                maxZones = 4
            )
            for (zone in missedZones) {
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

        // Stage 2C: Upgrade #1 — Zoomed Numeric, Date & Citation Self-Verification via <2 GB VLM (up to 4 low-conf tokens!)
        var numericPatchedCount = 0
        if (isVisionReady && isAiOcrCompatibleScript(detectedLang.displayName)) {
            val suspects = com.example.scanocr.ocr.NumericCitationVerifier.findSuspectNumericWords(
                blocks = finalBlocks,
                confThreshold = com.example.scanocr.ocr.NumericCitationVerifier.VLM_WORD_CONF_THRESHOLD,
                maxSuspects = 4
            )
            if (suspects.isNotEmpty()) {
                val replacements = LinkedHashMap<com.example.scanocr.ocr.SuspectNumericWord, Pair<String, Float>>()
                for (suspect in suspects) {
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
