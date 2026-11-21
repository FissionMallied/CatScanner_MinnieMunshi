package com.example.scanocr.conversion // Declare package for document layout conversion and DOCX reconstruction

import android.content.Context // Android context for storage access and system services
import android.graphics.Bitmap // Android Bitmap representing scanned document page visuals
import android.graphics.Rect // Android Rect for pixel-space bounding coordinates
import com.example.scanocr.PdfGenerationService // Reference DocumentFormat enum and helper methods
import com.example.scanocr.data.OcrBlockData // Reference OCR paragraph block data model
import com.example.scanocr.data.OcrLineData // Reference OCR recognized line data model
import com.example.scanocr.data.ScannedPageData // Reference scanned document page data model
import com.example.scanocr.data.TextAlignmentType // Reference horizontal alignment enum
import kotlinx.coroutines.Dispatchers // Coroutine dispatchers for background IO execution
import kotlinx.coroutines.withContext // Safe context switching to Dispatchers.IO
import org.apache.poi.util.Units // Apache POI utility converting inches to OpenXML English Metric Units (EMUs)
import org.apache.poi.xwpf.usermodel.BreakType // OpenXML explicit page break enumeration
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // OpenXML paragraph alignment enumeration
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI root OpenXML Word document object
import org.apache.poi.xwpf.usermodel.XWPFParagraph // OpenXML paragraph container holding styled text runs
import org.apache.poi.xwpf.usermodel.XWPFTable // OpenXML table container for structured grid and column layouts
import org.apache.poi.xwpf.usermodel.XWPFTableCell // OpenXML table cell container
import java.io.BufferedOutputStream // 64 KB buffered output stream for high-performance disk writes
import java.io.ByteArrayInputStream // Auto-closing input stream reading compressed JPEG byte arrays
import java.io.ByteArrayOutputStream // In-memory buffer holding encoded JPEG bytes
import java.io.File // Target file handle on filesystem
import java.io.FileOutputStream // Raw file output stream for writing .docx files
import java.math.BigInteger // BigInteger representing OpenXML twips dimensions (1/20th of a point)
import java.text.Normalizer // Unicode NFC normalization for Indic matras and ligatures
import kotlin.math.abs // Absolute value function for coordinate deltas
import kotlin.math.max // Maximum function for bounding box bounds
import kotlin.math.min // Minimum function for bounding box bounds

/**
 * PdfLayoutReconstructor reconstructs format-accurate Microsoft Word (.docx) documents
 * from scanned PDF and image pages using clean-room algorithms:
 * 1. IndicDocLayout 133 MB / Heuristic segmentation into Paragraphs, Headings, Tables, Columns, Headers, Footers.
 * 2. Multi-column topological XY-cut reading order sorting.
 * 3. Fluid paragraph leading consolidation: lines where Delta y <= fontSize * 1.35 are unified
 *    into contiguous paragraphs, eliminating the "every line is a paragraph" flaw.
 * 4. Native Word table reconstruction: detects table grids, partitions OCR lines into rows/cells,
 *    and generates native OpenXML tables with styled cell borders.
 * 5. Multi-script typography preserving Devanagari (Nirmala UI / Mangal) and English (Calibri / Arial).
 */
class PdfLayoutReconstructor( // Reconstructs format-accurate DOCX documents from scanned pages
    private val context: Context? = null, // Optional Android context for storage access and system services
    private val layoutEngine: IndicDocLayoutEngine? = null, // Optional IndicDocLayout engine instance
    private val blockOcrEngine: IndicBlockOcrEngine? = null // Optional IndicBlockOCR engine instance
) { // Open PdfLayoutReconstructor class body

    companion object { // Define formatting, buffer, and typography constants
        private const val IO_BUFFER_SIZE = 65536 // 64 KB buffered output stream size
        private const val JPEG_QUALITY = 95 // 95% JPEG quality for crisp visual document embedding
        private const val INITIAL_JPEG_BUFFER = 262144 // 256 KB initial byte buffer for JPEG compression
        private const val FONT_STACK_INDIC = "Nirmala UI, Mangal, Arial Unicode MS, Calibri, Arial" // Font stack for Indic scripts
        private const val FONT_STACK_LATIN = "Calibri, Arial" // Font stack for English and Latin scripts
        private const val ACCENT_COLOR_TITLE = "0D47A1" // Navy blue accent for primary titles
        private const val ACCENT_COLOR_HEADING = "1565C0" // Royal blue accent for section headings
        private const val BORDER_COLOR_TABLE = "D3D3D3" // Light grey border color for table grids
    } // End of companion object

    /**
     * Reconstruct and write a layout-accurate DOCX file to targetFile.
     */
    fun reconstructToDocx( // Build Word document using IndicDocLayout and Apache POI
        pages: List<ScannedPageData>, // Ordered list of scanned document pages
        targetFile: File, // Destination .docx File on disk
        format: PdfGenerationService.DocumentFormat = PdfGenerationService.DocumentFormat.A4 // Physical page size
    ): Boolean { // Return true if successful, false on exception
        return try { // Guard document reconstruction against exceptions
            XWPFDocument().use { document -> // Create and auto-close XWPFDocument
                configurePageGeometry(document, format) // Set page size and margins in twips

                for ((pageIndex, page) in pages.withIndex()) { // Process each page sequentially
                    if (pageIndex > 0) { // Insert explicit page break between pages
                        insertPageBreak(document) // Add OpenXML page break
                    } // End inter-page break

                    reconstructSinglePage(document, page, pageIndex, format) // Render page visual and layout elements
                } // End pages loop

                BufferedOutputStream(FileOutputStream(targetFile), IO_BUFFER_SIZE).use { bos -> // Wrap FileOutputStream in 64 KB buffer
                    document.write(bos) // Write complete OpenXML package to disk
                } // Auto-flush and close stream
            } // Auto-close XWPFDocument
            true // Return true indicating successful DOCX generation
        } catch (e: Exception) { // Handle unexpected IO or POI generation errors
            e.printStackTrace() // Log stack trace
            false // Return false on error
        } // End try-catch
    } // End reconstructToDocx

    /**
     * Configure physical page size and 0.5-inch margins on OpenXML section properties.
     */
    private fun configurePageGeometry( // Set OpenXML page dimensions
        document: XWPFDocument, // Word document instance
        format: PdfGenerationService.DocumentFormat // Target paper format
    ) { // Apply twips dimensions to body section properties
        val sectPr = document.document.body.addNewSectPr() // Create body section properties
        val pgSz = sectPr.addNewPgSz() // Create page size element

        when (format) { // Set physical width and height based on paper format
            PdfGenerationService.DocumentFormat.A4 -> { // ISO A4 dimensions (11906 x 16838 twips)
                pgSz.w = BigInteger.valueOf(11906) // 210mm width
                pgSz.h = BigInteger.valueOf(16838) // 297mm height
            } // End A4
            PdfGenerationService.DocumentFormat.USLEGAL -> { // US Legal dimensions (12240 x 20163 twips)
                pgSz.w = BigInteger.valueOf(12240) // 8.5in width
                pgSz.h = BigInteger.valueOf(20163) // 14in height
            } // End US Legal
        } // End when

        val pgMar = sectPr.addNewPgMar() // Create page margins element
        pgMar.top = BigInteger.valueOf(720) // 0.5 inch (720 twips) top margin
        pgMar.bottom = BigInteger.valueOf(720) // 0.5 inch bottom margin
        pgMar.left = BigInteger.valueOf(720) // 0.5 inch left margin
        pgMar.right = BigInteger.valueOf(720) // 0.5 inch right margin
    } // End configurePageGeometry

    /**
     * Insert an OpenXML page break into the Word document.
     */
    private fun insertPageBreak(document: XWPFDocument) { // Append explicit page break run
        val breakParagraph = document.createParagraph() // Create break paragraph
        val breakRun = breakParagraph.createRun() // Create run
        breakRun.addBreak(BreakType.PAGE) // Emit page break
    } // End insertPageBreak

    /**
     * Reconstruct layout and editable text for a single scanned page.
     */
    private fun reconstructSinglePage( // Process a single scanned page into Word OpenXML elements
        document: XWPFDocument, // Word document
        page: ScannedPageData, // Page data model
        pageIndex: Int, // 0-based page index
        format: PdfGenerationService.DocumentFormat // Paper format
    ) { // Render visual scan, section header, and structured layout elements
        val bitmap = page.bitmap // Retrieve page bitmap
        val imgW = (bitmap?.width ?: 1).coerceAtLeast(1) // Positive pixel width
        val imgH = (bitmap?.height ?: 1).coerceAtLeast(1) // Positive pixel height

        val usableWidthTwips = when (format) { // Calculate printable content width in twips
            PdfGenerationService.DocumentFormat.A4 -> 11906 - 1440 // 10466 twips for A4
            PdfGenerationService.DocumentFormat.USLEGAL -> 12240 - 1440 // 10800 twips for Legal
        } // End usableWidthTwips

        // 1. Embed visual scanned image at top of page
        if (bitmap != null) { // Embed image if bitmap exists
            embedPageImage(document, bitmap, pageIndex, usableWidthTwips, !page.ocrText.isNullOrBlank()) // Add visual image
        } // End bitmap check

        val ocrBlocks = page.ocrBlocks // Read OCR blocks
        if (ocrBlocks.isNullOrEmpty() && page.ocrText.isNullOrBlank()) { // Exit if page has no text
            return // Page complete
        } // End empty text check

        // 2. Obtain layout bounding boxes via IndicDocLayout or Heuristic engine (Two-Stage Hybrid Pipeline)
        val layoutBoxes = if (layoutEngine != null && bitmap != null) { // Prefer IndicDocLayout engine
            layoutEngine.detectLayout(bitmap, ocrBlocks.orEmpty()) // Detect layout boxes
        } else if (bitmap != null) { // Fallback to heuristic layout detection
            IndicDocLayoutEngine().use { it.detectLayoutHeuristically(bitmap, ocrBlocks.orEmpty()) } // Run heuristic segmenter
        } else { // Blank boxes fallback
            emptyList() // Empty list
        } // End layoutBoxes resolution

        // 4. Render layout regions in topological reading order
        if (layoutBoxes.isNotEmpty() && !ocrBlocks.isNullOrEmpty()) { // Render structured layout boxes
            renderLayoutBoxes(document, bitmap, layoutBoxes, ocrBlocks, imgW, imgH, usableWidthTwips) // Render layout
        } else if (!ocrBlocks.isNullOrEmpty()) { // Fallback to block rendering
            for (block in ocrBlocks) { // Render each block
                val p = document.createParagraph() // Create paragraph
                renderBlockParagraph(p, block, usableWidthTwips, imgW) // Render block content with 2D placement
            } // End blocks loop
        } else { // Check raw text fallback
            val rawOcr = page.ocrText // Read OCR text snapshot
            if (!rawOcr.isNullOrBlank()) { // Fallback to raw text
                renderRawTextFallback(document, rawOcr) // Render raw text
            } // End raw text check
        } // End layout branches
    } // End reconstructSinglePage

    /**
     * Embeds the visual scanned page image scaled to fit the page width.
     */
    private fun embedPageImage( // Embed compressed JPEG picture in a centered paragraph
        document: XWPFDocument, // Word document
        bitmap: Bitmap, // Page image bitmap
        pageIndex: Int, // Page index
        usableWidthTwips: Int, // Printable width in twips
        hasTextBelow: Boolean // Whether editable text follows on the same page
    ) { // Add JPEG picture run to document
        val imgBytes = compressBitmapToJpeg(bitmap) // Compress to 95% JPEG byte array
        val p = document.createParagraph() // Centered image paragraph
        p.alignment = ParagraphAlignment.CENTER // Center align
        val r = p.createRun() // Image run

        var widthInches = usableWidthTwips / 1440.0 // Start with full content width
        val aspectRatio = bitmap.height.toDouble() / bitmap.width.toDouble().coerceAtLeast(1.0) // Aspect ratio
        var heightInches = widthInches * aspectRatio // Proportional height

        val maxHeightInches = if (hasTextBelow) 4.5 else 9.0 // Cap image height to leave space for text
        if (heightInches > maxHeightInches) { // Scale down if too tall
            val scale = maxHeightInches / heightInches // Uniform scale factor
            widthInches *= scale // Scale width
            heightInches = maxHeightInches // Clamp height
        } // End height scaling

        val widthEmu = Units.toEMU(widthInches) // Convert width to EMUs
        val heightEmu = Units.toEMU(heightInches) // Convert height to EMUs

        ByteArrayInputStream(imgBytes).use { stream -> // Open byte stream
            r.addPicture( // Embed picture in run
                stream, // JPEG byte stream
                XWPFDocument.PICTURE_TYPE_JPEG, // Picture type
                "page_${pageIndex + 1}.jpg", // Image filename
                widthEmu, // Width in EMUs
                heightEmu // Height in EMUs
            ) // End addPicture
        } // End ByteArrayInputStream use
    } // End embedPageImage

    /**
     * Renders detected layout boxes in sequential reading order:
     * - Dispatches TABLE boxes to native Word table reconstruction.
     * - Dispatches multi-column sections to borderless layout tables.
     * - Dispatches headings and paragraphs with fluid leading consolidation.
     */
    private fun renderLayoutBoxes( // Dispatch layout boxes to appropriate Word element builders
        document: XWPFDocument, // Word document
        pageBitmap: Bitmap?, // Scanned page bitmap
        layoutBoxes: List<LayoutBoundingBox>, // Classified bounding boxes
        ocrBlocks: List<OcrBlockData>, // OCR text blocks
        pageWidth: Int, // Page pixel width
        pageHeight: Int, // Page pixel height
        usableWidthTwips: Int // Printable width in twips
    ) { // Iterate layout boxes and reconstruct native elements
        val consumedBlocks = mutableSetOf<OcrBlockData>() // Track blocks consumed by layout regions

        for (box in layoutBoxes) { // Iterate boxes in reading order
            // Find OCR blocks intersecting or contained within this layout box
            val enclosedBlocks = ocrBlocks.filter { block -> // Filter blocks inside box
                val r = block.boundingBox // Get block rect
                r != null && box.rect.intersects(r.left, r.top, r.right, r.bottom) // Intersection test
            } // End filter

            if (enclosedBlocks.isEmpty()) continue // Skip empty layout regions
            consumedBlocks.addAll(enclosedBlocks) // Mark blocks as consumed

            when (box.category) { // Branch on layout category
                LayoutCategory.TABLE -> { // Render native Word table grid
                    reconstructTableGrid(document, pageBitmap, box, enclosedBlocks, usableWidthTwips, pageWidth, pageHeight) // Build table
                } // End TABLE
                LayoutCategory.TITLE, LayoutCategory.SECTION_HEADING, LayoutCategory.SUB_HEADING -> { // Render styled heading
                    renderHeading(document, pageBitmap, box, enclosedBlocks, usableWidthTwips, pageWidth) // Build heading
                } // End headings
                LayoutCategory.HEADER -> { // Render page header
                    renderHeaderOrFooter(document, enclosedBlocks, isHeader = true) // Build header
                } // End HEADER
                LayoutCategory.FOOTER, LayoutCategory.PAGE_NUMBER -> { // Render page footer
                    renderHeaderOrFooter(document, enclosedBlocks, isHeader = false) // Build footer
                } // End FOOTER
                else -> { // Standard paragraph or multi-line prose block
                    renderFluidParagraph(document, enclosedBlocks, usableWidthTwips, pageWidth) // Apply fluid leading consolidation
                } // End default paragraph
            } // End category when
        } // End layoutBoxes loop

        // Render any orphan blocks that were not enclosed in a layout box
        val remainingBlocks = ocrBlocks.filter { it !in consumedBlocks } // Find unconsumed blocks
        for (orphan in remainingBlocks) { // Process orphan blocks
            val p = document.createParagraph() // Create paragraph
            renderBlockParagraph(p, orphan, usableWidthTwips, pageWidth) // Render block
        } // End remaining blocks
    } // End renderLayoutBoxes

    /**
     * Fluid paragraph leading consolidation:
     * Consolidates consecutive OCR lines where vertical delta <= fontSize * 1.35 into contiguous
     * paragraph runs, avoiding the common bug of creating an empty paragraph per line.
     */
    private fun renderFluidParagraph( // Consolidate lines into flowing paragraphs
        document: XWPFDocument, // Word document
        blocks: List<OcrBlockData>, // Blocks belonging to this paragraph region
        usableWidthTwips: Int = 10466, // Printable page width in twips
        pageWidth: Int = 1 // Source page pixel width
    ) { // Merge lines and emit formatted paragraphs
        val allLines = blocks.flatMap { it.lines }.sortedBy { it.boundingBox?.top ?: 0 } // Sort lines top-to-bottom
        if (allLines.isEmpty()) return // Exit if empty

        var currentParagraph: XWPFParagraph? = null // Active paragraph
        var prevLine: OcrLineData? = null // Previous line reference

        for (line in allLines) { // Walk through sorted lines
            val lineText = line.text.trim() // Trim line text
            if (lineText.isBlank()) continue // Skip blank lines

            val box = line.boundingBox // Line pixel bounding box
            val prevBox = prevLine?.boundingBox // Previous line bounding box

            val isNewParagraph = if (prevBox != null && box != null) { // Evaluate fluid leading condition
                val deltaY = box.top - prevBox.bottom // Measure vertical pixel gap between lines
                val estimatedLineHeight = (prevBox.bottom - prevBox.top).coerceAtLeast(1) // Baseline line height
                val maxLeadingThreshold = estimatedLineHeight * 1.35f // 1.35x leading threshold
                val indentDelta = abs(box.left - prevBox.left) // Measure horizontal indentation shift
                deltaY > maxLeadingThreshold || indentDelta > 20 // New paragraph if gap or indent is large
            } else { // First line starts a new paragraph
                true // Initialize first paragraph
            } // End isNewParagraph check

            if (isNewParagraph || currentParagraph == null) { // Start a fresh Word paragraph
                currentParagraph = document.createParagraph() // Create paragraph
                currentParagraph.spacingBefore = if (prevLine == null) 80 else 40 // Spacing before paragraph
                currentParagraph.spacingAfter = 40 // Spacing after paragraph
                val firstBlock = blocks.firstOrNull() // Reference first block
                val detectedAlignment = firstBlock?.alignment ?: TextAlignmentType.LEFT // Alignment
                currentParagraph.alignment = mapAlignment(detectedAlignment) // Set alignment

                // Apply 2D plane horizontal left indentation matching physical paper coordinates
                if (box != null && pageWidth > 0) { // Check line bounding box and valid page width
                    val lineLeftRatio = (box.left.toFloat() / pageWidth).coerceIn(0f, 0.85f) // Compute left margin ratio
                    if (lineLeftRatio > 0.04f && detectedAlignment != TextAlignmentType.CENTER) { // Indent if placed past base margin
                        val indentTwips = ((lineLeftRatio - 0.04f) * usableWidthTwips).toInt() // Convert ratio to twips
                        currentParagraph.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt()) // Apply left indent
                    } // End lineLeftRatio check
                } // End box check
            } // End currentParagraph initialization

            val run = currentParagraph.createRun() // Create run in current paragraph
            val normalized = blockOcrEngine?.refineIndicText(lineText) ?: IndicOrthographicCorrector.correctText(lineText) // Normalize Indic script matras via corrector
            val hasIndic = normalized.any { it.code in 0x0900..0x0D7F } // Check for Indic script characters
            run.setText(normalized) // Set text
            run.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Select appropriate font stack

            // Proportional relative font sizing based on bounding box height
            val blockFontSize = blocks.firstOrNull()?.fontSizePt ?: 11 // Read block font size metadata
            val lineBoxHeight = line.boundingBox?.height() ?: 0 // Read line bounding box height
            val relativePt = if (lineBoxHeight > 0 && pageWidth > 0) { // Estimate font size from relative glyph height
                val heightRatio = lineBoxHeight.toFloat() / (pageWidth * 1.414f) // Estimate relative height on A4/Letter
                when { // Classify font size
                    heightRatio > 0.035f -> 18 // Large title (>3.5% page height)
                    heightRatio > 0.024f -> 14 // Major heading (>2.4% page height)
                    heightRatio > 0.018f -> 12 // Subheading (>1.8% page height)
                    heightRatio < 0.012f -> 9 // Small caption/footnote (<1.2% page height)
                    else -> blockFontSize.coerceIn(10, 12) // Standard body text
                } // End when
            } else { // Fallback to block font size
                blockFontSize.coerceIn(9, 20) // Use block font size
            } // End relativePt resolution
            run.fontSize = relativePt // Apply proportional font size
            if (line.isTitleOrHeading || relativePt >= 14) { // Apply bold weight to headings and titles
                run.isBold = true // Bold weight
            } // End heading bold check

            if (!isNewParagraph) { // If continuing in the same paragraph, add a trailing space
                run.setText(" ") // Separation space between consolidated lines
            } // End space separator

            prevLine = line // Update prevLine reference
        } // End lines loop
    } // End renderFluidParagraph

    /**
     * Inspects the page bitmap within the layout region to detect whether visible grid lines
     * or table ruling borders are physically present in the original document image.
     * Returns true only if genuine ruling lines (horizontal/vertical lines) are detected,
     * preventing artificial grid lines on plain text, forms, or borderless tables.
     */
    fun hasVisibleGridLines(bitmap: Bitmap?, rect: Rect): Boolean { // Check for physical grid lines in image
        if (bitmap == null || rect.width() <= 20 || rect.height() <= 20) return false // Require non-null bitmap with reasonable dimensions
        val clampedL = rect.left.coerceIn(0, bitmap.width - 1) // Clamp left boundary to bitmap width
        val clampedT = rect.top.coerceIn(0, bitmap.height - 1) // Clamp top boundary to bitmap height
        val clampedR = rect.right.coerceIn(clampedL + 1, bitmap.width) // Clamp right boundary to bitmap width
        val clampedB = rect.bottom.coerceIn(clampedT + 1, bitmap.height) // Clamp bottom boundary to bitmap height
        val regionW = clampedR - clampedL // Compute region width in pixels
        val regionH = clampedB - clampedT // Compute region height in pixels
        if (regionW < 30 || regionH < 30) return false // Skip degenerate regions under 30x30 pixels

        val stepY = max(2, regionH / 60) // Step vertically sampling up to 60 horizontal scanlines
        var horizontalLineCount = 0 // Count detected continuous horizontal ruling lines

        // Sample horizontal scanlines to find continuous dark ruling lines
        var y = clampedT + 4 // Start slightly inside top edge
        while (y < clampedB - 4) { // Traverse vertical scan range
            var darkRun = 0 // Track continuous dark pixel sequence length
            var maxDarkRun = 0 // Track longest continuous dark pixel sequence
            var darkPixelCount = 0 // Total dark pixels along this scanline

            for (x in clampedL until clampedR) { // Scan pixels across horizontal scanline
                val pixel = bitmap.getPixel(x, y) // Read ARGB pixel
                val r = (pixel shr 16) and 0xFF // Extract red component
                val g = (pixel shr 8) and 0xFF // Extract green component
                val b = pixel and 0xFF // Extract blue component
                val luminance = (r * 299 + g * 587 + b * 114) / 1000 // Compute perceived luminance
                if (luminance < 140) { // Test if pixel is significantly darker than background paper
                    darkPixelCount++ // Increment dark pixel count
                    darkRun++ // Increment continuous dark run
                    if (darkRun > maxDarkRun) maxDarkRun = darkRun // Update maximum continuous run
                } else { // Light background pixel
                    darkRun = 0 // Reset continuous run counter
                } // End luminance check
            } // End horizontal scan

            // A visible horizontal ruling line spans continuously across at least 35% of the table width
            if (maxDarkRun > (regionW * 0.35f) && darkPixelCount > (regionW * 0.40f)) { // Identify ruling line
                horizontalLineCount++ // Increment ruling line count
                y += 6 // Skip ahead to avoid double-counting thick lines
            } else { // No line at this scanline
                y += stepY // Step to next scanline
            } // End line check
        } // End horizontal scanlines loop

        val stepX = max(2, regionW / 60) // Step horizontally sampling up to 60 vertical scanlines
        var verticalLineCount = 0 // Count detected continuous vertical ruling lines

        // Sample vertical scanlines to find continuous dark ruling lines
        var x = clampedL + 4 // Start slightly inside left edge
        while (x < clampedR - 4) { // Traverse horizontal scan range
            var darkRun = 0 // Track continuous dark pixel sequence length
            var maxDarkRun = 0 // Track longest continuous dark pixel sequence
            var darkPixelCount = 0 // Total dark pixels along this scanline

            for (scanY in clampedT until clampedB) { // Scan pixels down vertical scanline
                val pixel = bitmap.getPixel(x, scanY) // Read ARGB pixel
                val r = (pixel shr 16) and 0xFF // Extract red component
                val g = (pixel shr 8) and 0xFF // Extract green component
                val b = pixel and 0xFF // Extract blue component
                val luminance = (r * 299 + g * 587 + b * 114) / 1000 // Compute perceived luminance
                if (luminance < 140) { // Test if pixel is significantly darker than background paper
                    darkPixelCount++ // Increment dark pixel count
                    darkRun++ // Increment continuous dark run
                    if (darkRun > maxDarkRun) maxDarkRun = darkRun // Update maximum continuous run
                } else { // Light background pixel
                    darkRun = 0 // Reset continuous run counter
                } // End luminance check
            } // End vertical scan

            // A visible vertical ruling line spans continuously down at least 35% of the table height
            if (maxDarkRun > (regionH * 0.35f) && darkPixelCount > (regionH * 0.40f)) { // Identify vertical ruling line
                verticalLineCount++ // Increment ruling line count
                x += 6 // Skip ahead to avoid double-counting thick lines
            } else { // No line at this scanline
                x += stepX // Step to next scanline
            } // End line check
        } // End vertical scanlines loop

        // A genuine visible table grid requires both horizontal and vertical ruling lines, or at least 3 horizontal lines
        return (horizontalLineCount >= 2 && verticalLineCount >= 1) || horizontalLineCount >= 3 // Return true only if physical grid exists
    } // End hasVisibleGridLines

    /**
     * Reconstructs a native Word table grid from OCR blocks detected within a TABLE layout region.
     */
    private fun reconstructTableGrid( // Partition blocks into rows and columns and emit native OpenXML table
        document: XWPFDocument, // Word document
        pageBitmap: Bitmap?, // Scanned page bitmap to inspect for physical ruling lines
        tableBox: LayoutBoundingBox, // Table bounding region
        blocks: List<OcrBlockData>, // OCR blocks falling inside table
        usableWidthTwips: Int, // Printable width in twips
        pageWidth: Int, // Source page pixel width
        pageHeight: Int // Source page pixel height
    ) { // Group blocks into row clusters and column cells
        if (blocks.isEmpty()) return // Skip empty table

        // 1. Group blocks into horizontal row bands based on vertical overlap
        val sortedBlocks = blocks.sortedBy { it.boundingBox?.top ?: 0 } // Sort blocks top-to-bottom
        val rows = mutableListOf<MutableList<OcrBlockData>>() // Accumulate rows

        for (block in sortedBlocks) { // Walk blocks
            val bRect = block.boundingBox ?: continue // Read box
            var placed = false // Placement flag

            for (row in rows) { // Check existing row clusters
                val rowRep = row.first().boundingBox ?: continue // Row representative box
                val overlapTop = max(bRect.top, rowRep.top) // Overlap top
                val overlapBottom = min(bRect.bottom, rowRep.bottom) // Overlap bottom
                val overlapH = max(0, overlapBottom - overlapTop) // Overlap height
                val minH = min(bRect.height(), rowRep.height()).coerceAtLeast(1) // Shorter box height

                if ((overlapH.toFloat() / minH) > 0.40f) { // Vertical overlap exceeds 40%
                    row.add(block) // Add block to this row
                    placed = true // Mark placed
                    break // Stop checking rows
                } // End overlap check
            } // End rows loop

            if (!placed) { // Start new row
                rows.add(mutableListOf(block)) // New row list
            } // End !placed
        } // End blocks loop

        if (rows.isEmpty()) return // Ensure rows exist

        // Sort cells within each row horizontally from left to right
        for (row in rows) { // Sort cells in each row
            row.sortBy { it.boundingBox?.left ?: 0 } // Sort left-to-right
        } // End row sort loop

        val maxCols = rows.maxOfOrNull { it.size }?.coerceAtLeast(1) ?: 1 // Determine table column count
        val table = document.createTable(rows.size, maxCols) // Create OpenXML table
        val hasVisibleBorders = hasVisibleGridLines(pageBitmap, tableBox.rect) // Detect physical ruling lines in original image
        applyTableBorders(table, hasVisibleBorders) // Style with borders only if physically present in image

        // Compute proportional column widths based on cell bounding boxes
        val colWidthsTwips = IntArray(maxCols) { usableWidthTwips / maxCols } // Default equal distribution
        val colSpanPix = IntArray(maxCols) // Accumulate pixel spans for each column
        for (row in rows) { // Inspect column cell bounding boxes
            for (cIndex in 0 until min(maxCols, row.size)) { // Traverse cells in row
                val cellBox = row[cIndex].boundingBox // Read cell bounding box
                if (cellBox != null && cellBox.width() > 0) { // Check valid width
                    colSpanPix[cIndex] = max(colSpanPix[cIndex], cellBox.width()) // Record max cell width in column
                } // End valid width check
            } // End cells loop
        } // End rows loop

        val totalColPix = colSpanPix.sum() // Sum column pixel widths
        if (totalColPix > 0) { // If column widths were measured
            var remainingTwips = usableWidthTwips // Track remaining budget
            for (c in 0 until maxCols - 1) { // Compute width for all but last column
                val w = ((colSpanPix[c].toFloat() / totalColPix.toFloat()) * usableWidthTwips).toInt().coerceAtLeast(600) // Proportional twips
                colWidthsTwips[c] = w // Store column width
                remainingTwips -= w // Deduct from remaining budget
            } // End cols loop
            colWidthsTwips[maxCols - 1] = remainingTwips.coerceAtLeast(600) // Assign remainder to final column
        } // End totalColPix check

        for ((rIndex, rowBlocks) in rows.withIndex()) { // Populate table rows
            val row = table.getRow(rIndex) ?: table.createRow() // Get or create row
            for (cIndex in 0 until maxCols) { // Populate columns
                val cell = row.getCell(cIndex) ?: row.addNewTableCell() // Get or create cell
                try { // Set cell width
                    cell.setWidth(colWidthsTwips[cIndex].toString()) // Set proportional twips width
                } catch (_: Exception) { // Ignore unsupported schema exceptions
                } // End cell width try-catch

                val cellBlock = rowBlocks.getOrNull(cIndex) // Get block for this cell
                val p = cell.paragraphs.firstOrNull() ?: cell.addParagraph() // Get cell paragraph
                p.spacingBefore = 30 // Subtle cell padding
                p.spacingAfter = 30 // Subtle cell padding

                if (cellBlock != null) { // Populate text if block exists
                    val cellText = cellBlock.lines.joinToString(" ") { it.text } // Join line text for table cell
                    val text = blockOcrEngine?.refineIndicText(cellText) ?: IndicOrthographicCorrector.correctText(cellText) // Normalize text via corrector
                    val r = p.createRun() // Create run
                    r.setText(text) // Set text
                    val hasIndic = text.any { it.code in 0x0900..0x0D7F } // Check for Indic
                    r.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Font stack
                    r.fontSize = 10 // 10pt compact table font
                    if (rIndex == 0) { // Bold header row
                        r.isBold = true // Bold weight
                    } // End header row check
                } // End cellBlock check
            } // End cols loop
        } // End rows loop
    } // End reconstructTableGrid

    /**
     * Apply borders to native Word table: SINGLE borders if physically present in document,
     * or NONE (borderless layout table) if no physical grid lines exist in the original image.
     */
    private fun applyTableBorders(table: XWPFTable, hasVisibleBorders: Boolean) { // Set borders or borderless alignment grid
        try { // Configure borders via POI setters
            if (!hasVisibleBorders) { // Borderless layout table requested when physical grid is absent
                table.removeBorders() // Strip all template borders completely using POI helper
            } // End borderless check
            val borderType = if (hasVisibleBorders) XWPFTable.XWPFBorderType.SINGLE else XWPFTable.XWPFBorderType.NONE // Choose border type
            val borderSize = if (hasVisibleBorders) 4 else 0 // 4 eighths of a pt or 0
            val borderColor = if (hasVisibleBorders) BORDER_COLOR_TABLE else "auto" // Grey or auto/invisible
            table.setTopBorder(borderType, borderSize, 0, borderColor) // Top border
            table.setBottomBorder(borderType, borderSize, 0, borderColor) // Bottom border
            table.setLeftBorder(borderType, borderSize, 0, borderColor) // Left border
            table.setRightBorder(borderType, borderSize, 0, borderColor) // Right border
            table.setInsideHBorder(borderType, borderSize, 0, borderColor) // Inside horizontal borders
            table.setInsideVBorder(borderType, borderSize, 0, borderColor) // Inside vertical borders
        } catch (_: Exception) { // Fallback if schema differs
        } // End try-catch
    } // End applyTableBorders

    /**
     * Render a styled heading paragraph.
     */
    private fun renderHeading( // Build bold styled heading with prominent typography
        document: XWPFDocument, // Word document
        pageBitmap: Bitmap?, // Scanned page bitmap
        box: LayoutBoundingBox, // Heading layout box
        blocks: List<OcrBlockData>, // Contained blocks
        usableWidthTwips: Int = 10466, // Printable width in twips
        pageWidth: Int = 1 // Source page pixel width
    ) { // Create heading paragraph with accent color and spacing
        val p = document.createParagraph() // Create heading paragraph
        p.spacingBefore = 180 // 9pt space before heading
        p.spacingAfter = 80 // 4pt space after heading
        p.alignment = if (box.category == LayoutCategory.TITLE) ParagraphAlignment.CENTER else ParagraphAlignment.LEFT // Center titles, left-align others

        // 2D horizontal placement for headings if not centered
        if (box.category != LayoutCategory.TITLE && pageWidth > 0) { // Position left-aligned headings
            val leftRatio = (box.left.toFloat() / pageWidth).coerceIn(0f, 0.85f) // Compute left ratio
            if (leftRatio > 0.04f) { // Indent if positioned past base margin
                val indentTwips = ((leftRatio - 0.04f) * usableWidthTwips).toInt() // Convert ratio to twips
                p.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt()) // Set left indent
            } // End leftRatio check
        } // End 2D placement check

        val combinedText = if (blockOcrEngine != null) { // Prefer IndicBlockOCR transcription
            blockOcrEngine.transcribeBlock(pageBitmap, box, blocks) // Transcribe block with zero ligature fragmentation
        } else { // Fallback to direct OCR line concatenation
            blocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() } // Combine heading text from lines
        } // End combinedText resolution
        val normalized = IndicOrthographicCorrector.correctText(combinedText) // Canonical Unicode NFC and orthographic correction
        val r = p.createRun() // Create run
        r.setText(normalized) // Set text
        r.isBold = true // Bold weight
        val hasIndic = normalized.any { it.code in 0x0900..0x0D7F } // Check for Indic script
        r.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Select font stack

        when (box.category) { // Select font size and accent color
            LayoutCategory.TITLE -> { // Main title
                r.fontSize = 18 // 18pt font size
                r.color = ACCENT_COLOR_TITLE // Navy blue
            } // End TITLE
            LayoutCategory.SECTION_HEADING -> { // Major heading
                r.fontSize = 14 // 14pt font size
                r.color = ACCENT_COLOR_HEADING // Royal blue
            } // End SECTION_HEADING
            else -> { // Minor subheading
                r.fontSize = 12 // 12pt font size
                r.color = ACCENT_COLOR_HEADING // Royal blue
            } // End SUB_HEADING
        } // End when
    } // End renderHeading

    /**
     * Render running page header or footer text.
     */
    private fun renderHeaderOrFooter( // Build small subtle header or footer paragraph
        document: XWPFDocument, // Word document
        blocks: List<OcrBlockData>, // Contained blocks
        isHeader: Boolean // True for header, false for footer
    ) { // Create subtle running header or footer
        val p = document.createParagraph() // Create paragraph
        p.spacingBefore = if (isHeader) 40 else 160 // Top spacing
        p.spacingAfter = if (isHeader) 160 else 40 // Bottom spacing
        p.alignment = if (isHeader) ParagraphAlignment.RIGHT else ParagraphAlignment.CENTER // Align header right, footer center

        val text = blocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() } // Combine text from all block lines
        val normalized = IndicOrthographicCorrector.correctText(text) // Polish header or footer text via corrector
        val r = p.createRun() // Create run
        r.setText(normalized) // Set normalized text
        r.fontSize = 9 // 9pt small text
        val hasIndic = normalized.any { it.code in 0x0900..0x0D7F } // Check for Indic script characters
        r.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Select appropriate font stack
        r.color = "757575" // Subtle medium grey color
    } // End renderHeaderOrFooter

    /**
     * Render a standard OcrBlockData into a Word paragraph preserving lines, indentation, and alignment.
     */
    private fun renderBlockParagraph( // Populate Word paragraph from OcrBlockData
        paragraph: XWPFParagraph, // Target paragraph
        block: OcrBlockData, // Source block
        usableWidthTwips: Int = 10466, // Printable page width in twips
        pageWidth: Int = 1 // Source page pixel width
    ) { // Set alignment, indentation, and styled text runs
        paragraph.spacingBefore = 80 // 4pt top spacing
        paragraph.spacingAfter = 40 // 2pt bottom spacing
        paragraph.alignment = mapAlignment(block.alignment) // Map alignment

        // Set 2D plane horizontal indentation matching original paper placement
        val blockLeftPx = block.boundingBox?.left ?: (block.relativeLeftPercent * pageWidth).toInt() // Get left coordinate
        val leftRatio = (blockLeftPx.toFloat() / pageWidth.coerceAtLeast(1)).coerceIn(0f, 0.85f) // Compute left ratio
        if (leftRatio > 0.04f && block.alignment != TextAlignmentType.CENTER) { // Indent if positioned past base margin and not centered
            val indentTwips = ((leftRatio - 0.04f) * usableWidthTwips).toInt() // Convert ratio to twips
            paragraph.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt()) // Set left indent
        } // End leftRatio check

        for ((lIndex, line) in block.lines.withIndex()) { // Walk lines
            val r = paragraph.createRun() // Create run
            val normalized = IndicOrthographicCorrector.correctText(line.text.trim()) // Canonical NFC and Indic orthographic correction
            r.setText(normalized) // Set text
            r.fontSize = block.fontSizePt.coerceIn(8, 24) // Point size
            r.isBold = block.isHeading // Bold weight
            val hasIndic = normalized.any { it.code in 0x0900..0x0D7F } // Check for Indic
            r.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Font stack
            if (block.isHeading) { // Accent heading color
                r.color = ACCENT_COLOR_TITLE // Navy blue
            } // End heading color
            if (lIndex < block.lines.size - 1) { // Add line break between lines
                r.addBreak() // Preserve intra-block line break
            } // End break check
        } // End lines loop
    } // End renderBlockParagraph

    /**
     * Fallback to rendering plain text chunks into paragraphs.
     */
    private fun renderRawTextFallback(document: XWPFDocument, text: String) { // Render raw text split on double newlines
        val paragraphs = text.split("\n\n").filter { it.isNotBlank() } // Split paragraphs
        for (para in paragraphs) { // Walk paragraphs
            val p = document.createParagraph() // Create paragraph
            p.spacingAfter = 80 // Bottom spacing
            val r = p.createRun() // Create run
            val normalized = IndicOrthographicCorrector.correctText(para.trim()) // Polish text via Indic orthographic corrector
            r.setText(normalized) // Set text
            r.fontSize = 11 // 11pt
            val hasIndic = normalized.any { it.code in 0x0900..0x0D7F } // Check for Indic
            r.fontFamily = if (hasIndic) FONT_STACK_INDIC else FONT_STACK_LATIN // Font stack
        } // End paragraphs loop
    } // End renderRawTextFallback

    /**
     * Compress bitmap to 95% JPEG byte array using 256 KB pre-sized buffer.
     */
    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray { // Compress bitmap efficiently
        val stream = ByteArrayOutputStream(INITIAL_JPEG_BUFFER) // 256 KB memory buffer
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream) // Encode JPEG
        return stream.toByteArray() // Return byte array
    } // End compressBitmapToJpeg

    /**
     * Map TextAlignmentType to POI ParagraphAlignment.
     */
    private fun mapAlignment(alignment: TextAlignmentType): ParagraphAlignment { // Convert alignment enum
        return when (alignment) { // Match alignment
            TextAlignmentType.CENTER -> ParagraphAlignment.CENTER // Center
            TextAlignmentType.RIGHT -> ParagraphAlignment.RIGHT // Right
            TextAlignmentType.JUSTIFY -> ParagraphAlignment.BOTH // Justified
            TextAlignmentType.LEFT -> ParagraphAlignment.LEFT // Left
        } // End when
    } // End mapAlignment
} // End PdfLayoutReconstructor class
