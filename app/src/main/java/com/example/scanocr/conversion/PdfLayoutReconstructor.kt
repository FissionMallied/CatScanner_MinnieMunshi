package com.example.scanocr.conversion // Conversion package for spatially accurate DOCX reconstruction

import android.content.Context // Android Context for optional downstream extensions
import android.graphics.Bitmap // Android Bitmap for page raster & cropped figure extraction
import android.graphics.BitmapFactory // On-demand disk-backed page bitmap decoding for 100+ page streaming PDFs
import android.graphics.Rect // Pixel bounding rectangle
import com.example.scanocr.PdfGenerationService // DocumentFormat enum (A4, USLEGAL)
import com.example.scanocr.TypographyEstimator // PrintableFrame calibration
import com.example.scanocr.data.OcrBlockData // Spatial OCR paragraph block model
import com.example.scanocr.data.ScannedPageData // Scanned page carrier
import com.example.scanocr.data.TextAlignmentType // Horizontal alignment enum
import com.example.scanocr.ocr.BoxBounds // Pure-JVM bounding box
import org.apache.poi.wp.usermodel.HeaderFooterType // Native Word header/footer type
import org.apache.poi.xwpf.usermodel.BreakType // Word page/line break enum
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // Word paragraph alignment enum
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI WordprocessingML document builder
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph handle
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc // OOXML tab stop alignment enum
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STVerticalJc // OOXML cell vertical alignment
import java.io.BufferedOutputStream // 64 KB buffered file output stream
import java.io.File // Target .docx file handle
import java.io.FileOutputStream // Disk file stream
import kotlin.math.abs // Alignment/indent/section-break tolerance math
import kotlin.math.max // Coordinate clamping
import kotlin.math.min // Coordinate clamping
import kotlin.math.roundToInt // Twips rounding

/**
 * Modular, format-accurate Microsoft Word (`.docx`) reconstructor powered by:
 * - Single-pass typed [PageLayoutModel] IR (reusing `page.precomputedLayout` from Phase 3
 *   **DocLayout-YOLO ONNX** or OpenCV 4-signal segmentation with zero duplicate layout passes).
 * - Per-page mixed Portrait/Landscape & A4/Legal OOXML `<w:sectPr>` section breaks.
 * - Authentic typography, calibrated line spacing, native OOXML hanging indents, right-aligned tab
 *   stops, inline bold lead-in labels (`विषय:`, `Subject:`, `आदेश:`, `Note:`), and zero redundant
 *   `IndicOrthographicCorrector` passes on already-polished ML Kit/translated lines.
 * - Delegated high-fidelity table rendering ([DocxTableWriter]) and lossless PNG figure/map +
 *   side-by-side Stamp/Seal + Text layout tables ([DocxFigureWriter]).
 */
class PdfLayoutReconstructor( // Orchestrates format-accurate DOCX reconstruction
    @Suppress("unused")
    private val context: Context? = null,
    private val layoutEngine: IndicDocLayoutEngine? = null
) { // Open PdfLayoutReconstructor

    companion object {
        private const val IO_BUFFER_SIZE = 131_072 // 128 KB buffered write for faster multi-page DOCX flushing
    }

    private data class PageSectionGeometry( // Per-page Word dimensions & calibrated margins in twips
        val pageWidthTwips: Int,
        val pageHeightTwips: Int,
        val marginTopTwips: Int,
        val marginBottomTwips: Int,
        val marginLeftTwips: Int,
        val marginRightTwips: Int,
        val usableWidthTwips: Int,
        val isLandscape: Boolean
    ) {
        fun differsFrom(other: PageSectionGeometry): Boolean {
            return isLandscape != other.isLandscape ||
                abs(pageWidthTwips - other.pageWidthTwips) > 200 ||
                abs(pageHeightTwips - other.pageHeightTwips) > 200
        }
    }

    /**
     * Reconstructs an entire multi-page [pages] list into a single editable, format-accurate Word
     * `.docx` file at [targetFile], automatically emitting native OOXML section breaks whenever
     * adjacent pages switch orientation (Portrait <-> Landscape) or paper size (A4 <-> Legal).
     */
    fun reconstructToDocx( // Build format-accurate Word .docx atomically from OCR blocks & layout IR
        pages: List<ScannedPageData>,
        targetFile: File,
        format: PdfGenerationService.DocumentFormat = PdfGenerationService.DocumentFormat.A4,
        embedFullPageImage: Boolean = false
    ): Boolean {
        targetFile.parentFile?.mkdirs()
        val tempFile = PdfGenerationService.atomicTempFileFor(targetFile)
        return try {
            XWPFDocument().use { document ->
                if (pages.isEmpty()) {
                    val fallbackGeom = computeDefaultGeometry(format)
                    OoxmlStyleHelper.applyDynamicPageGeometry(
                        document, fallbackGeom.pageWidthTwips, fallbackGeom.pageHeightTwips,
                        fallbackGeom.marginTopTwips, fallbackGeom.marginBottomTwips,
                        fallbackGeom.marginLeftTwips, fallbackGeom.marginRightTwips,
                        fallbackGeom.isLandscape
                    )
                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { document.write(it) }
                } else {
                    val pageGeoms = calibratePerPageGeometries(pages, format)
                    val nativeHeaderFooter = if (pages.size >= 2) {
                        installNativeRepeatingHeaderFooter(document, pages)
                    } else {
                        Pair<String?, String?>(null, null)
                    }

                    var prevPageTrailingTableCols: Int? = null
                    for ((pageIndex, page) in pages.withIndex()) {
                        if (Thread.currentThread().isInterrupted) {
                            throw kotlinx.coroutines.CancellationException("DOCX reconstruction cancelled")
                        }
                        val currGeom = pageGeoms[pageIndex]
                        prevPageTrailingTableCols = reconstructSinglePage(
                            document = document,
                            page = page,
                            pageIndex = pageIndex,
                            pageGeom = currGeom,
                            embedFullPageImage = embedFullPageImage,
                            nativeHeaderText = nativeHeaderFooter.first,
                            nativeFooterText = nativeHeaderFooter.second,
                            prevPageTrailingTableCols = prevPageTrailingTableCols
                        )

                        if (pageIndex < pages.lastIndex) {
                            val nextGeom = pageGeoms[pageIndex + 1]
                            if (currGeom.differsFrom(nextGeom)) {
                                // OOXML rule: paragraph-level <w:sectPr> closes the PRECEDING section (currGeom)
                                // and begins the next section on a new page!
                                OoxmlStyleHelper.applyParagraphSectionBreak(
                                    document = document,
                                    widthTwips = currGeom.pageWidthTwips,
                                    heightTwips = currGeom.pageHeightTwips,
                                    marginTopTwips = currGeom.marginTopTwips,
                                    marginBottomTwips = currGeom.marginBottomTwips,
                                    marginLeftTwips = currGeom.marginLeftTwips,
                                    marginRightTwips = currGeom.marginRightTwips,
                                    isLandscape = currGeom.isLandscape
                                )
                            } else {
                                insertPageBreak(document)
                            }
                        }
                    }

                    // Body-level <w:sectPr> configures the final section (or whole doc if uniform)
                    val lastGeom = pageGeoms.last()
                    OoxmlStyleHelper.applyDynamicPageGeometry(
                        document = document,
                        widthTwips = lastGeom.pageWidthTwips,
                        heightTwips = lastGeom.pageHeightTwips,
                        marginTopTwips = lastGeom.marginTopTwips,
                        marginBottomTwips = lastGeom.marginBottomTwips,
                        marginLeftTwips = lastGeom.marginLeftTwips,
                        marginRightTwips = lastGeom.marginRightTwips,
                        isLandscape = lastGeom.isLandscape
                    )

                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_SIZE).use { bos ->
                        document.write(bos)
                    }
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            targetFile.exists() && targetFile.length() > 0L
        } catch (e: Throwable) {
            try { if (tempFile.exists()) tempFile.delete() } catch (_: Throwable) {}
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.printStackTrace()
            false
        }
    } // Close reconstructToDocx

    fun hasVisibleGridLines(bitmap: Bitmap?, rect: Rect): Boolean { // Delegate for compatibility
        return DocxTableWriter.hasVisibleGridLines(bitmap, rect)
    }

    private fun computeDefaultGeometry(format: PdfGenerationService.DocumentFormat): PageSectionGeometry {
        val (w, h) = when (format) {
            PdfGenerationService.DocumentFormat.A4 -> 11906 to 16838
            PdfGenerationService.DocumentFormat.USLEGAL -> 12240 to 20163
        }
        return PageSectionGeometry(w, h, 720, 720, 720, 720, w - 1440, false)
    }

    private fun calibratePerPageGeometries( // Calibrate each page's exact dimensions & shared median margins
        pages: List<ScannedPageData>,
        fallbackFormat: PdfGenerationService.DocumentFormat
    ): List<PageSectionGeometry> {
        val leftFracs = mutableListOf<Float>()
        val rightFracs = mutableListOf<Float>()
        val topFracs = mutableListOf<Float>()
        val botFracs = mutableListOf<Float>()

        for (p in pages) {
            val blks = p.ocrBlocks.orEmpty()
            if (blks.isEmpty()) continue
            val imgW = (p.bitmap?.width ?: p.precomputedLayout?.pageWidthPx ?: inferWidthFromBlocks(blks)).coerceAtLeast(1).toFloat()
            val imgH = (p.bitmap?.height ?: p.precomputedLayout?.pageHeightPx ?: inferHeightFromBlocks(blks)).coerceAtLeast(1).toFloat()
            val boxes = blks.flatMap { it.lines }.mapNotNull { it.boxBounds }
                .ifEmpty { blks.mapNotNull { it.boxBounds } }
            if (boxes.size < 3) continue
            val frame = TypographyEstimator.computePrintableFrame(boxes.map { it.left }, boxes.map { it.right }, imgW.toInt())
            leftFracs.add(frame.contentLeft / imgW)
            rightFracs.add((imgW - frame.contentRight) / imgW)
            topFracs.add(boxes.minOf { it.top }.toFloat() / imgH)
            botFracs.add((imgH - boxes.maxOf { it.bottom }) / imgH)
        }

        fun medianFrac(fracs: List<Float>): Float? {
            if (fracs.isEmpty()) return null
            val sorted = fracs.sorted()
            return sorted[sorted.size / 2]
        }

        val medLeft = medianFrac(leftFracs)
        val medRight = medianFrac(rightFracs)
        val medTop = medianFrac(topFracs)
        val medBot = medianFrac(botFracs)

        val (defaultW, defaultH) = when (fallbackFormat) {
            PdfGenerationService.DocumentFormat.A4 -> 11906 to 16838
            PdfGenerationService.DocumentFormat.USLEGAL -> 12240 to 20163
        }

        return pages.map { page ->
            val hasCustomPt = page.pageWidthPt in 280f..1400f && page.pageHeightPt in 280f..1800f
            val isUndersizedPhoneScan = hasCustomPt && min(page.pageWidthPt, page.pageHeightPt) < 480f
            val isNonDefaultPt = hasCustomPt && !isUndersizedPhoneScan &&
                (abs(page.pageWidthPt - 595f) > 5f || abs(page.pageHeightPt - 842f) > 5f)
            val pageBmp = page.bitmap
            val layoutW = pageBmp?.width ?: page.precomputedLayout?.pageWidthPx ?: 0
            val layoutH = pageBmp?.height ?: page.precomputedLayout?.pageHeightPx ?: 0
            val bitmapIsLandscape = layoutW > 0 && layoutH > 0 && layoutW > layoutH * 1.15f
            val (pageW, pageH) = when {
                isUndersizedPhoneScan -> {
                    // Phone-scanned PDFs often encode 4x6 in (288x432 pt) MediaBoxes; normalize proportionally
                    // up to standard A4 width so Word documents render at readable full-page width!
                    val isLand = page.pageWidthPt > page.pageHeightPt * 1.10f || bitmapIsLandscape
                    val shortPt = min(page.pageWidthPt, page.pageHeightPt).coerceAtLeast(1f)
                    val longPt = max(page.pageWidthPt, page.pageHeightPt).coerceAtLeast(shortPt)
                    val aspect = (longPt / shortPt).coerceIn(1.25f, 1.72f)
                    val normShortTwips = 11906 // Standard A4 short edge (595.3 pt)
                    val normLongTwips = (normShortTwips * aspect).roundToInt().coerceIn(14800, 20163)
                    if (isLand) normLongTwips to normShortTwips else normShortTwips to normLongTwips
                }
                isNonDefaultPt -> {
                    (page.pageWidthPt * 20f).roundToInt().coerceIn(5760, 28800) to
                        (page.pageHeightPt * 20f).roundToInt().coerceIn(5760, 28800)
                }
                bitmapIsLandscape -> defaultH to defaultW
                else -> defaultW to defaultH
            }

            val mLeft = medLeft?.let { (it * pageW).roundToInt().coerceIn(576, 1512) } ?: 720
            val mRight = medRight?.let { (it * pageW).roundToInt().coerceIn(576, 1512) } ?: 720
            val mTop = medTop?.let { (it * pageH).roundToInt().coerceIn(576, 1512) } ?: 720
            val mBottom = medBot?.let { (it * pageH).roundToInt().coerceIn(576, 1512) } ?: 720
            val usableW = (pageW - mLeft - mRight).coerceAtLeast(3600)

            PageSectionGeometry(
                pageWidthTwips = pageW,
                pageHeightTwips = pageH,
                marginTopTwips = mTop,
                marginBottomTwips = mBottom,
                marginLeftTwips = mLeft,
                marginRightTwips = mRight,
                usableWidthTwips = usableW,
                isLandscape = pageW > pageH
            )
        }
    } // Close calibratePerPageGeometries

    private fun installNativeRepeatingHeaderFooter( // Emit repeated multi-page headers/footers as native Word header/footer
        document: XWPFDocument,
        pages: List<ScannedPageData>
    ): Pair<String?, String?> {
        val topTexts = mutableListOf<String>()
        val botTexts = mutableListOf<String>()
        for (p in pages) {
            val blks = p.ocrBlocks.orEmpty()
            val imgH = (p.bitmap?.height ?: p.precomputedLayout?.pageHeightPx ?: inferHeightFromBlocks(blks)).coerceAtLeast(1)
            val topThresh = (imgH * 0.08f).toInt()
            val botThresh = (imgH * 0.92f).toInt()
            val headerTxt = blks.filter { (it.boxBounds?.bottom ?: imgH) <= topThresh }
                .joinToString(" ") { b -> b.lines.joinToString(" ") { it.text.trim() } }.trim()
            if (headerTxt.isNotBlank()) topTexts.add(headerTxt)
            val footerTxt = blks.filter { (it.boxBounds?.top ?: 0) >= botThresh }
                .joinToString(" ") { b -> b.lines.joinToString(" ") { it.text.trim() } }.trim()
            if (footerTxt.isNotBlank()) botTexts.add(footerTxt)
        }

        val repeatingHeader = topTexts.groupingBy { it }.eachCount().entries.firstOrNull { it.value >= 2 }?.key
        val repeatingFooter = botTexts.groupingBy { it }.eachCount().entries.firstOrNull { it.value >= 2 }?.key
        val langOverride = mapDetectedLanguageToCode(pages.firstOrNull()?.detectedLanguage)

        if (repeatingHeader != null) {
            try {
                val hdr = document.createHeader(HeaderFooterType.DEFAULT)
                val p = hdr.paragraphs.firstOrNull() ?: hdr.createParagraph()
                p.alignment = ParagraphAlignment.RIGHT
                val r = p.createRun()
                val norm = IndicOrthographicCorrector.correctText(repeatingHeader)
                r.setText(norm)
                OoxmlStyleHelper.applyRunTypography(r, norm, 9.0, isBold = false, colorHex = "666666", overrideLangCode = langOverride)
            } catch (_: Exception) {
            }
        }
        if (repeatingFooter != null) {
            try {
                val ftr = document.createFooter(HeaderFooterType.DEFAULT)
                val p = ftr.paragraphs.firstOrNull() ?: ftr.createParagraph()
                p.alignment = ParagraphAlignment.CENTER
                val r = p.createRun()
                val norm = IndicOrthographicCorrector.correctText(repeatingFooter)
                r.setText(norm)
                OoxmlStyleHelper.applyRunTypography(r, norm, 9.0, isBold = false, colorHex = "666666", overrideLangCode = langOverride)
            } catch (_: Exception) {
            }
        }
        return Pair(repeatingHeader, repeatingFooter)
    } // Close installNativeRepeatingHeaderFooter

    private fun insertPageBreak(document: XWPFDocument) {
        val breakParagraph = document.createParagraph()
        OoxmlStyleHelper.applyParagraphSpacing(breakParagraph, 0, 0, 240)
        breakParagraph.createRun().addBreak(BreakType.PAGE)
    }

    private fun reconstructSinglePage( // Process a single page into calibrated native Word elements (returns trailing table col count)
        document: XWPFDocument,
        page: ScannedPageData,
        pageIndex: Int,
        pageGeom: PageSectionGeometry,
        embedFullPageImage: Boolean,
        nativeHeaderText: String?,
        nativeFooterText: String?,
        prevPageTrailingTableCols: Int? = null
    ): Int? {
        val ocrBlocks = page.ocrBlocks
        val hasText = !ocrBlocks.isNullOrEmpty() || !page.ocrText.isNullOrBlank()
        val langOverride = mapDetectedLanguageToCode(page.detectedLanguage)

        // Upgrade #8: Disk-backed streaming support! When page.bitmap was freed for RAM safety (>12 page PDF),
        // decode page.imagePath ONLY if this page actually embeds figures or full-page scan, and recycle immediately!
        val needsDiskDecode = page.bitmap == null && !page.imagePath.isNullOrBlank() && (
            embedFullPageImage ||
                !hasText ||
                (page.precomputedLayout == null) ||
                (page.precomputedLayout?.figureBoxes?.isNotEmpty() == true)
            )
        val tempDiskBitmap = if (needsDiskDecode) {
            try { BitmapFactory.decodeFile(page.imagePath) } catch (_: Throwable) { null }
        } else {
            null
        }
        val bitmap = page.bitmap ?: tempDiskBitmap

        try {
            val imgW = (bitmap?.width ?: page.precomputedLayout?.pageWidthPx ?: inferWidthFromBlocks(page.ocrBlocks)).coerceAtLeast(1)
            val imgH = (bitmap?.height ?: page.precomputedLayout?.pageHeightPx ?: inferHeightFromBlocks(page.ocrBlocks)).coerceAtLeast(1)
            val usableWidthTwips = pageGeom.usableWidthTwips

            if (bitmap != null && (embedFullPageImage || !hasText)) {
                DocxFigureWriter.embedPageImage(document, bitmap, pageIndex, usableWidthTwips, hasTextBelow = hasText)
            }
            if (!hasText) return null

            val pageFrame = computePageTextFrame(ocrBlocks.orEmpty(), imgW, pageGeom.pageWidthTwips)

            // Reuse single-pass precomputed layout IR whenever available (eliminates duplicate OpenCV/ONNX work!)
            val layoutModel = page.precomputedLayout ?: PageLayoutModel.analyzePage(
                bitmap = bitmap,
                ocrBlocks = ocrBlocks.orEmpty(),
                pageWidthPx = imgW,
                pageHeightPx = imgH,
                nativeFigureRects = page.embeddedFigureRects.orEmpty(),
                layoutEngine = layoutEngine
            )

            return if (layoutModel.layoutBoxes.isNotEmpty() && !ocrBlocks.isNullOrEmpty()) {
                renderLayoutBoxes(
                    document = document,
                    pageBitmap = bitmap,
                    page = page,
                    pageIndex = pageIndex,
                    layoutBoxes = layoutModel.layoutBoxes,
                    ruledGrids = layoutModel.ruledGrids,
                    ocrBlocks = ocrBlocks,
                    pageWidth = imgW,
                    usableWidthTwips = usableWidthTwips,
                    pageFrame = pageFrame,
                    langOverride = langOverride,
                    nativeHeaderText = nativeHeaderText,
                    nativeFooterText = nativeFooterText,
                    prevPageTrailingTableCols = prevPageTrailingTableCols
                )
            } else if (!ocrBlocks.isNullOrEmpty()) {
                for (block in ocrBlocks) {
                    renderBlockParagraph(document.createParagraph(), block, usableWidthTwips, imgW, pageFrame, langOverride)
                }
                null
            } else {
                val rawOcr = page.ocrText
                if (!rawOcr.isNullOrBlank()) {
                    renderRawTextFallback(document, rawOcr, langOverride)
                }
                null
            }
        } finally {
            if (tempDiskBitmap != null && !tempDiskBitmap.isRecycled) {
                tempDiskBitmap.recycle()
            }
        }
    } // Close reconstructSinglePage

    private fun computePageTextFrame(
        blocks: List<OcrBlockData>,
        imgW: Int,
        pageWidthTwips: Int
    ): PageTextFrame {
        val lineBoxes = blocks.flatMap { blk ->
            blk.lines.mapNotNull { ln ->
                val b = ln.boxBounds ?: return@mapNotNull null
                TextLineBox(ln.text, b.left, b.top, b.right, b.bottom, blk.isHeading, blk.fontSizePt, ln.confidence, ln.isOrthographicallyPolished)
            }
        }
        val frame = TypographyEstimator.computePrintableFrame(
            lineBoxes.map { it.left },
            lineBoxes.map { it.right },
            imgW
        )
        val visualRows = DocxLayoutGeometry.groupLinesIntoVisualRows(lineBoxes)
        val lineSpacing = DocxLayoutGeometry.computeLineSpacing240ths(visualRows)
        val ptPerPx = (pageWidthTwips / 20f) / imgW.coerceAtLeast(1).toFloat()
        return PageTextFrame(
            contentLeftPx = frame.contentLeft,
            contentRightPx = frame.contentRight,
            frameWidthPx = frame.frameWidth,
            frameCenterPx = frame.frameCenter,
            ptPerPx = ptPerPx,
            defaultLineSpacing240ths = lineSpacing
        )
    } // Close computePageTextFrame

    private fun renderLayoutBoxes( // Dispatch layout boxes into tables, figures, side-by-side stamps & calibrated prose
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        page: ScannedPageData,
        pageIndex: Int,
        layoutBoxes: List<LayoutBoundingBox>,
        ruledGrids: List<RuledTableGrid>,
        ocrBlocks: List<OcrBlockData>,
        pageWidth: Int,
        usableWidthTwips: Int,
        pageFrame: PageTextFrame,
        langOverride: String?,
        nativeHeaderText: String?,
        nativeFooterText: String?,
        prevPageTrailingTableCols: Int? = null
    ): Int? {
        val consumedBlocks = mutableSetOf<OcrBlockData>()
        val consumedBoxIndices = mutableSetOf<Int>()
        val pageHeight = pageBitmap?.height
            ?: page.precomputedLayout?.pageHeightPx?.takeIf { it > 0 }
            ?: (pageWidth * 1.414f).toInt()
        var figureCounter = 0
        var seenBodyContentBeforeTable = false
        var trailingTableCols: Int? = null

        // Single canonical figure-interior suppression using PageLayoutModel.isBoundsEnclosedIn (>= 0.55),
        // skipping blocks that sit inside any confirmed RuledTableGrid!
        val figureRegions = layoutBoxes.filter { PageLayoutModel.isVisualFigureCategory(it.category) }
        val ruledBounds = ruledGrids.map { BoxBounds(it.left, it.top, it.right, it.bottom) }
        for (fig in figureRegions) {
            val figBounds = fig.toBoxBounds()
            for (blk in ocrBlocks) {
                val bBounds = blk.boxBounds ?: continue
                val blkText = blk.lines.joinToString(" ") { it.text }.trim()
                if (DocxLayoutGeometry.isMapOrFigureCaptionLine(blkText)) continue
                if (ruledBounds.any { g -> PageLayoutModel.intersectionOverMinArea(bBounds, g) >= 0.35f }) continue
                if (PageLayoutModel.isBoundsEnclosedIn(bBounds, figBounds)) {
                    consumedBlocks.add(blk)
                }
            }
        }

        var idx = 0
        while (idx < layoutBoxes.size) {
            if (idx in consumedBoxIndices) {
                idx++
                continue
            }
            val box = layoutBoxes[idx]

            // 1. Check for small Figure/Stamp/Seal paired side-by-side with adjacent narrow text (either order!)
            val sideBySidePair = findSideBySideFigurePair(
                layoutBoxes = layoutBoxes,
                startIdx = idx,
                consumedBoxIndices = consumedBoxIndices,
                pageWidth = pageWidth,
                pageFrame = pageFrame
            )
            if (sideBySidePair != null) {
                val (figIdx, textBoxIndices) = sideBySidePair
                val figBox = layoutBoxes[figIdx]
                val adjBlocks = textBoxIndices.flatMap { tIdx ->
                    val tBox = layoutBoxes[tIdx]
                    findEnclosedBlocks(tBox, ocrBlocks, consumedBlocks).also { consumedBlocks.addAll(it) }
                }
                if (adjBlocks.isNotEmpty()) {
                    consumedBoxIndices.add(figIdx)
                    consumedBoxIndices.addAll(textBoxIndices)
                    val legend = page.figureTranslatedLegends?.get(figureCounter)
                    DocxFigureWriter.renderSideBySideFigureAndText(
                        document = document,
                        pageBitmap = pageBitmap,
                        figureBox = figBox,
                        adjacentBlocks = adjBlocks,
                        pageIndex = pageIndex,
                        figureIndex = figureCounter++,
                        usableWidthTwips = usableWidthTwips,
                        pageFrame = pageFrame,
                        translatedLegend = legend,
                        langOverride = langOverride
                    )
                    idx++
                    continue
                }
            }

            // 2. Check for genuine side-by-side 2-column text band
            if (box.columnIndex == 0 && !box.category.isHeaderFooterClass &&
                !box.category.isTableClass && !PageLayoutModel.isVisualFigureCategory(box.category)
            ) {
                val twoColEnd = detectTwoColumnBandEndIndex(layoutBoxes, idx, consumedBoxIndices, pageWidth, pageHeight)
                if (twoColEnd > idx) {
                    val band = (idx..twoColEnd).filter { it !in consumedBoxIndices }.map { layoutBoxes[it] }
                    val leftBoxes = band.filter { it.columnIndex == 0 }
                    val rightBoxes = band.filter { it.columnIndex == 1 }
                    renderTwoColumnBand(
                        document = document,
                        leftBoxes = leftBoxes,
                        rightBoxes = rightBoxes,
                        ocrBlocks = ocrBlocks,
                        consumedBlocks = consumedBlocks,
                        usableWidthTwips = usableWidthTwips,
                        pageFrame = pageFrame,
                        langOverride = langOverride
                    )
                    idx = twoColEnd + 1
                    continue
                }
            }

            // 3. Standalone Figure / Map / Chart / Stamp / Seal
            if (PageLayoutModel.isVisualFigureCategory(box.category)) {
                val nextIsCaption = (idx + 1 < layoutBoxes.size) && layoutBoxes[idx + 1].category == LayoutCategory.CAPTION
                val legend = page.figureTranslatedLegends?.get(figureCounter)
                DocxFigureWriter.embedCroppedFigure(
                    document = document,
                    pageBitmap = pageBitmap,
                    box = box,
                    pageIndex = pageIndex,
                    figureIndex = figureCounter++,
                    usableWidthTwips = usableWidthTwips,
                    pageFrame = pageFrame,
                    keepWithNextCaption = nextIsCaption,
                    translatedLegend = legend,
                    langOverride = langOverride
                )
                idx++
                continue
            }

            val enclosedBlocks = findEnclosedBlocks(box, ocrBlocks, consumedBlocks)
            if (enclosedBlocks.isEmpty()) {
                idx++
                continue
            }
            consumedBlocks.addAll(enclosedBlocks)

            when (box.category) {
                LayoutCategory.TABLE -> {
                    val bBounds = box.toBoxBounds()
                    val matchingGrid = ruledGrids.firstOrNull { g ->
                        PageLayoutModel.intersectionOverMinArea(bBounds, BoxBounds(g.left, g.top, g.right, g.bottom)) >= 0.35f
                    }
                    val renderedCols = DocxTableWriter.reconstructTableGrid(
                        document = document,
                        pageBitmap = pageBitmap,
                        tableBox = box,
                        ruledGrid = matchingGrid,
                        blocks = enclosedBlocks,
                        usableWidthTwips = usableWidthTwips,
                        pageWidth = pageWidth,
                        langOverride = langOverride,
                        prevPageTrailingTableCols = if (!seenBodyContentBeforeTable) prevPageTrailingTableCols else null
                    )
                    if (renderedCols > 0) {
                        trailingTableCols = renderedCols
                        seenBodyContentBeforeTable = true
                    } else {
                        // Degenerate 1-column multi-line border frame -> emit clean narrative paragraphs
                        renderFluidParagraph(document, enclosedBlocks, usableWidthTwips, pageWidth, pageFrame, langOverride)
                        seenBodyContentBeforeTable = true
                        trailingTableCols = null
                    }
                }
                LayoutCategory.TITLE, LayoutCategory.SECTION_HEADING, LayoutCategory.SUB_HEADING -> {
                    renderHeading(document, box, enclosedBlocks, usableWidthTwips, pageFrame, langOverride)
                    seenBodyContentBeforeTable = true
                    trailingTableCols = null
                }
                LayoutCategory.CAPTION -> {
                    renderCaptionParagraph(document, enclosedBlocks, langOverride)
                    seenBodyContentBeforeTable = true
                    trailingTableCols = null
                }
                LayoutCategory.HEADER -> {
                    val txt = enclosedBlocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() }.trim()
                    if (nativeHeaderText == null || txt != nativeHeaderText) {
                        renderHeaderOrFooter(document, enclosedBlocks, isHeader = true, langOverride = langOverride)
                    }
                }
                LayoutCategory.FOOTER, LayoutCategory.PAGE_NUMBER -> {
                    val txt = enclosedBlocks.flatMap { it.lines }.joinToString(" ") { it.text.trim() }.trim()
                    if (nativeFooterText == null || txt != nativeFooterText) {
                        renderHeaderOrFooter(document, enclosedBlocks, isHeader = false, langOverride = langOverride)
                    }
                }
                else -> {
                    renderFluidParagraph(document, enclosedBlocks, usableWidthTwips, pageWidth, pageFrame, langOverride)
                    seenBodyContentBeforeTable = true
                    trailingTableCols = null
                }
            }
            idx++
        }

        // Render any remaining non-figure orphan blocks not enclosed in a layout box
        for (orphan in ocrBlocks) {
            if (orphan !in consumedBlocks) {
                renderBlockParagraph(document.createParagraph(), orphan, usableWidthTwips, pageWidth, pageFrame, langOverride)
                trailingTableCols = null
            }
        }
        return trailingTableCols
    } // Close renderLayoutBoxes

    private fun findEnclosedBlocks( // Pure-Kotlin box containment check (JVM test safe!)
        box: LayoutBoundingBox,
        ocrBlocks: List<OcrBlockData>,
        consumedBlocks: Set<OcrBlockData>
    ): List<OcrBlockData> {
        val boxBounds = box.toBoxBounds()
        return ocrBlocks.filter { block ->
            if (block in consumedBlocks) return@filter false
            val b = block.boxBounds ?: return@filter false
            val cx = (b.left + b.right) / 2
            val cy = (b.top + b.bottom) / 2
            box.contains(cx, cy) || PageLayoutModel.intersectionOverMinArea(b, boxBounds) >= 0.45f
        }
    }

    /**
     * Detects a small Figure/Stamp/Seal (`width <= 36%` of frame width) sitting horizontally beside
     * 1..4 narrow text boxes that vertically overlap `>= 35%` and occupy the opposite horizontal side.
     * Supports BOTH left-figure + right-text and left-text + right-figure orderings!
     */
    private fun findSideBySideFigurePair(
        layoutBoxes: List<LayoutBoundingBox>,
        startIdx: Int,
        consumedBoxIndices: Set<Int>,
        pageWidth: Int,
        pageFrame: PageTextFrame
    ): Pair<Int, List<Int>>? {
        val safeW = max(1, pageWidth)
        val refWidth = max(pageFrame.frameWidthPx, safeW * 0.80f)
        val maxFigW = (refWidth * 0.36f).toInt()
        val maxTextW = (refWidth * 0.72f).toInt()
        val horizTol = (safeW * 0.04f).toInt()
        val lookaheadLimit = min(layoutBoxes.size, startIdx + 6)
        val first = layoutBoxes[startIdx]

        fun isEligibleSideText(b: LayoutBoundingBox): Boolean {
            return !PageLayoutModel.isVisualFigureCategory(b.category) &&
                !b.category.isTableClass &&
                !b.category.isHeaderFooterClass &&
                b.category != LayoutCategory.CAPTION &&
                b.width <= maxTextW
        }

        fun sitsHorizontallyOpposite(fig: LayoutBoundingBox, txt: LayoutBoundingBox): Boolean {
            val vOverlap = DocxLayoutGeometry.verticalOverlapRatio(fig.top, fig.bottom, txt.top, txt.bottom)
            if (vOverlap < 0.35f) return false
            return (fig.right <= txt.left + horizTol) || (txt.right <= fig.left + horizTol)
        }

        // Case A: Small figure appears first at startIdx
        if (PageLayoutModel.isVisualFigureCategory(first.category) && first.width <= maxFigW) {
            val adjText = mutableListOf<Int>()
            for (j in (startIdx + 1) until lookaheadLimit) {
                if (j in consumedBoxIndices) continue
                val cand = layoutBoxes[j]
                if (isEligibleSideText(cand) && sitsHorizontallyOpposite(first, cand)) {
                    adjText.add(j)
                }
            }
            if (adjText.isNotEmpty()) return Pair(startIdx, adjText)
        }

        // Case B: Narrow text appears first at startIdx, small figure follows within the same vertical band
        if (isEligibleSideText(first)) {
            var figIdx = -1
            for (j in (startIdx + 1) until lookaheadLimit) {
                if (j in consumedBoxIndices) continue
                val cand = layoutBoxes[j]
                if (PageLayoutModel.isVisualFigureCategory(cand.category) &&
                    cand.width <= maxFigW &&
                    sitsHorizontallyOpposite(cand, first)
                ) {
                    figIdx = j
                    break
                }
            }
            if (figIdx >= 0) {
                val figBox = layoutBoxes[figIdx]
                val adjText = mutableListOf(startIdx)
                for (j in (startIdx + 1) until lookaheadLimit) {
                    if (j == figIdx || j in consumedBoxIndices) continue
                    val cand = layoutBoxes[j]
                    if (isEligibleSideText(cand) && sitsHorizontallyOpposite(figBox, cand)) {
                        adjText.add(j)
                    }
                }
                return Pair(figIdx, adjText)
            }
        }
        return null
    } // Close findSideBySideFigurePair

    private fun detectTwoColumnBandEndIndex(
        boxes: List<LayoutBoundingBox>,
        startIdx: Int,
        consumedBoxIndices: Set<Int>,
        pageWidth: Int,
        pageHeight: Int
    ): Int {
        val safeW = max(1, pageWidth)
        val maxColGapY = max(160, (pageHeight * 0.085f).toInt())
        var i = startIdx
        val leftRun = mutableListOf<LayoutBoundingBox>()
        while (i < boxes.size) {
            if (i in consumedBoxIndices) {
                i++
                continue
            }
            val b = boxes[i]
            val prevBottom = leftRun.lastOrNull()?.bottom
            val verticalGapTooLarge = prevBottom != null && (b.top - prevBottom) > maxColGapY
            if (!verticalGapTooLarge && b.columnIndex == 0 && b.width < safeW * 0.52f && !b.category.isHeaderFooterClass &&
                !b.category.isTableClass && !PageLayoutModel.isVisualFigureCategory(b.category)
            ) {
                leftRun.add(b)
                i++
            } else {
                break
            }
        }
        if (leftRun.isEmpty() || i >= boxes.size || boxes[i].columnIndex != 1) return -1

        val rightRun = mutableListOf<LayoutBoundingBox>()
        while (i < boxes.size) {
            if (i in consumedBoxIndices) {
                i++
                continue
            }
            val b = boxes[i]
            val prevBottom = rightRun.lastOrNull()?.bottom
            val verticalGapTooLarge = prevBottom != null && (b.top - prevBottom) > maxColGapY
            if (!verticalGapTooLarge && b.columnIndex == 1 && b.width < safeW * 0.52f && !b.category.isHeaderFooterClass &&
                !b.category.isTableClass && !PageLayoutModel.isVisualFigureCategory(b.category)
            ) {
                rightRun.add(b)
                i++
            } else {
                break
            }
        }
        if (rightRun.isEmpty()) return -1

        val overlap = DocxLayoutGeometry.verticalOverlapRatio(
            leftRun.minOf { it.top }, leftRun.maxOf { it.bottom },
            rightRun.minOf { it.top }, rightRun.maxOf { it.bottom }
        )
        return if (overlap >= 0.30f) i - 1 else -1
    } // Close detectTwoColumnBandEndIndex

    private fun renderTwoColumnBand(
        document: XWPFDocument,
        leftBoxes: List<LayoutBoundingBox>,
        rightBoxes: List<LayoutBoundingBox>,
        ocrBlocks: List<OcrBlockData>,
        consumedBlocks: MutableSet<OcrBlockData>,
        usableWidthTwips: Int,
        pageFrame: PageTextFrame,
        langOverride: String?
    ) {
        val leftBlocks = leftBoxes.flatMap { box -> findEnclosedBlocks(box, ocrBlocks, consumedBlocks).also { consumedBlocks.addAll(it) } }
        val rightBlocks = rightBoxes.flatMap { box -> findEnclosedBlocks(box, ocrBlocks, consumedBlocks).also { consumedBlocks.addAll(it) } }
        if (leftBlocks.isEmpty() && rightBlocks.isEmpty()) return

        val table = document.createTable(1, 2)
        DocxTableWriter.applyTableBorders(table, hasVisibleBorders = false)
        OoxmlStyleHelper.applyTableCellMargins(table, topTwips = 20, bottomTwips = 20, leftTwips = 80, rightTwips = 140)
        val halfW = usableWidthTwips / 2
        OoxmlStyleHelper.applyFixedTableColumnWidths(table, intArrayOf(halfW, usableWidthTwips - halfW), usableWidthTwips)
        val row = table.getRow(0)
        OoxmlStyleHelper.applyTableRowProperties(row, cantSplit = false, repeatHeader = false)

        fun populateColumnCell(cell: org.apache.poi.xwpf.usermodel.XWPFTableCell, blocks: List<OcrBlockData>) {
            OoxmlStyleHelper.applyCellProperties(cell, verticalAlign = STVerticalJc.TOP)
            var emittedPara = false
            for (blk in blocks) {
                val colLineBoxes = blk.lines.mapNotNull { ln ->
                    val lb = ln.boxBounds ?: return@mapNotNull null
                    if (ln.text.isBlank()) null else TextLineBox(ln.text.trim(), lb.left, lb.top, lb.right, lb.bottom, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, ln.confidence, ln.isOrthographicallyPolished)
                }
                val vRows = if (colLineBoxes.isNotEmpty()) {
                    DocxLayoutGeometry.groupLinesIntoVisualRows(colLineBoxes)
                } else {
                    emptyList()
                }
                if (vRows.isEmpty()) {
                    val p = if (!emittedPara) (cell.paragraphs.firstOrNull() ?: cell.addParagraph()) else cell.addParagraph()
                    emittedPara = true
                    p.alignment = mapAlignment(blk.alignment)
                    OoxmlStyleHelper.applyParagraphSpacing(p, beforeTwips = 40, afterTwips = 30, lineSpacing240ths = pageFrame.defaultLineSpacing240ths)
                    val joined = blk.lines.joinToString(" ") { it.text.trim() }.trim()
                    val alreadyPolished = blk.lines.isNotEmpty() && blk.lines.all { it.isOrthographicallyPolished }
                    val norm = polishIfNeeded(joined, alreadyPolished, blk.lines.map { it.confidence }.average().toFloat())
                    emitFormattedRuns(p, norm, blk.fontSizePt.coerceIn(8, 22).toDouble(), blk.isHeading || blk.isBoldDetected, blk.inkColorHex, langOverride, allowLeadInBold = true)
                    continue
                }

                // Preserve distinct lines for address / key-value metadata inside two-column bands instead of flattening to spaces
                val blockW = (colLineBoxes.maxOf { it.right } - colLineBoxes.minOf { it.left }).coerceAtLeast(1)
                val segs = mutableListOf<List<TextLineBox>>()
                val curSeg = mutableListOf<TextLineBox>()
                var prevRowTop = Int.MIN_VALUE
                var prevRowBottom = Int.MIN_VALUE
                var prevRowW = 0
                for (rowLines in vRows) {
                    val rowText = rowLines.joinToString(" ") { it.text }.trim()
                    if (rowText.isEmpty()) continue
                    val rTop = rowLines.minOf { it.top }
                    val rBot = rowLines.maxOf { it.bottom }
                    val rW = rowLines.maxOf { it.right } - rowLines.minOf { it.left }
                    val prevH = if (prevRowTop != Int.MIN_VALUE) max(1, prevRowBottom - prevRowTop) else max(1, rBot - rTop)
                    val startsNewPara = curSeg.isEmpty() ||
                        (rTop - prevRowBottom) > prevH * 1.25f ||
                        prevRowW < blockW * 0.78f ||
                        rowText.contains(':') ||
                        DocxLayoutGeometry.detectListOrClausePrefix(rowText) != null
                    if (startsNewPara && curSeg.isNotEmpty()) {
                        segs.add(curSeg.toList())
                        curSeg.clear()
                    }
                    curSeg.addAll(rowLines)
                    prevRowTop = rTop
                    prevRowBottom = rBot
                    prevRowW = rW
                }
                if (curSeg.isNotEmpty()) segs.add(curSeg.toList())

                for ((sIdx, seg) in segs.withIndex()) {
                    val p = if (!emittedPara) (cell.paragraphs.firstOrNull() ?: cell.addParagraph()) else cell.addParagraph()
                    emittedPara = true
                    p.alignment = mapAlignment(blk.alignment)
                    OoxmlStyleHelper.applyParagraphSpacing(
                        p,
                        beforeTwips = if (sIdx == 0) 40 else 15,
                        afterTwips = 25,
                        lineSpacing240ths = pageFrame.defaultLineSpacing240ths
                    )
                    val joined = seg.joinToString(" ") { it.text }.trim()
                    val alreadyPolished = seg.all { it.isOrthographicallyPolished }
                    val norm = polishIfNeeded(joined, alreadyPolished, seg.map { it.confidence }.average().toFloat())
                    emitFormattedRuns(
                        paragraph = p,
                        text = norm,
                        fontSizePt = blk.fontSizePt.coerceIn(8, 22).toDouble(),
                        isBold = blk.isHeading || blk.isBoldDetected,
                        colorHex = blk.inkColorHex,
                        langOverride = langOverride,
                        allowLeadInBold = true
                    )
                }
            }
        }

        populateColumnCell(row.getCell(0), leftBlocks)
        populateColumnCell(row.getCell(1), rightBlocks)
    } // Close renderTwoColumnBand

    private fun renderFluidParagraph( // Calibrated spacing, indents, hanging clauses, right tab stops & inline bold lead-ins
        document: XWPFDocument,
        blocks: List<OcrBlockData>,
        usableWidthTwips: Int,
        pageWidth: Int,
        pageFrame: PageTextFrame,
        langOverride: String?
    ) {
        val rawLines = blocks.flatMap { blk -> blk.lines.map { ln -> Pair(blk, ln) } }
        if (rawLines.isEmpty()) return

        val lineBoxes = rawLines.mapNotNull { (blk, ln) ->
            val b = ln.boxBounds ?: return@mapNotNull null
            if (ln.text.isBlank()) return@mapNotNull null
            TextLineBox(
                text = ln.text.trim(),
                left = b.left,
                top = b.top,
                right = b.right,
                bottom = b.bottom,
                isHeading = ln.isTitleOrHeading || blk.isHeading || blk.isBoldDetected,
                fontSizePt = blk.fontSizePt,
                confidence = ln.confidence,
                isOrthographicallyPolished = ln.isOrthographicallyPolished
            )
        }

        val firstBlock = blocks.firstOrNull()
        val blockColor = firstBlock?.inkColorHex

        if (lineBoxes.isNotEmpty()) {
            val visualRows = DocxLayoutGeometry.groupLinesIntoVisualRows(lineBoxes)
            val paraLineSpacing = DocxLayoutGeometry.computeLineSpacing240ths(visualRows)
            var currentParagraph: XWPFParagraph? = null
            var prevRowBottom = Int.MIN_VALUE
            var prevRowLeft = Int.MIN_VALUE
            var prevRowHeight = 24
            var currentParaBaseLeft = Int.MIN_VALUE
            val detectedAlignment = firstBlock?.alignment ?: TextAlignmentType.LEFT

            for ((rowIdx, rowLines) in visualRows.withIndex()) {
                val splitRow = DocxLayoutGeometry.detectSplitTabRow(rowLines, pageWidth, usableWidthTwips)
                if (splitRow != null) {
                    currentParagraph = null
                    val tabPara = document.createParagraph()
                    val deltaTwips = if (prevRowBottom != Int.MIN_VALUE) {
                        ((rowLines.minOf { it.top } - prevRowBottom) * pageFrame.ptPerPx * 20f).roundToInt().coerceIn(40, 420)
                    } else 60
                    OoxmlStyleHelper.applyParagraphSpacing(tabPara, beforeTwips = deltaTwips, afterTwips = 40, lineSpacing240ths = paraLineSpacing)
                    tabPara.alignment = ParagraphAlignment.LEFT
                    OoxmlStyleHelper.applyTabStop(tabPara, splitRow.tabPosTwips, STTabJc.RIGHT)

                    val leftRaw = splitRow.leftLines.joinToString(" ") { it.text }
                    val rightRaw = splitRow.rightLines.joinToString(" ") { it.text }
                    val leftNorm = polishIfNeeded(leftRaw, splitRow.leftLines.all { it.isOrthographicallyPolished })
                    val rightNorm = polishIfNeeded(rightRaw, splitRow.rightLines.all { it.isOrthographicallyPolished })
                    val rowPt = splitRow.leftLines.firstOrNull()?.fontSizePt?.toDouble() ?: 11.0

                    val leftRun = emitFormattedRuns(tabPara, leftNorm, rowPt, splitRow.leftLines.any { it.isHeading }, blockColor, langOverride, allowLeadInBold = true)
                    leftRun.addTab()
                    emitFormattedRuns(tabPara, rightNorm, rowPt, splitRow.rightLines.any { it.isHeading }, blockColor, langOverride, allowLeadInBold = true)

                    prevRowBottom = rowLines.maxOf { it.bottom }
                    prevRowLeft = rowLines.minOf { it.left }
                    prevRowHeight = max(1, prevRowBottom - rowLines.minOf { it.top })
                    continue
                }

                val mergedText = rowLines.joinToString(" ") { it.text }.trim()
                if (mergedText.isEmpty()) continue
                val rowTop = rowLines.minOf { it.top }
                val rowBottom = rowLines.maxOf { it.bottom }
                val rowLeft = rowLines.minOf { it.left }
                val rowHeight = max(1, rowBottom - rowTop)

                val listMatch = DocxLayoutGeometry.detectListOrClausePrefix(mergedText)
                val nextRow = visualRows.getOrNull(rowIdx + 1)
                val nextRowLeft = nextRow?.minOf { it.left } ?: rowLeft

                val isContinuationAfterFirstLineIndent = currentParagraph != null &&
                    prevRowBottom != Int.MIN_VALUE &&
                    (rowTop - prevRowBottom) <= prevRowHeight * 1.45f &&
                    (prevRowLeft - rowLeft) in (pageFrame.frameWidthPx * 0.02f).toInt()..(pageFrame.frameWidthPx * 0.12f).toInt() &&
                    listMatch == null

                val isNewParagraph = if (currentParagraph == null || prevRowBottom == Int.MIN_VALUE) {
                    true
                } else if (listMatch != null) {
                    true
                } else if (isContinuationAfterFirstLineIndent) {
                    val baseIndentTwips = computeRelativeIndentTwips(rowLeft, pageFrame, usableWidthTwips)
                    val firstDeltaTwips = (((prevRowLeft - rowLeft).toFloat() / pageFrame.frameWidthPx.coerceAtLeast(1f)) * usableWidthTwips)
                        .roundToInt().coerceIn(180, 1080)
                    if (detectedAlignment != TextAlignmentType.CENTER && detectedAlignment != TextAlignmentType.RIGHT) {
                        currentParagraph.indentationLeft = baseIndentTwips
                        currentParagraph.indentationFirstLine = firstDeltaTwips
                    }
                    currentParaBaseLeft = rowLeft
                    false
                } else {
                    val deltaY = rowTop - prevRowBottom
                    val refLeft = if (currentParaBaseLeft != Int.MIN_VALUE) currentParaBaseLeft else prevRowLeft
                    deltaY > prevRowHeight * 1.40f || abs(rowLeft - refLeft) > max(28, (pageFrame.frameWidthPx * 0.045f).toInt())
                }

                if (isNewParagraph || currentParagraph == null) {
                    currentParagraph = document.createParagraph()
                    val beforeTwips = if (prevRowBottom == Int.MIN_VALUE) 80 else {
                        ((rowTop - prevRowBottom) * pageFrame.ptPerPx * 20f).roundToInt().coerceIn(40, 480)
                    }
                    OoxmlStyleHelper.applyParagraphSpacing(currentParagraph, beforeTwips = beforeTwips, afterTwips = 40, lineSpacing240ths = paraLineSpacing)

                    // Upgrade #7: Apply gentle Indian legal semantic alignment/keepNext fallback on unmistakable court/signature lines
                    val legalHint = DocxLayoutGeometry.classifyIndianLegalSemanticStyle(mergedText, isAlreadyHeading = false)
                    val effAlignment = legalHint?.alignment ?: detectedAlignment
                    currentParagraph.alignment = mapAlignment(effAlignment)
                    if (legalHint?.keepWithNext == true) {
                        OoxmlStyleHelper.applyKeepWithNext(currentParagraph)
                    }

                    val relIndentTwips = computeRelativeIndentTwips(rowLeft, pageFrame, usableWidthTwips)
                    if (listMatch != null && effAlignment != TextAlignmentType.CENTER && effAlignment != TextAlignmentType.RIGHT) {
                        val hangTwips = ((listMatch.marker.length + 2) * 95).coerceIn(280, 680)
                        val bodyLeftTwips = (relIndentTwips + hangTwips).coerceAtMost((usableWidthTwips * 0.72f).toInt())
                        currentParagraph.indentationLeft = bodyLeftTwips
                        currentParagraph.indentationHanging = hangTwips
                        OoxmlStyleHelper.applyTabStop(currentParagraph, bodyLeftTwips, STTabJc.LEFT)
                        currentParaBaseLeft = if (nextRow != null && nextRowLeft > rowLeft) nextRowLeft else rowLeft
                    } else if (effAlignment != TextAlignmentType.CENTER && effAlignment != TextAlignmentType.RIGHT) {
                        currentParagraph.indentationLeft = relIndentTwips
                        currentParaBaseLeft = rowLeft
                    }
                }

                val alreadyPolished = rowLines.all { it.isOrthographicallyPolished }
                val meanConf = rowLines.map { it.confidence }.average().toFloat()
                val normalized = polishIfNeeded(mergedText, alreadyPolished, meanConf)
                val rowLegalHint = if (isNewParagraph) DocxLayoutGeometry.classifyIndianLegalSemanticStyle(normalized, isAlreadyHeading = false) else null
                val measuredPt = rowLines.first().fontSizePt
                val fontSizePt = if (measuredPt in 8..28) {
                    measuredPt // Always honor real calibrated pixel-measured font size!
                } else {
                    max(estimateLineFontSizePt(measuredPt, rowHeight, pageWidth), rowLegalHint?.minFontSizePt ?: 0)
                }
                val isBold = rowLines.any { it.isHeading } || fontSizePt >= 14 || (rowLegalHint?.isBold == true)

                if (isNewParagraph && listMatch != null) {
                    val normBody = polishIfNeeded(listMatch.body, alreadyPolished, meanConf)
                    val markerRun = currentParagraph.createRun()
                    markerRun.setText(listMatch.marker)
                    OoxmlStyleHelper.applyRunTypography(markerRun, listMatch.marker, fontSizePt.toDouble(), isBold, colorHex = blockColor, overrideLangCode = langOverride)
                    markerRun.addTab()
                    emitFormattedRuns(currentParagraph, normBody, fontSizePt.toDouble(), isBold, blockColor, langOverride, allowLeadInBold = true)
                } else {
                    val displayText = if (!isNewParagraph) " $normalized" else normalized
                    emitFormattedRuns(
                        paragraph = currentParagraph,
                        text = displayText,
                        fontSizePt = fontSizePt.toDouble(),
                        isBold = isBold,
                        colorHex = blockColor,
                        langOverride = langOverride,
                        allowLeadInBold = isNewParagraph
                    )
                }

                prevRowBottom = rowBottom
                prevRowLeft = rowLeft
                prevRowHeight = rowHeight
            }
            return
        }

        // Fallback when line bounding boxes are absent
        for ((block, line) in rawLines) {
            val p = document.createParagraph()
            OoxmlStyleHelper.applyParagraphSpacing(p, 40, 40, pageFrame.defaultLineSpacing240ths)
            p.alignment = mapAlignment(block.alignment)
            val normalized = polishIfNeeded(line.text.trim(), line.isOrthographicallyPolished, line.confidence)
            emitFormattedRuns(
                paragraph = p,
                text = normalized,
                fontSizePt = block.fontSizePt.coerceIn(9, 20).toDouble(),
                isBold = line.isTitleOrHeading || block.isHeading || block.isBoldDetected,
                colorHex = block.inkColorHex,
                langOverride = langOverride,
                allowLeadInBold = true
            )
        }
    } // Close renderFluidParagraph

    /**
     * Emits either a single styled run or a bold inline lead-in label run (`विषय:`, `Subject:`,
     * `आदेश:`, `Note:`) followed by a regular body run. Returns the final emitted `XWPFRun`.
     */
    private fun emitFormattedRuns( // Emit inline bold lead-in label + regular body runs
        paragraph: XWPFParagraph,
        text: String,
        fontSizePt: Double,
        isBold: Boolean,
        colorHex: String?,
        langOverride: String?,
        allowLeadInBold: Boolean
    ): org.apache.poi.xwpf.usermodel.XWPFRun {
        val split = if (allowLeadInBold && !isBold) DocxLayoutGeometry.splitLeadingLabelPrefix(text) else null
        if (split != null) {
            val lblRun = paragraph.createRun()
            lblRun.setText(split.label)
            OoxmlStyleHelper.applyRunTypography(lblRun, split.label, fontSizePt, isBold = true, colorHex = colorHex, overrideLangCode = langOverride)
            val bodyRun = paragraph.createRun()
            bodyRun.setText(split.body)
            OoxmlStyleHelper.applyRunTypography(bodyRun, split.body, fontSizePt, isBold = false, colorHex = colorHex, overrideLangCode = langOverride)
            return bodyRun
        }
        val run = paragraph.createRun()
        run.setText(text)
        OoxmlStyleHelper.applyRunTypography(run, text, fontSizePt, isBold = isBold, colorHex = colorHex, overrideLangCode = langOverride)
        return run
    } // Close emitFormattedRuns

    private fun renderHeading(
        document: XWPFDocument,
        box: LayoutBoundingBox,
        blocks: List<OcrBlockData>,
        usableWidthTwips: Int,
        pageFrame: PageTextFrame,
        langOverride: String?
    ) {
        val p = document.createParagraph()
        OoxmlStyleHelper.applyParagraphSpacing(p, beforeTwips = 160, afterTwips = 70, lineSpacing240ths = 264)
        OoxmlStyleHelper.applyKeepWithNext(p)

        val firstBlock = blocks.firstOrNull()
        val align = when {
            firstBlock != null -> mapAlignment(firstBlock.alignment)
            box.category == LayoutCategory.TITLE -> ParagraphAlignment.CENTER
            else -> ParagraphAlignment.LEFT
        }
        p.alignment = align
        if (align == ParagraphAlignment.LEFT) {
            p.indentationLeft = computeRelativeIndentTwips(box.left, pageFrame, usableWidthTwips)
        }

        val allLines = blocks.flatMap { it.lines }
        val combinedText = allLines.joinToString(" ") { it.text.trim() }
        val alreadyPolished = allLines.isNotEmpty() && allLines.all { it.isOrthographicallyPolished }
        val meanConf = allLines.map { it.confidence }.average().toFloat().takeIf { it.isFinite() } ?: 0.85f
        val normalized = polishIfNeeded(combinedText, alreadyPolished, meanConf)

        val r = p.createRun()
        r.setText(normalized)
        val measuredPt = firstBlock?.fontSizePt?.coerceIn(10, 26)?.toDouble() ?: when (box.category) {
            LayoutCategory.TITLE -> 16.0
            LayoutCategory.SECTION_HEADING -> 13.5
            else -> 12.0
        }
        OoxmlStyleHelper.applyRunTypography(
            run = r,
            text = normalized,
            fontSizePt = measuredPt,
            isBold = true,
            colorHex = firstBlock?.inkColorHex,
            overrideLangCode = langOverride
        )
    } // Close renderHeading

    private fun renderCaptionParagraph(
        document: XWPFDocument,
        blocks: List<OcrBlockData>,
        langOverride: String?
    ) {
        val p = document.createParagraph()
        p.alignment = ParagraphAlignment.CENTER
        OoxmlStyleHelper.applyParagraphSpacing(p, beforeTwips = 30, afterTwips = 120, lineSpacing240ths = 240)
        val allLines = blocks.flatMap { it.lines }
        val raw = allLines.joinToString(" ") { it.text.trim() }.trim()
        val norm = polishIfNeeded(raw, allLines.isNotEmpty() && allLines.all { it.isOrthographicallyPolished })
        val r = p.createRun()
        r.setText(norm)
        OoxmlStyleHelper.applyRunTypography(
            run = r,
            text = norm,
            fontSizePt = 10.0,
            isBold = true,
            colorHex = blocks.firstOrNull()?.inkColorHex,
            overrideLangCode = langOverride,
            isItalic = true
        )
    } // Close renderCaptionParagraph

    private fun renderHeaderOrFooter(
        document: XWPFDocument,
        blocks: List<OcrBlockData>,
        isHeader: Boolean,
        langOverride: String?
    ) {
        val p = document.createParagraph()
        OoxmlStyleHelper.applyParagraphSpacing(p, beforeTwips = if (isHeader) 20 else 140, afterTwips = if (isHeader) 120 else 20, lineSpacing240ths = 240)
        val firstBlock = blocks.firstOrNull()
        p.alignment = firstBlock?.let { mapAlignment(it.alignment) }
            ?: if (isHeader) ParagraphAlignment.RIGHT else ParagraphAlignment.CENTER

        val allLines = blocks.flatMap { it.lines }
        val text = allLines.joinToString(" ") { it.text.trim() }
        val normalized = polishIfNeeded(text, allLines.isNotEmpty() && allLines.all { it.isOrthographicallyPolished })
        val r = p.createRun()
        r.setText(normalized)
        OoxmlStyleHelper.applyRunTypography(
            run = r,
            text = normalized,
            fontSizePt = firstBlock?.fontSizePt?.coerceIn(8, 11)?.toDouble() ?: 9.5,
            isBold = firstBlock?.isBoldDetected == true,
            colorHex = firstBlock?.inkColorHex ?: "555555",
            overrideLangCode = langOverride
        )
    } // Close renderHeaderOrFooter

    private fun renderBlockParagraph(
        paragraph: XWPFParagraph,
        block: OcrBlockData,
        usableWidthTwips: Int,
        pageWidth: Int,
        pageFrame: PageTextFrame,
        langOverride: String?
    ) {
        OoxmlStyleHelper.applyParagraphSpacing(paragraph, beforeTwips = 70, afterTwips = 40, lineSpacing240ths = pageFrame.defaultLineSpacing240ths)
        paragraph.alignment = mapAlignment(block.alignment)

        val blockLeftPx = block.boxBounds?.left ?: (block.relativeLeftPercent * pageWidth).toInt()
        if (block.alignment != TextAlignmentType.CENTER && block.alignment != TextAlignmentType.RIGHT) {
            paragraph.indentationLeft = computeRelativeIndentTwips(blockLeftPx, pageFrame, usableWidthTwips)
        }

        for ((lIndex, line) in block.lines.withIndex()) {
            val normalized = polishIfNeeded(line.text.trim(), line.isOrthographicallyPolished, line.confidence)
            val isBold = block.isHeading || line.isTitleOrHeading || block.isBoldDetected
            val lastRun = emitFormattedRuns(
                paragraph = paragraph,
                text = normalized,
                fontSizePt = block.fontSizePt.coerceIn(8, 24).toDouble(),
                isBold = isBold,
                colorHex = block.inkColorHex,
                langOverride = langOverride,
                allowLeadInBold = lIndex == 0
            )
            if (lIndex < block.lines.size - 1) {
                lastRun.addBreak()
            }
        }
    } // Close renderBlockParagraph

    private fun renderRawTextFallback(document: XWPFDocument, rawText: String, langOverride: String? = null) {
        val normalized = IndicOrthographicCorrector.correctText(rawText)
        val paragraphs = normalized.split("\n\n").filter { it.isNotBlank() }
        for (paraText in paragraphs) {
            val p = document.createParagraph()
            OoxmlStyleHelper.applyParagraphSpacing(p, 80, 60, 264)
            val lines = paraText.split("\n")
            for ((idx, ln) in lines.withIndex()) {
                val trimmed = ln.trim()
                val lastRun = emitFormattedRuns(p, trimmed, 11.0, false, null, langOverride, allowLeadInBold = idx == 0)
                if (idx < lines.size - 1) lastRun.addBreak()
            }
        }
    }

    private fun polishIfNeeded(text: String, alreadyPolished: Boolean, confidence: Float = 0.85f): String {
        return if (alreadyPolished) text else IndicOrthographicCorrector.correctText(text, confidence)
    }

    private fun computeRelativeIndentTwips(rowLeftPx: Int, pageFrame: PageTextFrame, usableWidthTwips: Int): Int {
        val deltaPx = rowLeftPx - pageFrame.contentLeftPx
        if (deltaPx <= pageFrame.frameWidthPx * 0.025f) return 0
        val ratio = (deltaPx / pageFrame.frameWidthPx.coerceAtLeast(1f)).coerceIn(0f, 0.70f)
        return (ratio * usableWidthTwips).roundToInt().coerceIn(0, (usableWidthTwips * 0.70f).toInt())
    }

    private fun estimateLineFontSizePt(blockFontSize: Int, lineBoxHeight: Int, pageWidth: Int): Int {
        if (blockFontSize in 8..28) return blockFontSize
        return if (lineBoxHeight > 0 && pageWidth > 0) {
            val heightRatio = lineBoxHeight.toFloat() / (pageWidth * 1.414f)
            when {
                heightRatio > 0.035f -> 18
                heightRatio > 0.024f -> 14
                heightRatio > 0.018f -> 12
                heightRatio < 0.012f -> 9
                else -> 11
            }
        } else 11
    }

    private fun inferWidthFromBlocks(blocks: List<OcrBlockData>?): Int {
        val maxRight = blocks?.mapNotNull { it.boxBounds?.right }?.maxOrNull() ?: 0
        return if (maxRight > 100) maxRight + 40 else 1000
    }

    private fun inferHeightFromBlocks(blocks: List<OcrBlockData>?): Int {
        val maxBottom = blocks?.mapNotNull { it.boxBounds?.bottom }?.maxOrNull() ?: 0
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

    private fun mapAlignment(type: TextAlignmentType): ParagraphAlignment = when (type) {
        TextAlignmentType.CENTER -> ParagraphAlignment.CENTER
        TextAlignmentType.RIGHT -> ParagraphAlignment.RIGHT
        TextAlignmentType.JUSTIFY -> ParagraphAlignment.BOTH
        TextAlignmentType.LEFT -> ParagraphAlignment.LEFT
    }
} // Close PdfLayoutReconstructor
