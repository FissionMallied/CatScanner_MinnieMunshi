package com.example.scanocr // Declare root application package for ViewModel and scanning services

import android.content.Context // Import Android Context for accessing app-private cache storage safely
import android.graphics.Bitmap // Import Android Bitmap for camera capture and perspective-warped page images
import android.graphics.PointF // Import PointF for normalized 4-corner document quadrilateral coordinates
import androidx.lifecycle.ViewModel // Import Jetpack ViewModel to survive screen rotation and configuration changes
import androidx.lifecycle.viewModelScope // Import viewModelScope coroutine scope bound to ViewModel lifecycle
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData holding per-page bitmaps, filters, and OCR blocks
import com.example.scanocr.ocr.DocumentOcrCoordinator // Unified single-pass ML Kit + AI + DocLayout-YOLO coordinator
import kotlinx.coroutines.CancellationException // Preserve structured cancellation across OCR and processing loops
import kotlinx.coroutines.Dispatchers // Import Dispatchers for offloading CPU vision and IO disk tasks off Main thread
import kotlinx.coroutines.async // Overlap JPEG cache write and fast script identification off Main thread
import kotlinx.coroutines.coroutineScope // Coordinate parallel cache write + script detection
import kotlinx.coroutines.ensureActive // Cooperative cancellation check between pages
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
    private val ocrServiceLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { OcrService.getInstance(appContext) }
    private val ocrService: OcrService by ocrServiceLazy // Shared app-scoped on-device Google ML Kit OCR singleton (lazy for faster cold launch)
    private val ocrCoordinator: DocumentOcrCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { DocumentOcrCoordinator(appContext) } // Unified single-pass OCR & layout IR coordinator

    companion object { // Hold static constants and default fallback crop bounds
        const val CAMERA_ID = "camera" // Identifier tag used for camera pipeline tracing
        private const val CACHE_IO_BUFFER_BYTES = 131_072 // Use 128 KB buffer for fast non-blocking JPEG cache writes
        private const val CACHE_JPEG_QUALITY = 90 // Crisp 90% JPEG quality (~40% smaller & faster than 95% with identical legibility)
        private val DEFAULT_DOCUMENT_CORNERS = listOf( // Pre-allocate immutable 4% margin fallback quad corners once
            PointF(0.04f, 0.04f), // Top-left fallback corner at 4% inset
            PointF(0.96f, 0.04f), // Top-right fallback corner at 4% inset
            PointF(0.96f, 0.96f), // Bottom-right fallback corner at 4% inset
            PointF(0.04f, 0.96f) // Bottom-left fallback corner at 4% inset
        ) // End pre-allocated fallback corners list
    } // Close companion object

    /**
     * Immediately transitions camera shutter UI to "capturing" to prevent rapid double-taps
     * while CameraX ImageCapture encodes and delivers the still JPEG frame.
     */
    fun markCapturing() {
        if (cameraState.value == "idle") {
            cameraState.value = "capturing"
        }
    }

    /**
     * Restores camera shutter UI back to "idle" if hardware capture fails before processImage starts.
     */
    fun resetCapturingOnFailure() {
        if (cameraState.value == "capturing") {
            cameraState.value = "idle"
        }
    }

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

                    // Overlap JPEG cache write (IO) and downscaled script detection (Default) in parallel
                    val (path, detectedLang) = coroutineScope {
                        val pathDef = async(Dispatchers.IO) { saveToStorage(processed) }
                        val langDef = async(Dispatchers.Default) {
                            try { ocrService.quickDetectLanguageFromBitmap(processed) } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                DetectedLanguage.UNKNOWN
                            }
                        }
                        Pair(pathDef.await(), langDef.await())
                    }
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
                if (e is CancellationException) throw e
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
     * Executes unified single-pass OCR + Phase 3 DocLayout-YOLO ONNX / OpenCV layout IR across all
     * final edited/filtered pages at save time via [DocumentOcrCoordinator].
     * Translation is handled exclusively by Google ML Kit.
     */
    suspend fun performOcrOnEditedPages( // Run clarity-enhanced OCR + single-pass layout across a batch of edited pages
        pages: List<ScannedPageData>, // Ordered list of user-edited scanned pages
        onProgress: ((Int, Int) -> Unit)? = null // Optional callback receiving (currentPage1Based, totalPages)
    ) = withContext(Dispatchers.IO) { // Run multi-page OCR batch off the UI thread
        var rollingContext = "" // Upgrade #6: Cross-page sliding context
        for ((index, page) in pages.withIndex()) { // Process each page sequentially in document order
            coroutineContext.ensureActive()
            val tempDiskBmp = if (page.bitmap == null && !page.imagePath.isNullOrBlank()) { // Disk-streamed pages (> 12-page PDFs) keep only imagePath
                try { android.graphics.BitmapFactory.decodeFile(page.imagePath) } catch (_: Throwable) { null }
            } else null
            val targetBmp = page.bitmap ?: tempDiskBmp ?: continue // Skip page safely if neither an in-memory nor disk bitmap exists
            onProgress?.invoke(index + 1, pages.size) // Report 1-based page progress to caller
            try { // Isolate per-page OCR exceptions so one bad page never aborts the whole document
                val (finalResult, lang, layoutModel) = ocrCoordinator.recognizeInPlace(
                    bitmap = targetBmp,
                    pageWidthPt = page.pageWidthPt,
                    pageNumber = index + 1,
                    previousPageContext = rollingContext
                )
                page.ocrText = finalResult.fullText // Assign clean normalized OCR text
                page.ocrBlocks = finalResult.blocks // Assign spatial layout blocks
                page.precomputedLayout = layoutModel // Cache single-pass layout IR for instant DOCX export
                page.detectedLanguage = lang.displayName // Clean detected language name without AI badges
                val nextCtx = DocumentOcrCoordinator.computeTrailingContext(finalResult, layoutModel)
                if (nextCtx.isNotBlank()) rollingContext = nextCtx
                if (lang != DetectedLanguage.UNKNOWN) { // Check if script was identified
                    _detectedLanguage.value = lang // Publish detected language to StateFlow
                } // End language update
            } catch (e: Exception) { // Catch per-page recognition failure safely
                if (e is CancellationException) throw e
                e.printStackTrace() // Log per-page error and continue with remaining pages
            } finally {
                if (tempDiskBmp != null && !tempDiskBmp.isRecycled) tempDiskBmp.recycle() // Release temporary disk-decoded page bitmap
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
     * Releases lifecycle references when the ViewModel is permanently destroyed.
     */
    override fun onCleared() { // Execute lifecycle cleanup when Activity finishes permanently
        super.onCleared() // Invoke ViewModel superclass cleanup
        if (ocrServiceLazy.isInitialized()) {
            ocrService.close() // Safe no-op on app-scoped shared singleton
        }
    } // Close onCleared method
} // Close CameraViewModel class
