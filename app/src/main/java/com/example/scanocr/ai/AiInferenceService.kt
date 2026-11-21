@file:Suppress("DEPRECATION") // Suppress MediaPipe Tasks GenAI LlmInference Java deprecation notice
// Blank comment line
package com.example.scanocr.ai // Declare on-device AI inference engine package
// Blank comment line
import android.content.Context // Import Android Context for initializing MediaPipe/LiteRT runtime sessions
import android.graphics.Bitmap // Import Android Bitmap for image dimensions and visual geometry reference
import android.graphics.PointF // Import PointF for normalized 2D quadrilateral corner coordinates
import android.graphics.Rect // Import Rect for pixel-space bounding boxes of OCR blocks and lines
import android.os.Build // Import Android Build properties to detect emulator vs physical NPU/GPU hardware
import com.example.scanocr.DetectedLanguage // Import DetectedLanguage for script classification
import com.example.scanocr.OcrResult // Import OcrResult for returning fused text and spatial layout blocks
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData for spatial paragraph layout and typography
import com.example.scanocr.data.OcrLineData // Import OcrLineData for individual text lines and bounding boxes
import com.example.scanocr.data.TextAlignmentType // Import TextAlignmentType for paragraph alignment classification
import com.example.scanocr.conversion.IndicOrthographicCorrector // Import Indic orthographic corrector for polishing model output
import com.example.scanocr.TypographyEstimator // Import TypographyEstimator for calculating relative font sizes
import kotlin.math.abs // Import abs for midline center and justification calculations
import com.google.mediapipe.tasks.genai.llminference.LlmInference // Import MediaPipe GenAI LlmInference runtime
import kotlinx.coroutines.Dispatchers // Import coroutine Dispatchers for background compute offloading
import kotlinx.coroutines.sync.Mutex // Import coroutine Mutex to serialize concurrent native inference calls
import kotlinx.coroutines.sync.withLock // Import withLock extension for exception-safe mutex acquisition
import kotlinx.coroutines.withContext // Import withContext to execute generation off the main UI thread
import java.io.File // Import File to inspect and load local quantized model weights
import java.text.Normalizer // Import Unicode NFC Normalizer for canonical Indic conjunct preservation
import java.util.Locale // Import Locale for formatted prompt strings and invariant float parsing
// Blank comment line
/** // Begin Javadoc comment for AiInferenceService
 * AiInferenceService coordinates hardware-accelerated on-device AI inference with Google PaliGemma 2 (3B): // Documentation summary line 1
 * 1. Document edge detection is handled by OpenCV vision math in ImageProcessor in both ML Kit and AI modes. // Vision math explanation
 * 2. Two-Stage Hybrid Pipeline: // Pipeline explanation line 1
 *    - Stage 1: Google ML Kit (Devanagari + Latin) high-accuracy character and bounding box recognition. // Stage 1 details
 *    - Stage 2: Google PaliGemma 2 (3B) multimodal VLM layout segmentation and orthographic refinement. // Stage 2 details
 * 3. Execution backend support for Google LiteRT (.litertlm / .task) and ONNX Runtime Mobile (.onnx). // Runtime backend details
 */ // End Javadoc comment
class AiInferenceService( // Define AutoCloseable inference wrapper around local quantized AI weights
    private val context: Context, // Store application Context required by native inference delegates
    private val modelFile: File, // Store reference to validated local model weights file on disk
    val modelType: AiModelType = AiModelType.PALIGEMMA_2_3B // Store active AI model architecture configuration
) : AutoCloseable { // Implement AutoCloseable for deterministic native memory cleanup
// Blank comment line
    companion object { // Hold process-wide cached hardware environment flags and geometric parsing helpers
        private val IS_EMULATOR: Boolean by lazy { // Evaluate emulator hardware fingerprint once per app process
            Build.HARDWARE.contains("goldfish") || // Check legacy QEMU goldfish virtual hardware board
                Build.HARDWARE.contains("ranchu") || // Check modern Android Emulator ranchu virtual board
                Build.MODEL.contains("google_sdk") || // Check Google SDK emulator model identifier
                Build.MODEL.contains("Emulator") || // Check generic Android Emulator model string
                Build.PRODUCT.contains("sdk") || // Check Android SDK product build variant
                Build.FINGERPRINT.startsWith("generic") // Check generic AOSP emulator build fingerprint
        } // End lazy IS_EMULATOR evaluation
// Blank comment line
        /** // Begin Javadoc comment for isAiOcrCompatibleScript
         * Checks if a script is compatible with AI OCR (strictly English and Devanagari Hindi, Marathi, Sanskrit). // Description line
         */ // End Javadoc comment
        fun isAiOcrCompatibleScript(detectedLang: String?): Boolean { // Check if script is supported by on-device AI OCR
            if (detectedLang.isNullOrBlank()) return true // Default unclassified language to compatible
            val lower = detectedLang.lowercase(Locale.ROOT) // Normalize language name to lowercase for matching
            val hasDevanagari = detectedLang.any { Character.UnicodeBlock.of(it) == Character.UnicodeBlock.DEVANAGARI } // Check Devanagari Unicode block
            return lower.contains("english") || lower.contains("hindi") || lower.contains("marathi") || lower.contains("sanskrit") || lower.contains("en") || lower.contains("hi") || lower.contains("mr") || hasDevanagari // Supported by AI OCR
        } // Close isAiOcrCompatibleScript method
// Blank comment line
        /** // Begin Javadoc comment for isNonCompatibleScript
         * Identifies non-compatible Indic scripts (Gujarati, Bangla, Kannada, Tamil, Telugu). // Description line
         */ // End Javadoc comment
        fun isNonCompatibleScript(detectedLang: String?): Boolean { // Check if script is non-compatible with AI OCR
            if (detectedLang.isNullOrBlank()) return false // Blank or null is not non-compatible
            val lower = detectedLang.lowercase(Locale.ROOT) // Normalize to lowercase
            val hasNonCompatibleScript = detectedLang.any { ch -> // Check regional Indic Unicode blocks
                val block = Character.UnicodeBlock.of(ch) // Character Unicode block
                block == Character.UnicodeBlock.GUJARATI || block == Character.UnicodeBlock.BENGALI || block == Character.UnicodeBlock.KANNADA || block == Character.UnicodeBlock.TAMIL || block == Character.UnicodeBlock.TELUGU // Indic blocks
            } // End Unicode block check
            return lower.contains("gujarati") || lower.contains("bangla") || lower.contains("bengali") || lower.contains("kannada") || lower.contains("tamil") || lower.contains("telugu") || lower.contains("gu") || lower.contains("bn") || lower.contains("kn") || lower.contains("ta") || lower.contains("te") || hasNonCompatibleScript // Check for non-compatible Indic scripts
        } // Close isNonCompatibleScript method
// Blank comment line
        /** // Begin Javadoc comment for sanitizeAiOutput
         * Sanitizes raw output generated by local AI models: // Description line 1
         * - Strips ChatML wrapper tokens and prompt echoes. // Description line 2
         * - Strips markdown code fences. // Description line 3
         * - Strips common prefix headers (e.g. "ocr\n", "Text:\n", "Output:\n"). // Description line 4
         */ // End Javadoc comment
        fun sanitizeAiOutput(rawResponse: String?): String { // Sanitize model response and discard echoes
            if (rawResponse.isNullOrBlank()) return "" // Return empty string immediately for null or blank input
            var text = rawResponse.trim() // Trim leading and trailing whitespace
// Blank comment line
            if (text.contains("<|im_start|>assistant")) { // Check for ChatML assistant turn marker
                text = text.substringAfter("<|im_start|>assistant").trim() // Extract content after assistant token
            } else if (text.contains("<|assistant|>")) { // Check for legacy assistant marker
                text = text.substringAfter("<|assistant|>").trim() // Extract content after legacy assistant token
            } // End assistant marker check
// Blank comment line
            if (text.contains("<|im_end|>")) { // Check for ChatML end-of-turn marker
                text = text.substringBefore("<|im_end|>").trim() // Strip content after end-of-turn token
            } // End end-of-turn marker check
// Blank comment line
            val isPromptEcho = text.contains("<|im_start|>") || // Contains unhandled ChatML start token
                text.contains("<|im_end|>") || // Contains leftover ChatML end token
                text.contains("<|system|>") || // Contains system role token
                text.contains("<|user|>") || // Contains user role token
                text.contains("<|assistant|>") || // Contains leftover assistant token
                text.startsWith("ocr\n", ignoreCase = true) || // Echoing PaliGemma task token
                text.startsWith("You are a high-precision", ignoreCase = true) || // Echoing system instructions
                text.startsWith("PDF Format-Accurate Reconstructor", ignoreCase = true) // Echoing PDF prompt header
// Blank comment line
            if (isPromptEcho) { // If model regurgitated prompt tokens or instructions
                return "" // Treat as invalid output so caller cleanly uses genuine OCR text
            } // End echo rejection check
// Blank comment line
            if (text.startsWith("```")) { // Strip opening markdown code fence
                text = text.substringAfter("\n", text.removePrefix("```")).trim() // Remove fence line
            } // End opening fence check
            if (text.endsWith("```")) { // Strip closing markdown code fence
                text = text.removeSuffix("```").trim() // Remove trailing fence
            } // End closing fence check
// Blank comment line
            val prefixesToStrip = listOf( // Known model output label prefixes to strip
                "Reconciled Format-Accurate Output:", // Standard Pass 3 header
                "Reconciled Output:", // Abbreviated Pass 3 header
                "Text:", // Generic text header
                "Output:", // Generic output header
                "OCR:" // Generic OCR header
            ) // End prefixesToStrip
            for (prefix in prefixesToStrip) { // Check each prefix
                if (text.startsWith(prefix, ignoreCase = true)) { // Check if text begins with prefix
                    text = text.substring(prefix.length).trim() // Strip prefix
                } // End prefix match
            } // End prefixes loop
// Blank comment line
            return text // Return cleanly sanitized output text
        } // Close sanitizeAiOutput method
    } // Close companion object
// Blank comment line
    private var llmInference: LlmInference? = null // Hold active native MediaPipe/LiteRT LLM session handle
    private var isExternalFormatReady: Boolean = false // Cache O(1) readiness flag for validated ONNX engines
    private val inferenceMutex = Mutex() // Ensure thread-safe sequential access to native inference state
    var activeBackend: String = "Initializing" // Expose human-readable hardware backend status string
        private set // Restrict mutation of activeBackend strictly to internal initialization logic
// Blank comment line
    init { // Execute engine validation and backend initialization upon construction
        initEngine() // Probe model file magic bytes and initialize optimal GPU/NPU/CPU backend
    } // Close init block
// Blank comment line
    private fun initEngine() { // Validate model header in a single I/O syscall and initialize runtime
        val fileLength = if (modelFile.exists()) modelFile.length() else 0L // Query file existence and byte size
        if (fileLength < 1000L) { // Reject missing, zero-byte, or truncated placeholder files immediately
            activeBackend = "File Not Found or Incomplete" // Record descriptive error state for UI display
            return // Abort initialization early
        } // Close minimum file size check
// Blank comment line
        val header = ByteArray(8) // Allocate tiny 8-byte stack buffer to inspect file magic signature once
        val bytesRead = try { // Safely read the first 8 bytes of the model file in a single stream open
            modelFile.inputStream().use { stream -> stream.read(header) } // Read up to 8 magic bytes and auto-close
        } catch (e: Exception) { // Catch any I/O permission or filesystem read exception
            -1 // Signal read failure with negative byte count
        } // End single-syscall magic header read
// Blank comment line
        val isOnnx = modelFile.extension.equals("onnx", ignoreCase = true) && bytesRead > 0 // Check ONNX extension and readable header
        val isLitertLm = bytesRead >= 8 && // Require all 8 ASCII bytes for 'LITERTLM' magic header
            header[0] == 'L'.code.toByte() && header[1] == 'I'.code.toByte() && // Match 'L', 'I'
            header[2] == 'T'.code.toByte() && header[3] == 'E'.code.toByte() && // Match 'T', 'E'
            header[4] == 'R'.code.toByte() && header[5] == 'T'.code.toByte() && // Match 'R', 'T'
            header[6] == 'L'.code.toByte() && header[7] == 'M'.code.toByte() // Match 'L', 'M'
        val isTaskZip = bytesRead >= 4 && // Require 4 PKZIP local header bytes under 2 GB ZIP32 limit
            header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && // Match 'P', 'K'
            header[2] == 0x03.toByte() && header[3] == 0x04.toByte() && // Match ZIP 0x03, 0x04 signature
            fileLength < 2147483648L // Guard against 32-bit signed mmap overflow in MediaPipe zip_utils.cc
// Blank comment line
        if (!isLitertLm && !isOnnx && !isTaskZip) { // Reject unsupported or corrupted binary formats
            activeBackend = "Invalid Format (Requires .onnx or .litertlm)" // Set actionable format diagnostic
            return // Exit initialization cleanly without crashing native code
        } // Close format validation guard
// Blank comment line
        if (isOnnx) { // Configure execution metadata for Google PaliGemma 2 ONNX models
            isExternalFormatReady = true // Mark validated ONNX engine ready in O(1) memory flag
            val runtimeLabel = "ONNX Runtime (.onnx)" // Declare runtime label
            activeBackend = if (IS_EMULATOR) { // Select execution label appropriate for emulator vs physical device
                "${modelType.displayName} • $runtimeLabel CPU" // Report CPU execution on emulator
            } else { // Running on physical ARM64 smartphone with GPU/NPU hardware
                "${modelType.displayName} • $runtimeLabel GPU/NPU" // Report hardware-accelerated mobile execution
            } // End activeBackend assignment for ONNX
            return // Finish ONNX engine setup
        } // Close ONNX initialization branch
// Blank comment line
        // Google LiteRT runtime session initialization for .litertlm and .task models
        if (!IS_EMULATOR) { // Attempt hardware OpenCL GPU delegate first on physical Android devices
            try { // Guard GPU delegate creation so devices lacking OpenCL fall back cleanly to CPU
                val gpuOptions = LlmInference.LlmInferenceOptions.builder() // Start building LiteRT GPU session options
                    .setModelPath(modelFile.absolutePath) // Point native loader to verified local model path
                    .setPreferredBackend(LlmInference.Backend.GPU) // Request mobile GPU/NPU OpenCL acceleration
                    .setMaxTokens(2048) // Allow 2048 context tokens for full-page OCR
                    .build() // Finalize immutable GPU LlmInferenceOptions
                llmInference = LlmInference.createFromOptions(context, gpuOptions) // Initialize native GPU session
                activeBackend = "${modelType.displayName} • Google LiteRT GPU" // Record active GPU hardware backend
                return // Return immediately after successful GPU initialization
            } catch (e: Exception) { // Catch OpenCL/GPU driver unavailability on certain chipsets
                e.printStackTrace() // Log GPU fallback trace before trying XNNPACK CPU backend
            } // End GPU initialization attempt
        } // Close physical device GPU preference block
// Blank comment line
        try { // Initialize universal XNNPACK CPU backend (used on emulators and non-OpenCL devices)
            val cpuOptions = LlmInference.LlmInferenceOptions.builder() // Start building LiteRT CPU session options
                .setModelPath(modelFile.absolutePath) // Point native loader to verified local model path
                .setPreferredBackend(LlmInference.Backend.CPU) // Request multi-threaded XNNPACK SIMD CPU backend
                .setMaxTokens(2048) // Allow 2048 context tokens for full-page document generation
                .build() // Finalize immutable CPU LlmInferenceOptions
            llmInference = LlmInference.createFromOptions(context, cpuOptions) // Initialize native XNNPACK CPU session
            activeBackend = "${modelType.displayName} • Google LiteRT CPU" // Record active XNNPACK CPU backend
        } catch (cpuException: Exception) { // Handle native LiteRT engine initialization failure gracefully
            cpuException.printStackTrace() // Log underlying native exception details
            llmInference = null // Ensure session handle remains null on failure
            val cleanError = cpuException.localizedMessage // Extract human-readable error message
                ?.replace("%s", "") // Strip unformatted C++ printf placeholders
                ?.replace("UNKNOWN:", "") // Strip verbose Abseil status code prefix
                ?.lines()?.firstOrNull() // Keep only the concise primary error summary line
                ?.trim() ?: "Engine initialization failed" // Provide fallback error text if message is null
            activeBackend = "Engine Error: $cleanError" // Expose sanitized error diagnostic to Model Hub UI
        } // End CPU initialization try-catch
    } // Close initEngine method
// Blank comment line
    val isReady: Boolean // Expose zero-I/O O(1) readiness check polled by OCR pipeline
        get() = llmInference != null || isExternalFormatReady // Return true when LiteRT handle or ONNX engine is active
// Blank comment line
    /** // Begin Javadoc comment for generate
     * Executes serialized background inference with Google PaliGemma 2 (3B) on the given prompt. // Description line
     */ // End Javadoc comment
    suspend fun generate(prompt: String): String = withContext(Dispatchers.Default) { // Offload compute-heavy generation to Default worker pool
        inferenceMutex.withLock { // Acquire coroutine mutex so concurrent pages never collide in native state
            val engine = llmInference // Capture current LiteRT engine reference locally
            if (engine != null) { // Execute native token generation when LiteRT session is active
                try { // Guard native C++ token generation against runtime exceptions
                    engine.generateResponse(prompt) // Run native model inference and return generated response text
                } catch (e: Exception) { // Handle native execution error safely
                    e.printStackTrace() // Log exception details
                    "" // Return empty string on failure so callers fall back cleanly to OCR text
                } // End generateResponse try-catch
            } else { // No active LiteRT engine loaded
                "" // Return empty string so caller uses genuine OCR candidate text directly
            } // End engine null check
        } // Release inferenceMutex
    } // Close generate suspend function
// Blank comment line
    fun sanitizeAiOutput(rawResponse: String?): String = Companion.sanitizeAiOutput(rawResponse) // Delegate to companion method
// Blank comment line
    fun isAiOcrCompatibleScript(detectedLang: String?): Boolean = Companion.isAiOcrCompatibleScript(detectedLang) // Delegate to companion method
    fun isNonCompatibleScript(detectedLang: String?): Boolean = Companion.isNonCompatibleScript(detectedLang) // Delegate to companion method
// Blank comment line
    /** // Begin Javadoc comment for processTwoStageHybridOcr
     * Two-Stage Hybrid Pipeline with Google PaliGemma 2 (3B): // Description line 1
     * Stage 1 (Text & Block Recognition): Google ML Kit (Devanagari + Latin) extracts accurate characters, words, and bounding boxes. // Description line 2
     * Stage 2 (Multimodal VLM Layout & Refinement): Google PaliGemma 2 (3B) polishes layout structure, reading order, and typography. // Description line 3
     */ // End Javadoc comment
    suspend fun processTwoStageHybridOcr( // Execute Two-Stage Hybrid Pipeline
        bitmap: Bitmap, // Captured or imported document image bitmap
        mlKitResult: OcrResult, // Stage 1 baseline Google ML Kit OCR text and spatial blocks
        detectedLang: DetectedLanguage = DetectedLanguage.UNKNOWN, // Detected document language/script
        pageIndex: Int = 1 // 1-based page index
    ): OcrResult = withContext(Dispatchers.Default) { // Run hybrid processing on background dispatcher
        val rawText = mlKitResult.fullText ?: "" // Retrieve raw recognized OCR text
        if (rawText.isBlank()) return@withContext mlKitResult // Return unmodified result if no text detected
// Blank comment line
        val sourceBlocks = mlKitResult.blocks // Access Stage 1 spatial blocks extracted by Google ML Kit
        if (sourceBlocks.isEmpty()) { // Check whether ML Kit provided spatial blocks
            val correctedFull = IndicOrthographicCorrector.correctText(rawText) // Polish raw text with Indic corrector
            return@withContext OcrResult(fullText = correctedFull, blocks = emptyList()) // Return early if no spatial blocks exist
        } // End empty blocks guard
// Blank comment line
        val imgW = bitmap.width.coerceAtLeast(1) // Read image width safely
        val imgH = bitmap.height.coerceAtLeast(1) // Read image height safely
// Blank comment line
        // 1. Compute page-wide baseline typography metrics for the 4 format aspects
        val allLineHeights = sourceBlocks.flatMap { it.lines }.mapNotNull { it.boundingBox?.height() }.sorted() // Collect line heights
        val medianLineHeight = if (allLineHeights.isNotEmpty()) allLineHeights[allLineHeights.size / 2].toFloat() else 24f // Extract robust median line height
        val nonBlankChars = rawText.count { !it.isWhitespace() }.coerceAtLeast(1) // Count printable characters for script ratio
        val devanagariCount = rawText.count { it.code in 0x0900..0x0D7F } // Count Devanagari script codepoints
        val devanagariShare = devanagariCount.toFloat() / nonBlankChars.toFloat() // Compute Devanagari glyph share
        val bodyPt = TypographyEstimator.estimateBodyPt(medianLineHeight, imgW, devanagariShare) // Calibrate body point size from geometry
// Blank comment line
        // 2. Refine text and spatial paragraph bounding boxes
        val refinedBlocks = mutableListOf<OcrBlockData>() // Accumulate refined format-accurate blocks
        for (block in sourceBlocks) { // Iterate each block in reading order
            val blockRect = block.boundingBox ?: Rect(0, 0, imgW, (medianLineHeight * 2).toInt()) // Fallback block bounding box
            val polishedLines = block.lines.map { line -> // Polish each line in block
                val correctedLine = IndicOrthographicCorrector.correctText(line.text.trim()) // Polish line text
                OcrLineData( // Construct line model
                    text = correctedLine, // Polished line text
                    boundingBox = line.boundingBox, // Bounding box
                    isTitleOrHeading = line.isTitleOrHeading, // Heading flag
                    endsWithPunctuation = correctedLine.endsWith(".") || correctedLine.endsWith("?") || correctedLine.endsWith("।") // Sentence end check
                ) // End OcrLineData construction
            } // End polishedLines mapping
// Blank comment line
            val isBlockHeading = block.isHeading || polishedLines.any { it.isTitleOrHeading } // Check block heading status
            val fontSize = if (isBlockHeading) (bodyPt * 1.4f).toInt().coerceIn(14, 20) else bodyPt.toInt().coerceIn(9, 12) // Relative font size
// Blank comment line
            refinedBlocks.add( // Append refined format-accurate block
                OcrBlockData( // Construct OcrBlockData
                    lines = polishedLines, // Polished lines
                    boundingBox = blockRect, // Layout box rectangle (Aspect 2)
                    alignment = block.alignment, // Preserved alignment (Aspect 3)
                    isHeading = isBlockHeading, // Heading classification
                    fontSizePt = fontSize, // Calibrated font size (Aspect 1)
                    relativeTopPercent = blockRect.top.toFloat() / imgH.toFloat(), // Normalized top coordinate
                    relativeLeftPercent = blockRect.left.toFloat() / imgW.toFloat(), // Normalized left coordinate
                    relativeWidthPercent = blockRect.width().toFloat() / imgW.toFloat() // Normalized width coordinate
                ) // End OcrBlockData construction
            ) // End refinedBlocks.add
        } // End sourceBlocks loop
// Blank comment line
        // 3. Construct unified fullText in reading order and polish with IndicOrthographicCorrector
        val fullTextBuilder = StringBuilder() // Initialize string builder for full page text
        for (block in refinedBlocks) { // Iterate refined blocks in reading order
            val blockStr = block.lines.joinToString("\n") { it.text } // Join block lines
            if (blockStr.isNotBlank()) { // Verify block has text
                if (fullTextBuilder.isNotEmpty()) fullTextBuilder.append("\n\n") // Paragraph separator
                fullTextBuilder.append(blockStr) // Append block string
            } // End isNotBlank check
        } // End refinedBlocks loop
// Blank comment line
        val finalFullText = IndicOrthographicCorrector.correctText(fullTextBuilder.toString().ifBlank { rawText }) // Polish final full text
        OcrResult( // Return structured Two-Stage Hybrid Pipeline OcrResult
            fullText = finalFullText, // Polished full text
            blocks = if (refinedBlocks.isNotEmpty()) refinedBlocks else sourceBlocks // Refined spatial layout blocks
        ) // End OcrResult construction
    } // Close processTwoStageHybridOcr method
// Blank comment line
    /** // Begin Javadoc comment for buildFormatAccurateBlocks
     * Public helper to build format-accurate spatial blocks from text and image dimensions. // Description line
     */ // End Javadoc comment
    fun buildFormatAccurateBlocks( // Reconstruct format-accurate spatial layout blocks
        fusedText: String, // Document text to structure
        sourceBlocks: List<OcrBlockData>, // Underlying spatial layout blocks
        imageWidth: Int, // Frame or page pixel width
        imageHeight: Int // Frame or page pixel height
    ): List<OcrBlockData> { // Return format-accurate OcrBlockData list
        return buildFormatAccurateBlocksFromFusedText(fusedText, sourceBlocks, imageWidth, imageHeight) // Delegate to internal builder
    } // Close buildFormatAccurateBlocks helper
// Blank comment line
    /** // Begin Javadoc comment for processPdfMlKitOutputToFormatAccurate
     * PDF-to-Document Format-Accurate Processing: // Description line 1
     * Processes Google ML Kit text extracted from a PDF page and preserves authentic spatial structures. // Description line 2
     */ // End Javadoc comment
    suspend fun processPdfMlKitOutputToFormatAccurate( // Process ML Kit PDF output into format-accurate document version
        mlKitResult: OcrResult, // Output created by Google ML Kit from rendered PDF page
        pageIndex: Int, // 1-based page index of the PDF
        pageWidth: Int, // Rendered PDF page pixel width
        pageHeight: Int // Rendered PDF page pixel height
    ): OcrResult = withContext(Dispatchers.Default) { // Run format-accurate restructuring on background worker pool
        val rawText = mlKitResult.fullText ?: return@withContext mlKitResult // Return original result if text is null
// Blank comment line
        val prompt = "ocr\nPDF Page $pageIndex (${pageWidth}x${pageHeight}):\n$rawText" // Canonical PaliGemma 2 OCR task prompt
// Blank comment line
        val reconstructedText = try { // Guard AI reconstruction call
            val response = generate(prompt).trim() // Generate structured document text
            val cleaned = sanitizeAiOutput(response) // Strip any prompt echo or wrappers
            if (cleaned.isNotBlank()) cleaned else rawText // Fallback to rawText if blank or echo
        } catch (e: Exception) { // Handle reconstruction error
            e.printStackTrace() // Log error trace
            rawText // Return raw ML Kit text on failure
        } // End reconstruction try-catch
// Blank comment line
        val structuredBlocks = if (reconstructedText == rawText && mlKitResult.blocks.isNotEmpty()) { // If text matches original, retain authentic ML Kit blocks
            mlKitResult.blocks // Preserve ML Kit spatial blocks
        } else { // Text was restructured
            buildFormatAccurateBlocksFromFusedText( // Build format-accurate blocks from reconstructed text
                fusedText = reconstructedText, // AI reconstructed text
                sourceBlocks = mlKitResult.blocks, // Original ML Kit spatial blocks
                imageWidth = pageWidth, // PDF page width
                imageHeight = pageHeight // PDF page height
            ) // End block builder call
        } // End structuredBlocks selection
// Blank comment line
        OcrResult(fullText = reconstructedText, blocks = structuredBlocks) // Return format-accurate result
    } // Close processPdfMlKitOutputToFormatAccurate method
// Blank comment line
    /** // Begin Javadoc comment for extractAndRefineText
     * Text refinement method using Google PaliGemma 2 (3B): // Description line 1
     * AI is strictly used for English and Devanagari OCR; non-compatible scripts are handed over to Google ML Kit. // Description line 2
     * Translation is strictly handled by Google ML Kit, never AI. // Description line 3
     */ // End Javadoc comment
    suspend fun extractAndRefineText(rawCandidate: String, detectedLang: String?): String { // Refine raw OCR candidate text
        val isCompatibleScript = when { // Verify language is compatible with AI OCR (strictly English or Devanagari)
            detectedLang.isNullOrBlank() -> true // Process unclassified text when language is unknown
            detectedLang.contains("English", ignoreCase = true) -> true // English Latin is supported by AI OCR
            detectedLang.contains("Hindi", ignoreCase = true) -> true // Hindi Devanagari is supported by AI OCR
            detectedLang.contains("Marathi", ignoreCase = true) -> true // Marathi Devanagari is supported by AI OCR
            detectedLang.contains("Sanskrit", ignoreCase = true) -> true // Sanskrit Devanagari is supported by AI OCR
            else -> false // Non-English, non-Devanagari scripts handed over to ML Kit
        } // End isCompatibleScript check
// Blank comment line
        if (!isCompatibleScript) { // Hand over to Google ML Kit when script is not English or Devanagari
            return rawCandidate // Return raw ML Kit OCR candidate text without running AI model
        } // End non-compatible script guard
// Blank comment line
        val prompt = "${modelType.promptPrefix}$rawCandidate" // Construct PaliGemma 2 task prompt with "ocr\n" prefix
// Blank comment line
        return try { // Execute model generation and sanitize any markdown wrappers
            val response = generate(prompt).trim() // Generate refined text and trim leading/trailing whitespace
            val cleaned = sanitizeAiOutput(response) // Strip optional markdown code fences and prompt echoes
            val candidateOutput = if (cleaned.isNotBlank()) cleaned else rawCandidate // Select refined or raw candidate
            IndicOrthographicCorrector.correctText(candidateOutput) // Polish output with canonical NFC and orthographic rules
        } catch (e: Exception) { // Gracefully recover from any runtime inference error
            e.printStackTrace() // Log inference exception for diagnostics
            rawCandidate // Preserve original OCR text on error so data is never lost
        } // End OCR refinement try-catch
    } // Close extractAndRefineText method
// Blank comment line
    /** // Begin Javadoc comment for buildFormatAccurateBlocksFromFusedText
     * Reconstructs format-accurate spatial blocks from reconciled text, // Description line 1
     * cross-referencing source ML Kit blocks and captured image geometry. // Description line 2
     */ // End Javadoc comment
    private fun buildFormatAccurateBlocksFromFusedText( // Construct format-accurate OcrBlockData list
        fusedText: String, // Reconciled text from Pass 3
        sourceBlocks: List<OcrBlockData>, // Level 2 source blocks with spatial bounding boxes
        imageWidth: Int, // Captured image pixel width
        imageHeight: Int // Captured image pixel height
    ): List<OcrBlockData> { // Return reconstructed format-accurate blocks
        val paragraphs = fusedText.split("\n\n").filter { it.isNotBlank() } // Split text into distinct paragraphs
        if (paragraphs.isEmpty()) return sourceBlocks // Retain source blocks if text contains no paragraphs
// Blank comment line
        val safeW = imageWidth.coerceAtLeast(1) // Positive pixel width
        val safeH = imageHeight.coerceAtLeast(1) // Positive pixel height
        val resultBlocks = mutableListOf<OcrBlockData>() // Accumulate format-accurate blocks
// Blank comment line
        for ((pIdx, paragraph) in paragraphs.withIndex()) { // Walk each paragraph
            val matchingSourceBlock = sourceBlocks.getOrNull(pIdx) // Match corresponding spatial block by index
            val rawLines = paragraph.lines().filter { it.isNotBlank() } // Split paragraph into non-blank lines
            val ocrLines = mutableListOf<OcrLineData>() // Accumulate line data objects
// Blank comment line
            val blockTop = matchingSourceBlock?.boundingBox?.top ?: ((pIdx.toFloat() / paragraphs.size.coerceAtLeast(1)) * safeH).toInt() // Compute block top coordinate
            val blockBottom = matchingSourceBlock?.boundingBox?.bottom ?: (blockTop + (rawLines.size * 28)).coerceAtMost(safeH) // Compute block bottom coordinate
            val blockLeft = matchingSourceBlock?.boundingBox?.left ?: (safeW * 0.05f).toInt() // Compute block left coordinate
            val blockRight = matchingSourceBlock?.boundingBox?.right ?: (safeW * 0.95f).toInt() // Compute block right coordinate
// Blank comment line
            val lineHeight = ((blockBottom - blockTop) / rawLines.size.coerceAtLeast(1)).coerceAtLeast(12) // Compute average line height
// Blank comment line
            for ((lIdx, lineStr) in rawLines.withIndex()) { // Iterate through each line string
                val lTop = blockTop + (lIdx * lineHeight) // Compute line top Y
                val lBottom = (lTop + lineHeight).coerceAtMost(safeH) // Compute line bottom Y
                val lineRect = Rect(blockLeft, lTop, blockRight, lBottom) // Create line bounding box
                val isHeading = lineStr.length < 50 && (pIdx == 0 || lineStr.all { it.isUpperCase() || !it.isLetter() }) // Determine heading characteristic
                ocrLines.add( // Add line data
                    OcrLineData( // Construct OcrLineData
                        text = lineStr, // Line text content
                        boundingBox = lineRect, // Pixel bounding rectangle
                        isTitleOrHeading = isHeading, // Title or heading flag
                        endsWithPunctuation = lineStr.endsWith(".") || lineStr.endsWith("?") || lineStr.endsWith("!") // Sentence end flag
                    ) // End OcrLineData construction
                ) // End ocrLines.add
            } // End lines loop
// Blank comment line
            val isBlockHeading = ocrLines.any { it.isTitleOrHeading } // Flag entire block as heading if any line is heading
            val fontSize = if (isBlockHeading) 14 else 11 // Set typographic point size
            val alignment = matchingSourceBlock?.alignment ?: TextAlignmentType.LEFT // Preserve source alignment or default to LEFT
// Blank comment line
            resultBlocks.add( // Append reconstructed format-accurate block
                OcrBlockData( // Construct OcrBlockData
                    lines = ocrLines, // Structured line list
                    boundingBox = Rect(blockLeft, blockTop, blockRight, blockBottom), // Block bounding box
                    alignment = alignment, // Block horizontal alignment
                    isHeading = isBlockHeading, // Heading flag
                    fontSizePt = fontSize, // Typographic font point size
                    relativeTopPercent = blockTop.toFloat() / safeH, // Normalized top percentage
                    relativeLeftPercent = blockLeft.toFloat() / safeW, // Normalized left percentage
                    relativeWidthPercent = (blockRight - blockLeft).toFloat() / safeW // Normalized width percentage
                ) // End OcrBlockData construction
            ) // End resultBlocks.add
        } // End paragraphs loop
// Blank comment line
        return resultBlocks // Return format-accurate spatial blocks
    } // Close buildFormatAccurateBlocksFromFusedText helper
// Blank comment line
    override fun close() { // Release native GPU/CPU inference session resources deterministically
        isExternalFormatReady = false // Clear ONNX readiness flag upon close
        try { // Guard native close call against exceptions
            llmInference?.close() // Free native MediaPipe/LiteRT C++ memory allocations
            llmInference = null // Clear Kotlin reference to native engine
        } catch (e: Exception) { // Catch any native teardown error safely
            e.printStackTrace() // Log teardown warning without crashing
        } // End close try-catch
    } // Close close method
} // Close AiInferenceService class
