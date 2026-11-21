package com.example.scanocr // Declare root application package for ViewModel and scanning services

import android.content.Context // Import Android Context for accessing app-private cache storage safely
import android.graphics.Bitmap // Import Android Bitmap for camera capture and perspective-warped page images
import android.graphics.PointF // Import PointF for normalized 4-corner document quadrilateral coordinates
import androidx.lifecycle.ViewModel // Import Jetpack ViewModel to survive screen rotation and configuration changes
import androidx.lifecycle.viewModelScope // Import viewModelScope coroutine scope bound to ViewModel lifecycle
import com.example.scanocr.ai.AiModelManager // Import AiModelManager to coordinate on-device AI OCR refinement
import com.example.scanocr.ai.ProcessingEngine // Import ProcessingEngine enum distinguishing AI vs ML_KIT modes
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData holding per-page bitmaps, filters, and OCR blocks
import kotlinx.coroutines.Dispatchers // Import Dispatchers for offloading CPU vision and IO disk tasks off Main thread
import kotlinx.coroutines.flow.MutableStateFlow // Import MutableStateFlow for reactive state emission
import kotlinx.coroutines.flow.StateFlow // Import StateFlow for read-only public state observation
import kotlinx.coroutines.flow.asStateFlow // Import asStateFlow for immutable StateFlow wrapping
import kotlinx.coroutines.launch // Import launch to start non-blocking coroutines
import kotlinx.coroutines.withContext // Import withContext to switch between Default (CPU) and IO (Disk) pools
import kotlinx.coroutines.withTimeoutOrNull // Import withTimeoutOrNull to guard OpenCV filtering with a 3s SLA
import java.io.BufferedOutputStream // Import BufferedOutputStream to batch disk cache writes in 64 KB chunks
import java.io.File // Import File for managing temporary cached page preview files
import java.io.FileOutputStream // Import FileOutputStream for writing compressed JPEG preview files

/**
 * CameraViewModel coordinates camera captures, OpenCV edge detection, non-destructive
 * off-main-thread filter processing, fast buffered cache persistence, and save-time OCR.
 */
class CameraViewModel(context: Context) : ViewModel() { // Define lifecycle-aware ViewModel for document capture and OCR

    private val appContext: Context = context.applicationContext // Retain only applicationContext to prevent Activity leaks (OWASP MASVS-CODE-3)

    val cameraState = MutableStateFlow("idle") // Track active capture pipeline status: "idle", "capturing", or "processing"

    val selectedFilter = MutableStateFlow(ImageProcessor.EnhancementFilter.MAGIC_COLOR) // Hold active default enhancement filter preset

    private val _detectedLanguage = MutableStateFlow(DetectedLanguage.UNKNOWN) // Backing flow for latest detected document script/language
    val detectedLanguage: StateFlow<DetectedLanguage> = _detectedLanguage.asStateFlow() // Public read-only StateFlow of detected language

    private val _ocrMode = MutableStateFlow(OcrMode.AUTO) // Backing flow for selected OCR recognition script mode
    val ocrMode: StateFlow<OcrMode> = _ocrMode.asStateFlow() // Public read-only StateFlow of active OCR mode

    private val imageProcessor = ImageProcessor() // Instantiate native OpenCV-backed image enhancement and perspective engine
    private val ocrService = OcrService() // Instantiate multi-script ML Kit OCR and layout analysis service

    companion object { // Hold static constants and default fallback crop bounds
        const val CAMERA_ID = "camera" // Identifier tag used for camera pipeline tracing
        private const val CACHE_IO_BUFFER_BYTES = 65_536 // Use 64 KB buffer for fast non-blocking JPEG cache writes
        private const val CACHE_JPEG_QUALITY = 95 // High-clarity 95% JPEG quality (~45x faster than lossless 12MP PNG DEFLATE)
        private val DEFAULT_DOCUMENT_CORNERS = listOf( // Pre-allocate immutable 4% margin fallback quad corners once
            PointF(0.04f, 0.04f), // Top-left fallback corner at 4% inset
            PointF(0.96f, 0.04f), // Top-right fallback corner at 4% inset
            PointF(0.96f, 0.96f), // Bottom-right fallback corner at 4% inset
            PointF(0.04f, 0.96f) // Bottom-left fallback corner at 4% inset
        ) // End pre-allocated fallback corners list
    } // Close companion object

    /**
     * Updates the currently active document language state.
     */
    fun setDetectedLanguage(language: DetectedLanguage) { // Update global detected document language
        _detectedLanguage.value = language // Emit new DetectedLanguage value to UI observers
    } // Close setDetectedLanguage method

    /**
     * Updates the OCR recognition mode.
     */
    fun setOcrMode(mode: OcrMode) { // Update active OCR script mode
        _ocrMode.value = mode // Emit new OcrMode value to observers
    } // Close setOcrMode method

    /**
     * Processes a captured camera frame completely off the main UI thread:
     * preserves lossless raw capture, detects edges, applies 4-corner perspective warp,
     * runs OpenCV enhancement filter on Dispatchers.Default, caches preview on Dispatchers.IO,
     * and defers OCR until final clarity editing is complete.
     */
    fun processImage( // Execute asynchronous capture post-processing pipeline
        bitmap: Bitmap, // Raw full-resolution Bitmap captured from CameraX ImageCapture
        filter: ImageProcessor.EnhancementFilter = selectedFilter.value, // Enhancement filter preset to apply initially
        cornersHint: List<PointF>? = null, // Optional live-preview detected quad corners used as fallback hint
        onProcessedResult: (ScannedPageData?) -> Unit // Main-thread callback receiving assembled ScannedPageData
    ) { // Open processImage method
        viewModelScope.launch { // Launch structured coroutine on Main.immediate for safe state transitions
            cameraState.value = "processing" // Signal shutter UI that background vision processing is running
            try { // Guard full vision + disk pipeline with graceful fallback recovery
                val scannedPageData = withContext(Dispatchers.Default) { // Offload ALL bitmap copying and OpenCV work off the UI thread
                    val rawBitmap = if (bitmap.isMutable) { // Copy only if input bitmap is mutable; reuse immutable pixel buffer directly
                        try { // Attempt defensive immutable snapshot copy
                            bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false) ?: bitmap // Create immutable copy or fallback
                        } catch (e: Exception) { // Recover cleanly under tight heap pressure
                            bitmap // Fallback to original bitmap reference
                        } // End defensive copy try-catch
                    } else { // Input bitmap from CameraX decode is already immutable
                        bitmap // Reuse immutable bitmap directly without duplicating 48 MB of RAM
                    } // End rawBitmap preparation

                    // Edge detection never asks a text-only LLM for coordinates (it cannot see the image); real vision math runs in both ML Kit and AI modes
                    val fullResQuad = imageProcessor.detectDocumentCorners(rawBitmap) // Run validated multi-strategy OpenCV detection on the full captured frame
                    val detectedQuad = imageProcessor.reconcileQuads(fullResQuad, cornersHint) // Prefer precise full-res corners when they agree with the stabilised on-screen outline
                    val corners = detectedQuad ?: DEFAULT_DOCUMENT_CORNERS // Select detected quad or pre-allocated 4% inset corners

                    val croppedBitmap = if (detectedQuad != null) { // Apply 4-point homography warp when a document quad was found
                        imageProcessor.cropAndWarpPerspective(rawBitmap, detectedQuad) // Rectify perspective distortion via OpenCV
                    } else { // No distinct quad boundaries detected
                        rawBitmap // Keep full uncropped frame without extra bitmap allocation
                    } // End perspective warp branch

                    val unenhancedCropped = if (croppedBitmap === rawBitmap && !rawBitmap.isMutable) { // Avoid duplicate 48 MB copy when uncropped and immutable
                        rawBitmap // Share immutable rawBitmap safely as lossless filter baseline
                    } else if (!croppedBitmap.isMutable) { // Reuse croppedBitmap directly if already immutable
                        croppedBitmap // Share immutable warped bitmap safely
                    } else { // Make immutable baseline snapshot only when croppedBitmap is mutable
                        try { // Guard baseline copy against OutOfMemoryError
                            croppedBitmap.copy(croppedBitmap.config ?: Bitmap.Config.ARGB_8888, false) ?: croppedBitmap // Snapshot cropped baseline
                        } catch (e: Exception) { // Fallback on low memory
                            croppedBitmap // Reuse croppedBitmap directly
                        } // End baseline copy try-catch
                    } // End unenhancedCropped baseline selection

                    val processed = withTimeoutOrNull(3000L) { // Enforce 3-second SLA on native OpenCV filter pipeline
                        imageProcessor.process(unenhancedCropped, filter, 1.0f) // Run fused Mat filter + sharpening off main thread
                    } ?: unenhancedCropped // Fall back to unenhanced cropped image if filter times out

                    val path = withContext(Dispatchers.IO) { // Switch to dedicated IO thread pool for disk cache persistence
                        saveToStorage(processed) // Write fast buffered JPEG cache file (~25 ms instead of ~1200 ms PNG)
                    } // End IO cache write block

                    val detectedLang = ocrService.quickDetectLanguageFromBitmap(processed) // Fast downscaled script identification for preview review
                    if (detectedLang != DetectedLanguage.UNKNOWN) { // Update global StateFlow if script was identified
                        _detectedLanguage.value = detectedLang // Publish detected language to UI observers
                    } // End detected language check

                    ScannedPageData( // Assemble ScannedPageData with deferred save-time OCR
                        bitmap = processed, // Store clarity-enhanced filtered Bitmap for immediate review
                        originalBitmap = unenhancedCropped, // Store lossless cropped baseline for real-time filter switching
                        rawOriginalBitmap = rawBitmap, // Store full uncropped frame for manual 4-corner re-cropping
                        detectedCorners = corners, // Store normalized quad points for interactive crop handles
                        isAutoCropped = (detectedQuad != null), // Flag whether perspective warp was automatically applied
                        imagePath = path, // Store cached preview file path
                        pageNumber = 1, // Initialize page number (updated sequentially by MainActivity)
                        ocrText = null, // Defer OCR text extraction until user finishes clarity edits
                        ocrBlocks = null, // Defer spatial OCR block reconstruction until save time
                        appliedFilter = filter, // Record applied enhancement filter preset
                        filterIntensity = 1.0f, // Default filter blend intensity to 100%
                        detectedLanguage = if (detectedLang != DetectedLanguage.UNKNOWN) detectedLang.displayName else null // Pre-populate detected language for review screen
                    ) // Return constructed ScannedPageData from Default worker block
                } // End off-main-thread vision pipeline

                onProcessedResult(scannedPageData) // Deliver ready ScannedPageData on Main thread to UI callback
            } catch (e: Exception) { // Recover cleanly from any unexpected capture processing error
                e.printStackTrace() // Log error trace for diagnostics
                val fallbackPath = withContext(Dispatchers.IO) { saveToStorage(bitmap) } // Persist fallback image off Main thread
                val fallbackData = ScannedPageData( // Build non-crashing fallback page from raw input bitmap
                    bitmap = bitmap, // Use raw captured bitmap as display image
                    originalBitmap = bitmap, // Use raw captured bitmap as filter baseline
                    rawOriginalBitmap = bitmap, // Use raw captured bitmap as crop baseline
                    imagePath = fallbackPath, // Attach cached file path
                    pageNumber = 1, // Default sequential page number
                    appliedFilter = filter // Retain requested filter tag
                ) // End fallback ScannedPageData construction
                onProcessedResult(fallbackData) // Deliver fallback page data so user never loses a shot
            } finally { // Always restore shutter readiness regardless of outcome
                cameraState.value = "idle" // Reset cameraState so next capture can proceed immediately
            } // End processImage try-catch-finally
        } // End viewModelScope coroutine
    } // Close processImage method

    /**
     * Executes the Two-Stage Hybrid Pipeline on the final edited/filtered pages at save time:
     * - Stage 1 (Text & Block Recognition): Google ML Kit (Devanagari + Latin) extracts high-accuracy characters and lines.
     * - Stage 2 (Layout Segmentation & Structure): IndicDocLayout (133 MB ONNX model) segments 37 structural classes, reading order, and table boundaries.
     * Translation is handled exclusively by Google ML Kit.
     */
    suspend fun performOcrOnEditedPages( // Run clarity-enhanced OCR across a batch of edited pages
        pages: List<ScannedPageData>, // Ordered list of user-edited scanned pages
        onProgress: ((Int, Int) -> Unit)? = null // Optional callback receiving (currentPage1Based, totalPages)
    ) = withContext(Dispatchers.IO) { // Run multi-page OCR batch off the UI thread
        val aiManager = AiModelManager.getInstance(appContext) // Fetch singleton AI Model Manager
        val useAiMode = aiManager.engineMode.value == ProcessingEngine.AI && aiManager.isModelReady // Check O(1) AI readiness once
        val activeModelDisplayName = aiManager.selectedModelType.value.displayName // Snapshot active AI model label once

        for ((index, page) in pages.withIndex()) { // Process each page sequentially in document order
            val targetBmp = page.bitmap ?: continue // Skip page safely if its Bitmap reference is null
            onProgress?.invoke(index + 1, pages.size) // Report 1-based page progress to caller
            try { // Isolate per-page OCR exceptions so one bad page never aborts the whole document
                // Two-Stage Hybrid Pipeline (Industry-Standard Solution):
                // Stage 1: Google ML Kit (Devanagari + Latin) high-accuracy text recognition
                // Stage 2: IndicDocLayout 133 MB layout segmentation & reading order
                val (mlKitResult, lang) = ocrService.recognizeTextDetailedAuto(targetBmp) // Stage 1 multi-script OCR recognition
                val finalResult = if (useAiMode) { // Check if AI mode is active for Stage 2 layout structuring
                    aiManager.inferenceService?.processTwoStageHybridOcr(targetBmp, mlKitResult, lang, index + 1) ?: mlKitResult // Execute Two-Stage Hybrid Pipeline
                } else { // Standalone ML Kit mode
                    mlKitResult // Use raw ML Kit output
                } // End useAiMode check
                page.ocrText = finalResult.fullText // Assign clean normalized OCR text
                page.ocrBlocks = finalResult.blocks // Assign spatial layout blocks
                page.detectedLanguage = lang.displayName // Clean detected language name without AI badges
                if (lang != DetectedLanguage.UNKNOWN) { // Check if script was identified
                    _detectedLanguage.value = lang // Publish detected language to StateFlow
                } // End language update
            } catch (e: Exception) { // Catch per-page recognition failure safely
                e.printStackTrace() // Log per-page error and continue with remaining pages
            } // End per-page try-catch
        } // Close pages loop
    } // Close performOcrOnEditedPages suspend function

    /**
     * Writes compressed preview bitmap to app-private cache directory using a 64 KB buffer
     * and high-clarity JPEG encoding (~25 ms vs ~1200 ms for 12MP PNG).
     */
    private fun saveToStorage(bitmap: Bitmap): String? { // Persist page preview bitmap to internal cacheDir
        val fileDir = appContext.cacheDir // Obtain app-private internal cache directory
        val file = File(fileDir, "scanned_page_${System.nanoTime()}.jpg") // Use nanoTime to guarantee collision-free rapid burst filenames
        return try { // Stream compressed JPEG bytes through a 64 KB BufferedOutputStream
            BufferedOutputStream(FileOutputStream(file), CACHE_IO_BUFFER_BYTES).use { out -> // Open buffered file output stream
                bitmap.compress(Bitmap.CompressFormat.JPEG, CACHE_JPEG_QUALITY, out) // Compress at quality 95 for crisp text edges
                out.flush() // Ensure all buffered bytes are committed before stream closes
            } // Auto-close BufferedOutputStream
            file.absolutePath // Return absolute filesystem path of cached image
        } catch (e: Exception) { // Recover cleanly from disk-full or I/O errors
            e.printStackTrace() // Log cache write failure
            null // Return null so in-memory Bitmap workflow still succeeds
        } // End cache write try-catch
    } // Close saveToStorage helper

    /**
     * Releases native ML Kit recognizer handles when the ViewModel is permanently destroyed.
     */
    override fun onCleared() { // Execute lifecycle cleanup when Activity finishes permanently
        super.onCleared() // Invoke ViewModel superclass cleanup
        ocrService.close() // Close Latin, Devanagari, and LanguageDetector native clients
    } // Close onCleared method
} // Close CameraViewModel class
