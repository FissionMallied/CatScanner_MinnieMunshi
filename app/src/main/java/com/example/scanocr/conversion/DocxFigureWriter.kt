package com.example.scanocr.conversion // Conversion package for lossless figure, map & side-by-side stamp DOCX rendering

import android.graphics.Bitmap // Android Bitmap for page raster and cropped figures
import android.graphics.Color // Pixel luminance inspection for PNG vs JPEG selection
import com.example.scanocr.data.OcrBlockData // Text blocks adjacent to side-by-side stamps/seals
import com.example.scanocr.data.TextAlignmentType // Paragraph alignment enum
import org.apache.poi.util.Units // Apache POI EMU <-> Inches unit converter
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // Word paragraph alignment
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI document builder
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph handle
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STVerticalJc // Cell vertical alignment
import java.io.ByteArrayInputStream // In-memory stream for XWPFRun.addPicture
import java.io.ByteArrayOutputStream // In-memory PNG/JPEG buffer
import kotlin.math.abs // Center-offset alignment tolerance
import kotlin.math.max // Sampling stride math
import kotlin.math.roundToInt // Proportional cell width rounding

/**
 * Per-page calibrated content frame in pixels & pt-per-px ratio, shared across
 * `PdfLayoutReconstructor` and `DocxFigureWriter`.
 */
internal data class PageTextFrame( // Calibrated page-local printable frame
    val contentLeftPx: Float,
    val contentRightPx: Float,
    val frameWidthPx: Float,
    val frameCenterPx: Float,
    val ptPerPx: Float,
    val defaultLineSpacing240ths: Int
) // Close PageTextFrame

/**
 * Dedicated OOXML figure, map, stamp, seal & side-by-side stamp+text writer extracted from
 * `PdfLayoutReconstructor`:
 * - Embeds crisp line-art maps, diagrams, stamps & seals as **lossless PNG** (`PICTURE_TYPE_PNG`),
 *   and continuous-tone photographs as high-quality JPEG (`90`).
 * - Preserves exact horizontal alignment (`LEFT` / `CENTER` / `RIGHT`) relative to the printable frame.
 * - Glues captions and translated map-label legends via native OOXML `<w:keepNext/>`.
 * - Renders small stamps/seals/logos sitting beside narrow text blocks in clean **borderless
 *   2-cell Word layout tables**, preserving authentic side-by-side visual alignment!
 */
object DocxFigureWriter { // Stateless OOXML figure & side-by-side stamp+text writer

    private const val PHOTO_JPEG_QUALITY = 90

    fun embedPageImage( // Embed full-page scan image when explicitly requested or page is image-only
        document: XWPFDocument,
        bitmap: Bitmap,
        pageIndex: Int,
        usableWidthTwips: Int,
        hasTextBelow: Boolean
    ) {
        val imgBytes = compressBitmapToJpeg(bitmap)
        val p = document.createParagraph()
        p.alignment = ParagraphAlignment.CENTER
        val r = p.createRun()

        var widthInches = usableWidthTwips / 1440.0
        val aspectRatio = bitmap.height.toDouble() / bitmap.width.toDouble().coerceAtLeast(1.0)
        var heightInches = widthInches * aspectRatio
        val maxHeightInches = if (hasTextBelow) 4.5 else 9.0
        if (heightInches > maxHeightInches) {
            val scale = maxHeightInches / heightInches
            widthInches *= scale
            heightInches = maxHeightInches
        }

        ByteArrayInputStream(imgBytes).use { stream ->
            r.addPicture(
                stream,
                XWPFDocument.PICTURE_TYPE_JPEG,
                "page_${pageIndex + 1}.jpg",
                Units.toEMU(widthInches),
                Units.toEMU(heightInches)
            )
        }
    } // Close embedPageImage

    /**
     * Crops a detected map, diagram, stamp, seal, or photo from [pageBitmap] and embeds it inline
     * at its exact reading-order position with authentic alignment and `<w:keepNext/>` caption glue.
     */
    internal fun embedCroppedFigure( // Embed standalone cropped map/diagram/photo inline
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        box: LayoutBoundingBox,
        pageIndex: Int,
        figureIndex: Int,
        usableWidthTwips: Int,
        pageFrame: PageTextFrame,
        keepWithNextCaption: Boolean,
        translatedLegend: String? = null,
        langOverride: String? = null
    ) {
        if (pageBitmap == null || pageBitmap.isRecycled) return
        val crop = cropRegion(pageBitmap, box) ?: return
        try {
            val usePng = box.category == LayoutCategory.STAMP ||
                box.category == LayoutCategory.SEAL ||
                isLineArtGraphic(crop)
            val imgBytes = if (usePng) compressBitmapToPng(crop) else compressBitmapToJpeg(crop)
            val picType = if (usePng) XWPFDocument.PICTURE_TYPE_PNG else XWPFDocument.PICTURE_TYPE_JPEG
            val ext = if (usePng) "png" else "jpg"

            val p = document.createParagraph()
            p.alignment = inferFigureAlignment(box, pageFrame)
            OoxmlStyleHelper.applyParagraphSpacing(
                p,
                beforeTwips = 100,
                afterTwips = if (keepWithNextCaption || !translatedLegend.isNullOrBlank()) 40 else 100,
                lineSpacing240ths = 240
            )
            if (keepWithNextCaption || !translatedLegend.isNullOrBlank()) {
                OoxmlStyleHelper.applyKeepWithNext(p)
            }

            val widthFraction = (crop.width.toDouble() / pageFrame.frameWidthPx.toDouble().coerceAtLeast(1.0)).coerceIn(0.22, 0.94)
            var widthInches = (usableWidthTwips / 1440.0) * widthFraction
            val aspect = crop.height.toDouble() / crop.width.toDouble().coerceAtLeast(1.0)
            var heightInches = widthInches * aspect
            val maxFigureHeightIn = 5.4
            if (heightInches > maxFigureHeightIn) {
                val s = maxFigureHeightIn / heightInches
                widthInches *= s
                heightInches = maxFigureHeightIn
            }

            val run = p.createRun()
            ByteArrayInputStream(imgBytes).use { stream ->
                run.addPicture(
                    stream,
                    picType,
                    "page_${pageIndex + 1}_figure_${figureIndex + 1}.$ext",
                    Units.toEMU(widthInches),
                    Units.toEMU(heightInches)
                )
            }

            if (!translatedLegend.isNullOrBlank()) {
                emitTranslatedLegendParagraph(document.createParagraph(), translatedLegend, langOverride)
            }
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
    } // Close embedCroppedFigure

    /**
     * Renders a small Stamp, Seal, Logo, or Inset Figure (`width <= 36%` of frame width) alongside
     * vertically overlapping narrow text blocks using a clean **borderless 2-cell Word layout table**,
     * preserving authentic left-vs-right spatial placement (e.g., official stamp beside signature block
     * or ministry crest beside letterhead title).
     */
    internal fun renderSideBySideFigureAndText( // Emit borderless 2-cell Word table for Stamp/Seal + Text
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        figureBox: LayoutBoundingBox,
        adjacentBlocks: List<OcrBlockData>,
        pageIndex: Int,
        figureIndex: Int,
        usableWidthTwips: Int,
        pageFrame: PageTextFrame,
        translatedLegend: String? = null,
        langOverride: String? = null
    ) {
        val textCenterX = adjacentBlocks.mapNotNull { it.boxBounds?.centerX }.average().toFloat()
            .takeIf { it.isFinite() } ?: pageFrame.frameCenterPx
        val figureIsOnLeft = figureBox.centerX < textCenterX

        val figRatio = (figureBox.width.toFloat() / pageFrame.frameWidthPx.coerceAtLeast(1f)).coerceIn(0.22f, 0.38f)
        val maxFigTwips = (usableWidthTwips * 0.42f).roundToInt().coerceAtLeast(1000)
        val minFigTwips = minOf(1800, (usableWidthTwips * 0.24f).roundToInt().coerceAtLeast(900)).coerceAtMost(maxFigTwips)
        val figColTwips = (usableWidthTwips * figRatio).roundToInt().coerceIn(minFigTwips, maxFigTwips)
        val textColTwips = (usableWidthTwips - figColTwips).coerceAtLeast(1400)
        val colWidths = if (figureIsOnLeft) intArrayOf(figColTwips, textColTwips) else intArrayOf(textColTwips, figColTwips)

        val table = document.createTable(1, 2)
        DocxTableWriter.applyTableBorders(table, hasVisibleBorders = false)
        OoxmlStyleHelper.applyTableCellMargins(table, topTwips = 20, bottomTwips = 20, leftTwips = 60, rightTwips = 80)
        OoxmlStyleHelper.applyFixedTableColumnWidths(table, colWidths, usableWidthTwips)
        val row = table.getRow(0)
        OoxmlStyleHelper.applyTableRowProperties(row, cantSplit = true, repeatHeader = false)

        val figCell = if (figureIsOnLeft) row.getCell(0) else row.getCell(1)
        val textCell = if (figureIsOnLeft) row.getCell(1) else row.getCell(0)
        OoxmlStyleHelper.applyCellProperties(figCell, verticalAlign = STVerticalJc.CENTER, widthTwips = figColTwips)
        OoxmlStyleHelper.applyCellProperties(textCell, verticalAlign = STVerticalJc.CENTER, widthTwips = textColTwips)

        // Populate figure cell
        val crop = if (pageBitmap != null && !pageBitmap.isRecycled) cropRegion(pageBitmap, figureBox) else null
        if (crop != null) {
            try {
                val usePng = figureBox.category == LayoutCategory.STAMP ||
                    figureBox.category == LayoutCategory.SEAL ||
                    isLineArtGraphic(crop)
                val imgBytes = if (usePng) compressBitmapToPng(crop) else compressBitmapToJpeg(crop)
                val picType = if (usePng) XWPFDocument.PICTURE_TYPE_PNG else XWPFDocument.PICTURE_TYPE_JPEG
                val ext = if (usePng) "png" else "jpg"

                val figPara = figCell.paragraphs.firstOrNull() ?: figCell.addParagraph()
                figPara.alignment = ParagraphAlignment.CENTER
                OoxmlStyleHelper.applyParagraphSpacing(figPara, beforeTwips = 20, afterTwips = 20, lineSpacing240ths = 240)

                val maxCellWidthIn = ((figColTwips - 200).coerceAtLeast(1000)) / 1440.0
                var widthInches = maxCellWidthIn
                val aspect = crop.height.toDouble() / crop.width.toDouble().coerceAtLeast(1.0)
                var heightInches = widthInches * aspect
                val maxStampHeightIn = 2.6
                if (heightInches > maxStampHeightIn) {
                    val s = maxStampHeightIn / heightInches
                    widthInches *= s
                    heightInches = maxStampHeightIn
                }

                val run = figPara.createRun()
                ByteArrayInputStream(imgBytes).use { stream ->
                    run.addPicture(
                        stream,
                        picType,
                        "page_${pageIndex + 1}_side_figure_${figureIndex + 1}.$ext",
                        Units.toEMU(widthInches),
                        Units.toEMU(heightInches)
                    )
                }

                if (!translatedLegend.isNullOrBlank()) {
                    emitTranslatedLegendParagraph(figCell.addParagraph(), translatedLegend, langOverride)
                }
            } finally {
                if (!crop.isRecycled) crop.recycle()
            }
        }

        // Populate adjacent text cell preserving authentic alignment, bold & inline lead-in labels
        for ((bIdx, blk) in adjacentBlocks.withIndex()) {
            val p = if (bIdx == 0) (textCell.paragraphs.firstOrNull() ?: textCell.addParagraph()) else textCell.addParagraph()
            p.alignment = when (blk.alignment) {
                TextAlignmentType.CENTER -> ParagraphAlignment.CENTER
                TextAlignmentType.RIGHT -> ParagraphAlignment.RIGHT
                TextAlignmentType.JUSTIFY -> ParagraphAlignment.BOTH
                TextAlignmentType.LEFT -> ParagraphAlignment.LEFT
            }
            OoxmlStyleHelper.applyParagraphSpacing(
                p,
                beforeTwips = if (bIdx == 0) 20 else 60,
                afterTwips = 30,
                lineSpacing240ths = pageFrame.defaultLineSpacing240ths
            )
            val isBold = blk.isHeading || blk.isBoldDetected
            val fontSizePt = blk.fontSizePt.coerceIn(8, 22).toDouble()
            for ((lIdx, ln) in blk.lines.withIndex()) {
                val raw = ln.text.trim()
                if (raw.isEmpty()) continue
                val norm = if (ln.isOrthographicallyPolished) raw else IndicOrthographicCorrector.correctText(raw, ln.confidence)
                val splitLabel = if (!isBold && lIdx == 0) DocxLayoutGeometry.splitLeadingLabelPrefix(norm) else null
                if (splitLabel != null) {
                    val lblRun = p.createRun()
                    lblRun.setText(splitLabel.label)
                    OoxmlStyleHelper.applyRunTypography(lblRun, splitLabel.label, fontSizePt, isBold = true, colorHex = blk.inkColorHex, overrideLangCode = langOverride)
                    val bodyRun = p.createRun()
                    bodyRun.setText(splitLabel.body)
                    OoxmlStyleHelper.applyRunTypography(bodyRun, splitLabel.body, fontSizePt, isBold = false, colorHex = blk.inkColorHex, overrideLangCode = langOverride)
                    if (lIdx < blk.lines.size - 1) bodyRun.addBreak()
                } else {
                    val r = p.createRun()
                    r.setText(norm)
                    OoxmlStyleHelper.applyRunTypography(r, norm, fontSizePt, isBold = isBold || ln.isTitleOrHeading, colorHex = blk.inkColorHex, overrideLangCode = langOverride)
                    if (lIdx < blk.lines.size - 1) r.addBreak()
                }
            }
        }
    } // Close renderSideBySideFigureAndText

    private fun cropRegion(pageBitmap: Bitmap, box: LayoutBoundingBox): Bitmap? {
        val l = box.left.coerceIn(0, pageBitmap.width - 1)
        val t = box.top.coerceIn(0, pageBitmap.height - 1)
        val r = box.right.coerceIn(l + 1, pageBitmap.width)
        val b = box.bottom.coerceIn(t + 1, pageBitmap.height)
        val w = r - l
        val h = b - t
        if (w < 40 || h < 40) return null
        return try {
            Bitmap.createBitmap(pageBitmap, l, t, w, h)
        } catch (_: Exception) {
            null
        }
    }

    private fun emitTranslatedLegendParagraph(
        legPara: XWPFParagraph,
        translatedLegend: String,
        langOverride: String?
    ) {
        legPara.alignment = ParagraphAlignment.CENTER
        OoxmlStyleHelper.applyParagraphSpacing(legPara, beforeTwips = 20, afterTwips = 100, lineSpacing240ths = 240)
        val legRun = legPara.createRun()
        legRun.setText(translatedLegend)
        OoxmlStyleHelper.applyRunTypography(
            run = legRun,
            text = translatedLegend,
            fontSizePt = 9.0,
            isBold = false,
            colorHex = "444444",
            overrideLangCode = langOverride,
            isItalic = true
        )
    }

    internal fun inferFigureAlignment(box: LayoutBoundingBox, pageFrame: PageTextFrame): ParagraphAlignment {
        val frameW = pageFrame.frameWidthPx.coerceAtLeast(1f)
        if (box.width >= frameW * 0.65f) return ParagraphAlignment.CENTER
        val centerOffset = (box.centerX - pageFrame.frameCenterPx) / frameW
        return when {
            abs(centerOffset) <= 0.14f -> ParagraphAlignment.CENTER
            centerOffset > 0.14f -> ParagraphAlignment.RIGHT
            else -> ParagraphAlignment.LEFT
        }
    } // Close inferFigureAlignment

    /**
     * Heuristic distinguishing crisp line-art maps/diagrams/stamps (high near-white background share
     * -> lossless PNG) from continuous-tone photographs (JPEG 90).
     */
    fun isLineArtGraphic(bmp: Bitmap): Boolean {
        return try {
            val w = bmp.width
            val h = bmp.height
            if (w <= 0 || h <= 0) return true
            val stepX = max(1, w / 36)
            val stepY = max(1, h / 36)
            val rowBuf = IntArray(w)
            var total = 0
            var nearWhite = 0
            var y = 0
            while (y < h) {
                bmp.getPixels(rowBuf, 0, w, 0, y, w, 1)
                var x = 0
                while (x < w) {
                    val px = rowBuf[x]
                    val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                    total++
                    if (luma >= 218) nearWhite++
                    x += stepX
                }
                y += stepY
            }
            total > 0 && (nearWhite.toFloat() / total.toFloat()) >= 0.48f
        } catch (_: Throwable) {
            true
        }
    } // Close isLineArtGraphic

    private fun compressBitmapToJpeg(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream(65536)
        bitmap.compress(Bitmap.CompressFormat.JPEG, PHOTO_JPEG_QUALITY, baos)
        return baos.toByteArray()
    }

    private fun compressBitmapToPng(bitmap: Bitmap): ByteArray {
        val baos = ByteArrayOutputStream(65536)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
        return baos.toByteArray()
    }
} // Close DocxFigureWriter
