package com.example.scanocr // Define root package for core ScanOCR document generation services

import android.content.Context // Import Android Context for storage access, AI manager, and MediaScanner indexing
import android.graphics.Bitmap // Import Bitmap for encoding scanned page images into JPEG byte streams
import android.graphics.BitmapFactory // On-demand disk-backed bitmap decoding for streamed 100+ page PDFs
import android.media.MediaScannerConnection // Import MediaScannerConnection to index newly saved or deleted documents in Android MediaStore
import android.os.Environment // Import Environment to locate the device's public Documents directory
import com.example.scanocr.ai.AiModelManager // Import AiModelManager to obtain shared Phase 3 DocLayout-YOLO ONNX engine
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData representing spatial paragraph bounding boxes and typography
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData holding page bitmaps, OCR blocks, and detected language metadata
import com.example.scanocr.data.TextAlignmentType // Import TextAlignmentType enum for left, center, right, and justified alignment
import com.example.scanocr.ocr.DocumentOcrCoordinator // Unified single-pass ML Kit + AI + DocLayout-YOLO coordinator
import com.itextpdf.io.font.PdfEncodings // Identity-H Unicode encoding for Devanagari searchable PDF text layer
import com.itextpdf.io.font.constants.StandardFonts // Import StandardFonts for embedding the invisible searchable PDF text layer
import com.itextpdf.io.image.ImageDataFactory // Import ImageDataFactory to wrap compressed JPEG byte arrays for iText PDF embedding
import com.itextpdf.kernel.font.PdfFont // PDF font handle for Latin & Devanagari invisible text selection
import com.itextpdf.kernel.font.PdfFontFactory // Import PdfFontFactory to instantiate PDF fonts for the invisible OCR text layer
import com.itextpdf.kernel.geom.PageSize // Import PageSize to configure A4 and US Legal PDF page dimensions
import com.itextpdf.kernel.pdf.PdfDocument // Import PdfDocument representing the low-level iText PDF document structure and info metadata
import com.itextpdf.kernel.pdf.PdfWriter // Import PdfWriter to stream encoded PDF structures to disk
import com.itextpdf.kernel.pdf.canvas.PdfCanvas // Import PdfCanvas to draw invisible searchable OCR text at exact page coordinates
import com.itextpdf.layout.Document // Import high-level iText Document layout container for adding page images and page breaks
import com.itextpdf.layout.element.AreaBreak // Import AreaBreak to insert explicit page breaks between multi-page scans
import com.itextpdf.layout.element.Image // Import iText Image element for scaling and centering page bitmaps on PDF pages
import com.itextpdf.layout.properties.AreaBreakType // Import AreaBreakType to specify NEXT_PAGE transitions in multi-page PDFs
import kotlinx.coroutines.CancellationException // Preserve structured coroutine cancellation without leaving partial PDFs
import kotlinx.coroutines.Dispatchers // Import Dispatchers to offload heavy OCR, image compression, and disk I/O onto IO threads
import kotlinx.coroutines.async // Import async to execute PDF/DOCX export and multi-core page JPEG encoding concurrently
import kotlinx.coroutines.awaitAll // Await bounded parallel JPEG compression batches cleanly
import kotlinx.coroutines.coroutineScope // Import coroutineScope to coordinate structured parallel PDF and DOCX export tasks
import kotlinx.coroutines.ensureActive // Cooperatively stop saving/OCR between pages when user cancels a running task
import kotlinx.coroutines.withContext // Import withContext to switch suspend functions safely onto Dispatchers.IO
import java.io.BufferedOutputStream // Import BufferedOutputStream to batch disk writes into 256 KB chunks for fast file output
import java.io.ByteArrayOutputStream // Import ByteArrayOutputStream to hold compressed JPEG bytes in pre-sized memory buffers
import java.io.File // Import File for filesystem path manipulation, canonical containment checks, and file deletion
import java.io.FileInputStream // Inspect JPEG magic headers for zero-decode disk-streamed page passthrough
import java.io.FileOutputStream // Import FileOutputStream to open writable file handles for target PDF and DOCX files
import java.text.Normalizer // Import Normalizer to apply canonical Unicode NFC normalization for Indic script matras
import java.text.SimpleDateFormat // Import SimpleDateFormat to format timestamps for default filenames and gallery display dates
import java.util.Date // Import Date to wrap epoch millisecond timestamps for date formatting
import java.util.Locale // Import Locale to respect the user's device locale when formatting dates
import kotlin.coroutines.coroutineContext // Check active coroutine state inside suspend loops
import kotlin.math.abs // Import abs to measure horizontal center separation when detecting two-column layouts

/**
 * PdfGenerationService generates searchable sandwich PDFs and layout-accurate DOCX files
 * from scanned document pages, manages saved documents in Documents/ScanOCR, and coordinates
 * pre-export OCR processing.
 */
class PdfGenerationService(private val context: Context) { // Construct PdfGenerationService with an Android Context for storage and AI access

    companion object { // Hold pre-compiled regular expressions, buffer size constants, and stateless layout/optimization helpers
        private val SANITIZE_FILENAME_REGEX = Regex("[^a-zA-Z0-9._-]") // Pre-compiled regex stripping unsafe filename characters once at class load
        private val CONTROL_CHARS_REGEX = Regex("[\\x00-\\x1F\\x7F]") // Pre-compiled regex removing ASCII control characters inside PDF line loops
        private const val IO_BUFFER_SIZE = 262_144 // Use 256 KB output buffer to minimize write syscalls on multi-page PDFs
        private const val INITIAL_JPEG_BUFFER_SIZE = 262_144 // Pre-allocate 256 KB per JPEG stream to avoid repeated reallocations
        private const val JPEG_QUALITY = 88 // Crisp 88% JPEG quality (~35% faster encode & ~2x smaller PDFs with sharp Devanagari text)
        const val MAX_PDF_EMBED_LONG_SIDE_PX = 2480 // Cap oversized 12-48MP raw bitmaps at 300-DPI A4 long edge while preserving OCR coordinate space
        private const val MAX_PARALLEL_JPEG_BATCH = 4 // Bound concurrent JPEG encode workers for speed + flat peak memory

        /** Pure-JVM helper computing aspect-preserving PDF embed raster dimensions (capped at 300-DPI A4). */
        fun computePdfEmbedDimensions(
            width: Int,
            height: Int,
            maxLongSidePx: Int = MAX_PDF_EMBED_LONG_SIDE_PX
        ): Pair<Int, Int> {
            val safeW = width.coerceAtLeast(1)
            val safeH = height.coerceAtLeast(1)
            val longSide = maxOf(safeW, safeH)
            if (longSide <= maxLongSidePx) return Pair(safeW, safeH)
            val scale = maxLongSidePx.toFloat() / longSide.toFloat()
            return Pair(
                (safeW * scale).toInt().coerceAtLeast(1),
                (safeH * scale).toInt().coerceAtLeast(1)
            )
        }

        /** Pure-JVM check for JPEG SOI magic bytes (`0xFF 0xD8`) enabling zero-decode disk JPEG passthrough. */
        fun isJpegMagicHeader(header: ByteArray, bytesRead: Int): Boolean {
            return bytesRead >= 2 &&
                (header[0].toInt() and 0xFF) == 0xFF &&
                (header[1].toInt() and 0xFF) == 0xD8
        }

        /** Pure-JVM helper choosing bounded multi-core parallelism for batch page JPEG compression. */
        fun computeCompressionParallelism(pageCount: Int, availableProcessors: Int): Int {
            if (pageCount <= 1) return 1
            return minOf(pageCount, availableProcessors.coerceAtLeast(1), MAX_PARALLEL_JPEG_BATCH)
        }

        /** Pure-JVM helper returning a safe sibling temp file for atomic PDF/DOCX writes. */
        fun atomicTempFileFor(targetFile: File): File {
            return File(targetFile.parentFile, ".${targetFile.name}.tmp")
        }

        /**
         * Segment OCR blocks on a page into top-to-bottom single blocks and two-column rows
         * based on bounding box vertical overlap and horizontal column separation.
         */
        fun segmentPageLayout( // Public companion layout segmentation helper callable statically without an instance
            blocks: List<OcrBlockData>, // List of spatial OCR blocks extracted from a single scanned page
            imageWidth: Int, // Width of the source page bitmap in pixels for horizontal column calculations
            imageHeight: Int // Height of the source page bitmap in pixels for vertical ordering fallback
        ): List<PageLayoutItem> { // Return ordered list of Single and TwoColumns layout items
            if (blocks.isEmpty()) return emptyList() // Return empty layout immediately when the page has no OCR blocks

            val sortedBlocks = blocks.sortedBy { block -> // Sort OCR blocks vertically from top of page to bottom of page
                block.boundingBox?.top ?: (block.relativeTopPercent * imageHeight).toInt() // Prefer exact pixel top coordinate or fall back to relative percentage
            } // End vertical block sorting
            val items = mutableListOf<PageLayoutItem>() // Accumulate ordered single-column and two-column layout items
            val consumed = BooleanArray(sortedBlocks.size) // Track which sorted block indices have already been assigned to a layout item

            for (i in sortedBlocks.indices) { // Walk through every sorted OCR block in top-down reading order
                if (consumed[i]) continue // Skip blocks already grouped into an earlier two-column row
                val b1 = sortedBlocks[i] // Retrieve the primary candidate block at index i
                val box1 = b1.boundingBox // Extract pixel bounding box of the primary candidate block

                val isBroad = b1.relativeWidthPercent > 0.60f || b1.isHeading || b1.alignment == TextAlignmentType.CENTER // Identify wide, heading, or centered full-width blocks
                if (isBroad || box1 == null) { // Render wide blocks, headings, centered titles, or boxless blocks as single full-width items
                    items.add(PageLayoutItem.Single(b1)) // Append single full-width block item to layout list
                    consumed[i] = true // Mark current block index as consumed
                    continue // Proceed to the next unconsumed block
                } // End full-width single block check

                val parallelCandidates = mutableListOf<Int>() // Collect indices of blocks horizontally parallel to b1 within the same vertical band
                for (j in (i + 1) until sortedBlocks.size) { // Scan subsequent unconsumed blocks for vertical overlap with b1
                    if (consumed[j]) continue // Skip candidate blocks already consumed by previous groups
                    val b2 = sortedBlocks[j] // Retrieve secondary candidate block at index j
                    val box2 = b2.boundingBox ?: continue // Require a valid pixel bounding box to compute geometric overlap

                    val topMax = maxOf(box1.top, box2.top) // Compute upper boundary of the vertical intersection interval
                    val bottomMin = minOf(box1.bottom, box2.bottom) // Compute lower boundary of the vertical intersection interval
                    val verticalOverlap = maxOf(0, bottomMin - topMax) // Calculate positive pixel height of vertical overlap between box1 and box2
                    val minH = minOf(box1.height(), box2.height()) // Find the shorter block height to normalize overlap ratio

                    if (verticalOverlap > minH * 0.35f) { // Require at least 35% vertical overlap to consider blocks side-by-side
                        val c1 = (box1.left + box1.right) / 2f // Compute horizontal center X coordinate of primary block
                        val c2 = (box2.left + box2.right) / 2f // Compute horizontal center X coordinate of secondary block
                        if (abs(c1 - c2) > imageWidth * 0.22f) { // Require centers to be separated by more than 22% of page width
                            parallelCandidates.add(j) // Record index j as a parallel column partner for block i
                        } // End horizontal separation check
                    } // End vertical overlap threshold check
                } // End inner scan for parallel blocks

                if (parallelCandidates.isNotEmpty()) { // Build a two-column layout item when parallel partner blocks were found
                    val leftCol = mutableListOf<OcrBlockData>() // Collect blocks belonging to the left column
                    val rightCol = mutableListOf<OcrBlockData>() // Collect blocks belonging to the right column
                    val midX = imageWidth / 2f // Compute horizontal midpoint of the page to partition left vs right columns

                    val firstCenterX = (box1.left + box1.right) / 2f // Compute horizontal center of primary block b1
                    if (firstCenterX < midX) { // Place primary block into left column if its center lies left of page midpoint
                        leftCol.add(b1) // Add b1 to left column list
                    } else { // Place primary block into right column otherwise
                        rightCol.add(b1) // Add b1 to right column list
                    } // End column assignment for primary block b1
                    consumed[i] = true // Mark primary block index i as consumed

                    for (idx in parallelCandidates) { // Partition each parallel partner block into left or right column
                        val b = sortedBlocks[idx] // Fetch parallel partner block by index
                        val box = b.boundingBox // Read bounding box of partner block
                        val centerX = if (box != null) (box.left + box.right) / 2f else b.relativeLeftPercent * imageWidth // Compute horizontal center X
                        if (centerX < midX) { // Assign to left column when center X is left of page midpoint
                            leftCol.add(b) // Append block to left column list
                        } else { // Assign to right column when center X is at or right of page midpoint
                            rightCol.add(b) // Append block to right column list
                        } // End partner column assignment
                        consumed[idx] = true // Mark partner block index as consumed
                    } // End loop partitioning parallel candidates

                    if (leftCol.isNotEmpty() && rightCol.isNotEmpty()) { // Emit TwoColumns item only when both columns actually contain blocks
                        items.add(PageLayoutItem.TwoColumns(leftCol, rightCol)) // Add balanced two-column row to page layout
                    } else { // Fall back to emitting individual Single items if all blocks landed on the same side
                        for (b in leftCol) { // Iterate any blocks collected on the left side
                            items.add(PageLayoutItem.Single(b)) // Emit left block as standalone Single item
                        } // End left fallback loop
                        for (b in rightCol) { // Iterate any blocks collected on the right side
                            items.add(PageLayoutItem.Single(b)) // Emit right block as standalone Single item
                        } // End right fallback loop
                    } // End non-empty two-column validation
                } else { // Emit standalone Single item when no parallel column blocks exist in this vertical band
                    items.add(PageLayoutItem.Single(b1)) // Append b1 as a single-column layout block
                    consumed[i] = true // Mark block i as consumed
                } // End parallel candidate branching
            } // End outer loop over sorted blocks

            return items // Return complete top-to-bottom sequence of single and two-column layout items
        } // End companion segmentPageLayout function
    } // End companion object

    /**
     * Physical page size formats supported when generating PDF and DOCX files.
     */
    enum class DocumentFormat { // Enumerate supported physical paper dimensions
        A4, // Standard international ISO A4 paper size (210 x 297 mm)
        USLEGAL // North American US Legal paper size (215.9 x 355.6 mm)
    } // End DocumentFormat enum

    /**
     * Output file type: PDF only, DOCX only, or BOTH PDF and DOCX.
     */
    enum class OutputType { // Enumerate user-selectable export file combinations
        PDF, // Export only a searchable sandwich PDF file
        DOCX, // Export only a layout-structured Microsoft Word DOCX file
        BOTH // Export both PDF and DOCX concurrently under the same base filename
    } // End OutputType enum

    /**
     * Metadata model representing a saved PDF or DOCX file inside Documents/ScanOCR.
     */
    data class SavedDocument( // Immutable value object describing a persisted document for gallery listing
        val name: String, // Filename including extension (e.g., Scan_20261031.pdf)
        val file: File, // Underlying Java File reference pointing to the saved document on disk
        val sizeBytes: Long, // File size on disk measured in bytes
        val lastModified: Long, // Last-modified epoch timestamp in milliseconds
        val formattedDate: String, // Human-readable formatted date string for UI display
        val isDocx: Boolean = file.extension.equals("docx", ignoreCase = true) // Flag true when file extension is .docx, false for .pdf
    ) // End SavedDocument data class

    /**
     * Sealed hierarchy representing either a full-width paragraph block or a two-column row on a page.
     */
    sealed class PageLayoutItem { // Base type for reconstructed page layout elements
        data class Single(val block: OcrBlockData) : PageLayoutItem() // Single full-width or aligned OCR block element
        data class TwoColumns( // Side-by-side two-column layout row containing left and right block lists
            val leftColumn: List<OcrBlockData>, // Ordered OCR blocks positioned in the left column
            val rightColumn: List<OcrBlockData> // Ordered OCR blocks positioned in the right column
        ) : PageLayoutItem() // Inherit from PageLayoutItem sealed class
    } // End PageLayoutItem sealed class

    private val ocrCoordinator by lazy { // Unified OCR + layout coordinator sharing app-scoped OcrService singleton
        DocumentOcrCoordinator(context.applicationContext)
    } // End lazy ocrCoordinator delegate

    @Volatile
    var lastSaveError: String? = null
        private set

    /**
     * Get the dedicated ScanOCR directory inside the phone's public Documents folder.
     */
    fun getDocumentsDirectory(): File { // Resolve and ensure existence of the public Documents/ScanOCR output folder
        val documentsDir = File( // Construct File pointing to Documents/ScanOCR on external public storage
            Environment.getExternalStoragePublicDirectory( // Query Android for the top-level public Documents directory
                Environment.DIRECTORY_DOCUMENTS // Specify standard DIRECTORY_DOCUMENTS storage type
            ), // End getExternalStoragePublicDirectory call
            "ScanOCR" // Use dedicated ScanOCR subfolder name
        ) // End File construction
        if (!documentsDir.exists()) { // Check whether the ScanOCR directory does not yet exist on disk
            documentsDir.mkdirs() // Create ScanOCR and any missing parent directories
        } // End directory existence check
        return documentsDir // Return the ready-to-use Documents/ScanOCR directory File
    } // End getDocumentsDirectory method

    /**
     * Clean custom base name to avoid duplicate extensions (.pdf.pdf, .docx.docx)
     * and strictly sanitize filename against directory traversal attacks (OWASP MASVS-STORAGE-1).
     */
    private fun cleanBaseName(customName: String?): String { // Sanitize user-provided document name or generate a timestamped default name
        return if (!customName.isNullOrBlank()) { // Process custom filename when user supplied a non-blank string
            val baseOnly = File(customName).name // Strip any directory components to prevent path traversal outside ScanOCR
            val sanitized = baseOnly.replace(SANITIZE_FILENAME_REGEX, "_") // Replace disallowed characters using pre-compiled regex
                .replace("..", "_") // Collapse any double-dot sequences to prevent relative path tricks
                .trim() // Trim leading or trailing whitespace
                .removeSuffix(".pdf") // Strip lowercase .pdf suffix to prevent double extensions
                .removeSuffix(".PDF") // Strip uppercase .PDF suffix to prevent double extensions
                .removeSuffix(".docx") // Strip lowercase .docx suffix to prevent double extensions
                .removeSuffix(".DOCX") // Strip uppercase .DOCX suffix to prevent double extensions
            if (sanitized.isNotBlank()) { // Use sanitized base name if characters remain after stripping suffixes
                sanitized // Return clean, safe base filename
            } else { // Fall back to timestamped name if custom input reduced to blank after sanitization
                val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date()) // Format current local date and time
                "Scan_$timeStamp" // Return fallback timestamped scan base name
            } // End non-blank sanitized check
        } else { // Generate default timestamped filename when no custom name was provided
            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date()) // Format current local date and time
            "Scan_$timeStamp" // Return default timestamped scan base name
        } // End customName presence check
    } // End cleanBaseName helper

    /**
     * Pre-encoded JPEG payload for one PDF page carrying its original pixel dimensions so OCR
     * bounding boxes project accurately even when oversized camera frames are downscaled for PDF embedding.
     */
    private data class PreparedPdfPage(
        val jpegBytes: ByteArray,
        val sourceWidthPx: Int,
        val sourceHeightPx: Int
    )

    /**
     * Document-scoped lazy font holder avoiding repeated TrueType disk parsing and duplicate
     * embedded font subsets across multi-page searchable PDFs.
     */
    private class DocumentFontCache {
        private var latinFont: PdfFont? = null
        private var unicodeFont: PdfFont? = null
        private var unicodeFontChecked = false

        fun getLatinFont(): PdfFont {
            latinFont?.let { return it }
            return PdfFontFactory.createFont(StandardFonts.HELVETICA).also { latinFont = it }
        }

        fun getUnicodeFontOrNull(): PdfFont? {
            if (unicodeFontChecked) return unicodeFont
            unicodeFontChecked = true
            unicodeFont = try {
                val systemFont = listOf(
                    "/system/fonts/NotoSansDevanagari-Regular.ttf",
                    "/system/fonts/NotoSerifDevanagari-Regular.ttf",
                    "/system/fonts/Roboto-Regular.ttf"
                ).firstOrNull { File(it).exists() }
                if (systemFont != null) {
                    PdfFontFactory.createFont(
                        systemFont,
                        PdfEncodings.IDENTITY_H,
                        PdfFontFactory.EmbeddingStrategy.PREFER_EMBEDDED
                    )
                } else null
            } catch (_: Exception) {
                null
            }
            return unicodeFont
        }
    }

    /**
     * Compress a page Bitmap to an 88%-quality JPEG byte array using a pre-sized 256 KB buffer,
     * capping oversized >2480 px raw camera bitmaps cleanly to 300-DPI A4 dimensions.
     */
    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray { // Encode a Bitmap to JPEG bytes once in memory without repeated buffer growth
        val (targetW, targetH) = computePdfEmbedDimensions(bitmap.width, bitmap.height)
        val scaled = if (targetW != bitmap.width || targetH != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        return try {
            val stream = ByteArrayOutputStream(INITIAL_JPEG_BUFFER_SIZE)
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            stream.toByteArray()
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    } // End compressBitmapToJpeg helper

    /**
     * Prepares one page for PDF embedding:
     * - Zero-decode passthrough when disk-streamed (`bitmap == null`) and file on disk is already a JPEG!
     * - Fast bounded JPEG compression when an in-memory Bitmap is present.
     */
    private fun prepareSinglePdfPage(
        page: ScannedPageData,
        precompressedJpeg: ByteArray? = null
    ): PreparedPdfPage? {
        val inMemBmp = page.bitmap?.takeIf { !it.isRecycled }
        if (precompressedJpeg != null) {
            val w = inMemBmp?.width ?: probeImageDimensions(page.imagePath)?.first ?: 1240
            val h = inMemBmp?.height ?: probeImageDimensions(page.imagePath)?.second ?: 1754
            return PreparedPdfPage(precompressedJpeg, w, h)
        }
        if (inMemBmp != null) {
            return PreparedPdfPage(
                jpegBytes = compressBitmapToJpeg(inMemBmp),
                sourceWidthPx = inMemBmp.width.coerceAtLeast(1),
                sourceHeightPx = inMemBmp.height.coerceAtLeast(1)
            )
        }
        val path = page.imagePath?.takeIf { it.isNotBlank() } ?: return null
        val diskFile = File(path)
        if (!diskFile.isFile || diskFile.length() <= 0L) return null

        // Fast zero-decode path: disk-streamed cache pages are already JPEG on disk!
        val isJpegOnDisk = try {
            val head = ByteArray(4)
            val n = FileInputStream(diskFile).use { it.read(head) }
            isJpegMagicHeader(head, n)
        } catch (_: Throwable) {
            false
        }
        if (isJpegOnDisk) {
            val dims = probeImageDimensions(path)
            val rawBytes = try { diskFile.readBytes() } catch (_: Throwable) { null }
            if (rawBytes != null && rawBytes.isNotEmpty() && dims != null) {
                return PreparedPdfPage(rawBytes, dims.first, dims.second)
            }
        }

        // Non-JPEG fallback: decode once, compress, and immediately recycle
        val decoded = try { BitmapFactory.decodeFile(path) } catch (_: Throwable) { null } ?: return null
        return try {
            PreparedPdfPage(
                jpegBytes = compressBitmapToJpeg(decoded),
                sourceWidthPx = decoded.width.coerceAtLeast(1),
                sourceHeightPx = decoded.height.coerceAtLeast(1)
            )
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    private fun probeImageDimensions(path: String?): Pair<Int, Int>? {
        if (path.isNullOrBlank()) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) Pair(opts.outWidth, opts.outHeight) else null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Ensures all pages have their OCR text and spatial bounding blocks processed on their
     * current edited, filtered bitmap before saving. This guarantees that OCR leverages
     * the image enhancements (Magic Color, B&W, clarity filters) applied during review.
     */
    suspend fun ensureOcrProcessed( // Populate missing OCR text, blocks, layout IR, and language labels across all scanned pages
        pages: List<ScannedPageData>, // List of scanned pages whose filtered bitmaps should be OCR-processed if needed
        onProgress: ((Int, Int) -> Unit)? = null // Optional callback receiving (currentPageOneBased, totalPages) progress updates
    ): Unit = withContext(Dispatchers.IO) { // Run OCR and optional AI refinement off the main thread on Dispatchers.IO
        var rollingContext = "" // Upgrade #6: Cross-page sliding context
        for ((index, page) in pages.withIndex()) { // Iterate over every page along with its zero-based page index
            coroutineContext.ensureActive() // Cooperatively stop OCR immediately if task was cancelled
            if (!page.ocrBlocks.isNullOrEmpty() && !page.ocrText.isNullOrBlank()) { // Check if page already has valid OCR blocks and text
                rollingContext = DocumentOcrCoordinator.computeTrailingContext(
                    OcrResult(page.ocrText, page.ocrBlocks.orEmpty()),
                    page.precomputedLayout
                ).ifBlank { rollingContext }
                continue // Skip redundant OCR pass when current bitmap has already been recognized
            } // End existing OCR check
            val tempDiskBmp = if (page.bitmap == null && !page.imagePath.isNullOrBlank()) {
                try { BitmapFactory.decodeFile(page.imagePath) } catch (_: Throwable) { null }
            } else null
            val bmp = page.bitmap ?: tempDiskBmp ?: continue // Skip pages with neither in-memory nor disk-cached bitmap

            onProgress?.invoke(index + 1, pages.size) // Report 1-based page OCR progress to optional UI listener
            try { // Guard individual page OCR so a failure on one page does not abort the entire document
                val (finalResult, lang, layoutModel) = ocrCoordinator.recognizeInPlace(
                    bitmap = bmp,
                    pageWidthPt = page.pageWidthPt,
                    pageNumber = index + 1,
                    previousPageContext = rollingContext
                )
                page.ocrText = finalResult.fullText?.let { text: String -> Normalizer.normalize(text, Normalizer.Form.NFC) } // Normalize NFC text
                page.ocrBlocks = finalResult.blocks // Store spatial layout blocks
                page.precomputedLayout = layoutModel // Cache single-pass layout IR for instant DOCX export
                page.detectedLanguage = lang.displayName // Clean script language name without AI badges
                val nextCtx = DocumentOcrCoordinator.computeTrailingContext(finalResult, layoutModel)
                if (nextCtx.isNotBlank()) rollingContext = nextCtx
            } catch (e: Exception) { // Catch any unexpected exception during page OCR recognition
                if (e is CancellationException) throw e // Never swallow structured task cancellation!
                e.printStackTrace() // Print stack trace and continue processing remaining pages
            } finally {
                if (tempDiskBmp != null && !tempDiskBmp.isRecycled) tempDiskBmp.recycle()
            } // End per-page OCR try-catch-finally
        } // End loop over scanned pages
    } // End ensureOcrProcessed method

    /**
     * Save BOTH scanned pages as PDF and DOCX files with the exact SAME base name
     * into the dedicated phone's Documents/ScanOCR folder.
     * Pre-compresses each page JPEG concurrently across CPU cores and writes PDF and DOCX in parallel.
     */
    @JvmOverloads
    suspend fun saveBothPdfAndDocxToDocuments( // Export both searchable PDF and layout-matched DOCX in parallel
        pages: List<ScannedPageData>, // Ordered list of scanned pages to export
        customName: String? = null, // Optional user-specified filename (sanitized before use)
        format: DocumentFormat = DocumentFormat.A4, // Target physical page format (defaults to ISO A4)
        onProgress: ((currentPage: Int, totalPages: Int, stage: String) -> Unit)? = null
    ): Pair<File?, File?> = withContext(Dispatchers.IO) { // Execute OCR, JPEG encoding, and parallel file writes on IO thread pool
        lastSaveError = null
        coroutineContext.ensureActive()
        ensureOcrProcessed(pages) { cur, tot ->
            onProgress?.invoke(cur, tot, "Running OCR on page $cur of $tot...")
        } // Ensure every page has up-to-date OCR text and spatial blocks before export
        coroutineContext.ensureActive()

        val baseName = cleanBaseName(customName) // Compute sanitized base filename shared by both PDF and DOCX outputs
        val documentsDir = getDocumentsDirectory() // Obtain target Documents/ScanOCR directory

        val pdfTargetFile = File(documentsDir, "$baseName.pdf") // Build destination File path for the PDF output
        val docxTargetFile = File(documentsDir, "$baseName.docx") // Build destination File path for the DOCX output

        onProgress?.invoke(0, pages.size, "Writing PDF and Word .docx...")
        val (pdfSuccess, docxSuccess) = coroutineScope { // Create coroutineScope to run PDF and DOCX generation concurrently
            val pdfDef = async { // Launch asynchronous coroutine generating the searchable PDF file
                generatePdfToFile(pages, pdfTargetFile, format, null) { cur, tot ->
                    onProgress?.invoke(cur, tot, "Encoding PDF page $cur of $tot...")
                }
            } // End async PDF task
            val docxDef = async { // Launch asynchronous coroutine generating the structured DOCX file
                generateDocxToFile(pages, docxTargetFile, format)
            } // End async DOCX task
            Pair(pdfDef.await(), docxDef.await()) // Await both parallel file writers and collect their boolean success flags
        } // End parallel PDF and DOCX generation scope

        val savedPdf = if (pdfSuccess && pdfTargetFile.exists() && pdfTargetFile.length() > 0L) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(pdfTargetFile.absolutePath),
                arrayOf("application/pdf"),
                null
            )
            pdfTargetFile
        } else {
            null
        }

        val savedDocx = if (docxSuccess && docxTargetFile.exists() && docxTargetFile.length() > 0L) {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(docxTargetFile.absolutePath),
                arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                null
            )
            docxTargetFile
        } else {
            null
        }

        Pair(savedPdf, savedDocx) // Return pair of (savedPdfFileOrNull, savedDocxFileOrNull)
    } // End saveBothPdfAndDocxToDocuments method

    /**
     * Save scanned pages as a PDF file to Documents/ScanOCR.
     *
     * By default (`includeOcrTextLayer = false`), writes an instant multi-core JPEG-encoded PDF
     * without running multi-second OCR (while still embedding any OCR blocks already attached to
     * `pages` for free!). Pass `includeOcrTextLayer = true` to run full OCR before saving a
     * searchable sandwich PDF.
     */
    @JvmOverloads
    suspend fun savePdfToDocuments( // Export scanned pages as a standalone fast or searchable PDF in Documents/ScanOCR
        pages: List<ScannedPageData>, // Ordered list of scanned pages to include in the PDF
        customName: String? = null, // Optional user-provided document name
        format: DocumentFormat = DocumentFormat.A4, // Physical page format (A4 or USLEGAL)
        includeOcrTextLayer: Boolean = false, // Opt-in OCR before save; existing page.ocrBlocks are always embedded!
        onProgress: ((currentPage: Int, totalPages: Int, stage: String) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) { // Perform optional OCR and parallel buffered PDF writing on Dispatchers.IO
        lastSaveError = null
        try { // Guard PDF save flow against unexpected I/O or encoding errors
            coroutineContext.ensureActive()
            if (includeOcrTextLayer) {
                ensureOcrProcessed(pages) { cur, tot ->
                    onProgress?.invoke(cur, tot, "Running OCR on page $cur of $tot...")
                }
                coroutineContext.ensureActive()
            }

            val baseName = cleanBaseName(customName) // Sanitize custom name or generate timestamped base name
            val documentsDir = getDocumentsDirectory() // Ensure Documents/ScanOCR folder exists
            val targetFile = File(documentsDir, "$baseName.pdf") // Resolve target .pdf file path

            val success = generatePdfToFile(pages, targetFile, format) { cur, tot ->
                onProgress?.invoke(cur, tot, "Saving PDF page $cur of $tot...")
            } // Generate multi-page PDF with bounded parallel JPEG encoding & atomic temp write
            if (success && targetFile.exists() && targetFile.length() > 0L) { // Index file in MediaStore if PDF generation succeeded
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(targetFile.absolutePath),
                    arrayOf("application/pdf"),
                    null
                )
                targetFile // Return the saved PDF File
            } else { // Return null when PDF writer reported failure
                if (lastSaveError == null) {
                    lastSaveError = "Failed writing ${targetFile.name} to Documents/ScanOCR."
                }
                null // Indicate unsuccessful PDF export
            } // End success check
        } catch (e: Throwable) { // Catch unexpected errors while strictly propagating CancellationException
            if (e is CancellationException) throw e
            e.printStackTrace() // Log error stack trace for debugging
            lastSaveError = e.localizedMessage ?: e.javaClass.simpleName
            null // Return null on failure
        } // End try-catch block
    } // End savePdfToDocuments method

    /**
     * Save scanned pages as a DOCX file to Documents/ScanOCR.
     * Each page gets formatted layout matching the scanned images plus embedded scan.
     */
    @JvmOverloads
    suspend fun saveDocxToDocuments( // Export scanned pages as a standalone structured DOCX in Documents/ScanOCR
        pages: List<ScannedPageData>, // Ordered list of scanned pages to include in the DOCX
        customName: String? = null, // Optional user-provided document name
        format: DocumentFormat = DocumentFormat.A4, // Physical page format (A4 or USLEGAL)
        onProgress: ((currentPage: Int, totalPages: Int, stage: String) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) { // Perform OCR and buffered DOCX file writing on Dispatchers.IO
        lastSaveError = null
        try { // Guard DOCX save flow against unexpected I/O, OOM, or POI errors
            coroutineContext.ensureActive()
            ensureOcrProcessed(pages) { cur, tot ->
                onProgress?.invoke(cur, tot, "Running OCR on page $cur of $tot...")
            } // Guarantee OCR blocks and text exist for structured Word layout reconstruction
            coroutineContext.ensureActive()

            val baseName = cleanBaseName(customName) // Sanitize custom name or generate timestamped base name
            val documentsDir = getDocumentsDirectory() // Ensure Documents/ScanOCR folder exists
            val targetFile = File(documentsDir, "$baseName.docx") // Resolve target .docx file path

            onProgress?.invoke(pages.size, pages.size, "Writing Word .docx document...")
            val success = generateDocxToFile(pages, targetFile, format) // Generate layout-accurate DOCX file to disk
            if (success && targetFile.exists() && targetFile.length() > 0L) { // Index file in MediaStore if DOCX generation succeeded
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(targetFile.absolutePath),
                    arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                    null
                )
                targetFile // Return the saved DOCX File
            } else { // Return null when DOCX writer reported failure
                if (lastSaveError == null) {
                    lastSaveError = "Failed writing ${targetFile.name} to Documents/ScanOCR (check storage permission or free space)."
                }
                null // Indicate unsuccessful DOCX export
            } // End success check
        } catch (e: Throwable) { // Catch any unexpected exception or Error (e.g., OOM) during DOCX save pipeline
            if (e is CancellationException) throw e
            e.printStackTrace() // Log error stack trace for debugging
            lastSaveError = e.localizedMessage ?: e.javaClass.simpleName
            null // Return null on failure
        } // End try-catch block
    } // End saveDocxToDocuments method

    /**
     * Generate multi-page PDF into target File atomically (via `.tmp` rename):
     * - Bounded multi-core parallel JPEG encoding in small batches (fast + flat RAM for 100+ page scans)
     * - Zero-decode passthrough for disk-streamed JPEG pages
     * - Document-scoped lazy `PdfFont` reuse (no per-page TTF re-parsing or duplicate font subsets)
     * - Cooperative per-batch/per-page cancellation with automatic `.tmp` cleanup (zero corrupt files)
     */
    internal suspend fun generatePdfToFile( // Write a multi-page PDF into targetFile using batched multi-core JPEG compression & 256 KB buffered I/O
        pages: List<ScannedPageData>, // List of scanned pages containing bitmaps and optional OCR blocks
        targetFile: File, // Destination PDF File on disk
        format: DocumentFormat, // Selected page size format (A4 or USLEGAL)
        precompressedJpegs: Map<Int, ByteArray>? = null, // Optional map of pre-encoded JPEG bytes keyed by zero-based page index
        onPageWritten: ((currentPage: Int, totalPages: Int) -> Unit)? = null
    ): Boolean { // Return true if PDF was written and closed cleanly, false otherwise
        if (pages.isEmpty()) return false
        targetFile.parentFile?.mkdirs()
        val tempFile = atomicTempFileFor(targetFile)
        return try { // Guard iText PDF generation and disk I/O against exceptions while propagating cancellation
            coroutineContext.ensureActive()
            val pageSize = when (format) { // Map app DocumentFormat enum to iText PageSize dimensions
                DocumentFormat.A4 -> PageSize.A4 // Select ISO A4 page dimensions (595 x 842 pt)
                DocumentFormat.USLEGAL -> PageSize.LEGAL // Select US Legal page dimensions (612 x 1008 pt)
            } // End pageSize selection

            val combinedText = pages.mapNotNull { it.ocrText }.joinToString(" ") // Combine available OCR text across pages for language metadata tagging
            val detectedLang = if (combinedText.isBlank()) {
                "UNKNOWN"
            } else {
                val containsHindi = combinedText.any { ch -> ch.code in 0x0900..0x097F }
                val containsEnglish = combinedText.any { ch -> ch in 'a'..'z' || ch in 'A'..'Z' }
                val detectedScriptLang = LanguageDetector.detectFromScriptAndText(combinedText)
                when {
                    detectedScriptLang != DetectedLanguage.UNKNOWN -> detectedScriptLang.name
                    containsHindi -> "HINDI"
                    containsEnglish -> "ENGLISH"
                    else -> "UNKNOWN"
                }
            }

            val parallelism = computeCompressionParallelism(pages.size, Runtime.getRuntime().availableProcessors())
            val fontCache = DocumentFontCache() // Create Latin & Unicode PDF fonts ONCE per document instead of per page!

            BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { bufferedOut -> // Wrap FileOutputStream in 256 KB BufferedOutputStream
                val pdfWriter = PdfWriter(bufferedOut) // Attach iText PdfWriter to 256 KB buffered stream
                val pdfDocument = PdfDocument(pdfWriter) // Initialize low-level iText PdfDocument around writer
                pdfDocument.defaultPageSize = pageSize // Configure default page geometry for all pages in the PDF
                pdfDocument.documentInfo.setMoreInfo("OcrLanguage", detectedLang) // Embed OcrLanguage metadata for instant 0-render language inspection later

                val document = Document(pdfDocument, pageSize) // Create high-level iText layout Document with target page size
                document.setMargins(0f, 0f, 0f, 0f) // Zero out margins so full-page scans scale edge-to-edge cleanly

                // Process pages in bounded parallel batches (size <= 4) so JPEG compression uses up to 4 CPU cores
                // while peak RAM stays O(4) pages even for 100+ page documents!
                var writtenPageCount = 0
                var batchStart = 0
                while (batchStart < pages.size) {
                    coroutineContext.ensureActive()
                    val batchEnd = minOf(batchStart + parallelism, pages.size)
                    val preparedBatch: List<PreparedPdfPage?> = if (batchEnd - batchStart == 1) {
                        listOf(prepareSinglePdfPage(pages[batchStart], precompressedJpegs?.get(batchStart)))
                    } else {
                        coroutineScope {
                            (batchStart until batchEnd).map { idx ->
                                async(Dispatchers.Default) {
                                    prepareSinglePdfPage(pages[idx], precompressedJpegs?.get(idx))
                                }
                            }.awaitAll()
                        }
                    }

                    for (offset in preparedBatch.indices) {
                        coroutineContext.ensureActive()
                        val pageIdx = batchStart + offset
                        val prepared = preparedBatch[offset] ?: continue
                        if (writtenPageCount > 0) {
                            document.add(AreaBreak(AreaBreakType.NEXT_PAGE))
                        }
                        addPreparedPageToPdf(document, pages[pageIdx], prepared, pageSize, fontCache)
                        writtenPageCount++
                        onPageWritten?.invoke(pageIdx + 1, pages.size)
                    }
                    batchStart = batchEnd
                }

                if (writtenPageCount == 0) {
                    try { document.close() } catch (_: Throwable) {}
                    tempFile.delete()
                    return false
                }
                document.close() // Finalize PDF cross-reference table and flush iText structures into buffered stream
            } // Ensure BufferedOutputStream and FileOutputStream flush and close before rename

            coroutineContext.ensureActive()
            if (targetFile.exists()) targetFile.delete()
            val moved = tempFile.renameTo(targetFile)
            if (!moved) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            targetFile.exists() && targetFile.length() > 0L
        } catch (e: Throwable) { // Clean up partial temp file and ALWAYS rethrow CancellationException
            try { if (tempFile.exists()) tempFile.delete() } catch (_: Throwable) {}
            if (e is CancellationException) throw e
            e.printStackTrace() // Log stack trace for diagnostic troubleshooting
            lastSaveError = e.localizedMessage ?: e.javaClass.simpleName
            false // Return false indicating PDF generation failed
        } // End try-catch block
    } // End generatePdfToFile method

    /**
     * Add a pre-encoded scanned page image and its invisible searchable OCR text layer onto the current PDF page,
     * reusing document-scoped [DocumentFontCache] instances instead of re-parsing TrueType fonts per page.
     */
    private fun addPreparedPageToPdf(
        document: Document,
        pageData: ScannedPageData,
        prepared: PreparedPdfPage,
        pageSize: PageSize,
        fontCache: DocumentFontCache
    ) {
        val imageData = ImageDataFactory.create(prepared.jpegBytes) // Wrap pre-encoded JPEG payload into iText ImageData
        val pdfImage = Image(imageData) // Wrap ImageData in a positionable iText layout Image element

        val pageWidth = pageSize.width // Read PDF page width in typographic points
        val pageHeight = pageSize.height // Read PDF page height in typographic points
        pdfImage.scaleToFit(pageWidth, pageHeight) // Scale image uniformly to fit within page bounds while preserving aspect ratio

        val scaledWidth = pdfImage.imageScaledWidth // Retrieve resulting scaled image width in points
        val scaledHeight = pdfImage.imageScaledHeight // Retrieve resulting scaled image height in points
        val xOffset = (pageWidth - scaledWidth) / 2f // Compute horizontal margin offset to center image on the page
        val yOffset = (pageHeight - scaledHeight) / 2f // Compute vertical margin offset to center image on the page
        pdfImage.setFixedPosition(xOffset, yOffset) // Pin image at exact centered coordinates on the current page

        document.add(pdfImage) // Commit visual scanned image onto the PDF page

        val blocks = pageData.ocrBlocks // Read spatial OCR blocks for embedding searchable sandwich PDF text
        if (!blocks.isNullOrEmpty()) { // Only create PDF text canvas when OCR blocks are present
            try { // Guard invisible text layer drawing so visual PDF always succeeds even if font encoding fails
                val pdfPage = document.pdfDocument.lastPage // Obtain reference to the current low-level PdfPage just populated
                val canvas = PdfCanvas(pdfPage) // Open direct PdfCanvas on the page for coordinate-accurate invisible text placement
                val latinFont = fontCache.getLatinFont() // Reuse document-level Helvetica font (zero per-page allocation)
                val bmpW = prepared.sourceWidthPx.toFloat().coerceAtLeast(1f) // Source pixel width matching OCR bounding boxes
                val bmpH = prepared.sourceHeightPx.toFloat().coerceAtLeast(1f) // Source pixel height matching OCR bounding boxes

                for (block in blocks) { // Iterate through each spatial paragraph block on the page
                    for (line in block.lines) { // Iterate through each recognized text line inside the block
                        val lineText = line.text.trim() // Trim surrounding whitespace from the recognized line text
                        if (lineText.isBlank()) continue // Skip blank OCR lines that carry no searchable characters

                        val box = line.boundingBox // Read pixel bounding rectangle of the current OCR line
                        val (pdfX, pdfY, fontSize) = if (box != null) { // Map pixel bounding box into bottom-left-origin PDF page coordinates
                            val lineLeft = box.left / bmpW // Compute normalized left X ratio (0.0 to 1.0) across bitmap width
                            val lineBottom = box.bottom / bmpH // Compute normalized bottom Y ratio (0.0 to 1.0) down bitmap height
                            val lineHeight = (box.bottom - box.top) / bmpH // Compute normalized line height ratio relative to bitmap height
                            val x = xOffset + lineLeft * scaledWidth // Project normalized left X onto centered PDF image coordinates
                            val y = yOffset + (1f - lineBottom) * scaledHeight // Invert Y axis from top-left bitmap space to bottom-left PDF space
                            val size = (lineHeight * scaledHeight * 0.85f).coerceIn(6f, 32f) // Scale font size proportionally to line height within [6pt, 32pt]
                            Triple(x, y, size) // Bundle calculated PDF X, PDF Y, and font point size
                        } else { // Fall back to block-level relative percentages when line bounding box is absent
                            val x = xOffset + block.relativeLeftPercent * scaledWidth // Estimate PDF X position from block relative left percentage
                            val y = yOffset + (1f - block.relativeTopPercent) * scaledHeight // Estimate PDF Y position from inverted block relative top percentage
                            Triple(x, y, 10f) // Bundle fallback coordinates with default 10pt font size
                        } // End coordinate projection

                        val safeText = lineText.replace(CONTROL_CHARS_REGEX, " ") // Strip control characters using pre-compiled regex without inner-loop compilation
                        if (safeText.isNotBlank()) { // Proceed only when printable characters remain after control-char stripping
                            val needsUnicode = safeText.any { it.code > 0x00FF }
                            val activeFont = if (needsUnicode) (fontCache.getUnicodeFontOrNull() ?: latinFont) else latinFont
                            try { // Guard individual line glyph drawing against WinAnsi encoding limitations on non-Latin glyphs
                                canvas.beginText() // Enter PDF text object drawing state (BT operator)
                                canvas.setFontAndSize(activeFont, fontSize) // Set Latin or cached Devanagari Identity-H font
                                canvas.setTextRenderingMode(3) // Set PDF text rendering mode 3 (invisible searchable/selectable text)
                                canvas.moveText(pdfX.toDouble(), pdfY.toDouble()) // Position text matrix at projected baseline coordinates (Td operator)
                                canvas.showText(safeText) // Emit invisible searchable text string into PDF content stream (Tj operator)
                                canvas.endText() // Exit PDF text object state cleanly (ET operator)
                            } catch (_: Exception) { // Ignore glyph-level encoding exceptions while continuing remaining lines
                            } // End per-line canvas text try-catch
                        } // End non-blank safeText check
                    } // End inner loop over OCR lines
                } // End outer loop over OCR blocks
            } catch (e: Exception) { // Catch any page-level canvas or font creation error
                e.printStackTrace() // Log stack trace without failing the visual PDF export
            } // End invisible OCR layer try-catch
        } // End non-empty ocrBlocks check
    } // End addPreparedPageToPdf helper

    /**
     * Segment OCR blocks on a page into top-to-bottom single blocks and two-column rows.
     */
    fun segmentPageLayout( // Public instance method delegating to companion layout segmentation algorithm
        blocks: List<OcrBlockData>, // List of OCR blocks detected on the page
        imageWidth: Int, // Width of the page bitmap in pixels
        imageHeight: Int // Height of the page bitmap in pixels
    ): List<PageLayoutItem> { // Return ordered list of Single and TwoColumns layout items
        return Companion.segmentPageLayout(blocks, imageWidth, imageHeight) // Delegate directly to stateless companion implementation
    } // End public instance segmentPageLayout method

    /**
     * Generate highly accurate DOCX file matching the scanned image layout:
     * - Reuses single-pass precomputed layout IR (Phase 3 DocLayout-YOLO ONNX / OpenCV 4-signal).
     * - Preserves line breaks, paragraphing, alignments, vertical spacing, tables, maps & stamps.
     * - Renders Hindi / Devanagari with Nirmala UI and English with Calibri.
     */
    @JvmOverloads // Expose both 3-argument and 4-argument JVM overloads for full backward compatibility
    fun generateDocxToFile( // Build and write a multi-page structured Word .docx file using DocLayout-YOLO + Apache POI
        pages: List<ScannedPageData>, // Ordered list of scanned pages to serialize into the DOCX
        targetFile: File, // Destination .docx File on disk
        format: DocumentFormat, // Selected paper format (A4 or USLEGAL)
        @Suppress("UNUSED_PARAMETER")
        precompressedJpegs: Map<Int, ByteArray>? = null // Retained for backward-compatible method signature
    ): Boolean { // Return true when DOCX is generated and flushed successfully, false on error
        return try { // Guard DOCX reconstruction against unexpected exceptions
            // Acquire shared cached DocLayout-YOLO ONNX engine (active in BOTH ML Kit & AI modes; never close!)
            val layoutEngine = AiModelManager.getInstance(context).getIndicDocLayoutEngine()
            val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor(context, layoutEngine)
            reconstructor.reconstructToDocx(pages, targetFile, format) // Reconstruct format-accurate DOCX
        } catch (e: Throwable) { // Catch any unexpected exception or Error (e.g., OOM/XML) during DOCX reconstruction
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.printStackTrace() // Log exception stack trace
            lastSaveError = e.localizedMessage ?: e.javaClass.simpleName
            false // Return false on error
        } // End try-catch block
    } // End generateDocxToFile method

    /**
     * Retrieve all saved documents (both PDF and DOCX) from Documents/ScanOCR.
     */
    fun getSavedDocuments(): List<SavedDocument> { // Scan Documents/ScanOCR and return metadata sorted newest-first
        val dir = getDocumentsDirectory() // Resolve ScanOCR directory inside public Documents
        val files = dir.listFiles { file -> // List only regular files ending with .pdf or .docx extensions
            file.isFile && (file.extension.equals("pdf", ignoreCase = true) || // Match regular .pdf files case-insensitively
                file.extension.equals("docx", ignoreCase = true)) // Match regular .docx files case-insensitively
        } ?: emptyArray() // Default to empty array if directory listing returns null

        val dateFormat = SimpleDateFormat("MMM dd, yyyy \u2022 HH:mm", Locale.getDefault()) // Instantiate date formatter once outside mapping loop

        return files.sortedByDescending { it.lastModified() }.map { file -> // Sort files newest-first and map each into SavedDocument metadata
            val modified = file.lastModified() // Read file lastModified timestamp once per file
            SavedDocument( // Construct SavedDocument record for UI display
                name = file.name, // Populate filename with extension
                file = file, // Populate File handle
                sizeBytes = file.length(), // Populate size in bytes
                lastModified = modified, // Populate epoch millisecond timestamp
                formattedDate = dateFormat.format(Date(modified)), // Format human-readable timestamp string
                isDocx = file.extension.equals("docx", ignoreCase = true) // Flag whether document is a Word .docx file
            ) // End SavedDocument construction
        } // End map over sorted files
    } // End getSavedDocuments method

    /**
     * Delete a saved document from storage.
     * Enforces path containment to prevent arbitrary file deletion outside Documents/ScanOCR.
     */
    fun deleteSavedDocument(file: File): Boolean { // Safely delete a document inside Documents/ScanOCR and update MediaStore
        return try { // Guard canonical path resolution and deletion against I/O exceptions
            val documentsDir = getDocumentsDirectory() // Obtain canonical ScanOCR directory root
            val dirCanonical = documentsDir.canonicalPath // Resolve canonical path of Documents/ScanOCR
            val fileCanonical = file.canonicalPath // Resolve canonical path of target file (resolving any symlinks or .. segments)
            if (!fileCanonical.startsWith(dirCanonical)) { // Enforce strict directory containment check (OWASP MASVS-STORAGE-1)
                return false // Reject deletion attempt outside Documents/ScanOCR
            } // End path containment check
            val deleted = file.delete() // Delete target document file from filesystem
            if (deleted) { // Notify MediaStore when file was successfully removed from disk
                MediaScannerConnection.scanFile( // Trigger MediaScanner to purge deleted file entry from system index
                    context, // Provide Android Context
                    arrayOf(file.absolutePath), // Pass deleted file's absolute path
                    null, // Let MediaScanner infer MIME type removal
                    null // Omit completion callback
                ) // End MediaScannerConnection.scanFile call
            } // End deleted check
            deleted // Return true if file was deleted, false otherwise
        } catch (e: Exception) { // Catch SecurityException or IOException during deletion
            e.printStackTrace() // Log error stack trace
            false // Return false on exception
        } // End try-catch block
    } // End deleteSavedDocument method

    /**
     * Retained for API compatibility; shared app-scoped OcrService & DocLayout-YOLO engines persist across exports.
     */
    fun close() { // Safe no-op: shared app-scoped engines are managed centrally
    } // End close method
} // End PdfGenerationService class
