package com.example.scanocr.conversion // Declare package for document layout conversion and DOCX reconstruction

import android.content.Context // Android context for storage access and system services
import android.graphics.Bitmap // Android Bitmap representing scanned document page visuals
import android.graphics.Rect // Android Rect for pixel-space bounding coordinates
import com.example.scanocr.PdfGenerationService // Reference DocumentFormat enum and helper methods
import com.example.scanocr.data.OcrBlockData // Reference OCR paragraph block data model
import com.example.scanocr.data.OcrLineData // Reference OCR recognized line data model
import com.example.scanocr.data.ScannedPageData // Reference scanned document page data model
import com.example.scanocr.data.TextAlignmentType // Reference horizontal alignment enum
import org.apache.poi.util.Units // Apache POI utility converting inches to OpenXML English Metric Units (EMUs)
import org.apache.poi.xwpf.usermodel.BreakType // OpenXML explicit page break enumeration
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // OpenXML paragraph alignment enumeration
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI root OpenXML Word document object
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph container holding styled text runs
import org.apache.poi.xwpf.usermodel.XWPFTable // Apache POI table container for structured grid and column layouts
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc // OOXML tab stop alignment enum (RIGHT/CENTER)
import java.io.BufferedOutputStream // 64 KB buffered output stream for high-performance disk writes
import java.io.ByteArrayInputStream // Auto-closing input stream reading compressed JPEG byte arrays
import java.io.ByteArrayOutputStream // In-memory buffer holding encoded JPEG bytes
import java.io.File // Target file handle on filesystem
import java.io.FileOutputStream // Raw file output stream for writing .docx files
import java.math.BigInteger // BigInteger representing OpenXML twips dimensions (1/20th of a point)
import kotlin.math.abs // Absolute value function for coordinate deltas
import kotlin.math.max // Maximum function for bounding box bounds
import kotlin.math.min // Minimum function for bounding box bounds

/**
 * PdfLayoutReconstructor reconstructs format-accurate, editable-first Microsoft Word (.docx)
 * documents from scanned PDF and image pages:
 * 1. Editable-first layout: omits giant full-page scan photos by default (embeds ONLY cropped
 *    non-text figures/maps/diagrams detected via OpenCV inline at their real Y position, or the
 *    full page when a page has zero OCR text).
 * 2. OpenCV line-grid ruled table extraction + X-coordinate column alignment preserving empty
 *    cells and fixed OOXML `<w:tblGrid>` / `<w:tcW>` proportional widths.
 * 3. Native OOXML right-aligned tab stops (`<w:tabs><w:tab w:val="right"/></w:tabs>`) for
 *    left/right split metadata, date, and signature rows.
 * 4. Band-based multi-column XY-cut reading order via `IndicDocLayoutEngine`.
 * 5. Genuine OOXML complex-script Devanagari & Indic typography (`w:rFonts w:cs`, `w:szCs`,
 *    `w:bCs`, `w:lang w:bidi="hi-IN"`) so Microsoft Word, LibreOffice, and Google Docs render
 *    Devanagari at exact calibrated point sizes.
 */
class PdfLayoutReconstructor( // Reconstructs format-accurate DOCX documents from scanned pages
    private val context: Context? = null, // Optional Android context for storage access and system services
    private val layoutEngine: IndicDocLayoutEngine? = null, // Optional IndicDocLayout engine instance
    private val blockOcrEngine: IndicBlockOcrEngine? = null // Optional IndicBlockOCR engine instance
) { // Open PdfLayoutReconstructor class body

    companion object { // Define formatting, buffer, and typography constants
        private const val IO_BUFFER_SIZE = 65536 // 64 KB buffered output stream size
        private const val JPEG_QUALITY = 92 // High-clarity JPEG quality for cropped figures
        private const val INITIAL_JPEG_BUFFER = 262144 // 256 KB initial byte buffer for JPEG compression
        private const val ACCENT_COLOR_TITLE = "0D47A1" // Navy blue accent for primary titles
        private const val ACCENT_COLOR_HEADING = "1565C0" // Royal blue accent for section headings
        private const val BORDER_COLOR_TABLE = "BDBDBD" // Clean medium-light grey border color for ruled table grids
    } // End of companion object

    /**
     * Reconstruct and write a layout-accurate, editable-first DOCX file to [targetFile].
     *
     * @param embedFullPageImage Defaults to `false` (pure editable Word document embedding only
     *   cropped non-text diagrams/figures). Set `true` only if you want full-page scan images pasted
     *   above the editable text on every page.
     */
    @JvmOverloads
    fun reconstructToDocx( // Build Word document using IndicDocLayout, OpenCV grid/figure analysis, and Apache POI
        pages: List<ScannedPageData>, // Ordered list of scanned document pages
        targetFile: File, // Destination .docx File on disk
        format: PdfGenerationService.DocumentFormat = PdfGenerationService.DocumentFormat.A4, // Physical page size
        embedFullPageImage: Boolean = false // Editable-first by default: omit giant top scan photo when text exists
    ): Boolean { // Return true if successful, false on exception
        return try { // Guard document reconstruction against exceptions
            XWPFDocument().use { document -> // Create and auto-close XWPFDocument
                configurePageGeometry(document, format) // Set page size and margins in twips

                for ((pageIndex, page) in pages.withIndex()) { // Process each page sequentially
                    if (pageIndex > 0) { // Insert explicit page break between pages
                        insertPageBreak(document) // Add OpenXML page break
                    } // End inter-page break

                    reconstructSinglePage(document, page, pageIndex, format, embedFullPageImage) // Render page elements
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
        format: PdfGenerationService.DocumentFormat, // Paper format
        embedFullPageImage: Boolean // Whether to paste full scan photo at top
    ) { // Render editable structured elements (plus cropped figures or full scan only if requested/image-only)
        val bitmap = page.bitmap // Retrieve page bitmap
        val imgW = (bitmap?.width ?: inferWidthFromBlocks(page.ocrBlocks)).coerceAtLeast(1) // Positive pixel width
        val imgH = (bitmap?.height ?: inferHeightFromBlocks(page.ocrBlocks)).coerceAtLeast(1) // Positive pixel height

        val usableWidthTwips = when (format) { // Calculate printable content width in twips
            PdfGenerationService.DocumentFormat.A4 -> 11906 - 1440 // 10466 twips for A4
            PdfGenerationService.DocumentFormat.USLEGAL -> 12240 - 1440 // 10800 twips for Legal
        } // End usableWidthTwips

        val ocrBlocks = page.ocrBlocks // Read OCR blocks
        val hasText = !ocrBlocks.isNullOrEmpty() || !page.ocrText.isNullOrBlank()
        val langOverride = mapDetectedLanguageToCode(page.detectedLanguage)

        // 1. Editable-first mode: embed full-page scan ONLY when explicitly requested OR page has zero OCR text
        if (bitmap != null && (embedFullPageImage || !hasText)) {
            embedPageImage(document, bitmap, pageIndex, usableWidthTwips, hasTextBelow = hasText)
        }

        if (!hasText) return // Image-only page complete

        // 2. Pre-detect physical ruled tables once per page via OpenCV morphology (exact row/col coordinates)
        val ruledGrids = if (bitmap != null) {
            OpenCvTableAndFigureDetector.detectRuledTables(bitmap)
        } else {
            emptyList()
        }

        // 3. Obtain layout bounding boxes via IndicDocLayout / OpenCV-assisted heuristic engine
        val layoutBoxes = if (layoutEngine != null && bitmap != null) {
            layoutEngine.detectLayout(bitmap, ocrBlocks.orEmpty())
        } else if (bitmap != null) {
            IndicDocLayoutEngine().use { it.detectLayoutHeuristically(bitmap, ocrBlocks.orEmpty()) }
        } else if (!ocrBlocks.isNullOrEmpty()) {
            buildHeuristicBoxesWithoutBitmap(ocrBlocks, imgW, imgH)
        } else {
            emptyList()
        }

        // 4. Render layout regions in topological multi-column reading order
        if (layoutBoxes.isNotEmpty() && !ocrBlocks.isNullOrEmpty()) {
            renderLayoutBoxes(
                document = document,
                pageBitmap = bitmap,
                pageIndex = pageIndex,
                layoutBoxes = layoutBoxes,
                ruledGrids = ruledGrids,
                ocrBlocks = ocrBlocks,
                pageWidth = imgW,
                pageHeight = imgH,
                usableWidthTwips = usableWidthTwips,
                langOverride = langOverride
            )
        } else if (!ocrBlocks.isNullOrEmpty()) {
            for (block in ocrBlocks) {
                val p = document.createParagraph()
                renderBlockParagraph(p, block, usableWidthTwips, imgW, langOverride)
            }
        } else {
            val rawOcr = page.ocrText
            if (!rawOcr.isNullOrBlank()) {
                renderRawTextFallback(document, rawOcr, langOverride)
            }
        }
    } // End reconstructSinglePage

    private fun inferWidthFromBlocks(blocks: List<OcrBlockData>?): Int {
        val maxRight = blocks?.mapNotNull { it.boundingBox?.right }?.maxOrNull() ?: 0
        return if (maxRight > 100) maxRight + 40 else 1000
    }

    private fun inferHeightFromBlocks(blocks: List<OcrBlockData>?): Int {
        val maxBottom = blocks?.mapNotNull { it.boundingBox?.bottom }?.maxOrNull() ?: 0
        return if (maxBottom > 100) maxBottom + 40 else 1400
    }

    private fun mapDetectedLanguageToCode(displayName: String?): String? {
        if (displayName.isNullOrBlank()) return null
        val lower = displayName.lowercase()
        return when {
            lower.contains("marathi") -> "mr"
            lower.contains("hindi") -> "hi"
            lower.contains("gujarati") -> "gu"
            lower.contains("bangla") || lower.contains("bengali") -> "bn"
            lower.contains("kannada") -> "kn"
            lower.contains("tamil") -> "ta"
            lower.contains("telugu") -> "te"
            lower.contains("english") -> "en"
            else -> null
        }
    }

    /**
     * Pure-JVM heuristic layout box creation when page bitmap is null (e.g., unit tests or text-only imports).
     */
    private fun buildHeuristicBoxesWithoutBitmap(
        blocks: List<OcrBlockData>,
        pageWidth: Int,
        pageHeight: Int
    ): List<LayoutBoundingBox> {
        val raw = mutableListOf<LayoutBoundingBox>()
        for (block in blocks) {
            val rect = block.boundingBox ?: continue
            val cat = when {
                block.isHeading && block.fontSizePt >= 16 -> LayoutCategory.TITLE
                block.isHeading && block.fontSizePt >= 13 -> LayoutCategory.SECTION_HEADING
                block.isHeading -> LayoutCategory.SUB_HEADING
                else -> LayoutCategory.PARAGRAPH
            }
            raw.add(LayoutBoundingBox(rect, cat, 0.9f))
        }
        return if (raw.isNotEmpty()) DocxLayoutGeometry.orderMultiColumnBands(raw, pageWidth, pageHeight) else emptyList()
    }

    /**
     * Embeds a full scanned page image scaled to fit the page width (used only for image-only pages
     * or when `embedFullPageImage = true`).
     */
    private fun embedPageImage( // Embed compressed JPEG picture in a centered paragraph
        document: XWPFDocument, // Word document
        bitmap: Bitmap, // Page image bitmap
        pageIndex: Int, // Page index
        usableWidthTwips: Int, // Printable width in twips
        hasTextBelow: Boolean // Whether editable text follows on the same page
    ) { // Add JPEG picture run to document
        val imgBytes = compressBitmapToJpeg(bitmap) // Compress to JPEG byte array
        val p = document.createParagraph() // Centered image paragraph
        p.alignment = ParagraphAlignment.CENTER // Center align
        val r = p.createRun() // Image run

        var widthInches = usableWidthTwips / 1440.0 // Start with full content width
        val aspectRatio = bitmap.height.toDouble() / bitmap.width.toDouble().coerceAtLeast(1.0) // Aspect ratio
        var heightInches = widthInches * aspectRatio // Proportional height

        val maxHeightInches = if (hasTextBelow) 4.5 else 9.0 // Cap image height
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
     * Crops a detected genuine figure/diagram/map region from [pageBitmap] and embeds it inline
     * at its exact reading-order vertical position inside the editable Word document.
     */
    private fun embedCroppedFigure( // Crop and embed a non-text visual diagram/map region cleanly
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        box: LayoutBoundingBox,
        pageIndex: Int,
        figureIndex: Int,
        pageWidth: Int,
        usableWidthTwips: Int
    ) {
        if (pageBitmap == null || pageBitmap.isRecycled) return
        val l = box.left.coerceIn(0, pageBitmap.width - 1)
        val t = box.top.coerceIn(0, pageBitmap.height - 1)
        val r = box.right.coerceIn(l + 1, pageBitmap.width)
        val b = box.bottom.coerceIn(t + 1, pageBitmap.height)
        val w = r - l
        val h = b - t
        if (w < 40 || h < 40) return

        val cropped = try {
            Bitmap.createBitmap(pageBitmap, l, t, w, h)
        } catch (_: Exception) {
            return
        }
        try {
            val imgBytes = compressBitmapToJpeg(cropped)
            val p = document.createParagraph()
            p.alignment = ParagraphAlignment.CENTER
            p.spacingBefore = 100
            p.spacingAfter = 100
            val run = p.createRun()

            // Scale proportionally to its physical width fraction on the page (clamped neatly)
            val widthFraction = (w.toDouble() / pageWidth.toDouble().coerceAtLeast(1.0)).coerceIn(0.28, 0.90)
            var widthInches = (usableWidthTwips / 1440.0) * widthFraction
            val aspect = h.toDouble() / w.toDouble().coerceAtLeast(1.0)
            var heightInches = widthInches * aspect
            val maxFigureHeightIn = 4.8
            if (heightInches > maxFigureHeightIn) {
                val s = maxFigureHeightIn / heightInches
                widthInches *= s
                heightInches = maxFigureHeightIn
            }

            ByteArrayInputStream(imgBytes).use { stream ->
                run.addPicture(
                    stream,
                    XWPFDocument.PICTURE_TYPE_JPEG,
                    "page_${pageIndex + 1}_figure_${figureIndex + 1}.jpg",
                    Units.toEMU(widthInches),
                    Units.toEMU(heightInches)
                )
            }
        } finally {
            if (!cropped.isRecycled) cropped.recycle()
        }
    } // End embedCroppedFigure

    /**
     * Renders detected layout boxes in sequential reading order:
     * - Dispatches FIGURE boxes to cropped inline diagram embedding.
     * - Dispatches TABLE boxes to OpenCV-ruled or X-aligned Word table reconstruction.
     * - Dispatches headings, headers/footers, right-tabbed rows, and fluid paragraphs.
     */
    private fun renderLayoutBoxes( // Dispatch layout boxes to appropriate Word element builders
        document: XWPFDocument, // Word document
        pageBitmap: Bitmap?, // Scanned page bitmap
        pageIndex: Int, // 0-based page index
        layoutBoxes: List<LayoutBoundingBox>, // Classified bounding boxes in reading order
        ruledGrids: List<RuledTableGrid>, // OpenCV-detected physical ruled table grids
        ocrBlocks: List<OcrBlockData>, // OCR text blocks
        pageWidth: Int, // Page pixel width
        pageHeight: Int, // Page pixel height
        usableWidthTwips: Int, // Printable width in twips
        langOverride: String? // Optional page BCP-47 language override
    ) { // Iterate layout boxes and reconstruct native elements
        val consumedBlocks = mutableSetOf<OcrBlockData>() // Track blocks consumed by layout regions
        var figureCounter = 0

        for (box in layoutBoxes) { // Iterate boxes in reading order
            if (box.category == LayoutCategory.FIGURE || box.category == LayoutCategory.CHART) {
                embedCroppedFigure(document, pageBitmap, box, pageIndex, figureCounter++, pageWidth, usableWidthTwips)
                continue
            }

            // Find OCR blocks not yet consumed whose center or significant area lies inside this layout box
            val enclosedBlocks = ocrBlocks.filter { block ->
                if (block in consumedBlocks) return@filter false
                val r = block.boundingBox ?: return@filter false
                box.contains(r.centerX(), r.centerY()) || box.intersects(r)
            }

            if (enclosedBlocks.isEmpty()) continue // Skip empty layout regions
            consumedBlocks.addAll(enclosedBlocks) // Mark blocks as consumed

            when (box.category) { // Branch on layout category
                LayoutCategory.TABLE -> { // Render native Word table grid with exact X-column alignment
                    val matchingGrid = ruledGrids.firstOrNull { g ->
                        val ox = max(0, min(g.right, box.right) - max(g.left, box.left))
                        val oy = max(0, min(g.bottom, box.bottom) - max(g.top, box.top))
                        ox > 0 && oy > 0
                    }
                    reconstructTableGrid(
                        document = document,
                        pageBitmap = pageBitmap,
                        tableBox = box,
                        ruledGrid = matchingGrid,
                        blocks = enclosedBlocks,
                        usableWidthTwips = usableWidthTwips,
                        pageWidth = pageWidth,
                        langOverride = langOverride
                    )
                } // End TABLE
                LayoutCategory.TITLE, LayoutCategory.SECTION_HEADING, LayoutCategory.SUB_HEADING -> {
                    renderHeading(document, pageBitmap, box, enclosedBlocks, usableWidthTwips, pageWidth, langOverride)
                } // End headings
                LayoutCategory.HEADER -> {
                    renderHeaderOrFooter(document, enclosedBlocks, isHeader = true, langOverride = langOverride)
                } // End HEADER
                LayoutCategory.FOOTER, LayoutCategory.PAGE_NUMBER -> {
                    renderHeaderOrFooter(document, enclosedBlocks, isHeader = false, langOverride = langOverride)
                } // End FOOTER
                else -> {
                    renderFluidParagraph(document, enclosedBlocks, usableWidthTwips, pageWidth, langOverride)
                } // End default paragraph
            } // End category when
        } // End layoutBoxes loop

        // Render any orphan blocks not enclosed in a layout box
        val remainingBlocks = ocrBlocks.filter { it !in consumedBlocks }
        for (orphan in remainingBlocks) {
            val p = document.createParagraph()
            renderBlockParagraph(p, orphan, usableWidthTwips, pageWidth, langOverride)
        }
    } // End renderLayoutBoxes

    /**
     * Fluid paragraph leading consolidation with native right-aligned tab-stop support:
     * - Groups horizontally paired left + flush-right lines on the same visual row into a single
     *   Word paragraph with a genuine OOXML `<w:tabs><w:tab w:val="right" w:pos="..."/></w:tabs>`.
     * - Consolidates consecutive wrapped body lines where `Delta y <= lineHeight * 1.35` into
     *   contiguous paragraphs with proper single-space separation and real `w:cs` Devanagari fonts.
     */
    private fun renderFluidParagraph( // Consolidate lines into flowing paragraphs and right-tabbed rows
        document: XWPFDocument, // Word document
        blocks: List<OcrBlockData>, // Blocks belonging to this paragraph region
        usableWidthTwips: Int = 10466, // Printable page width in twips
        pageWidth: Int = 1, // Source page pixel width
        langOverride: String? = null
    ) {
        val rawLines = blocks.flatMap { block ->
            block.lines.map { line -> Pair(block, line) }
        }.filter { it.second.text.isNotBlank() }
        if (rawLines.isEmpty()) return

        // Convert to spatial TextLineBox where bounding boxes are available to detect split left/right tab rows
        val hasBoxes = rawLines.all { it.second.boundingBox != null }
        if (hasBoxes && pageWidth > 0) {
            val lineBoxes = rawLines.map { (blk, ln) ->
                val b = ln.boundingBox!!
                TextLineBox(
                    text = ln.text.trim(),
                    left = b.left,
                    top = b.top,
                    right = b.right,
                    bottom = b.bottom,
                    isHeading = ln.isTitleOrHeading || blk.isHeading,
                    fontSizePt = blk.fontSizePt.coerceIn(8, 22),
                    confidence = ln.confidence
                )
            }
            val visualRows = DocxLayoutGeometry.groupLinesIntoVisualRows(lineBoxes)
            var currentParagraph: XWPFParagraph? = null
            var prevRowBottom = Int.MIN_VALUE
            var prevRowLeft = Int.MIN_VALUE
            var prevRowHeight = 24
            val firstBlock = blocks.firstOrNull()
            val detectedAlignment = firstBlock?.alignment ?: TextAlignmentType.LEFT

            for (rowLines in visualRows) {
                val splitRow = DocxLayoutGeometry.detectSplitTabRow(rowLines, pageWidth, usableWidthTwips)
                if (splitRow != null) {
                    // Emit dedicated paragraph with genuine OOXML right-aligned tab stop
                    currentParagraph = null
                    val tabPara = document.createParagraph()
                    tabPara.spacingBefore = 60
                    tabPara.spacingAfter = 40
                    tabPara.alignment = ParagraphAlignment.LEFT
                    OoxmlStyleHelper.applyTabStop(tabPara, splitRow.tabPosTwips, STTabJc.RIGHT)

                    val leftRaw = splitRow.leftLines.joinToString(" ") { it.text }
                    val rightRaw = splitRow.rightLines.joinToString(" ") { it.text }
                    val leftNorm = blockOcrEngine?.refineIndicText(leftRaw) ?: IndicOrthographicCorrector.correctText(leftRaw)
                    val rightNorm = blockOcrEngine?.refineIndicText(rightRaw) ?: IndicOrthographicCorrector.correctText(rightRaw)
                    val rowPt = splitRow.leftLines.firstOrNull()?.fontSizePt?.toDouble() ?: 11.0
                    val rowBold = splitRow.leftLines.any { it.isHeading }

                    val leftRun = tabPara.createRun()
                    leftRun.setText(leftNorm)
                    OoxmlStyleHelper.applyRunTypography(leftRun, leftNorm, rowPt, rowBold, overrideLangCode = langOverride)
                    leftRun.addTab()

                    val rightRun = tabPara.createRun()
                    rightRun.setText(rightNorm)
                    OoxmlStyleHelper.applyRunTypography(rightRun, rightNorm, rowPt, splitRow.rightLines.any { it.isHeading }, overrideLangCode = langOverride)

                    prevRowBottom = rowLines.maxOf { it.bottom }
                    prevRowLeft = rowLines.minOf { it.left }
                    prevRowHeight = max(1, prevRowBottom - rowLines.minOf { it.top })
                    continue
                }

                // Normal visual row: merge fragments left-to-right into one logical line
                val mergedText = rowLines.joinToString(" ") { it.text }.trim()
                if (mergedText.isEmpty()) continue
                val rowTop = rowLines.minOf { it.top }
                val rowBottom = rowLines.maxOf { it.bottom }
                val rowLeft = rowLines.minOf { it.left }
                val rowHeight = max(1, rowBottom - rowTop)

                val isNewParagraph = if (currentParagraph != null && prevRowBottom != Int.MIN_VALUE) {
                    val deltaY = rowTop - prevRowBottom
                    val maxLeadingThreshold = prevRowHeight * 1.35f
                    val indentDelta = abs(rowLeft - prevRowLeft)
                    deltaY > maxLeadingThreshold || indentDelta > max(24, (pageWidth * 0.03f).toInt())
                } else {
                    true
                }

                if (isNewParagraph || currentParagraph == null) {
                    currentParagraph = document.createParagraph()
                    currentParagraph.spacingBefore = if (prevRowBottom == Int.MIN_VALUE) 80 else 40
                    currentParagraph.spacingAfter = 40
                    currentParagraph.alignment = mapAlignment(detectedAlignment)

                    val lineLeftRatio = (rowLeft.toFloat() / pageWidth).coerceIn(0f, 0.85f)
                    if (lineLeftRatio > 0.04f && detectedAlignment != TextAlignmentType.CENTER && detectedAlignment != TextAlignmentType.RIGHT) {
                        val indentTwips = ((lineLeftRatio - 0.04f) * usableWidthTwips).toInt()
                        currentParagraph.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt())
                    }
                }

                val normalized = blockOcrEngine?.refineIndicText(mergedText)
                    ?: IndicOrthographicCorrector.correctText(mergedText, rowLines.map { it.confidence }.average().toFloat())
                val displayText = if (!isNewParagraph) " $normalized" else normalized // Clean space separator BEFORE continuation line!

                val run = currentParagraph.createRun()
                run.setText(displayText)
                val fontSizePt = estimateLineFontSizePt(rowLines.first().fontSizePt, rowHeight, pageWidth)
                val isBold = rowLines.any { it.isHeading } || fontSizePt >= 14
                OoxmlStyleHelper.applyRunTypography(
                    run = run,
                    text = displayText,
                    fontSizePt = fontSizePt.toDouble(),
                    isBold = isBold,
                    overrideLangCode = langOverride
                )

                prevRowBottom = rowBottom
                prevRowLeft = rowLeft
                prevRowHeight = rowHeight
            }
            return
        }

        // Fallback when line bounding boxes are absent
        for ((block, line) in rawLines) {
            val p = document.createParagraph()
            p.spacingBefore = 40
            p.spacingAfter = 40
            p.alignment = mapAlignment(block.alignment)
            val normalized = blockOcrEngine?.refineIndicText(line.text.trim())
                ?: IndicOrthographicCorrector.correctText(line.text.trim(), line.confidence)
            val run = p.createRun()
            run.setText(normalized)
            OoxmlStyleHelper.applyRunTypography(
                run = run,
                text = normalized,
                fontSizePt = block.fontSizePt.coerceIn(9, 20).toDouble(),
                isBold = line.isTitleOrHeading || block.isHeading,
                overrideLangCode = langOverride
            )
        }
    } // End renderFluidParagraph

    private fun estimateLineFontSizePt(blockFontSize: Int, lineBoxHeight: Int, pageWidth: Int): Int {
        if (blockFontSize in 8..24) {
            // Prefer calibrated TypographyEstimator size stored on the block
            return blockFontSize
        }
        return if (lineBoxHeight > 0 && pageWidth > 0) {
            val heightRatio = lineBoxHeight.toFloat() / (pageWidth * 1.414f)
            when {
                heightRatio > 0.035f -> 18
                heightRatio > 0.024f -> 14
                heightRatio > 0.018f -> 12
                heightRatio < 0.012f -> 9
                else -> 11
            }
        } else {
            11
        }
    }

    /**
     * Inspects the page bitmap within [rect] to detect whether visible grid lines or table ruling
     * borders are physically present in the original document image.
     * Uses fast OpenCV morphological line detection when OpenCV is available, falling back to
     * scanline dark-run analysis otherwise.
     */
    fun hasVisibleGridLines(bitmap: Bitmap?, rect: Rect): Boolean { // Check for physical grid lines in image
        if (bitmap == null || rect.width() <= 20 || rect.height() <= 20) return false
        OpenCvTableAndFigureDetector.hasVisibleGridLinesOpenCv(bitmap, rect)?.let { return it }

        val clampedL = rect.left.coerceIn(0, bitmap.width - 1)
        val clampedT = rect.top.coerceIn(0, bitmap.height - 1)
        val clampedR = rect.right.coerceIn(clampedL + 1, bitmap.width)
        val clampedB = rect.bottom.coerceIn(clampedT + 1, bitmap.height)
        val regionW = clampedR - clampedL
        val regionH = clampedB - clampedT
        if (regionW < 30 || regionH < 30) return false

        val stepY = max(2, regionH / 60)
        var horizontalLineCount = 0
        var y = clampedT + 4
        while (y < clampedB - 4) {
            var darkRun = 0
            var maxDarkRun = 0
            var darkPixelCount = 0
            for (x in clampedL until clampedR) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val luminance = (r * 299 + g * 587 + b * 114) / 1000
                if (luminance < 140) {
                    darkPixelCount++
                    darkRun++
                    if (darkRun > maxDarkRun) maxDarkRun = darkRun
                } else {
                    darkRun = 0
                }
            }
            if (maxDarkRun > (regionW * 0.35f) && darkPixelCount > (regionW * 0.40f)) {
                horizontalLineCount++
                y += 6
            } else {
                y += stepY
            }
        }

        val stepX = max(2, regionW / 60)
        var verticalLineCount = 0
        var x = clampedL + 4
        while (x < clampedR - 4) {
            var darkRun = 0
            var maxDarkRun = 0
            var darkPixelCount = 0
            for (scanY in clampedT until clampedB) {
                val pixel = bitmap.getPixel(x, scanY)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val luminance = (r * 299 + g * 587 + b * 114) / 1000
                if (luminance < 140) {
                    darkPixelCount++
                    darkRun++
                    if (darkRun > maxDarkRun) maxDarkRun = darkRun
                } else {
                    darkRun = 0
                }
            }
            if (maxDarkRun > (regionH * 0.35f) && darkPixelCount > (regionH * 0.40f)) {
                verticalLineCount++
                x += 6
            } else {
                x += stepX
            }
        }

        return (horizontalLineCount >= 2 && verticalLineCount >= 1) || horizontalLineCount >= 3
    } // End hasVisibleGridLines

    /**
     * Reconstructs a native Word table grid from OCR lines inside [tableBox]:
     * - Uses OpenCV [ruledGrid] horizontal/vertical ruling coordinates when physically ruled.
     * - Uses X-coordinate column interval clustering (`DocxLayoutGeometry.alignLinesToColumnGrid`)
     *   for borderless tables so missing cells NEVER shift right-hand columns left.
     * - Writes fixed `<w:tblGrid>` + `<w:tcW>` proportional widths and real OOXML `w:cs` fonts.
     */
    private fun reconstructTableGrid( // Partition lines into exact X-aligned cells and emit fixed-grid OOXML table
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        tableBox: LayoutBoundingBox,
        ruledGrid: RuledTableGrid?,
        blocks: List<OcrBlockData>,
        usableWidthTwips: Int,
        pageWidth: Int,
        langOverride: String?
    ) {
        if (blocks.isEmpty()) return

        // Extract individual line boxes (preserving spatial accuracy even if blocks grouped multi-column lines)
        val lineBoxes = blocks.flatMap { blk ->
            if (blk.lines.isNotEmpty()) {
                blk.lines.mapNotNull { ln ->
                    val b = ln.boundingBox ?: blk.boundingBox ?: return@mapNotNull null
                    val txt = ln.text.trim()
                    if (txt.isEmpty()) return@mapNotNull null
                    TextLineBox(txt, b.left, b.top, b.right, b.bottom, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, ln.confidence)
                }
            } else {
                emptyList()
            }
        }
        if (lineBoxes.isEmpty()) return

        val hasVisibleBorders = ruledGrid?.hasVisibleBorders ?: hasVisibleGridLines(pageBitmap, tableBox.rect)
        val alignedGrid = if (ruledGrid != null) {
            DocxLayoutGeometry.assignLinesToRuledGrid(lineBoxes, ruledGrid)
        } else {
            DocxLayoutGeometry.alignLinesToColumnGrid(lineBoxes, pageWidth, hasVisibleBorders)
        }

        val numRows = alignedGrid.rows.size
        val numCols = alignedGrid.columns.size.coerceAtLeast(1)
        if (numRows == 0) return

        val table = document.createTable(numRows, numCols)
        applyTableBorders(table, alignedGrid.hasVisibleBorders)

        val colWidthsTwips = DocxLayoutGeometry.computeProportionalColumnWidths(alignedGrid.columns, usableWidthTwips)
        OoxmlStyleHelper.applyFixedTableColumnWidths(table, colWidthsTwips, usableWidthTwips)

        for (rIndex in 0 until numRows) {
            val row = table.getRow(rIndex) ?: table.createRow()
            val rowCells = alignedGrid.rows[rIndex]
            for (cIndex in 0 until numCols) {
                val cell = row.getCell(cIndex) ?: row.addNewTableCell()
                val cellLines = rowCells.getOrNull(cIndex).orEmpty()
                val p = cell.paragraphs.firstOrNull() ?: cell.addParagraph()
                p.spacingBefore = 30
                p.spacingAfter = 30

                if (cellLines.isNotEmpty()) {
                    val joined = cellLines.joinToString(" ") { it.text }
                    val meanConf = cellLines.map { it.confidence }.average().toFloat()
                    val text = blockOcrEngine?.refineIndicText(joined) ?: IndicOrthographicCorrector.correctText(joined, meanConf)
                    val r = p.createRun()
                    r.setText(text)
                    val isHeaderRow = rIndex == 0 && numRows >= 2
                    val cellPt = cellLines.first().fontSizePt.coerceIn(9, 12).toDouble()
                    OoxmlStyleHelper.applyRunTypography(
                        run = r,
                        text = text,
                        fontSizePt = cellPt,
                        isBold = isHeaderRow || cellLines.any { it.isHeading },
                        overrideLangCode = langOverride
                    )
                }
            }
        }
    } // End reconstructTableGrid

    /**
     * Apply borders to native Word table: SINGLE borders if physically present in document,
     * or NONE (borderless layout table) if no physical grid lines exist in the original image.
     */
    private fun applyTableBorders(table: XWPFTable, hasVisibleBorders: Boolean) { // Set borders or borderless alignment grid
        try {
            if (!hasVisibleBorders) {
                table.removeBorders()
            }
            val borderType = if (hasVisibleBorders) XWPFTable.XWPFBorderType.SINGLE else XWPFTable.XWPFBorderType.NONE
            val borderSize = if (hasVisibleBorders) 4 else 0
            val borderColor = if (hasVisibleBorders) BORDER_COLOR_TABLE else "auto"
            table.setTopBorder(borderType, borderSize, 0, borderColor)
            table.setBottomBorder(borderType, borderSize, 0, borderColor)
            table.setLeftBorder(borderType, borderSize, 0, borderColor)
            table.setRightBorder(borderType, borderSize, 0, borderColor)
            table.setInsideHBorder(borderType, borderSize, 0, borderColor)
            table.setInsideVBorder(borderType, borderSize, 0, borderColor)
        } catch (_: Exception) {
        }
    } // End applyTableBorders

    /**
     * Render a styled heading paragraph with real OOXML complex-script Devanagari typography.
     */
    private fun renderHeading( // Build bold styled heading with prominent typography
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        box: LayoutBoundingBox,
        blocks: List<OcrBlockData>,
        usableWidthTwips: Int = 10466,
        pageWidth: Int = 1,
        langOverride: String? = null
    ) {
        val p = document.createParagraph()
        p.spacingBefore = 180
        p.spacingAfter = 80
        p.alignment = if (box.category == LayoutCategory.TITLE) ParagraphAlignment.CENTER else ParagraphAlignment.LEFT

        if (box.category != LayoutCategory.TITLE && pageWidth > 0) {
            val leftRatio = (box.left.toFloat() / pageWidth).coerceIn(0f, 0.85f)
            if (leftRatio > 0.04f) {
                val indentTwips = ((leftRatio - 0.04f) * usableWidthTwips).toInt()
                p.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt())
            }
        }

        val combinedText = if (blockOcrEngine != null) {
            blockOcrEngine.transcribeBlock(pageBitmap, box, blocks)
        } else {
            blocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() }
        }
        val normalized = IndicOrthographicCorrector.correctText(combinedText)
        val r = p.createRun()
        r.setText(normalized)

        val (pt, colorHex) = when (box.category) {
            LayoutCategory.TITLE -> Pair(18.0, ACCENT_COLOR_TITLE)
            LayoutCategory.SECTION_HEADING -> Pair(14.0, ACCENT_COLOR_HEADING)
            else -> Pair(12.0, ACCENT_COLOR_HEADING)
        }
        OoxmlStyleHelper.applyRunTypography(
            run = r,
            text = normalized,
            fontSizePt = pt,
            isBold = true,
            colorHex = colorHex,
            overrideLangCode = langOverride
        )
    } // End renderHeading

    /**
     * Render running page header or footer text with proper OOXML complex-script typography.
     */
    private fun renderHeaderOrFooter( // Build small subtle header or footer paragraph
        document: XWPFDocument,
        blocks: List<OcrBlockData>,
        isHeader: Boolean,
        langOverride: String? = null
    ) {
        val p = document.createParagraph()
        p.spacingBefore = if (isHeader) 40 else 160
        p.spacingAfter = if (isHeader) 160 else 40
        p.alignment = if (isHeader) ParagraphAlignment.RIGHT else ParagraphAlignment.CENTER

        val text = blocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() }
        val normalized = IndicOrthographicCorrector.correctText(text)
        val r = p.createRun()
        r.setText(normalized)
        OoxmlStyleHelper.applyRunTypography(
            run = r,
            text = normalized,
            fontSizePt = 9.0,
            isBold = false,
            colorHex = "757575",
            overrideLangCode = langOverride
        )
    } // End renderHeaderOrFooter

    /**
     * Render a standard OcrBlockData into a Word paragraph preserving lines, indentation, alignment,
     * and genuine OOXML complex-script Devanagari typography.
     */
    private fun renderBlockParagraph( // Populate Word paragraph from OcrBlockData
        paragraph: XWPFParagraph,
        block: OcrBlockData,
        usableWidthTwips: Int = 10466,
        pageWidth: Int = 1,
        langOverride: String? = null
    ) {
        paragraph.spacingBefore = 80
        paragraph.spacingAfter = 40
        paragraph.alignment = mapAlignment(block.alignment)

        val blockLeftPx = block.boundingBox?.left ?: (block.relativeLeftPercent * pageWidth).toInt()
        val leftRatio = (blockLeftPx.toFloat() / pageWidth.coerceAtLeast(1)).coerceIn(0f, 0.85f)
        if (leftRatio > 0.04f && block.alignment != TextAlignmentType.CENTER && block.alignment != TextAlignmentType.RIGHT) {
            val indentTwips = ((leftRatio - 0.04f) * usableWidthTwips).toInt()
            paragraph.indentationLeft = indentTwips.coerceIn(0, (usableWidthTwips * 0.70f).toInt())
        }

        for ((lIndex, line) in block.lines.withIndex()) {
            val r = paragraph.createRun()
            val normalized = IndicOrthographicCorrector.correctText(line.text.trim(), line.confidence)
            r.setText(normalized)
            OoxmlStyleHelper.applyRunTypography(
                run = r,
                text = normalized,
                fontSizePt = block.fontSizePt.coerceIn(8, 24).toDouble(),
                isBold = block.isHeading || line.isTitleOrHeading,
                colorHex = if (block.isHeading) ACCENT_COLOR_TITLE else null,
                overrideLangCode = langOverride
            )
            if (lIndex < block.lines.size - 1) {
                r.addBreak()
            }
        }
    } // End renderBlockParagraph

    /**
     * Fallback to rendering plain text chunks into paragraphs.
     */
    private fun renderRawTextFallback(document: XWPFDocument, text: String, langOverride: String? = null) {
        val paragraphs = text.split("\n\n").filter { it.isNotBlank() }
        for (para in paragraphs) {
            val p = document.createParagraph()
            p.spacingAfter = 80
            val r = p.createRun()
            val normalized = IndicOrthographicCorrector.correctText(para.trim())
            r.setText(normalized)
            OoxmlStyleHelper.applyRunTypography(
                run = r,
                text = normalized,
                fontSizePt = 11.0,
                isBold = false,
                overrideLangCode = langOverride
            )
        }
    } // End renderRawTextFallback

    /**
     * Compress bitmap to JPEG byte array using 256 KB pre-sized buffer.
     */
    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray {
        val stream = ByteArrayOutputStream(INITIAL_JPEG_BUFFER)
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
        return stream.toByteArray()
    } // End compressBitmapToJpeg

    /**
     * Map TextAlignmentType to POI ParagraphAlignment.
     */
    private fun mapAlignment(alignment: TextAlignmentType): ParagraphAlignment {
        return when (alignment) {
            TextAlignmentType.CENTER -> ParagraphAlignment.CENTER
            TextAlignmentType.RIGHT -> ParagraphAlignment.RIGHT
            TextAlignmentType.JUSTIFY -> ParagraphAlignment.BOTH
            TextAlignmentType.LEFT -> ParagraphAlignment.LEFT
        }
    } // End mapAlignment
} // End PdfLayoutReconstructor class
