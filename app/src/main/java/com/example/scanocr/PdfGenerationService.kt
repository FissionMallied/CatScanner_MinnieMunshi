package com.example.scanocr // Define root package for core ScanOCR document generation services

import android.content.Context // Import Android Context for storage access, AI manager, and MediaScanner indexing
import android.graphics.Bitmap // Import Bitmap for encoding scanned page images into JPEG byte streams
import android.media.MediaScannerConnection // Import MediaScannerConnection to index newly saved or deleted documents in Android MediaStore
import android.os.Environment // Import Environment to locate the device's public Documents directory
import com.example.scanocr.ai.AiModelManager // Import AiModelManager to check on-device AI engine mode and readiness
import com.example.scanocr.ai.ProcessingEngine // Import ProcessingEngine enum distinguishing AI mode from ML Kit mode
import com.example.scanocr.data.OcrBlockData // Import OcrBlockData representing spatial paragraph bounding boxes and typography
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData holding page bitmaps, OCR blocks, and detected language metadata
import com.example.scanocr.data.TextAlignmentType // Import TextAlignmentType enum for left, center, right, and justified alignment
import com.itextpdf.io.font.constants.StandardFonts // Import StandardFonts for embedding the invisible searchable PDF text layer
import com.itextpdf.io.image.ImageDataFactory // Import ImageDataFactory to wrap compressed JPEG byte arrays for iText PDF embedding
import com.itextpdf.kernel.font.PdfFontFactory // Import PdfFontFactory to instantiate PDF fonts for the invisible OCR text layer
import com.itextpdf.kernel.geom.PageSize // Import PageSize to configure A4 and US Legal PDF page dimensions
import com.itextpdf.kernel.pdf.PdfDocument // Import PdfDocument representing the low-level iText PDF document structure and info metadata
import com.itextpdf.kernel.pdf.PdfWriter // Import PdfWriter to stream encoded PDF structures to disk
import com.itextpdf.kernel.pdf.canvas.PdfCanvas // Import PdfCanvas to draw invisible searchable OCR text at exact page coordinates
import com.itextpdf.layout.Document // Import high-level iText Document layout container for adding page images and page breaks
import com.itextpdf.layout.element.AreaBreak // Import AreaBreak to insert explicit page breaks between multi-page scans
import com.itextpdf.layout.element.Image // Import iText Image element for scaling and centering page bitmaps on PDF pages
import com.itextpdf.layout.properties.AreaBreakType // Import AreaBreakType to specify NEXT_PAGE transitions in multi-page PDFs
import kotlinx.coroutines.Dispatchers // Import Dispatchers to offload heavy OCR, image compression, and disk I/O onto IO threads
import kotlinx.coroutines.async // Import async to execute PDF and DOCX file generation concurrently
import kotlinx.coroutines.coroutineScope // Import coroutineScope to coordinate structured parallel PDF and DOCX export tasks
import kotlinx.coroutines.withContext // Import withContext to switch suspend functions safely onto Dispatchers.IO
import org.apache.poi.util.Units // Import Apache POI Units utility to convert inches into English Metric Units (EMUs)
import org.apache.poi.xwpf.usermodel.BreakType // Import BreakType to insert explicit page breaks in multi-page Word documents
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // Import ParagraphAlignment to align Word paragraphs to left, center, right, or both
import org.apache.poi.xwpf.usermodel.XWPFDocument // Import XWPFDocument to build and write structured .docx Word documents
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Import XWPFParagraph to configure paragraph spacing, indentation, and text runs
import org.apache.poi.xwpf.usermodel.XWPFTable // Import XWPFTable to build borderless two-column layout tables in Word documents
import java.io.BufferedOutputStream // Import BufferedOutputStream to batch disk writes into 64 KB chunks for fast file output
import java.io.ByteArrayInputStream // Import ByteArrayInputStream to feed pre-compressed JPEG bytes into Apache POI picture runs
import java.io.ByteArrayOutputStream // Import ByteArrayOutputStream to hold compressed JPEG bytes in pre-sized memory buffers
import java.io.File // Import File for filesystem path manipulation, canonical containment checks, and file deletion
import java.io.FileOutputStream // Import FileOutputStream to open writable file handles for target PDF and DOCX files
import java.math.BigInteger // Import BigInteger to set OpenXML page size and margin dimensions in twips
import java.text.Normalizer // Import Normalizer to apply canonical Unicode NFC normalization for Indic script matras
import java.text.SimpleDateFormat // Import SimpleDateFormat to format timestamps for default filenames and gallery display dates
import java.util.Date // Import Date to wrap epoch millisecond timestamps for date formatting
import java.util.Locale // Import Locale to respect the user's device locale when formatting dates
import kotlin.math.abs // Import abs to measure horizontal center separation when detecting two-column layouts

/**
 * PdfGenerationService generates searchable sandwich PDFs and layout-accurate DOCX files
 * from scanned document pages, manages saved documents in Documents/ScanOCR, and coordinates
 * pre-export OCR processing.
 */
class PdfGenerationService(private val context: Context) { // Construct PdfGenerationService with an Android Context for storage and AI access

    companion object { // Hold pre-compiled regular expressions, buffer size constants, and stateless layout helpers
        private val SANITIZE_FILENAME_REGEX = Regex("[^a-zA-Z0-9._-]") // Pre-compiled regex stripping unsafe filename characters once at class load
        private val CONTROL_CHARS_REGEX = Regex("[\\x00-\\x1F\\x7F]") // Pre-compiled regex removing ASCII control characters inside PDF line loops
        private const val IO_BUFFER_SIZE = 65536 // Use a 64 KB output stream buffer size to minimize kernel write syscalls
        private const val INITIAL_JPEG_BUFFER_SIZE = 262144 // Pre-allocate 256 KB per JPEG stream to avoid 15+ buffer reallocations per page
        private const val JPEG_QUALITY = 95 // Encode embedded page bitmaps at 95% JPEG quality for crisp text legibility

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

    private var ocrInitialized = false // Track whether the lazy OcrService has been instantiated to avoid unnecessary init on close()

    private val ocrService by lazy { // Lazily create OcrService only when pages require OCR processing before export
        ocrInitialized = true // Record that OcrService was initialized so close() releases its native recognizers
        OcrService() // Instantiate ML Kit OcrService
    } // End lazy ocrService delegate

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
     * Compress a page Bitmap to a 95%-quality JPEG byte array using a pre-sized 256 KB buffer.
     */
    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray { // Encode a Bitmap to JPEG bytes once in memory without repeated buffer growth
        val stream = ByteArrayOutputStream(INITIAL_JPEG_BUFFER_SIZE) // Pre-size buffer to 256 KB to eliminate 15+ array reallocations per page
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream) // Compress bitmap as 95%-quality JPEG into the pre-allocated buffer
        return stream.toByteArray() // Copy and return the final encoded JPEG byte array
    } // End compressBitmapToJpeg helper

    /**
     * Ensures all pages have their OCR text and spatial bounding blocks processed on their
     * current edited, filtered bitmap before saving. This guarantees that OCR leverages
     * the image enhancements (Magic Color, B&W, clarity filters) applied during review.
     */
    suspend fun ensureOcrProcessed( // Populate missing OCR text, blocks, and language labels across all scanned pages
        pages: List<ScannedPageData>, // List of scanned pages whose filtered bitmaps should be OCR-processed if needed
        onProgress: ((Int, Int) -> Unit)? = null // Optional callback receiving (currentPageOneBased, totalPages) progress updates
    ): Unit = withContext(Dispatchers.IO) { // Run OCR and optional AI refinement off the main thread on Dispatchers.IO
        val aiManager = AiModelManager.getInstance(context) // Obtain singleton AiModelManager to inspect current processing engine state
        val isAiMode = aiManager.engineMode.value == ProcessingEngine.AI && aiManager.isModelReady // Check whether user selected the on-device AI engine mode and it is ready
        val activeModelDisplayName = aiManager.selectedModelType.value.displayName // Snapshot active AI model label once

        for ((index, page) in pages.withIndex()) { // Iterate over every page along with its zero-based page index
            val bmp = page.bitmap ?: continue // Skip pages that do not carry a valid rendered bitmap
            if (!page.ocrBlocks.isNullOrEmpty() && !page.ocrText.isNullOrBlank()) { // Check if page already has valid OCR blocks and text
                continue // Skip redundant OCR pass when current bitmap has already been recognized
            } // End existing OCR check

            onProgress?.invoke(index + 1, pages.size) // Report 1-based page OCR progress to optional UI listener
            try { // Guard individual page OCR so a failure on one page does not abort the entire document
                // Two-Stage Hybrid Pipeline (Industry-Standard Solution):
                // Stage 1: Google ML Kit (Devanagari + Latin) high-accuracy text recognition
                // Stage 2: IndicDocLayout 133 MB layout segmentation & reading order
                val (rawMlResult, lang) = ocrService.recognizeTextDetailedAuto(bmp) // Run Google ML Kit OCR on page
                val finalResult = if (isAiMode) { // Check if AI mode is active for Stage 2 layout structuring
                    aiManager.inferenceService?.processTwoStageHybridOcr(bmp, rawMlResult, lang, index + 1) ?: rawMlResult // Execute Two-Stage Hybrid Pipeline
                } else { // Standalone ML Kit mode
                    rawMlResult // Retain raw ML Kit output
                } // End isAiMode branch
                page.ocrText = finalResult.fullText?.let { text: String -> Normalizer.normalize(text, Normalizer.Form.NFC) } // Normalize NFC text
                page.ocrBlocks = finalResult.blocks // Store spatial layout blocks
                page.detectedLanguage = lang.displayName // Clean script language name without AI badges
            } catch (e: Exception) { // Catch any unexpected exception during page OCR recognition
                e.printStackTrace() // Print stack trace and continue processing remaining pages
            } // End per-page OCR try-catch
        } // End loop over scanned pages
    } // End ensureOcrProcessed method

    /**
     * Save BOTH scanned pages as PDF and DOCX files with the exact SAME base name
     * into the dedicated phone's Documents/ScanOCR folder.
     * Pre-compresses each page JPEG once and writes PDF and DOCX concurrently in parallel.
     */
    suspend fun saveBothPdfAndDocxToDocuments( // Export both searchable PDF and layout-matched DOCX in parallel
        pages: List<ScannedPageData>, // Ordered list of scanned pages to export
        customName: String? = null, // Optional user-specified filename (sanitized before use)
        format: DocumentFormat = DocumentFormat.A4 // Target physical page format (defaults to ISO A4)
    ): Pair<File?, File?> = withContext(Dispatchers.IO) { // Execute OCR, JPEG encoding, and parallel file writes on IO thread pool
        ensureOcrProcessed(pages) // Ensure every page has up-to-date OCR text and spatial blocks before export

        val baseName = cleanBaseName(customName) // Compute sanitized base filename shared by both PDF and DOCX outputs
        val documentsDir = getDocumentsDirectory() // Obtain target Documents/ScanOCR directory

        val pdfTargetFile = File(documentsDir, "$baseName.pdf") // Build destination File path for the PDF output
        val docxTargetFile = File(documentsDir, "$baseName.docx") // Build destination File path for the DOCX output

        val precompressedJpegs = mutableMapOf<Int, ByteArray>() // Map page index to pre-encoded JPEG bytes so each bitmap is compressed only ONCE
        for ((index, page) in pages.withIndex()) { // Iterate through all pages prior to launching concurrent writers
            val bmp = page.bitmap ?: continue // Skip any page lacking an in-memory bitmap
            precompressedJpegs[index] = compressBitmapToJpeg(bmp) // Encode page bitmap once into a pre-sized 256 KB JPEG buffer
        } // End single-pass JPEG pre-compression loop

        val (pdfSuccess, docxSuccess) = coroutineScope { // Create coroutineScope to run PDF and DOCX generation concurrently
            val pdfDef = async { // Launch asynchronous coroutine generating the searchable PDF file
                generatePdfToFile(pages, pdfTargetFile, format, precompressedJpegs) // Write PDF reusing pre-compressed JPEG byte arrays
            } // End async PDF task
            val docxDef = async { // Launch asynchronous coroutine generating the structured DOCX file
                generateDocxToFile(pages, docxTargetFile, format, precompressedJpegs) // Write DOCX reusing pre-compressed JPEG byte arrays
            } // End async DOCX task
            Pair(pdfDef.await(), docxDef.await()) // Await both parallel file writers and collect their boolean success flags
        } // End parallel PDF and DOCX generation scope

        val savedPdf = if (pdfSuccess) { // Register saved PDF with Android MediaScanner when PDF write succeeded
            MediaScannerConnection.scanFile( // Notify MediaStore so the new PDF appears immediately in system file pickers
                context, // Provide Android Context for MediaScanner binding
                arrayOf(pdfTargetFile.absolutePath), // Supply absolute path of the newly written PDF file
                arrayOf("application/pdf"), // Specify standard PDF MIME type
                null // No post-scan completion callback required
            ) // End MediaScannerConnection.scanFile call for PDF
            pdfTargetFile // Yield saved PDF File reference
        } else { // Handle PDF generation failure
            null // Yield null when PDF generation failed
        } // End savedPdf resolution

        val savedDocx = if (docxSuccess) { // Register saved DOCX with Android MediaScanner when DOCX write succeeded
            MediaScannerConnection.scanFile( // Notify MediaStore so the new DOCX appears immediately in system file pickers
                context, // Provide Android Context for MediaScanner binding
                arrayOf(docxTargetFile.absolutePath), // Supply absolute path of the newly written DOCX file
                arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), // Specify OpenXML Word DOCX MIME type
                null // No post-scan completion callback required
            ) // End MediaScannerConnection.scanFile call for DOCX
            docxTargetFile // Yield saved DOCX File reference
        } else { // Handle DOCX generation failure
            null // Yield null when DOCX generation failed
        } // End savedDocx resolution

        Pair(savedPdf, savedDocx) // Return pair of (savedPdfFileOrNull, savedDocxFileOrNull)
    } // End saveBothPdfAndDocxToDocuments method

    /**
     * Save scanned pages as a PDF file to Documents/ScanOCR.
     */
    suspend fun savePdfToDocuments( // Export scanned pages as a standalone searchable PDF in Documents/ScanOCR
        pages: List<ScannedPageData>, // Ordered list of scanned pages to include in the PDF
        customName: String? = null, // Optional user-provided document name
        format: DocumentFormat = DocumentFormat.A4 // Physical page format (A4 or USLEGAL)
    ): File? = withContext(Dispatchers.IO) { // Perform OCR and buffered PDF file writing on Dispatchers.IO
        try { // Guard PDF save flow against unexpected I/O or encoding errors
            ensureOcrProcessed(pages) // Guarantee OCR blocks and text exist for searchable sandwich PDF layer

            val baseName = cleanBaseName(customName) // Sanitize custom name or generate timestamped base name
            val documentsDir = getDocumentsDirectory() // Ensure Documents/ScanOCR folder exists
            val targetFile = File(documentsDir, "$baseName.pdf") // Resolve target .pdf file path

            val success = generatePdfToFile(pages, targetFile, format) // Generate multi-page searchable PDF to disk
            if (success) { // Index file in MediaStore if PDF generation succeeded
                MediaScannerConnection.scanFile( // Trigger Android MediaScanner for immediate external visibility
                    context, // Pass application/activity Context
                    arrayOf(targetFile.absolutePath), // Pass saved PDF file path
                    arrayOf("application/pdf"), // Pass PDF MIME type
                    null // Omit scan completion listener
                ) // End MediaScannerConnection.scanFile call
                targetFile // Return the saved PDF File
            } else { // Return null when PDF writer reported failure
                null // Indicate unsuccessful PDF export
            } // End success check
        } catch (e: Exception) { // Catch any unexpected exception during PDF save pipeline
            e.printStackTrace() // Log error stack trace for debugging
            null // Return null on failure
        } // End try-catch block
    } // End savePdfToDocuments method

    /**
     * Save scanned pages as a DOCX file to Documents/ScanOCR.
     * Each page gets formatted layout matching the scanned images plus embedded scan.
     */
    suspend fun saveDocxToDocuments( // Export scanned pages as a standalone structured DOCX in Documents/ScanOCR
        pages: List<ScannedPageData>, // Ordered list of scanned pages to include in the DOCX
        customName: String? = null, // Optional user-provided document name
        format: DocumentFormat = DocumentFormat.A4 // Physical page format (A4 or USLEGAL)
    ): File? = withContext(Dispatchers.IO) { // Perform OCR and buffered DOCX file writing on Dispatchers.IO
        try { // Guard DOCX save flow against unexpected I/O or POI errors
            ensureOcrProcessed(pages) // Guarantee OCR blocks and text exist for structured Word layout reconstruction

            val baseName = cleanBaseName(customName) // Sanitize custom name or generate timestamped base name
            val documentsDir = getDocumentsDirectory() // Ensure Documents/ScanOCR folder exists
            val targetFile = File(documentsDir, "$baseName.docx") // Resolve target .docx file path

            val success = generateDocxToFile(pages, targetFile, format) // Generate layout-accurate DOCX file to disk
            if (success) { // Index file in MediaStore if DOCX generation succeeded
                MediaScannerConnection.scanFile( // Trigger Android MediaScanner for immediate external visibility
                    context, // Pass application/activity Context
                    arrayOf(targetFile.absolutePath), // Pass saved DOCX file path
                    arrayOf("application/vnd.openxmlformats-officedocument.wordprocessingml.document"), // Pass Word OpenXML MIME type
                    null // Omit scan completion listener
                ) // End MediaScannerConnection.scanFile call
                targetFile // Return the saved DOCX File
            } else { // Return null when DOCX writer reported failure
                null // Indicate unsuccessful DOCX export
            } // End success check
        } catch (e: Exception) { // Catch any unexpected exception during DOCX save pipeline
            e.printStackTrace() // Log error stack trace for debugging
            null // Return null on failure
        } // End try-catch block
    } // End saveDocxToDocuments method

    /**
     * Generate multi-page PDF into target File.
     * Ensures each page is placed on its own separate page, properly scaled and centered,
     * with an invisible searchable OCR text layer and embedded OcrLanguage metadata.
     */
    private fun generatePdfToFile( // Write a multi-page sandwich PDF into targetFile using a 64 KB buffered stream
        pages: List<ScannedPageData>, // List of scanned pages containing bitmaps and OCR blocks
        targetFile: File, // Destination PDF File on disk
        format: DocumentFormat, // Selected page size format (A4 or USLEGAL)
        precompressedJpegs: Map<Int, ByteArray>? = null // Optional map of pre-encoded JPEG bytes keyed by zero-based page index
    ): Boolean { // Return true if PDF was written and closed cleanly, false otherwise
        return try { // Guard iText PDF generation and disk I/O against exceptions
            val pageSize = when (format) { // Map app DocumentFormat enum to iText PageSize dimensions
                DocumentFormat.A4 -> PageSize.A4 // Select ISO A4 page dimensions (595 x 842 pt)
                DocumentFormat.USLEGAL -> PageSize.LEGAL // Select US Legal page dimensions (612 x 1008 pt)
            } // End pageSize selection

            val combinedText = pages.mapNotNull { it.ocrText }.joinToString(" ") // Combine available OCR text across pages for language metadata tagging
            val containsHindi = combinedText.any { ch -> ch.code in 0x0900..0x097F } // Fast codepoint range check for Devanagari script (U+0900..U+097F)
            val containsEnglish = combinedText.any { ch -> ch in 'a'..'z' || ch in 'A'..'Z' } // Fast ASCII range check for Latin alphabetical characters
            val detectedScriptLang = LanguageDetector.detectFromScriptAndText(combinedText) // Detect exact Indian or English language from script and lexical markers
            val detectedLang = when { // Select language tag string to embed in PDF OcrLanguage metadata
                detectedScriptLang != DetectedLanguage.UNKNOWN -> detectedScriptLang.name // Store exact DetectedLanguage enum name (e.g., MARATHI, HINDI, TAMIL, ENGLISH)
                containsHindi -> "HINDI" // Fallback to HINDI when Devanagari codepoints exist
                containsEnglish -> "ENGLISH" // Fallback to ENGLISH when Latin characters exist
                else -> "UNKNOWN" // Store UNKNOWN when document contains no recognizable script characters
            } // End detectedLang resolution

            BufferedOutputStream(FileOutputStream(targetFile), IO_BUFFER_SIZE).use { bufferedOut -> // Wrap FileOutputStream in 64 KB BufferedOutputStream with auto-close
                val pdfWriter = PdfWriter(bufferedOut) // Attach iText PdfWriter to the 64 KB buffered file output stream
                val pdfDocument = PdfDocument(pdfWriter) // Initialize low-level iText PdfDocument around writer
                pdfDocument.defaultPageSize = pageSize // Configure default page geometry for all pages in the PDF
                pdfDocument.documentInfo.setMoreInfo("OcrLanguage", detectedLang) // Embed OcrLanguage metadata for instant 0-render language inspection later

                val document = Document(pdfDocument, pageSize) // Create high-level iText layout Document with target page size
                document.setMargins(0f, 0f, 0f, 0f) // Zero out margins so full-page scans scale edge-to-edge cleanly

                for ((index, page) in pages.withIndex()) { // Iterate over each scanned page to render image and invisible OCR text
                    if (index > 0) { // Insert a page break before every page after the first page
                        document.add(AreaBreak(AreaBreakType.NEXT_PAGE)) // Advance iText Document layout to a fresh PDF page
                    } // End inter-page break check
                    addScannedPageToPdf(document, page, pageSize, precompressedJpegs?.get(index)) // Add scaled scan image and sandwich OCR text layer
                } // End loop adding pages to PDF

                document.close() // Finalize PDF cross-reference table and flush iText structures into buffered stream
            } // Ensure BufferedOutputStream and FileOutputStream flush and close even on exceptions
            true // Return true indicating PDF file was completely written
        } catch (e: Exception) { // Catch any IOException or iText PdfException
            e.printStackTrace() // Log stack trace for diagnostic troubleshooting
            false // Return false indicating PDF generation failed
        } // End try-catch block
    } // End generatePdfToFile method

    /**
     * Add a single scanned page image and its invisible searchable OCR text layer onto the current PDF page.
     */
    private fun addScannedPageToPdf( // Render visual scan bitmap and overlaid invisible OCR text onto the active PDF page
        document: Document, // Active iText Document receiving the image element
        pageData: ScannedPageData, // Source page model containing bitmap and spatial OCR line boxes
        pageSize: PageSize, // Target PDF page geometry used for aspect-preserving fit and centering
        precompressedJpeg: ByteArray? = null // Optional pre-compressed JPEG bytes avoiding duplicate bitmap compression
    ) { // Return Unit after populating current PDF page
        val bitmap = pageData.bitmap ?: return // Exit immediately if page has no bitmap to render
        val jpegBytes = precompressedJpeg ?: compressBitmapToJpeg(bitmap) // Reuse pre-encoded JPEG bytes if supplied or encode into 256 KB buffer
        val imageData = ImageDataFactory.create(jpegBytes) // Parse JPEG header and image payload into iText ImageData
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
                val font = PdfFontFactory.createFont(StandardFonts.HELVETICA) // Create lightweight built-in Helvetica font once per page
                val bmpW = bitmap.width.toFloat().coerceAtLeast(1f) // Convert source bitmap pixel width to float (guarded against division by zero)
                val bmpH = bitmap.height.toFloat().coerceAtLeast(1f) // Convert source bitmap pixel height to float (guarded against division by zero)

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
                            try { // Guard individual line glyph drawing against WinAnsi encoding limitations on non-Latin glyphs
                                canvas.beginText() // Enter PDF text object drawing state (BT operator)
                                canvas.setFontAndSize(font, fontSize) // Set Helvetica font and calculated point size (Tf operator)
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
    } // End addScannedPageToPdf helper

    /**
     * Remove all visible outer and inner cell borders from a Word layout table.
     */
    private fun removeTableBorders(table: XWPFTable) { // Strip borders from a two-column XWPFTable so columns appear seamlessly aligned
        try { // Attempt modern Apache POI single-call border removal first
            table.removeBorders() // Remove all table borders cleanly
        } catch (_: Exception) { // Fall back to explicit side-by-side border clearing on older POI implementations
            try { // Guard explicit border setters against POI schema differences
                table.setTopBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear top outer table border
                table.setBottomBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear bottom outer table border
                table.setLeftBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear left outer table border
                table.setRightBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear right outer table border
                table.setInsideHBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear internal horizontal row borders
                table.setInsideVBorder(XWPFTable.XWPFBorderType.NONE, 0, 0, null) // Clear internal vertical column divider border
            } catch (_: Exception) { // Safely ignore any remaining POI XML bean exceptions
            } // End fallback border clearing try-catch
        } // End primary removeBorders try-catch
    } // End removeTableBorders helper

    /**
     * Render a structured OcrBlockData into an Apache POI XWPFParagraph preserving alignment,
     * left indentation, line breaks, heading emphasis, and Indian script font families.
     */
    private fun renderBlockToParagraph( // Populate a Word paragraph with styled runs matching the scanned OCR block
        paragraph: XWPFParagraph, // Target POI paragraph in either main document body or a table cell
        block: OcrBlockData, // Spatial OCR block holding lines, alignment, heading flag, and font size
        spacingBeforeTwips: Int = 100 // Vertical spacing before paragraph measured in twips (1/20th of a point)
    ) { // Return Unit after configuring paragraph formatting and text runs
        paragraph.spacingBefore = spacingBeforeTwips // Apply proportional top spacing based on vertical pixel gap on the scan
        paragraph.spacingAfter = 60 // Apply subtle 3pt bottom spacing after paragraph
        paragraph.alignment = when (block.alignment) { // Map detected OCR block alignment to Word ParagraphAlignment
            TextAlignmentType.CENTER -> ParagraphAlignment.CENTER // Center-align titles and centered blocks
            TextAlignmentType.RIGHT -> ParagraphAlignment.RIGHT // Right-align dates, signatures, and right-justified blocks
            TextAlignmentType.JUSTIFY -> ParagraphAlignment.BOTH // Justify full-width prose blocks across both margins
            TextAlignmentType.LEFT -> ParagraphAlignment.LEFT // Left-align standard body paragraphs
        } // End paragraph alignment mapping

        if (block.alignment == TextAlignmentType.LEFT && block.relativeLeftPercent > 0.12f) { // Apply left indentation when left-aligned block starts noticeably right of margin
            val indentTwips = ((block.relativeLeftPercent - 0.06f) * 8500).toInt().coerceIn(0, 2400) // Convert relative horizontal offset to bounded twips
            paragraph.indentationLeft = indentTwips // Set left paragraph indentation in Word
        } // End left indentation check

        val lines = block.lines // Retrieve ordered lines belonging to this OCR block
        for ((lIndex, line) in lines.withIndex()) { // Create a styled text run for each recognized line
            val run = paragraph.createRun() // Append a new XWPFRun inside the Word paragraph
            val normalized = Normalizer.normalize(line.text, Normalizer.Form.NFC) // Normalize Indic Unicode characters to canonical NFC composition
            run.setText(normalized) // Set normalized line text on the Word run
            run.fontSize = block.fontSizePt // Apply estimated typographic point size from OCR block height
            run.isBold = block.isHeading // Enable bold weight when block was classified as a heading
            run.fontFamily = "Nirmala UI, Mangal, Arial Unicode MS, Calibri, Arial" // Specify font stack supporting Devanagari, Indic scripts, and Latin
            if (block.isHeading) { // Apply dark blue accent color to heading runs for visual hierarchy
                run.color = "0D47A1" // Set hex RGB color #0D47A1 on heading text
            } // End heading color check
            if (lIndex < lines.size - 1) { // Insert a line break after every line except the final line in the block
                run.addBreak() // Preserve original intra-paragraph line wrapping inside the block
            } // End intra-block line break check
        } // End loop over block lines
    } // End renderBlockToParagraph helper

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
     * - Preserves appropriate line breaks, paragraphing, alignments, and vertical spacing.
     * - Accounts for multi-column layouts using borderless alignment tables.
     * - Reconstructs document structure using spatial OCR bounding box metadata.
     * - Renders Hindi / Devanagari with Nirmala UI / Mangal and English with Calibri / Arial.
     * - Embeds the visual scanned image alongside editable structured text.
     */
    @JvmOverloads // Expose both 3-argument and 4-argument JVM overloads for full backward compatibility
    fun generateDocxToFile( // Build and write a multi-page structured Word .docx file using IndicDocLayout and Apache POI
        pages: List<ScannedPageData>, // Ordered list of scanned pages to serialize into the DOCX
        targetFile: File, // Destination .docx File on disk
        format: DocumentFormat, // Selected paper format (A4 or USLEGAL)
        precompressedJpegs: Map<Int, ByteArray>? = null // Optional pre-compressed JPEG bytes per page index to skip re-encoding
    ): Boolean { // Return true when DOCX is generated and flushed successfully, false on error
        return try { // Guard DOCX reconstruction against unexpected exceptions
            val layoutEngine = AiModelManager.getInstance(context).getIndicDocLayoutEngine() // Acquire IndicDocLayout engine instance
            val blockOcrEngine = AiModelManager.getInstance(context).getIndicBlockOcrEngine() // Acquire IndicBlockOCR engine instance
            val reconstructor = com.example.scanocr.conversion.PdfLayoutReconstructor(context, layoutEngine, blockOcrEngine) // Initialize two-stage hybrid layout reconstructor
            reconstructor.reconstructToDocx(pages, targetFile, format) // Reconstruct format-accurate DOCX
        } catch (e: Exception) { // Catch any unexpected error during DOCX reconstruction
            e.printStackTrace() // Log exception stack trace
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
     * Release lazily initialized OCR resources when this service is no longer needed.
     */
    fun close() { // Cleanly dispose native ML Kit OCR clients only if ocrService was actually initialized
        if (ocrInitialized) { // Avoid triggering lazy OcrService instantiation during shutdown if unused
            try { // Guard recognizer disposal against unexpected runtime exceptions
                ocrService.close() // Close underlying ML Kit Latin and Devanagari text recognizers
            } catch (e: Exception) { // Catch any exception raised while closing recognizers
                e.printStackTrace() // Log close exception safely
            } // End try-catch around ocrService.close()
        } // End ocrInitialized check
    } // End close method
} // End PdfGenerationService class
