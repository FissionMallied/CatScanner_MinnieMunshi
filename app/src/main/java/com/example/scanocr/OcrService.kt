package com.example.scanocr // Declare the root package namespace for the ScanOCR application

import android.content.Context // Keep optional Android Context constructor parameter for caller compatibility
import android.graphics.Bitmap // Import Android Bitmap class representing pixel buffers for OCR input
import android.media.Image // Import Android hardware Image for zero-allocation live preview frame recognition
import android.util.Log // Import Log for per-page OCR trace diagnostics
import com.example.scanocr.conversion.IndicOrthographicCorrector // Import Indic orthographic corrector for Devanagari ligatures and lexicon disambiguation
import com.example.scanocr.data.OcrBlockData // Import spatial paragraph/block layout model used for document reconstruction
import com.example.scanocr.data.OcrLineData // Import line-level text and bounding-box layout model
import com.example.scanocr.data.TextAlignmentType // Import horizontal paragraph alignment classification enum
import com.example.scanocr.ocr.DevanagariTextQuality // Import Devanagari akshara well-formedness scorer
import com.example.scanocr.ocr.OcrEngineSource // Import canonical engine attribution constants
import com.example.scanocr.ocr.OcrPipelineTrace // Import per-page OCR trace diagnostics
import com.google.mlkit.vision.common.InputImage // Import ML Kit InputImage wrapper used by on-device vision recognizers
import com.google.mlkit.vision.text.TextRecognition // Import ML Kit TextRecognition factory entry point
import com.google.mlkit.vision.text.TextRecognizer // Import ML Kit TextRecognizer client interface
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions // Import Devanagari recognizer options for Hindi, Marathi, and Sanskrit
import com.google.mlkit.vision.text.latin.TextRecognizerOptions // Import Latin recognizer options for English and Western scripts
import java.text.Normalizer // Import Unicode Normalizer for canonical NFC composition of Indic vowel matras and nuktas
import kotlin.coroutines.resume // Import coroutine continuation resume function for async callback bridging
import kotlin.math.abs // Import fast floating-point absolute value function for alignment centering math
import kotlinx.coroutines.Dispatchers // Import coroutine thread dispatchers for CPU preprocessing and IO inference
import kotlinx.coroutines.async // Import async coroutine builder to run Latin and Devanagari recognizers in parallel
import kotlinx.coroutines.coroutineScope // Import structured concurrency scope to await parallel recognizer jobs safely
import kotlinx.coroutines.suspendCancellableCoroutine // Import cancellable coroutine bridge for Google Play Tasks callbacks
import kotlinx.coroutines.withContext // Import coroutine context switcher for thread offloading

/**
 * OCR execution mode controlling which on-device ML Kit script recognizer pipeline is selected.
 */
enum class OcrMode { // Declare enum listing supported OCR recognition modes
    AUTO, // Run parallel Devanagari and Latin recognition with automatic multi-script language detection
    ENGLISH, // Run only the Latin script ML Kit text recognizer
    HINDI, // Run only the Devanagari script ML Kit text recognizer
    OFF // Disable OCR text extraction while retaining backward API compatibility
} // Close OcrMode enum class

/**
 * Structured OCR output combining normalized full-page text, spatial paragraph layout blocks,
 * preprocessed coordinate dimensions, and per-page multi-engine pipeline trace diagnostics.
 */
data class OcrResult( // Declare immutable data carrier returned by detailed OCR operations
    val fullText: String?, // Hold canonical NFC-normalized full page text or null when no text is detected
    val blocks: List<OcrBlockData> = emptyList(), // Hold ordered spatial paragraph blocks with typography and alignment metadata
    val imageWidth: Int = 0, // Width in pixels of the coordinate space used by block/line bounding boxes
    val imageHeight: Int = 0, // Height in pixels of the coordinate space used by block/line bounding boxes
    val trace: OcrPipelineTrace? = null // Optional OCR stage telemetry (ML Kit + optional <2 GB Vision VLM)
) // Close OcrResult data class

/**
 * OcrService executes 100% on-device text recognition and native spatial paragraph extraction
 * using Google ML Kit (Devanagari + Latin) with OpenCV Lab shadow-flattening and real per-line
 * confidence scoring. Native ML Kit paragraph blocks are preserved intact for format-accurate Word
 * document reconstruction without fragmented line boxes.
 */
class OcrService( // Declare service class encapsulating ML Kit Devanagari & Latin recognizers
    @Suppress("UNUSED_PARAMETER")
    private val context: Context? = null // Optional Context kept for backward constructor compatibility
) { // Open OcrService class body

    private val imageProcessor = ImageProcessor() // Instantiate ImageProcessor used for resolution capping and contrast preprocessing

    @Volatile // Ensure cross-thread memory visibility of English recognizer initialization flag
    private var englishInitialized = false // Track whether lazy englishRecognizer has actually been instantiated

    @Volatile // Ensure cross-thread memory visibility of Devanagari recognizer initialization flag
    private var hindiInitialized = false // Track whether lazy hindiRecognizer has actually been instantiated

    private val englishRecognizer: TextRecognizer by lazy { // Lazily create Latin ML Kit recognizer only when first requested
        val client = TextRecognition.getClient(TextRecognizerOptions.Builder().build()) // Build native ML Kit Latin text recognizer client
        englishInitialized = true // Mark Latin recognizer as initialized so close() knows to release it
        client // Return the initialized Latin TextRecognizer instance
    } // Close lazy delegate for englishRecognizer

    private val hindiRecognizer: TextRecognizer by lazy { // Lazily create Devanagari ML Kit recognizer only when first requested
        val client = TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()) // Build native ML Kit Devanagari text recognizer client
        hindiInitialized = true // Mark Devanagari recognizer as initialized so close() knows to release it
        client // Return the initialized Devanagari TextRecognizer instance
    } // Close lazy delegate for hindiRecognizer

    /**
     * Fast live preview language identification directly from CameraX ImageProxy hardware Image (zero-Bitmap allocation).
     * Runs asynchronously on background thread and delivers detected language via callback.
     */
    fun quickDetectLanguageFromPreview( // Run low-latency script detection on live camera frame without Bitmap allocation
        mediaImage: Image, // Live hardware camera frame from ImageProxy.image
        rotationDegrees: Int, // Frame sensor-to-display rotation angle in degrees
        onComplete: () -> Unit = {}, // Callback when ML Kit processing finishes to release camera frame safely
        onDetected: (DetectedLanguage) -> Unit // Completion callback delivering detected document language
    ) { // Begin quickDetectLanguageFromPreview method
        try { // Guard ML Kit InputImage creation and asynchronous processing
            val inputImage = InputImage.fromMediaImage(mediaImage, rotationDegrees) // Wrap camera hardware Image directly in InputImage
            hindiRecognizer.process(inputImage) // Run Devanagari recognizer first (covers Hindi & Marathi & Indic scripts)
                .addOnSuccessListener { visionText -> // Handle recognition success
                    val text = visionText.text // Extract recognized text string
                    if (text.isNotBlank()) { // Proceed only when text characters were observed in frame
                        val detected = LanguageDetector.detectFromScriptAndText(text) // Run fast Unicode script and vocabulary detection
                        if (detected != DetectedLanguage.UNKNOWN) { // Deliver result when script is confidently identified
                            onDetected(detected) // Invoke caller callback with detected language
                            onComplete() // Signal completion to release hardware frame buffer
                            return@addOnSuccessListener // Deliver detected language and finish
                        } // Close non-UNKNOWN guard
                    } // Close non-blank text guard
                    englishRecognizer.process(inputImage) // Run Latin recognizer for English
                        .addOnSuccessListener { engText -> // Handle Latin recognition success
                            val engString = engText.text // Extract Latin text string
                            if (engString.isNotBlank()) { // Verify Latin text was observed
                                val detectedEng = LanguageDetector.detectFromScriptAndText(engString) // Run script check on Latin text
                                if (detectedEng != DetectedLanguage.UNKNOWN) { // Verify language is identified
                                    onDetected(detectedEng) // Invoke callback with English or other detected language
                                } // Close non-UNKNOWN guard
                            } // Close non-blank text guard
                        } // Close Latin onSuccessListener
                        .addOnCompleteListener { // Run on completion of Latin recognition
                            onComplete() // Signal completion to release hardware frame buffer
                        } // Close Latin onCompleteListener
                } // Close Devanagari onSuccessListener
                .addOnFailureListener { // Handle Devanagari failure
                    englishRecognizer.process(inputImage) // Fall back to Latin recognizer
                        .addOnSuccessListener { engText -> // Handle Latin recognition success
                            val engString = engText.text // Extract Latin text string
                            if (engString.isNotBlank()) { // Verify Latin text was observed
                                val detectedEng = LanguageDetector.detectFromScriptAndText(engString) // Run script check on Latin text
                                if (detectedEng != DetectedLanguage.UNKNOWN) { // Verify language is identified
                                    onDetected(detectedEng) // Invoke callback with English or other detected language
                                } // Close non-UNKNOWN guard
                            } // Close non-blank text guard
                        } // Close Latin fallback onSuccessListener
                        .addOnCompleteListener { // Run on completion of Latin fallback
                            onComplete() // Signal completion to release hardware frame buffer
                        } // Close Latin fallback onCompleteListener
                } // Close Devanagari onFailureListener
        } catch (_: Exception) { // Ignore transient hardware image errors
            onComplete() // Guarantee onComplete is called on synchronous exception
        } // Close try-catch block
    } // Close quickDetectLanguageFromPreview method

    /**
     * Fast language identification from a Bitmap by downscaling to max 512px.
     * Takes ~10ms on background CPU thread and frees temporary bitmap immediately.
     */
    suspend fun quickDetectLanguageFromBitmap(bitmap: Bitmap): DetectedLanguage = withContext(Dispatchers.Default) { // Run fast downscaled OCR language probe
        val maxDim = maxOf(bitmap.width, bitmap.height) // Determine largest source dimension
        val scale = if (maxDim > 512) 512f / maxDim else 1f // Compute downscale factor to cap at 512px
        val scaledBmp = if (scale < 1.0f) { // Scale down to 512px if source is larger
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true) // Downscale bitmap
        } else { // Source is already small
            bitmap // Reuse bitmap directly
        } // Close scaling conditional

        try { // Guarantee scaled bitmap is recycled
            val inputImage = InputImage.fromBitmap(scaledBmp, 0) // Wrap downscaled bitmap in ML Kit InputImage
            val hindiText = suspendCancellableCoroutine<String?> { cont -> // Bridge Devanagari ML Kit Task into coroutine
                hindiRecognizer.process(inputImage) // Run Devanagari recognition on downscaled image
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) } // Deliver recognized Devanagari text
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) } // Deliver null on error
            } // Close Devanagari coroutine bridge
            if (!hindiText.isNullOrBlank()) { // Check if text was extracted by Devanagari recognizer
                val detected = LanguageDetector.detectFromScriptAndText(hindiText) // Detect language from Devanagari script
                if (detected != DetectedLanguage.UNKNOWN) { // Return detected Indian language immediately
                    return@withContext detected // Yield detected language
                } // Close non-UNKNOWN guard
            } // Close hindiText non-blank guard

            val englishText = suspendCancellableCoroutine<String?> { cont -> // Bridge Latin ML Kit Task into coroutine
                englishRecognizer.process(inputImage) // Run Latin recognition on downscaled image
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) } // Deliver recognized Latin text
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) } // Deliver null on error
            } // Close Latin coroutine bridge
            if (!englishText.isNullOrBlank()) { // Check if text was extracted by Latin recognizer
                LanguageDetector.detectFromScriptAndText(englishText) // Detect language from Latin script
            } else { // Blank image
                DetectedLanguage.UNKNOWN // Return UNKNOWN
            } // Close englishText check
        } finally { // Cleanup
            if (scaledBmp !== bitmap && !scaledBmp.isRecycled) { // Check if scaled bitmap was a temporary allocation
                scaledBmp.recycle() // Recycle temporary scaled bitmap immediately
            } // Close recycle check
        } // Close try-finally block
    } // Close quickDetectLanguageFromBitmap method

    /**
     * Performs automatic parallel OCR across Devanagari and Latin models while preprocessing the source
     * bitmap only ONCE on Dispatchers.Default and recycling the temporary preprocessed bitmap immediately after use.
     */
    suspend fun recognizeTextDetailedAuto(bitmap: Bitmap): Pair<OcrResult, DetectedLanguage> { // Run concurrent dual-script OCR and language identification
        val (preprocessedBitmap, inputImage) = withContext(Dispatchers.Default) { // Offload bitmap scaling, grayscale contrast filter, and InputImage wrapping to CPU pool once
            val prepared = try { // Guard preprocessing so any unexpected graphics failure falls back to raw source bitmap
                imageProcessor.prepareForOcr(bitmap) // Downscale to <=2048px and boost grayscale contrast once for both recognizers
            } catch (e: Exception) { // Catch any bitmap allocation or canvas exception during preprocessing
                bitmap // Fall back safely to the caller's original bitmap
            } // Close preprocessing try-catch expression
            val image = InputImage.fromBitmap(prepared, 0) // Wrap the single preprocessed bitmap into one shared ML Kit InputImage at 0-degree rotation
            Pair(prepared, image) // Return both the prepared bitmap reference and shared InputImage from CPU context
        } // Close Dispatchers.Default preprocessing block

        val imgWidth = preprocessedBitmap.width // Capture preprocessed pixel width once before launching parallel inference coroutines
        val imgHeight = preprocessedBitmap.height // Capture preprocessed pixel height once before launching parallel inference coroutines
        var inferenceFinished = false // Track whether all native recognizers finished reading preprocessedBitmap pixels

        try { // Ensure temporary preprocessedBitmap is recycled in finally after ML Kit completes
            val (hindiResult, englishResult) = coroutineScope { // Open structured coroutine scope to execute Devanagari and Latin recognizers concurrently
                val hindiDeferred = async(Dispatchers.IO) { // Launch Devanagari ML Kit recognizer asynchronously on IO pool
                    runRecognizerOnInputImage(inputImage, imgWidth, imgHeight, hindiRecognizer) // Run Devanagari model on shared InputImage
                } // Close Devanagari async job
                val englishDeferred = async(Dispatchers.IO) { // Launch Latin ML Kit recognizer asynchronously on IO pool
                    runRecognizerOnInputImage(inputImage, imgWidth, imgHeight, englishRecognizer) // Run Latin model on shared InputImage
                } // Close Latin async job
                val hRes = hindiDeferred.await() // Await completion of the Devanagari OCR recognition task
                val eRes = englishDeferred.await() // Await completion of the Latin OCR recognition task
                Pair(hRes, eRes) // Return paired Devanagari and Latin OCR results from coroutineScope
            } // Close concurrent coroutineScope block

            val hindiText = hindiResult.fullText?.trim() ?: "" // Extract trimmed Devanagari text string or empty string if null
            val englishText = englishResult.fullText?.trim() ?: "" // Extract trimmed Latin text string or empty string if null

            var devanagariCount = 0 // Initialize counter for Devanagari codepoints recognized by the Hindi/Marathi model
            for (i in 0 until hindiText.length) { // Loop over Hindi recognizer text by primitive index without boxing Characters
                val code = hindiText[i].code // Read integer Unicode codepoint at current character position
                if (code in 0x0900..0x097F || code in 0xA8E0..0xA8FF) { // Check fast integer codepoint ranges for Devanagari and Devanagari Extended blocks
                    devanagariCount++ // Increment Devanagari glyph count
                } // Close Devanagari range check
            } // Close Devanagari counting loop

            var latinCount = 0 // Initialize counter for ASCII Latin letters recognized by the English/Latin model
            for (i in 0 until englishText.length) { // Loop over English recognizer text by primitive index without boxing Characters
                val code = englishText[i].code // Read integer Unicode codepoint at current character position
                if (code in 0x0041..0x005A || code in 0x0061..0x007A) { // Check fast integer codepoint ranges for uppercase A-Z and lowercase a-z
                    latinCount++ // Increment Latin alphabetic character count
                } // Close Latin range check
            } // Close Latin counting loop

            val chosenResult: OcrResult // Declare holder for the winning recognizer's spatial OcrResult
            val textForDetection: String // Declare holder for the text string passed into LanguageDetector

            if (devanagariCount > 0 && devanagariCount >= latinCount * 0.4) { // Prefer Devanagari result when significant Indic glyphs exist relative to Latin noise
                chosenResult = hindiResult // Select Devanagari spatial blocks and full text as winning result
                textForDetection = hindiText // Use Devanagari text for Marathi vs Hindi language identification
            } else if (latinCount > 0) { // Otherwise select Latin result when recognizable Latin characters are present
                chosenResult = englishResult // Select Latin spatial blocks and full text as winning result
                textForDetection = englishText // Use Latin text for language identification
            } else { // Fall back when text consists only of numbers, punctuation, or non-Latin/non-Devanagari symbols
                chosenResult = if (hindiText.length > englishText.length) hindiResult else englishResult // Pick whichever recognizer extracted more raw characters
                textForDetection = chosenResult.fullText ?: "" // Extract non-null string from chosen fallback result for language detection
            } // Close recognizer winner selection branches

            val detectedLang = if (textForDetection.isNotBlank()) { // Run language identification only when extracted text contains non-whitespace characters
                LanguageDetector.detectLanguage(textForDetection) // Detect exact language across English, Hindi, Marathi, Gujarati, Bangla, Kannada, Tamil, and Telugu
            } else { // Skip language detector when no text was extracted from the page
                DetectedLanguage.UNKNOWN // Report UNKNOWN language for blank or graphic-only pages
            } // Close language identification conditional expression

            val allLines = chosenResult.blocks.flatMap { it.lines }
            val meanConf = if (allLines.isNotEmpty()) allLines.map { it.confidence }.average().toFloat() else 0f
            val trace = OcrPipelineTrace(mlKitLineCount = allLines.size, meanConfidence = meanConf)
            Log.i(
                "ScanOCR_Pipeline",
                "Stage 1 (MLKit): blocks=${chosenResult.blocks.size}, lines=${trace.mlKitLineCount}, " +
                    "meanConf=${String.format(java.util.Locale.US, "%.2f", trace.meanConfidence)}, lang=${detectedLang.displayName}"
            )
            inferenceFinished = true // All native inference complete; temporary bitmap can now be safely recycled
            return Pair(chosenResult.copy(trace = trace), detectedLang)
        } finally { // Execute deterministic memory cleanup after parallel recognizer tasks conclude
            if (inferenceFinished && preprocessedBitmap !== bitmap && !preprocessedBitmap.isRecycled) { // Verify bitmap is a distinct temporary copy and native inference is done
                preprocessedBitmap.recycle() // Immediately free native pixel memory instead of waiting for garbage collection
            } // Close temporary bitmap recycle guard
        } // Close try-finally block around parallel ML Kit inference
    } // Close recognizeTextDetailedAuto suspending function

    /**
     * Recognizes plain full-page text string from a bitmap using the requested OCR mode.
     */
    suspend fun recognizeText(bitmap: Bitmap, mode: OcrMode = OcrMode.AUTO): String? { // Provide simple String-returning convenience overload
        if (mode == OcrMode.AUTO) { // Check whether caller requested automatic dual-model recognition
            return recognizeTextDetailedAuto(bitmap).first.fullText // Delegate to auto pipeline and return its normalized fullText string
        } // Close AUTO mode branch
        return recognizeTextDetailed(bitmap, mode).fullText // Delegate explicit ENGLISH, HINDI, or OFF mode to detailed recognizer and return fullText
    } // Close recognizeText suspending function

    /**
     * Recognizes text together with rich spatial paragraph blocks, line alignments, and typography metrics.
     */
    suspend fun recognizeTextDetailed(bitmap: Bitmap, mode: OcrMode): OcrResult { // Run spatial OCR for a specific OcrMode
        if (mode == OcrMode.OFF) return OcrResult(null, emptyList()) // Return empty OcrResult immediately when OCR mode is OFF
        if (mode == OcrMode.AUTO) return recognizeTextDetailedAuto(bitmap).first // Delegate AUTO mode to the optimized single-preprocess parallel pipeline

        val (preprocessedBitmap, inputImage) = withContext(Dispatchers.Default) { // Preprocess bitmap once on CPU dispatcher before IO inference
            val prepared = try { // Guard bitmap contrast preprocessing against unexpected graphics errors
                imageProcessor.prepareForOcr(bitmap) // Downscale and enhance grayscale contrast for optimal glyph edge clarity
            } catch (e: Exception) { // Fall back if preprocessing throws an exception
                bitmap // Reuse original caller bitmap safely
            } // Close preprocessing try-catch expression
            val image = InputImage.fromBitmap(prepared, 0) // Create ML Kit InputImage wrapper at 0-degree rotation
            Pair(prepared, image) // Return prepared bitmap and InputImage pair
        } // Close Dispatchers.Default preprocessing block

        val imgWidth = preprocessedBitmap.width // Read preprocessed bitmap width before running recognizer
        val imgHeight = preprocessedBitmap.height // Read preprocessed bitmap height before running recognizer
        var inferenceFinished = false // Track completion of native ML Kit inference before recycling temporary bitmap

        return try { // Execute single-model ML Kit recognition and guarantee bitmap cleanup afterward
            withContext(Dispatchers.IO) { // Run ML Kit recognizer task bridging on IO dispatcher
                val recognizer = when (mode) { // Select the requested ML Kit TextRecognizer client
                    OcrMode.ENGLISH -> englishRecognizer // Use lazy Latin text recognizer for ENGLISH mode
                    OcrMode.HINDI -> hindiRecognizer // Use lazy Devanagari text recognizer for HINDI mode
                    OcrMode.AUTO -> englishRecognizer // Unreachable due to early AUTO guard above, kept for exhaustive when
                    OcrMode.OFF -> return@withContext OcrResult(null, emptyList()) // Return empty result if OFF
                } // Close recognizer selection when expression
                val result = runRecognizerOnInputImage(inputImage, imgWidth, imgHeight, recognizer) // Run ML Kit inference and spatial layout extraction
                val allLines = result.blocks.flatMap { it.lines }
                val meanConf = if (allLines.isNotEmpty()) allLines.map { it.confidence }.average().toFloat() else 0f
                val trace = OcrPipelineTrace(mlKitLineCount = allLines.size, meanConfidence = meanConf)
                inferenceFinished = true // Mark native inference complete so temporary bitmap can be safely recycled
                result.copy(trace = trace) // Return extracted OcrResult with native ML Kit spatial blocks intact
            } // Close Dispatchers.IO block
        } finally { // Clean up temporary preprocessed bitmap if one was allocated
            if (inferenceFinished && preprocessedBitmap !== bitmap && !preprocessedBitmap.isRecycled) { // Check that prepared bitmap is a distinct unrecycled temporary copy
                preprocessedBitmap.recycle() // Free native bitmap memory immediately
            } // Close recycle check
        } // Close try-finally block
    } // Close recognizeTextDetailed suspending function

    /**
     * Shared internal helper that executes a specific ML Kit TextRecognizer on a pre-built InputImage
     * and extracts paragraphs, alignments, heading flags, and font sizes with zero intermediate list allocations.
     */
    private suspend fun runRecognizerOnInputImage( // Execute ML Kit vision inference and convert TextBlocks into OcrResult
        inputImage: InputImage, // Shared pre-constructed ML Kit InputImage frame
        rawWidth: Int, // Width of the preprocessed image in pixels for relative layout coordinates
        rawHeight: Int, // Height of the preprocessed image in pixels for relative layout coordinates
        recognizer: TextRecognizer // Target ML Kit TextRecognizer client (Latin or Devanagari)
    ): OcrResult { // Return structured OcrResult never throwing to caller
        return try { // Catch any unexpected synchronous or coroutine exceptions from ML Kit
            suspendCancellableCoroutine { continuation -> // Bridge callback-based ML Kit Task into a suspending coroutine
                recognizer.process(inputImage) // Submit InputImage to ML Kit native text recognition engine
                    .addOnSuccessListener { visionText -> // Handle successful text recognition result from ML Kit
                        val rawText = visionText.text // Read raw concatenated page text recognized by ML Kit
                        val fullText = if (rawText.isBlank()) { // Check whether recognized page text is empty or whitespace-only
                            null // Normalize blank recognition output to null
                        } else { // When non-blank text is present
                            IndicOrthographicCorrector.correctText(rawText) // Apply Indic orthographic correction and canonical Unicode NFC
                        } // Close fullText normalization conditional

                        val imageWidth = rawWidth.coerceAtLeast(1) // Clamp image width to at least 1px to prevent division by zero
                        val imageHeight = rawHeight.coerceAtLeast(1) // Clamp image height to at least 1px to prevent division by zero
                        val textBlocks = visionText.textBlocks // Obtain list of detected spatial paragraph blocks from ML Kit

                        val allLineHeights = ArrayList<Int>() // Collect every line height so the robust median body size can be derived
                        var totalHeightSum = 0L // Initialize primitive accumulator for summing all line bounding-box heights across page
                        var totalHeightCount = 0 // Initialize primitive counter for number of lines with valid bounding boxes
                        for (bIdx in 0 until textBlocks.size) { // Iterate over blocks by primitive index without allocating flatMap lists
                            val blockLines = textBlocks[bIdx].lines // Access lines belonging to current text block
                            for (lIdx in 0 until blockLines.size) { // Iterate over lines by primitive index without iterator allocation
                                val lineBox = blockLines[lIdx].boundingBox // Read nullable Rect bounding box of current line
                                if (lineBox != null) { // Include line height only when ML Kit provided a valid bounding box
                                    totalHeightSum += lineBox.height() // Accumulate pixel height of current text line
                                    allLineHeights.add(lineBox.height()) // Record height for the median body-size estimate
                                    totalHeightCount++ // Increment count of measured lines
                                } // Close non-null lineBox check
                            } // Close inner line height accumulation loop
                        } // Close outer block height accumulation loop

                        val avgLineHeight = if (totalHeightCount > 0) { // Compute page-wide mean line height safely when measured lines exist
                            totalHeightSum.toFloat() / totalHeightCount.toFloat() // Divide accumulated pixel height sum by line count
                        } else { // Fall back when page has zero measured line bounding boxes
                            24f // Use 24px default baseline line height
                        } // Close avgLineHeight computation

                        allLineHeights.sort() // Order heights ascending to read the median
                        val medianLineHeight = if (allLineHeights.isNotEmpty()) allLineHeights[allLineHeights.size / 2].toFloat() else avgLineHeight // Median is not skewed by large headings the way the mean is
                        val nonBlankChars = rawText.count { !it.isWhitespace() }.coerceAtLeast(1) // Denominator for the script share calculation
                        val devanagariShare = rawText.count { it.code in 0x0900..0x097F }.toFloat() / nonBlankChars.toFloat() // Fraction of Devanagari glyphs on the page
                        val bodyPt = TypographyEstimator.estimateBodyPt(medianLineHeight, imageWidth, devanagariShare) // Calibrate body point size from physical page geometry

                        val ocrBlocks = ArrayList<OcrBlockData>(textBlocks.size) // Pre-size output block list to avoid dynamic array reallocations
                        val pageCenter = imageWidth * 0.5f // Precompute horizontal center X coordinate of the page once

                        for (bIdx in 0 until textBlocks.size) { // Convert each non-empty ML Kit TextBlock into an OcrBlockData object
                            val block = textBlocks[bIdx] // Fetch current ML Kit TextBlock at index bIdx
                            val lines = block.lines // Fetch detected text lines inside current block
                            if (lines.isEmpty()) continue // Skip degenerate blocks containing zero lines

                            val box = block.boundingBox // Read nullable bounding rectangle of the entire paragraph block
                            val bLeft = box?.left ?: 0 // Extract left pixel edge of block or default to left page edge
                            val bRight = box?.right ?: imageWidth // Extract right pixel edge of block or default to right page edge
                            val bWidth = box?.width() ?: (imageWidth * 0.8f).toInt() // Extract block pixel width or default to 80% of page width
                            val centerX = (bLeft + bRight) * 0.5f // Compute horizontal midpoint X coordinate of the block

                            val isJustified = lines.size >= 3 && run { // Evaluate full justification across multi-line paragraphs
                                val bodyLines = lines.subList(0, lines.size - 1) // Inspect all lines preceding terminal paragraph line
                                val validLineBoxes = bodyLines.mapNotNull { it.boundingBox } // Extract non-null line bounding boxes
                                validLineBoxes.size >= 2 && validLineBoxes.all { lBox -> // Ensure lines have valid geometry
                                    val leftDelta = abs(lBox.left - bLeft) // Measure left edge deviation from block left boundary
                                    val rightDelta = abs(lBox.right - bRight) // Measure right edge deviation from block right boundary
                                    leftDelta < (imageWidth * 0.06f) && rightDelta < (imageWidth * 0.07f) // Verify flush left and right margins
                                } // Close all line box evaluation
                            } // Close isJustified evaluation

                            val alignment = when { // Infer paragraph alignment from bounding box width and horizontal position
                                isJustified -> TextAlignmentType.JUSTIFY // Classify multi-line paragraph flush at both margins as JUSTIFY
                                bWidth < imageWidth * 0.7f && abs(centerX - pageCenter) < imageWidth * 0.09f -> // Detect narrow block centered within 9% of page midline
                                    TextAlignmentType.CENTER // Classify block as horizontally centered text
                                bRight > imageWidth * 0.85f && bLeft > imageWidth * 0.45f -> // Detect block flush near right margin starting right of midline
                                    TextAlignmentType.RIGHT // Classify block as right-aligned text
                                else -> // Default all standard margin paragraphs and wide blocks
                                    TextAlignmentType.LEFT // Classify block as left-aligned text
                            } // Close alignment classification when expression

                            var blockHeightSum = 0L // Initialize primitive sum of line bounding-box heights within this specific block
                            var blockHeightCount = 0 // Initialize primitive count of valid line bounding boxes within this block
                            for (lIdx in 0 until lines.size) { // Loop over block lines using primitive index without mapNotNull list allocation
                                val lineBox = lines[lIdx].boundingBox // Read nullable bounding box of current line in block
                                if (lineBox != null) { // Verify line has a non-null bounding rectangle
                                    blockHeightSum += lineBox.height() // Add line pixel height to block sum
                                    blockHeightCount++ // Increment valid line counter for block
                                } // Close non-null lineBox guard
                            } // Close per-block line height loop

                            val blockAvgHeight = if (blockHeightCount > 0) { // Compute average line height inside this block without NaN risk
                                blockHeightSum.toFloat() / blockHeightCount.toFloat() // Divide block height sum by valid line count
                            } else { // Fall back if individual line boxes were unavailable
                                avgLineHeight // Default to page-wide average line height
                            } // Close blockAvgHeight calculation

                            val isHeading = (blockAvgHeight > medianLineHeight * 1.25f) || // Flag as heading if glyphs are >25% taller than the median body line
                                (alignment == TextAlignmentType.CENTER && lines.size <= 2) // Also flag short 1-2 line centered titles as headings

                            val fontSize = TypographyEstimator.blockPt(bodyPt, blockAvgHeight, medianLineHeight) // Proportional point size: page-calibrated body size scaled by this block's height ratio

                            val lineDataList = ArrayList<OcrLineData>(lines.size) // Pre-allocate OcrLineData list matching exact line count
                            for (lIdx in 0 until lines.size) { // Normalize and package each individual line in the block
                                val line = lines[lIdx] // Access current ML Kit Line object
                                val rawLineText = line.text.trim()
                                // Extract real ML Kit Text Recognition v2 per-line/per-element confidence
                                val mlLineConf = try { line.confidence } catch (_: Throwable) { 0f }
                                val lineConf = if (mlLineConf in 0.01f..1.0f) {
                                    mlLineConf
                                } else {
                                    val elemConfs = line.elements.mapNotNull { el ->
                                        val c = try { el.confidence } catch (_: Throwable) { 0f }
                                        if (c in 0.01f..1.0f) c else null
                                    }
                                    if (elemConfs.isNotEmpty()) {
                                        elemConfs.average().toFloat()
                                    } else {
                                        DevanagariTextQuality.score(rawLineText).coerceIn(0.35f, 0.85f)
                                    }
                                }
                                val lineText = IndicOrthographicCorrector.correctText(rawLineText, lineConf) // Confidence-gated Indic orthographic polish
                                val lastChar = if (lineText.isNotEmpty()) lineText[lineText.length - 1] else '\u0000' // Inspect terminal character in O(1) without multiple endsWith calls
                                val endsWithPunc = lastChar == '.' || lastChar == '?' || lastChar == '!' || // Check standard ASCII sentence-ending punctuation
                                    lastChar == '।' || lastChar == '॥' || lastChar == ':' || // Check Indic single/double dandas and colon
                                    lastChar == ';' || lastChar == ',' // Check semicolon and comma clause terminators
                                lineDataList.add( // Append constructed OcrLineData entry to block's line list
                                    OcrLineData( // Instantiate spatial and lexical metadata for this single line
                                        text = lineText, // Store NFC-normalized line text
                                        boundingBox = line.boundingBox, // Preserve pixel bounding rectangle of the line
                                        isTitleOrHeading = isHeading, // Propagate block heading classification to line
                                        endsWithPunctuation = endsWithPunc, // Record terminal punctuation flag for paragraph reflow
                                        confidence = lineConf, // Record real ML Kit line confidence for hybrid routing
                                        engineSource = OcrEngineSource.ML_KIT // Tag provenance
                                    ) // Close OcrLineData constructor call
                                ) // Close lineDataList.add call
                            } // Close line mapping loop

                            val relTop = if (box != null) box.top.toFloat() / imageHeight.toFloat() else 0f // Compute normalized top offset in 0.0..1.0 page coordinates
                            val relLeft = if (box != null) box.left.toFloat() / imageWidth.toFloat() else 0f // Compute normalized left offset in 0.0..1.0 page coordinates
                            val relWidth = if (box != null) box.width().toFloat() / imageWidth.toFloat() else 1f // Compute normalized block width ratio in 0.0..1.0 page coordinates

                            ocrBlocks.add( // Append structured paragraph block to page block list
                                OcrBlockData( // Instantiate OcrBlockData capturing full spatial and typographic layout
                                    lines = lineDataList, // Attach normalized lines belonging to this paragraph block
                                    boundingBox = box, // Store pixel-space block bounding rectangle
                                    alignment = alignment, // Store inferred horizontal alignment (LEFT, CENTER, RIGHT)
                                    isHeading = isHeading, // Store heading vs body classification flag
                                    fontSizePt = fontSize, // Store estimated typography size in points
                                    relativeTopPercent = relTop, // Store relative vertical page position fraction
                                    relativeLeftPercent = relLeft, // Store relative horizontal page position fraction
                                    relativeWidthPercent = relWidth // Store relative page width occupancy fraction
                                ) // Close OcrBlockData constructor call
                            ) // Close ocrBlocks.add call
                        } // Close block conversion loop

                        if (continuation.isActive) { // Ensure coroutine has not been cancelled before resuming continuation
                            continuation.resume(OcrResult(fullText, ocrBlocks, imageWidth = imageWidth, imageHeight = imageHeight)) // Deliver populated OcrResult with coordinate dimensions
                        } // Close active continuation check
                    } // Close addOnSuccessListener callback lambda
                    .addOnFailureListener { e -> // Handle asynchronous ML Kit recognition failure cleanly
                        e.printStackTrace() // Log failure stack trace for diagnostics without crashing app
                        if (continuation.isActive) { // Verify coroutine continuation is still active
                            continuation.resume(OcrResult(null, emptyList())) // Resume with empty OcrResult fallback on ML Kit error
                        } // Close active continuation check
                    } // Close addOnFailureListener callback lambda
            } // Close suspendCancellableCoroutine block
        } catch (e: Exception) { // Catch any synchronous exception thrown outside Task listeners
            e.printStackTrace() // Print exception trace for debugging
            OcrResult(null, emptyList()) // Return safe empty OcrResult fallback
        } // Close outer try-catch expression
    } // Close runRecognizerOnInputImage helper function

    /**
     * Releases native ML Kit recognizer resources ONLY for recognizers that were actually initialized,
     * preventing lazy instantiation of heavy native models during teardown.
     */
    fun close() { // Release initialized ML Kit clients when OcrService is no longer needed
        try { // Guard close calls so teardown never throws to lifecycle owners
            if (englishInitialized) { // Check volatile flag to avoid instantiating unused lazy englishRecognizer
                englishRecognizer.close() // Release native memory held by the Latin ML Kit recognizer
                englishInitialized = false // Reset initialization flag after closing Latin recognizer
            } // Close englishInitialized check
            if (hindiInitialized) { // Check volatile flag to avoid instantiating unused lazy hindiRecognizer
                hindiRecognizer.close() // Release native memory held by the Devanagari ML Kit recognizer
                hindiInitialized = false // Reset initialization flag after closing Devanagari recognizer
            } // Close hindiInitialized check
        } catch (e: Exception) { // Ignore any exception raised while closing native ML Kit clients
            e.printStackTrace() // Log close exception stack trace safely
        } // Close try-catch block
    } // Close close() cleanup method
} // Close OcrService class
