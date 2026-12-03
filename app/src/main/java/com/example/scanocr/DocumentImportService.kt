package com.example.scanocr // Define root package for external document and image import services

import android.content.Context // Import Android Context for ContentResolver queries and cache directory access
import android.graphics.Bitmap // Import Bitmap for in-memory page rendering, EXIF rotation, and JPEG cache encoding
import android.graphics.BitmapFactory // Import BitmapFactory to probe image bounds and decode downsampled bitmaps safely
import android.graphics.Canvas // Import Canvas to paint white document backgrounds and draw StaticLayout text
import android.graphics.Color // Import Color for document background, title, subtitle, divider, and body text colors
import android.graphics.Matrix // Import Matrix to apply EXIF rotation transforms to camera-captured images
import android.graphics.Paint // Import Paint to draw horizontal header divider lines on rendered text pages
import android.graphics.pdf.PdfRenderer // Import Android native PdfRenderer to rasterize imported PDF pages into bitmaps
import android.media.ExifInterface // Import ExifInterface to read camera orientation tags from imported JPEG/PNG streams
import android.net.Uri // Import Uri representing external content:// or file:// document handles
import android.os.ParcelFileDescriptor // Import ParcelFileDescriptor required by native PdfRenderer for random-access PDF reading
import android.provider.OpenableColumns // Import OpenableColumns to query original DISPLAY_NAME metadata from ContentResolver URIs
import android.text.Layout // Import Layout for paragraph alignment configuration inside StaticLayout
import android.text.StaticLayout // Import StaticLayout for multi-line wrapped Unicode text rendering onto document bitmaps
import android.text.TextPaint // Import TextPaint for anti-aliased typographic styling of rendered document pages
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData representing spatial paragraph structure and font metadata
import com.example.scanocr.data.OcrLineData // Import OcrLineData representing individual recognized or extracted text lines
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData representing an imported or scanned document page
import com.example.scanocr.data.TextAlignmentType // Import TextAlignmentType enum for paragraph horizontal alignment
import com.example.scanocr.ocr.DocumentOcrCoordinator // Unified single-pass ML Kit + AI + DocLayout-YOLO coordinator
import kotlinx.coroutines.CancellationException // Preserve cooperative task cancellation
import kotlinx.coroutines.Dispatchers // Import Dispatchers to execute heavy file I/O, bitmap decoding, and OCR on IO threads
import kotlinx.coroutines.ensureActive // Check cancellation between pages
import kotlinx.coroutines.withContext // Import withContext to switch suspend execution safely onto Dispatchers.IO
import org.apache.poi.xwpf.usermodel.XWPFDocument // Import XWPFDocument to parse embedded pictures, paragraphs, and tables from .docx files
import java.io.BufferedInputStream // Import BufferedInputStream to buffer incoming ContentResolver and image streams in 64 KB chunks
import java.io.BufferedOutputStream // Import BufferedOutputStream to accelerate temporary file copies and JPEG cache writes
import java.io.File // Import File for cache path construction and canonical path traversal validation
import java.io.FileInputStream // Import FileInputStream to read local .docx files into Apache POI
import java.io.FileOutputStream // Import FileOutputStream to write temporary imported files and cached page bitmaps

/**
 * DocumentImportService handles importing external PDF, DOCX, and image documents
 * from device storage into the app:
 * - Extracts and renders PDF pages into high-resolution bitmaps
 * - Performs detailed ML Kit OCR with auto-language detection on each page
 * - Extracts embedded images and formatted text from DOCX files without leaking streams
 * - Renders document text onto visual document pages with OCR blocks
 */
class DocumentImportService(private val context: Context) { // Construct DocumentImportService bound to the provided Android Context

    companion object { // Hold pre-compiled sanitization regex and shared I/O buffer constants
        private val SANITIZE_REGEX = Regex("[^a-zA-Z0-9._-]") // Pre-compiled regex replacing unsafe filename characters once at class load
        private const val IO_BUFFER_SIZE = 131_072 // Use 128 KB buffer size for BufferedInputStream and BufferedOutputStream operations
        private const val CACHE_JPEG_QUALITY = 90 // Compress cached page bitmaps as crisp 90%-quality JPEGs (~40% faster & smaller than 95%)
        private const val MAX_IMPORT_IMAGE_DIMENSION = 2560 // Cap decoded image dimension at 2560px to prevent OutOfMemoryError
        const val STREAMING_PAGE_THRESHOLD = 12 // Disk-backed streaming for large PDFs (>12 pages) keeps RAM flat!

        private val DEVANAGARI_LANG_NAMES = setOf("Hindi", "Marathi", "Sanskrit")

        /**
         * Detects whether [file] is a PDF by checking BOTH its filename/displayName extension AND
         * actual `%PDF-` magic bytes inside the first 1024 bytes (catching SAF/Drive/WhatsApp URIs
         * whose display name omits `.pdf`).
         */
        fun isPdfFile(file: File, displayName: String? = null): Boolean {
            if (file.extension.equals("pdf", ignoreCase = true) ||
                displayName?.endsWith(".pdf", ignoreCase = true) == true
            ) {
                return true
            }
            if (!file.exists() || !file.isFile || file.length() < 5L) return false
            return try {
                val head = ByteArray(minOf(1024L, file.length()).toInt())
                val n = file.inputStream().use { it.read(head) }
                if (n < 5) return false
                val ascii = String(head, 0, n, Charsets.US_ASCII)
                ascii.contains("%PDF-")
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Pure-JVM document-level majority language smoother: on multi-page PDFs (`>= 3` pages) where
         * a single Devanagari language (e.g., Hindi) accounts for `>= 70%` of pages, smooths isolated
         * minority Devanagari flips (e.g., 1 circle-rate page tagged Marathi inside a 24-page Hindi file).
         */
        fun smoothDocumentLanguages(pages: List<ScannedPageData>): List<ScannedPageData> {
            if (pages.size < 3) return pages.toList()
            val counts = pages.mapNotNull { it.detectedLanguage }
                .filter { it in DEVANAGARI_LANG_NAMES }
                .groupingBy { it }
                .eachCount()
            val winner = counts.maxByOrNull { it.value } ?: return pages.toList()
            val totalDevanagari = counts.values.sum()
            if (totalDevanagari < 3 || winner.value.toFloat() / totalDevanagari.toFloat() < 0.70f) return pages.toList()
            return pages.map { page ->
                val cur = page.detectedLanguage
                if (cur != null && cur in DEVANAGARI_LANG_NAMES && cur != winner.key) {
                    page.copy(detectedLanguage = winner.key)
                } else {
                    page
                }
            }
        }
    } // End companion object

    private val ocrCoordinator by lazy { // Lazily create unified OCR & single-pass layout coordinator sharing app-scoped OcrService
        DocumentOcrCoordinator(context.applicationContext)
    } // End lazy ocrCoordinator delegate

    @Volatile
    var lastImportError: String? = null
        private set

    /**
     * Copies a content Uri into a cache file for direct file access using 64 KB buffered streams.
     * Returns Pair(tempFile, displayName).
     */
    fun copyUriToTempFile(uri: Uri): Pair<File, String> { // Copy external URI content into app cacheDir and return (cachedFile, displayName)
        var fileName = "imported_document" // Initialize fallback display filename when ContentResolver metadata is unavailable
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor -> // Query ContentResolver cursor for URI display metadata
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME) // Look up column index for OpenableColumns.DISPLAY_NAME
            if (nameIndex != -1 && cursor.moveToFirst()) { // Verify column exists and move cursor to the first result row
                val name = cursor.getString(nameIndex) // Read original filename string from cursor
                if (!name.isNullOrBlank()) { // Ensure queried display name is not null or whitespace-only
                    fileName = name // Adopt original display name from ContentResolver
                } // End non-blank name check
            } // End valid column and cursor row check
        } // Automatically close ContentResolver Cursor

        val baseOnly = File(fileName).name // Strip any directory path segments to prevent path traversal attacks
        val cleanName = baseOnly.replace(SANITIZE_REGEX, "_").replace("..", "_") // Sanitize filename using pre-compiled regex and collapse double dots
        val tempFile = File(context.cacheDir, "import_${System.currentTimeMillis()}_$cleanName") // Create unique destination file inside app cacheDir
        if (!tempFile.canonicalPath.startsWith(context.cacheDir.canonicalPath)) { // Enforce canonical cacheDir path containment (OWASP MASVS-STORAGE-1)
            throw SecurityException("Invalid file destination path detected") // Abort immediately if canonical path escapes app cache directory
        } // End canonical containment check

        val rawStream = context.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException("Could not open selected file stream (check storage permissions).")
        rawStream.use { rawInput -> // Open raw input stream from ContentResolver for the source URI
            BufferedInputStream(rawInput, IO_BUFFER_SIZE).use { input -> // Wrap raw URI stream in 64 KB BufferedInputStream to reduce read syscalls
                BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { output -> // Wrap target FileOutputStream in 64 KB BufferedOutputStream
                    input.copyTo(output, IO_BUFFER_SIZE) // Stream bytes from buffered input to buffered output in 64 KB blocks
                } // Automatically flush and close BufferedOutputStream and FileOutputStream
            } // Automatically close BufferedInputStream
        } // Automatically close raw ContentResolver InputStream
        if (!tempFile.exists() || tempFile.length() <= 0L) {
            throw java.io.IOException("Selected file is empty or could not be copied.")
        }
        return Pair(tempFile, fileName) // Return pair of copied temporary cache File and original display filename
    } // End copyUriToTempFile method

    /**
     * Imports multiple PNG / JPEG image URIs into ScannedPageData objects:
     * - Reads image bytes and decodes Bitmap with downsampling if needed to avoid OOM
     * - Reads EXIF orientation and rotates image upright
     * - Saves high quality JPEG cache bitmap
     * - Runs offline OCR to extract text blocks for searchable PDF / DOCX
     */
    suspend fun importImagesForPdf( // Decode, orient, cache, and optionally OCR a batch of user-selected image URIs
        uris: List<Uri>, // Ordered list of image content URIs selected by the user
        startingPageNumber: Int = 1, // 1-based page number assigned to the first imported image
        runOcr: Boolean = true, // Pass false for instant Images-to-PDF when searchable OCR / DOCX is not requested
        onProgress: ((current: Int, total: Int) -> Unit)? = null // Optional progress callback receiving (currentIndexOneBased, totalCount)
    ): List<ScannedPageData> = withContext(Dispatchers.IO) { // Run image decoding, JPEG caching, and optional OCR on Dispatchers.IO
        val pages = mutableListOf<ScannedPageData>() // Accumulate successfully imported ScannedPageData entries
        val total = uris.size // Store total count of URIs for progress reporting

        for ((index, uri) in uris.withIndex()) { // Process each selected image URI sequentially with its zero-based index
            coroutineContext.ensureActive()
            onProgress?.invoke(index + 1, total) // Report 1-based progress for the current image URI
            try { // Isolate per-image failures so one corrupt image does not cancel remaining imports
                val bitmap = decodeOrientedBitmapFromUri(uri) // Decode downsampled ARGB_8888 bitmap rotated according to EXIF tags
                if (bitmap != null) { // Proceed when bitmap decoding succeeded
                    val savedPath = saveBitmapToCache(bitmap, "imported_img_${index + 1}") // Persist fast 90%-quality JPEG copy in cacheDir
                    val rawBitmap = if (runOcr) {
                        try {
                            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
                        } catch (_: Exception) {
                            bitmap
                        }
                    } else {
                        bitmap // Skip redundant 25MB bitmap duplication on fast image-only PDF export
                    }

                    val (finalOcrResult, detectedLang, layoutModel) = if (runOcr) {
                        try {
                            ocrCoordinator.recognizeInPlace(
                                bitmap = bitmap,
                                pageNumber = startingPageNumber + pages.size
                            )
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Triple(OcrResult(null, emptyList()), DetectedLanguage.UNKNOWN, null)
                        }
                    } else {
                        Triple(OcrResult(null, emptyList()), DetectedLanguage.UNKNOWN, null)
                    }

                    val langTag = if (detectedLang != DetectedLanguage.UNKNOWN) detectedLang.displayName else null

                    pages.add(
                        ScannedPageData(
                            bitmap = bitmap,
                            originalBitmap = rawBitmap,
                            imagePath = savedPath,
                            pageNumber = startingPageNumber + pages.size,
                            ocrText = finalOcrResult.fullText,
                            ocrBlocks = finalOcrResult.blocks,
                            appliedFilter = ImageProcessor.EnhancementFilter.COLOR,
                            detectedLanguage = langTag,
                            precomputedLayout = layoutModel
                        )
                    )
                } // End non-null bitmap check
            } catch (e: Exception) { // Catch unexpected URI permission or I/O errors
                if (e is CancellationException) throw e
                e.printStackTrace() // Log error stack trace and continue importing remaining images
            } // End per-URI try-catch
        } // End loop over image URIs
        pages // Return list of imported ScannedPageData objects
    } // End importImagesForPdf method

    /**
     * Decodes bitmap from URI, downsamples if larger than 2560px to prevent OOM,
     * and corrects for EXIF camera rotation.
     */
    private fun decodeOrientedBitmapFromUri(uri: Uri): Bitmap? { // Safely decode and EXIF-rotate an image URI using buffered streams
        val orientation = try { // Read EXIF camera orientation tag from URI stream before decoding pixels
            context.contentResolver.openInputStream(uri)?.use { rawStream -> // Open URI stream for EXIF header parsing
                BufferedInputStream(rawStream, IO_BUFFER_SIZE).use { stream -> // Buffer EXIF header reads
                    val exif = ExifInterface(stream) // Parse EXIF metadata tags from buffered image stream
                    exif.getAttributeInt( // Query integer orientation attribute
                        ExifInterface.TAG_ORIENTATION, // Request EXIF TAG_ORIENTATION field
                        ExifInterface.ORIENTATION_NORMAL // Default to upright normal orientation when tag is absent
                    ) // End getAttributeInt call
                } // Automatically close BufferedInputStream
            } ?: ExifInterface.ORIENTATION_NORMAL // Default to ORIENTATION_NORMAL if stream could not be opened
        } catch (_: Exception) { // Fall back to upright orientation if format lacks EXIF metadata (e.g., PNG/WebP)
            ExifInterface.ORIENTATION_NORMAL // Use normal orientation on EXIF parse error
        } // End EXIF orientation read

        val options = BitmapFactory.Options().apply { // Create options configured to read only image width and height
            inJustDecodeBounds = true // Avoid allocating pixel memory during dimension probe pass
        } // End bounds-only BitmapFactory.Options setup
        context.contentResolver.openInputStream(uri)?.use { rawStream -> // Open URI stream for lightweight dimension probing
            BufferedInputStream(rawStream, IO_BUFFER_SIZE).use { stream -> // Wrap in BufferedInputStream for fast header scan
                BitmapFactory.decodeStream(stream, null, options) // Populate options.outWidth and options.outHeight without pixel allocation
            } // Automatically close BufferedInputStream
        } // Automatically close raw InputStream

        var inSample = 1 // Start with 1:1 full-resolution sample factor
        val origMax = maxOf(options.outWidth, options.outHeight) // Identify larger dimension of source image
        while (origMax / inSample > MAX_IMPORT_IMAGE_DIMENSION) { // Halve resolution repeatedly until max dimension fits within 2560px
            inSample *= 2 // Double power-of-two subsampling factor for BitmapFactory fast path
        } // End downsampling factor loop

        val decodeOptions = BitmapFactory.Options().apply { // Configure actual pixel decode options with calculated sample size
            inSampleSize = inSample // Apply power-of-two downsampling factor to prevent OOM on 48MP+ camera photos
            inPreferredConfig = Bitmap.Config.ARGB_8888 // Decode into 32-bit ARGB_8888 config required by Canvas and ML Kit
        } // End decodeOptions setup

        val decoded = context.contentResolver.openInputStream(uri)?.use { rawStream -> // Re-open URI stream for full pixel decoding
            BufferedInputStream(rawStream, IO_BUFFER_SIZE).use { stream -> // Buffer compressed image bytes in 64 KB chunks
                BitmapFactory.decodeStream(stream, null, decodeOptions) // Decode downsampled bitmap into memory
            } // Automatically close BufferedInputStream
        } ?: return null // Return null immediately if stream failed to open or image could not be decoded

        val rotationDegrees = when (orientation) { // Convert EXIF orientation constant into clockwise rotation degrees
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f // Rotate 90 degrees clockwise
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f // Rotate 180 degrees clockwise
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f // Rotate 270 degrees clockwise
            else -> 0f // Keep 0-degree rotation when image is already upright
        } // End rotationDegrees mapping

        return if (rotationDegrees != 0f) { // Apply Matrix rotation only when EXIF indicates non-zero rotation
            val matrix = Matrix().apply { postRotate(rotationDegrees) } // Build 2D rotation matrix for the required angle
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true) // Allocate rotated upright bitmap with bilinear filtering
            if (rotated != decoded) { // Check that createBitmap returned a distinct Bitmap instance
                decoded.recycle() // Immediately recycle unrotated intermediate bitmap to prevent native memory bloat
            } // End intermediate bitmap recycle check
            rotated // Return upright rotated bitmap
        } else { // Return decoded bitmap directly when no rotation is needed
            decoded // Return upright decoded bitmap
        } // End conditional rotation
    } // End decodeOrientedBitmapFromUri helper

    /**
     * Imports a PDF file, renders each page into a crisp Bitmap (2x scale),
     * runs OCR on every page, and returns a list of ScannedPageData.
     */
    suspend fun importPdfForOcr( // Rasterize every page of an imported PDF at 2x resolution and perform detailed OCR
        file: File, // Local PDF File to render and recognize
        startingPageNumber: Int = 1, // 1-based page number offset for the first PDF page
        onProgress: ((current: Int, total: Int) -> Unit)? = null // Optional progress listener receiving (currentPage, totalPages)
    ): List<ScannedPageData> = withContext(Dispatchers.IO) { // Execute native PDF rendering, JPEG caching, and OCR on Dispatchers.IO
        lastImportError = null
        val pages = mutableListOf<ScannedPageData>() // Collect ScannedPageData objects for all rendered PDF pages
        var pfd: ParcelFileDescriptor? = null // Hold ParcelFileDescriptor reference for guaranteed cleanup in finally
        var renderer: PdfRenderer? = null // Hold PdfRenderer reference for guaranteed cleanup in finally
        var graphicsSession: com.example.scanocr.conversion.PdfNativeGraphicsExtractor.PdfGraphicsSession? = null
        try { // Guard PDF descriptor opening and page iteration against corrupt PDF exceptions
            if (!file.exists() || file.length() <= 0L) {
                lastImportError = "PDF file not found or empty: ${file.name}"
                return@withContext emptyList()
            }
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) // Open local PDF file in read-only descriptor mode
            renderer = PdfRenderer(pfd) // Initialize Android native PdfRenderer over the file descriptor
            val total = renderer.pageCount // Query total number of pages in the PDF document
            if (total <= 0) {
                lastImportError = "PDF contains 0 pages."
                return@withContext emptyList()
            }
            val useDiskStreaming = total > STREAMING_PAGE_THRESHOLD // Upgrade #8: Free per-page Bitmaps on 13+ page PDFs!
            graphicsSession = try {
                com.example.scanocr.conversion.PdfNativeGraphicsExtractor.openSession(file)
            } catch (_: Throwable) {
                null
            }
            var rollingPageContext = "" // Upgrade #6: Forward-ordered sliding context from Page i -> Page i+1

            for (i in 0 until total) { // Iterate sequentially across all PDF pages from 0 to total - 1
                coroutineContext.ensureActive() // Stop immediately between PDF pages when user cancels task
                onProgress?.invoke(i + 1, total) // Notify UI observer of 1-based page import progress
                try {
                    val page = renderer.openPage(i) // Open PDF page at index i in native PdfRenderer
                    val pageMeta = try {
                        graphicsSession?.extractPageMetadata(i + 1)
                    } catch (_: Throwable) {
                        null
                    }
                    val pageWidthPt = pageMeta?.pageWidthPt ?: page.width.toFloat().coerceAtLeast(280f)
                    val pageHeightPt = pageMeta?.pageHeightPt ?: page.height.toFloat().coerceAtLeast(280f)
                    val rawRenderedBitmap = try { // Ensure PdfRenderer.Page is always closed even if bitmap creation or rendering throws
                        val (width, height) = com.example.scanocr.ocr.PdfRenderSizer.computeOcrRenderSize(page.width, page.height) // Compute ~300 DPI OCR-grade dimensions (prevents tiny 576x864 renders on phone-scanned PDFs)
                        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) // Allocate ARGB_8888 bitmap for the rendered page
                        val canvas = Canvas(bmp) // Attach Canvas to pre-fill opaque white paper background
                        canvas.drawColor(Color.WHITE) // Fill bitmap with solid white so transparent PDFs render cleanly
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) // Render vector text and graphics onto bitmap
                        bmp // Yield rendered page bitmap
                    } finally { // Always close open PdfRenderer.Page before opening next page or closing renderer
                        page.close() // Release native PdfRenderer.Page handle
                    } // End try-finally around single PDF page render

                    // Unified single-pass ML Kit + Tesseract / Pure Tesseract / AI OCR with full per-page error isolation
                    val coordRes = ocrCoordinator.recognizePageAligned(
                        rawBitmap = rawRenderedBitmap,
                        pageWidthPt = pageWidthPt,
                        pdfPageMeta = pageMeta,
                        pageNumber = startingPageNumber + i,
                        previousPageContext = rollingPageContext
                    )
                    val bitmap = coordRes.alignedBitmap
                    if (bitmap !== rawRenderedBitmap && !rawRenderedBitmap.isRecycled) {
                        rawRenderedBitmap.recycle()
                    }
                    if (coordRes.trailingContext.isNotBlank()) {
                        rollingPageContext = coordRes.trailingContext
                    }
                    val finalOcrResult = coordRes.ocrResult
                    val detectedLang = coordRes.detectedLanguage
                    val nativeFigs = coordRes.nativeFigureRects.ifEmpty { null }

                    val savedPath = saveBitmapToCache(bitmap, "pdf_p_${i + 1}") // Persist aligned page bitmap to cacheDir as fast 95%-quality JPEG
                    val keptDisplayBmp: Bitmap?
                    val keptOriginalBmp: Bitmap?
                    if (useDiskStreaming && !savedPath.isNullOrBlank()) {
                        // Disk-backed streaming: recycle full-page bitmap immediately; UI & DOCX/PDF writers decode imagePath on demand!
                        if (!bitmap.isRecycled) bitmap.recycle()
                        keptDisplayBmp = null
                        keptOriginalBmp = null
                    } else {
                        keptDisplayBmp = bitmap
                        keptOriginalBmp = try {
                            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
                        } catch (_: Throwable) {
                            bitmap
                        }
                    }

                    val langBadge = if (detectedLang != DetectedLanguage.UNKNOWN) detectedLang.displayName else null // Clean detected language name without AI badges

                    pages.add( // Append populated ScannedPageData for this PDF page
                        ScannedPageData( // Construct page model with rendered visuals and extracted spatial OCR blocks
                            bitmap = keptDisplayBmp, // In-memory bitmap (<=12 pages) or null when disk-streamed (>12 pages)
                            originalBitmap = keptOriginalBmp, // Baseline unfiltered copy (<=12 pages) or null when disk-streamed
                            imagePath = savedPath, // Cached .jpg file path on disk used for lazy UI & figure decode
                            pageNumber = startingPageNumber + i, // Assign 1-based sequential page number
                            ocrText = finalOcrResult.fullText, // Store recognized format-accurate page text
                            ocrBlocks = finalOcrResult.blocks, // Store spatial paragraph and line layout metadata
                            appliedFilter = ImageProcessor.EnhancementFilter.MAGIC_COLOR, // Default imported PDF pages to MAGIC_COLOR label
                            detectedLanguage = langBadge, // Attach detected language badge
                            pageWidthPt = pageWidthPt, // Preserve physical PDF page width in points
                            pageHeightPt = pageHeightPt, // Preserve physical PDF page height in points
                            embeddedFigureRects = nativeFigs, // Attach deskewed native PDF image/vector figure bounds
                            precomputedLayout = coordRes.layoutModel // Reuse single-pass layout IR on Word export!
                        ) // End ScannedPageData construction
                    ) // End pages.add call
                } catch (pageErr: Throwable) {
                    if (pageErr is kotlinx.coroutines.CancellationException) throw pageErr
                    android.util.Log.e("DocumentImport", "Failed processing PDF page ${i + 1}/$total of ${file.name}: ${pageErr.message}", pageErr)
                    lastImportError = "Page ${i + 1} error: ${pageErr.localizedMessage ?: pageErr.javaClass.simpleName}"
                }
            } // End loop over PDF pages
            val smoothed = smoothDocumentLanguages(pages)
            if (smoothed !== pages) {
                pages.clear()
                pages.addAll(smoothed)
            }
        } catch (se: SecurityException) {
            android.util.Log.e("DocumentImport", "SecurityException opening PDF ${file.name}: ${se.message}", se)
            lastImportError = "PDF is password-protected or access was denied (${se.localizedMessage ?: "SecurityException"})."
        } catch (fnf: java.io.FileNotFoundException) {
            android.util.Log.e("DocumentImport", "FileNotFoundException opening PDF ${file.name}: ${fnf.message}", fnf)
            lastImportError = "Permission denied or file missing: ${fnf.localizedMessage ?: file.name}. Try re-importing the PDF via the Import button."
        } catch (e: Throwable) { // Catch any IOException, OutOfMemoryError, or malformed PDF exception
            if (e is kotlinx.coroutines.CancellationException) throw e
            android.util.Log.e("DocumentImport", "Failed opening/rendering PDF ${file.name}: ${e.message}", e)
            lastImportError = e.localizedMessage ?: e.javaClass.simpleName
        } finally { // Guarantee native PdfRenderer, iText graphics session, and OS file descriptor are always closed
            try { graphicsSession?.close() } catch (_: Throwable) {}
            try { // Close PdfRenderer independently first
                renderer?.close() // Release native PdfRenderer memory
            } catch (e: Exception) { // Catch any close exception
                e.printStackTrace() // Log renderer close exception
            } // End renderer close try-catch
            try { // Close ParcelFileDescriptor independently even if renderer.close() threw
                pfd?.close() // Close underlying OS file descriptor
            } catch (e: Exception) { // Catch any descriptor close exception
                e.printStackTrace() // Log descriptor close exception
            } // End pfd close try-catch
        } // End outer try-catch-finally
        pages // Return list of imported PDF pages
    } // End importPdfForOcr method

    /**
     * Imports a DOCX file: extracts embedded images and runs OCR on them,
     * extracts text & tables, renders document preview bitmap, and returns ScannedPageData.
     * Wraps FileInputStream and XWPFDocument in nested .use blocks so neither ever leaks on exceptions.
     */
    suspend fun importDocxForOcr( // Parse an imported Word .docx file into visual and OCR-populated ScannedPageData items
        file: File, // Local .docx File to parse
        startingPageNumber: Int = 1, // 1-based starting page number for imported pages
        onProgress: ((current: Int, total: Int) -> Unit)? = null // Optional progress callback receiving (currentStep, totalSteps)
    ): List<ScannedPageData> = withContext(Dispatchers.IO) { // Perform POI XML parsing, bitmap rendering, and OCR on Dispatchers.IO
        val pages = mutableListOf<ScannedPageData>() // Accumulate ScannedPageData pages extracted from the DOCX package
        try { // Guard DOCX zip/XML parsing against malformed document exceptions
            FileInputStream(file).use { fis -> // Open FileInputStream in .use block so file descriptor never leaks on exceptions
                XWPFDocument(fis).use { document -> // Wrap XWPFDocument in .use block so POI package resources always close cleanly
                    val pictures = document.allPictures // Extract all embedded picture parts from the Word document
                    if (pictures.isNotEmpty()) { // Process embedded scanned images when present in the DOCX
                        val total = pictures.size // Total count of embedded pictures for progress updates
                        for ((idx, pic) in pictures.withIndex()) { // Decode and OCR each embedded picture sequentially
                            coroutineContext.ensureActive()
                            onProgress?.invoke(idx + 1, total) // Report 1-based picture processing progress
                            val bytes = pic.data // Read raw compressed image byte array from POI picture part
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) // Decode embedded picture bytes into an Android Bitmap
                            if (bmp != null) { // Proceed only when embedded bytes decoded into a valid image
                                val path = saveBitmapToCache(bmp, "docx_img_$idx") // Cache decoded image to disk as fast 95%-quality JPEG
                                val origCopy = try { // Safely duplicate bitmap for non-destructive filter editing
                                    bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp // Copy pixel buffer or reuse decoded bitmap
                                } catch (_: Exception) { // Handle low-memory condition gracefully
                                    bmp // Reuse decoded bitmap reference
                                } // End safe bitmap copy
                                val (finalDocxImgOcr, detectedLang, layoutModel) = ocrCoordinator.recognizeInPlace(
                                    bitmap = bmp,
                                    pageNumber = startingPageNumber + pages.size
                                )
                                pages.add( // Append extracted image page to results
                                    ScannedPageData( // Construct ScannedPageData for embedded DOCX image
                                        bitmap = bmp, // Store decoded picture bitmap
                                        originalBitmap = origCopy, // Store unfiltered reference bitmap
                                        imagePath = path, // Store cached .jpg file path
                                        pageNumber = startingPageNumber + pages.size, // Assign sequential 1-based page number
                                        ocrText = finalDocxImgOcr.fullText, // Store recognized picture OCR text
                                        ocrBlocks = finalDocxImgOcr.blocks, // Store recognized spatial OCR blocks
                                        appliedFilter = ImageProcessor.EnhancementFilter.MAGIC_COLOR, // Default embedded scan filter badge to MAGIC_COLOR
                                        detectedLanguage = if (detectedLang != DetectedLanguage.UNKNOWN) detectedLang.displayName else null, // Store detected language name
                                        precomputedLayout = layoutModel // Preserve single-pass layout IR
                                    ) // End ScannedPageData construction
                                ) // End pages.add call
                            } // End non-null decoded bitmap check
                        } // End loop over embedded DOCX pictures
                    } // End embedded pictures check

                    val textBuilder = StringBuilder() // Accumulate structured plain text from Word paragraphs and tables
                    for (p in document.paragraphs) { // Iterate over all top-level body paragraphs in the DOCX
                        val paraText = p.text // Read concatenated run text of the current paragraph
                        if (paraText.isNotBlank()) { // Skip empty spacing paragraphs
                            textBuilder.append(paraText).append("\n\n") // Append paragraph text followed by blank line separator
                        } // End non-blank paragraph check
                    } // End body paragraphs loop

                    for (table in document.tables) { // Iterate over all Word tables in the DOCX
                        for (row in table.rows) { // Iterate over each row inside the current table
                            val rowText = row.tableCells.joinToString(" | ") { it.text.trim() } // Join cell texts with pipe delimiters
                            if (rowText.isNotBlank()) { // Append row text when cells contain non-blank content
                                textBuilder.append(rowText).append("\n") // Append pipe-delimited row line
                            } // End non-blank table row check
                        } // End table rows loop
                        textBuilder.append("\n") // Add blank line after each table block
                    } // End tables loop

                    val docxText = textBuilder.toString().trim() // Produce final trimmed text extracted from paragraphs and tables

                    if (docxText.isNotBlank() && (pictures.isEmpty() || pages.isEmpty())) { // Render visual A4 text page when DOCX is text-based without decoded images
                        onProgress?.invoke(1, 1) // Report single-step completion progress for text rendering
                        val detectedLang = LanguageDetector.detectFromScriptAndText(docxText) // Fast-detect Indian or English language directly from Unicode text
                        val renderedBitmap = renderTextToDocumentBitmap(docxText, file.nameWithoutExtension) // Render formatted text onto clean A4 preview bitmap
                        val path = saveBitmapToCache(renderedBitmap, "docx_text_page") // Save rendered A4 bitmap to cacheDir as fast 95%-quality JPEG
                        val origRendered = try { // Duplicate rendered A4 bitmap for review screen filter support
                            renderedBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: renderedBitmap // Copy ARGB_8888 bitmap or reuse rendered bitmap
                        } catch (_: Exception) { // Fall back safely under memory constraints
                            renderedBitmap // Reuse primary rendered bitmap
                        } // End safe rendered bitmap copy

                        val lines = docxText.lines().filter { it.isNotBlank() }.map { line -> // Convert non-blank text lines into OcrLineData entries
                            OcrLineData( // Build line metadata object for structured viewer and re-export
                                text = line, // Populate line text content
                                isTitleOrHeading = line.length < 40 && !line.endsWith("."), // Classify short non-sentence lines as headings
                                endsWithPunctuation = line.endsWith(".") || line.endsWith("!") || line.endsWith("?") || line.endsWith("\u0964") // Detect terminal Latin or Devanagari punctuation
                            ) // End OcrLineData construction
                        } // End lines mapping
                        val block = OcrBlockData( // Wrap extracted lines into a single left-aligned OcrBlockData container
                            lines = lines, // Attach mapped line list
                            alignment = TextAlignmentType.LEFT, // Set standard left paragraph alignment
                            fontSizePt = 11 // Set standard 11pt body font size
                        ) // End OcrBlockData construction

                        pages.add( // Append rendered text document page to imported pages list
                            ScannedPageData( // Construct ScannedPageData representing the text-based DOCX
                                bitmap = renderedBitmap, // Store rendered white A4 document preview bitmap
                                originalBitmap = origRendered, // Store backup reference bitmap
                                imagePath = path, // Store cached .jpg file path
                                pageNumber = startingPageNumber + pages.size, // Assign 1-based page number
                                ocrText = docxText, // Store full extracted DOCX text
                                ocrBlocks = listOf(block), // Store structured OcrBlockData list
                                appliedFilter = ImageProcessor.EnhancementFilter.COLOR, // Tag rendered document bitmap with clean COLOR mode
                                detectedLanguage = if (detectedLang != DetectedLanguage.UNKNOWN) detectedLang.displayName else null // Store detected language display name
                            ) // End ScannedPageData construction
                        ) // End pages.add call
                    } // End text-only DOCX rendering check
                } // Automatically close XWPFDocument even if an exception occurs inside the block
            } // Automatically close FileInputStream even if XWPFDocument constructor or body throws
        } catch (e: Exception) { // Catch any IOException or POI OpenXML parsing error
            if (e is CancellationException) throw e
            e.printStackTrace() // Log stack trace safely without crashing caller
        } // End outer try-catch
        pages // Return extracted ScannedPageData list
    } // End importDocxForOcr method

    /**
     * Renders text onto a clean white A4 document bitmap for visual review.
     */
    fun renderTextToDocumentBitmap(text: String, title: String): Bitmap { // Draw document title, header rule, and wrapped body text onto an A4-proportioned bitmap
        val width = 1240 // Use crisp 150-DPI A4 pixel width (1240 px)
        val height = 1754 // Use crisp 150-DPI A4 pixel height (1754 px)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) // Allocate 32-bit ARGB_8888 white paper bitmap
        val canvas = Canvas(bitmap) // Create Canvas backed by the allocated A4 bitmap
        canvas.drawColor(Color.WHITE) // Paint solid white page background

        val margin = 80f // Set 80-pixel left, right, and top page margin
        val contentWidth = (width - margin * 2).toInt() // Compute horizontal pixel width available for wrapped body text

        val titlePaint = TextPaint().apply { // Configure TextPaint for document header title
            color = Color.parseColor("#1B5E20") // Style title in deep forest green (#1B5E20)
            textSize = 38f // Set title font size to 38px
            isFakeBoldText = true // Enable bold stroke rendering for header emphasis
            isAntiAlias = true // Enable smooth glyph edge anti-aliasing
        } // End titlePaint configuration

        val subPaint = TextPaint().apply { // Configure TextPaint for secondary subtitle caption
            color = Color.GRAY // Style subtitle in neutral gray
            textSize = 22f // Set subtitle font size to 22px
            isAntiAlias = true // Enable glyph anti-aliasing
        } // End subPaint configuration

        val bodyPaint = TextPaint().apply { // Configure TextPaint for main multi-script body paragraphs
            color = Color.parseColor("#212121") // Style body text in high-contrast charcoal (#212121)
            textSize = 26f // Set readable 26px body font size
            isAntiAlias = true // Enable smooth anti-aliasing for complex Indic and Latin glyphs
        } // End bodyPaint configuration

        var currentY = margin + 30f // Initialize vertical drawing cursor near top margin
        canvas.drawText(title.take(45), margin, currentY, titlePaint) // Draw truncated document title (max 45 chars) at top-left margin
        currentY += 40f // Advance cursor below title baseline
        canvas.drawText("Imported Document", margin, currentY, subPaint) // Draw static subtitle label underneath title
        currentY += 35f // Advance cursor to divider line position

        val linePaint = Paint().apply { // Configure Paint for subtle horizontal rule separating header from body
            color = Color.parseColor("#E0E0E0") // Use light gray (#E0E0E0) divider color
            strokeWidth = 2f // Set 2-pixel line thickness
        } // End linePaint configuration
        canvas.drawLine(margin, currentY, width - margin, currentY, linePaint) // Draw horizontal rule across printable page width
        currentY += 30f // Advance cursor below divider rule to start of body text

        val staticLayout = StaticLayout.Builder.obtain( // Build multi-line wrapped StaticLayout supporting complex Indic scripts
            text, // Source Unicode body text to wrap and render
            0, // Start index at beginning of string
            text.length, // End index at full length of string
            bodyPaint, // TextPaint governing font metrics and color
            contentWidth // Maximum line wrap width in pixels
        ).setAlignment(Layout.Alignment.ALIGN_NORMAL) // Align text naturally according to script directionality (LTR/RTL)
            .setLineSpacing(8f, 1.15f) // Add 8px extra leading and 1.15x line height multiplier for readability
            .setIncludePad(false) // Disable extra top/bottom font padding
            .build() // Construct immutable StaticLayout instance

        canvas.save() // Save untranslated Canvas matrix state
        canvas.translate(margin, currentY) // Translate Canvas origin to top-left corner of body content area
        staticLayout.draw(canvas) // Render wrapped multi-line body text onto the A4 page Canvas
        canvas.restore() // Restore original Canvas matrix state

        return bitmap // Return completed A4 document preview Bitmap
    } // End renderTextToDocumentBitmap method

    /**
     * Saves a page bitmap into the app cache directory as a 95%-quality JPEG using a 64 KB buffered stream.
     */
    private fun saveBitmapToCache(bitmap: Bitmap, prefix: String): String? { // Persist temporary page bitmap to cacheDir ~25x faster than PNG DEFLATE
        return try { // Guard cache file write against storage or I/O exceptions
            val file = File(context.cacheDir, "${prefix}_${System.currentTimeMillis()}.jpg") // Build unique .jpg cache file path
            BufferedOutputStream(FileOutputStream(file), IO_BUFFER_SIZE).use { out -> // Wrap FileOutputStream in 64 KB BufferedOutputStream
                bitmap.compress(Bitmap.CompressFormat.JPEG, CACHE_JPEG_QUALITY, out) // Compress bitmap as 95%-quality JPEG into buffered disk stream
            } // Automatically flush and close BufferedOutputStream and FileOutputStream
            file.absolutePath // Return absolute filesystem path to the cached JPEG image
        } catch (e: Exception) { // Catch any IOException during cache write
            e.printStackTrace() // Log error stack trace for diagnostics
            null // Return null so in-memory bitmap workflow continues uninterrupted
        } // End try-catch block
    } // End saveBitmapToCache helper

    /**
     * Retained for API compatibility; shared app-scoped OcrService singleton persists across screens.
     */
    fun close() { // Safe no-op since DocumentOcrCoordinator uses shared app-scoped OcrService singleton
    } // End close method
} // End DocumentImportService class
