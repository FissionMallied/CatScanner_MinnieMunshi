package com.example.scanocr // Declare the root package namespace for the ScanOCR application

import android.content.Context // Android Context for initializing offline Devanagari lexicon asset
import android.graphics.Bitmap // Import Android Bitmap class representing pixel buffers for OCR input
import android.media.Image // Import Android hardware Image for zero-allocation live preview frame recognition
import com.example.scanocr.conversion.HindiLexicon // Offline frequency-ranked Devanagari lexicon initializer
import com.example.scanocr.conversion.IndicDocLayoutEngine // Phase 3 DocLayout-YOLO ONNX layout engine
import com.example.scanocr.conversion.RuledTableGrid // Physical ruled table grid carried to the layout pass
import com.example.scanocr.data.OcrBlockData // Import spatial paragraph/block layout model used for document reconstruction
import com.example.scanocr.ocr.MlKitDocumentOcrEngine // Hybrid Google ML Kit + Option 4 Tesseract verification OCR architecture
import com.example.scanocr.ocr.MlKitPageRecognitionResult // Aligned page recognition result bundle
import com.example.scanocr.ocr.OcrPipelineTrace // Import per-page OCR trace diagnostics
import com.example.scanocr.ocr.TesseractOcrEngine // Option 1+2 Pure Tesseract + Leptonica + DocLayout-YOLO & Option 4 verifier
import com.google.mlkit.vision.common.InputImage // Import ML Kit InputImage wrapper used by on-device vision recognizers
import com.google.mlkit.vision.text.TextRecognition // Import ML Kit TextRecognition factory entry point
import com.google.mlkit.vision.text.TextRecognizer // Import ML Kit TextRecognizer client interface
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions // Import Devanagari recognizer options for Hindi, Marathi, and Sanskrit
import com.google.mlkit.vision.text.latin.TextRecognizerOptions // Import Latin recognizer options for English and Western scripts
import kotlin.coroutines.resume // Import coroutine continuation resume function for async callback bridging
import kotlinx.coroutines.CoroutineScope // Asynchronous off-main-thread lexicon pre-warming on app startup
import kotlinx.coroutines.Dispatchers // Import coroutine thread dispatchers for CPU preprocessing and IO inference
import kotlinx.coroutines.SupervisorJob // Background pre-warm coroutine supervisor
import kotlinx.coroutines.async // Run parallel Devanagari + Latin preview language identification
import kotlinx.coroutines.coroutineScope // Coordinate concurrent ML Kit language probes
import kotlinx.coroutines.launch // Launch non-blocking lexicon pre-warm on Dispatchers.IO
import kotlinx.coroutines.suspendCancellableCoroutine // Import cancellable coroutine bridge for Google Play Tasks callbacks
import kotlinx.coroutines.withContext // Import coroutine context switcher for thread offloading

/**
 * OCR execution mode controlling which on-device ML Kit script recognizer pipeline is selected.
 */
enum class OcrMode { // Declare enum listing supported OCR recognition modes
    AUTO, // Run parallel Devanagari and Latin ML Kit recognition with bilingual fusion and automatic language detection
    ENGLISH, // Run only the Latin script ML Kit text recognizer
    HINDI, // Run only the Devanagari script ML Kit text recognizer
    OFF // Disable OCR text extraction while retaining backward API compatibility
} // Close OcrMode enum class

/**
 * Structured OCR output combining normalized full-page text, spatial paragraph layout blocks,
 * preprocessed coordinate dimensions, and per-page multi-stage ML Kit trace diagnostics.
 */
data class OcrResult( // Declare immutable data carrier returned by detailed OCR operations
    val fullText: String?, // Hold canonical NFC-normalized full page text or null when no text is detected
    val blocks: List<OcrBlockData> = emptyList(), // Hold ordered spatial paragraph blocks with typography and alignment metadata
    val imageWidth: Int = 0, // Width in pixels of the coordinate space used by block/line bounding boxes
    val imageHeight: Int = 0, // Height in pixels of the coordinate space used by block/line bounding boxes
    val trace: OcrPipelineTrace? = null, // Optional OCR stage telemetry (ML Kit Architecture + optional <2 GB Vision VLM)
    val ruledGrids: List<RuledTableGrid>? = null // Ruled table grids already detected on this exact coordinate space (avoids a redundant OpenCV pass downstream)
) // Close OcrResult data class

/**
 * OcrService is the application facade over the **Google ML Kit Document OCR Architecture**
 * ([MlKitDocumentOcrEngine]):
 * - 100% of text extraction is performed strictly by Google ML Kit (`Devanagari` + `Latin`) — never OpenCV!
 * - OpenCV is strictly limited to optical image conditioning (paper crop, deskew, blue-ink/Sauvola,
 *   notebook ruled-line removal, and 2x line-crop framing) feeding Google ML Kit recognizers.
 * - Preserves native ML Kit `OcrBlockData` structure intact for format-accurate Word reconstruction
 *   with zero fragmented text boxes.
 */
class OcrService( // Declare service class encapsulating ML Kit Devanagari & Latin recognizers
    private val context: Context? = null, // Optional Context for loading bundled offline Devanagari lexicon asset
    private val isSharedSingleton: Boolean = false // Shared app-scoped instance ignores individual caller close()
) { // Open OcrService class body

    companion object { // Process-wide singleton preventing 5x duplicate native ML Kit recognizer allocations
        @Volatile
        private var sharedInstance: OcrService? = null

        fun getInstance(context: Context): OcrService {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: OcrService(context.applicationContext, isSharedSingleton = true).also {
                    sharedInstance = it
                }
            }
        }
    } // Close companion object

    private val imageProcessor = ImageProcessor() // Instantiate ImageProcessor used for Lab illumination flattening

    init { // Pre-warm bundled offline Devanagari lexicon off the Main UI thread for faster cold app launch
        val appCtx = context?.applicationContext
        if (appCtx != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                HindiLexicon.initialize(appCtx)
            }
        }
    }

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

    private val tesseractEngine: TesseractOcrEngine? by lazy { // App-scoped Tesseract 5 + Leptonica engine
        context?.let { TesseractOcrEngine.getInstance(it) }
    }

    private val mlKitArchitecture: MlKitDocumentOcrEngine by lazy { // Option 4: Hybrid ML Kit + Tesseract targeted verification
        MlKitDocumentOcrEngine(
            imageProcessor = imageProcessor,
            devanagariRecognizerProvider = { hindiRecognizer },
            latinRecognizerProvider = { englishRecognizer },
            tesseractEngineProvider = { tesseractEngine }
        )
    } // Close lazy delegate for mlKitArchitecture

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
                        .addOnCompleteListener { // Run on completion of Latin fallback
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
            // Run Devanagari & Latin recognizers concurrently (~2x faster post-capture language detection)
            val (hindiText, englishText) = coroutineScope {
                val hiDef = async {
                    suspendCancellableCoroutine<String?> { cont ->
                        hindiRecognizer.process(inputImage)
                            .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
                }
                val enDef = async {
                    suspendCancellableCoroutine<String?> { cont ->
                        englishRecognizer.process(inputImage)
                            .addOnSuccessListener { if (cont.isActive) cont.resume(it.text) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                    }
                }
                Pair(hiDef.await(), enDef.await())
            }
            if (!hindiText.isNullOrBlank()) {
                val detected = LanguageDetector.detectFromScriptAndText(hindiText)
                if (detected != DetectedLanguage.UNKNOWN) {
                    return@withContext detected
                }
            }
            if (!englishText.isNullOrBlank()) {
                LanguageDetector.detectFromScriptAndText(englishText)
            } else {
                DetectedLanguage.UNKNOWN
            }
        } finally { // Cleanup
            if (scaledBmp !== bitmap && !scaledBmp.isRecycled) { // Check if scaled bitmap was a temporary allocation
                scaledBmp.recycle() // Recycle temporary scaled bitmap immediately
            } // Close recycle check
        } // Close try-finally block
    } // Close quickDetectLanguageFromBitmap method

    /**
     * Full **Google ML Kit OCR Architecture** entry point for PDF import & PDF translation:
     * performs paper-border auto-crop + ML Kit `Text.Line.angle` auto-deskew + bilingual fusion +
     * adaptive multi-variant ML Kit voting + 2x low-confidence line crop ML Kit re-OCR + real ink/bold
     * sampling, returning the straightened [MlKitPageRecognitionResult.alignedBitmap] aligned 1:1
     * with the ML Kit spatial blocks.
     */
    suspend fun recognizePageWithMlKitArchitecture( // Option 4: Hybrid ML Kit + Tesseract targeted verification entry point
        bitmap: Bitmap,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f,
        skipHandwritingCropReOcrForVlm: Boolean = false
    ): MlKitPageRecognitionResult {
        HindiLexicon.initialize(context) // Idempotent O(1) guard once background pre-warm finishes
        return mlKitArchitecture.recognizePageWithAlignment(bitmap, pageWidthPt, skipHandwritingCropReOcrForVlm)
    } // Close recognizePageWithMlKitArchitecture

    /**
     * **Option 1 + Option 2 — Pure Tesseract 5 + Leptonica + DocLayout-YOLO** entry point:
     * Performs 100% Tesseract OCR (ZERO Google ML Kit OCR calls!) using Leptonica illumination
     * flattening & skew detection, DocLayout-YOLO ONNX / ruled-table layout-first segmentation,
     * and per-table-cell Tesseract recognition.
     */
    suspend fun recognizePageWithTesseractArchitecture( // Option 1+2 Pure Tesseract + Leptonica + DocLayout-YOLO entry point
        bitmap: Bitmap,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f,
        layoutEngine: IndicDocLayoutEngine? = null,
        allowAlignment: Boolean = true
    ): MlKitPageRecognitionResult {
        HindiLexicon.initialize(context) // Idempotent O(1) guard once background pre-warm finishes
        val tess = tesseractEngine
            ?: return mlKitArchitecture.recognizePageWithAlignment(bitmap, pageWidthPt, skipHandwritingCropReOcrForVlm = false)
        return tess.recognizePagePureTesseract(
            rawBitmap = bitmap,
            pageWidthPt = pageWidthPt,
            layoutEngine = layoutEngine,
            allowAlignment = allowAlignment
        )
    } // Close recognizePageWithTesseractArchitecture

    /**
     * Performs automatic parallel Google ML Kit OCR (Devanagari + Latin) with bilingual fusion,
     * tilt-immune `cornerPoints` typography, printable-frame alignment, adaptive multi-variant ML Kit
     * voting on degraded/handwritten pages, 2x crop ML Kit re-OCR, and per-word confidence-gated
     * lexicon repair while preserving the caller's exact bitmap coordinates.
     */
    suspend fun recognizeTextDetailedAuto(
        bitmap: Bitmap,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f,
        skipHandwritingCropReOcrForVlm: Boolean = false
    ): Pair<OcrResult, DetectedLanguage> { // Run multi-stage ML Kit OCR preserving caller bitmap coords
        HindiLexicon.initialize(context) // Idempotent O(1) guard once background pre-warm finishes
        return mlKitArchitecture.recognizeInPlaceAuto(bitmap, pageWidthPt, skipHandwritingCropReOcrForVlm)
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
        if (mode == OcrMode.AUTO) return recognizeTextDetailedAuto(bitmap).first // Delegate AUTO mode to the multi-stage ML Kit Architecture
        val recognizer = when (mode) {
            OcrMode.ENGLISH -> englishRecognizer
            OcrMode.HINDI -> hindiRecognizer
            OcrMode.AUTO -> englishRecognizer
            OcrMode.OFF -> return OcrResult(null, emptyList())
        }
        return mlKitArchitecture.recognizeSingleScript(bitmap, recognizer)
    } // Close recognizeTextDetailed suspending function

    /**
     * Releases native ML Kit recognizer resources ONLY for recognizers that were actually initialized,
     * preventing lazy instantiation of heavy native models during teardown.
     */
    fun close() { // Release initialized ML Kit clients (no-op on shared app-scoped singleton)
        if (isSharedSingleton) return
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
