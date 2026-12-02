package com.example.scanocr.conversion // Conversion package for high-fidelity OOXML Word table reconstruction

import android.graphics.Bitmap // Optional page raster for border-line presence checks
import android.graphics.Rect // Pixel bounding rect for border inspection
import com.example.scanocr.data.OcrBlockData // Spatial OCR paragraph blocks
import org.apache.poi.xwpf.usermodel.ParagraphAlignment // Word paragraph alignment
import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI Word document handle
import org.apache.poi.xwpf.usermodel.XWPFTable // Apache POI Word table handle
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge // OOXML vertical cell merge enum
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STVerticalJc // OOXML cell vertical alignment
import kotlin.math.max // Coordinate clamping
import kotlin.math.min // Coordinate clamping

/**
 * Dedicated OOXML Word table writer extracted from `PdfLayoutReconstructor` for clean modularity:
 * - Fixed `w:tblGrid` proportional widths + `CTTblCellMar` padding (preventing Devanagari matra clipping)
 * - Row `cantSplit` + repeating header row (`w:tblHeader`) + subtle header shading
 * - True OOXML horizontal (`w:gridSpan`) & vertical (`w:vMerge`) merged cells
 * - Preserved multi-line cell line breaks (`addBreak()`)
 * - Per-cell smart alignment (header centered, numeric/currency right-aligned, prose left-aligned)
 * - Dynamic translated-text font-size fit preventing cramped cell overflow
 * - Skips redundant `IndicOrthographicCorrector` passes when lines are already `isOrthographicallyPolished`
 */
object DocxTableWriter { // Stateless OOXML table generator

    private const val BORDER_COLOR_TABLE = "666666"
    private const val HEADER_SHADING_HEX = "F4F6F8"

    /**
     * Applies crisp thin borders for ruled physical tables or completely strips all borders
     * for borderless layout tables (2-column bands & side-by-side figure+text containers).
     */
    fun applyTableBorders(table: XWPFTable, hasVisibleBorders: Boolean) { // Set or remove OOXML table borders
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
    } // Close applyTableBorders

    /**
     * Checks whether a table region has visible dark grid lines (OpenCV morphology primary,
     * fast pixel scanline fallback).
     */
    fun hasVisibleGridLines(bitmap: Bitmap?, rect: Rect): Boolean { // Detect physical dark table grid lines
        val rawW = rect.right - rect.left
        val rawH = rect.bottom - rect.top
        if (bitmap == null || rawW <= 20 || rawH <= 20) return false
        OpenCvTableAndFigureDetector.hasVisibleGridLinesOpenCv(bitmap, rect)?.let { return it }

        val clampedL = rect.left.coerceIn(0, bitmap.width - 1)
        val clampedT = rect.top.coerceIn(0, bitmap.height - 1)
        val clampedR = rect.right.coerceIn(clampedL + 1, bitmap.width)
        val clampedB = rect.bottom.coerceIn(clampedT + 1, bitmap.height)
        val regionW = clampedR - clampedL
        val regionH = clampedB - clampedT
        if (regionW < 30 || regionH < 30) return false

        val minHRun = (regionW * 0.35f).toInt()
        val minVRun = (regionH * 0.35f).toInt()
        var horizLineCount = 0
        var vertLineCount = 0
        val yStep = max(2, regionH / 60)
        val xStep = max(2, regionW / 60)

        val rowBuf = IntArray(regionW)
        var y = clampedT
        while (y < clampedB && horizLineCount < 3) {
            bitmap.getPixels(rowBuf, 0, regionW, clampedL, y, regionW, 1)
            var run = 0
            var maxRun = 0
            var xOff = 0
            while (xOff < regionW) {
                val px = rowBuf[xOff]
                val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                if (luma < 145) {
                    run += 2
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
                xOff += 2
            }
            if (maxRun >= minHRun) horizLineCount++
            y += yStep
        }

        val colBuf = IntArray(regionH)
        var x = clampedL
        while (x < clampedR && vertLineCount < 2) {
            bitmap.getPixels(colBuf, 0, 1, x, clampedT, 1, regionH)
            var run = 0
            var maxRun = 0
            var yOff = 0
            while (yOff < regionH) {
                val px = colBuf[yOff]
                val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                if (luma < 145) {
                    run += 2
                    if (run > maxRun) maxRun = run
                } else {
                    run = 0
                }
                yOff += 2
            }
            if (maxRun >= minVRun) vertLineCount++
            x += xStep
        }

        return (horizLineCount >= 2 && vertLineCount >= 1) || horizLineCount >= 3
    } // Close hasVisibleGridLines

    /**
     * Reconstructs a high-fidelity native Word table from enclosed OCR [blocks] and optional
     * OpenCV physical [ruledGrid] coordinates (supporting merged cells, proportional widths, and
     * multi-page continuation tables where Row 0 is data rather than a repeated header).
     * Returns the emitted column count (0 if nothing was written).
     */
    fun reconstructTableGrid( // Build rich native Word table with merges, padding & continuation support
        document: XWPFDocument,
        pageBitmap: Bitmap?,
        tableBox: LayoutBoundingBox,
        ruledGrid: RuledTableGrid?,
        blocks: List<OcrBlockData>,
        usableWidthTwips: Int,
        pageWidth: Int,
        langOverride: String?,
        prevPageTrailingTableCols: Int? = null
    ): Int {
        val lineBoxes = blocks.flatMap { blk ->
            val fromLines = blk.lines.flatMap { ln ->
                DocxLayoutGeometry.splitLineByRuledColumns(
                    line = ln,
                    isHeading = ln.isTitleOrHeading || blk.isHeading || blk.isBoldDetected,
                    fontSizePt = blk.fontSizePt,
                    grid = ruledGrid
                )
            }
            if (fromLines.isNotEmpty()) {
                fromLines
            } else {
                val b = blk.boxBounds
                val joined = blk.lines.joinToString(" ") { it.text.trim() }.trim()
                if (b != null && joined.isNotEmpty()) {
                    listOf(
                        TextLineBox(
                            text = joined,
                            left = b.left,
                            top = b.top,
                            right = b.right,
                            bottom = b.bottom,
                            isHeading = blk.isHeading || blk.isBoldDetected,
                            fontSizePt = blk.fontSizePt,
                            confidence = blk.lines.map { it.confidence }.average().toFloat().takeIf { it.isFinite() } ?: 0.85f,
                            isOrthographicallyPolished = blk.lines.isNotEmpty() && blk.lines.all { it.isOrthographicallyPolished }
                        )
                    )
                } else {
                    emptyList()
                }
            }
        }
        if (lineBoxes.isEmpty()) return 0

        val hasVisibleBorders = ruledGrid?.hasVisibleBorders ?: hasVisibleGridLines(pageBitmap, tableBox.rect)
        val alignedGrid = if (ruledGrid != null) {
            DocxLayoutGeometry.assignLinesToRuledGrid(lineBoxes, ruledGrid)
        } else {
            DocxLayoutGeometry.alignLinesToColumnGrid(lineBoxes, pageWidth, hasVisibleBorders)
        }

        val numRows = alignedGrid.rows.size
        val numCols = alignedGrid.columns.size.coerceAtLeast(1)
        if (numRows == 0) return 0
        // Degenerate 1-column multi-line box is a border frame around prose, not a tabular grid -> let caller emit clean paragraphs
        if (numCols <= 1 && lineBoxes.size >= 3) return 0

        // Upgrade #6: Detect multi-page continuation table so data Row 0 is NOT bold/shaded as a header!
        val firstRowTexts = alignedGrid.rows[0].map { cellLines -> cellLines.joinToString(" ") { it.text.trim() }.trim() }
        val isContinuation = DocxLayoutGeometry.isLikelyContinuationTableFirstRow(
            firstRowCellTexts = firstRowTexts,
            prevPageTrailingTableCols = prevPageTrailingTableCols,
            currentColCount = numCols
        )

        val table = document.createTable(numRows, numCols)
        applyTableBorders(table, alignedGrid.hasVisibleBorders)
        OoxmlStyleHelper.applyTableCellMargins(table, topTwips = 60, bottomTwips = 60, leftTwips = 100, rightTwips = 100)

        val colWidthsTwips = DocxLayoutGeometry.computeProportionalColumnWidths(alignedGrid.columns, usableWidthTwips)
        OoxmlStyleHelper.applyFixedTableColumnWidths(table, colWidthsTwips, usableWidthTwips)

        // Index merge metadata for O(1) cell lookup
        val mergeOriginByPos = HashMap<Pair<Int, Int>, CellMergeSpan>()
        val coveredByHMerge = HashSet<Pair<Int, Int>>()
        val coveredByVMerge = HashMap<Pair<Int, Int>, CellMergeSpan>()
        for (span in alignedGrid.cellMerges) {
            mergeOriginByPos[Pair(span.row, span.col)] = span
            for (dr in 0 until span.rowSpan) {
                for (dc in 0 until span.colSpan) {
                    if (dr == 0 && dc == 0) continue
                    val rr = span.row + dr
                    val cc = span.col + dc
                    if (dc > 0) {
                        coveredByHMerge.add(Pair(rr, cc))
                    } else {
                        coveredByVMerge[Pair(rr, cc)] = span
                    }
                }
            }
        }

        for (rIndex in 0 until numRows) {
            val row = table.getRow(rIndex) ?: table.createRow()
            val isHeaderRow = rIndex == 0 && numRows >= 2 && !isContinuation
            OoxmlStyleHelper.applyTableRowProperties(row, cantSplit = true, repeatHeader = isHeaderRow)
            val rowCells = alignedGrid.rows[rIndex]

            for (cIndex in 0 until numCols) {
                if (Pair(rIndex, cIndex) in coveredByHMerge) continue
                val cell = row.getCell(cIndex) ?: row.addNewTableCell()
                val originSpan = mergeOriginByPos[Pair(rIndex, cIndex)]
                val vContSpan = coveredByVMerge[Pair(rIndex, cIndex)]
                val colSpan = originSpan?.colSpan ?: vContSpan?.colSpan ?: 1
                val vMergeEnum = when {
                    originSpan != null && originSpan.rowSpan > 1 -> STMerge.RESTART
                    vContSpan != null -> STMerge.CONTINUE
                    else -> null
                }

                val spanWidthTwips = (cIndex until min(numCols, cIndex + colSpan)).sumOf { colWidthsTwips[it] }
                OoxmlStyleHelper.applyCellProperties(
                    cell = cell,
                    colSpan = colSpan,
                    vMerge = vMergeEnum,
                    verticalAlign = STVerticalJc.CENTER,
                    widthTwips = spanWidthTwips,
                    shadingFillHex = if (isHeaderRow && alignedGrid.hasVisibleBorders) HEADER_SHADING_HEX else null
                )

                val p0 = cell.paragraphs.firstOrNull() ?: cell.addParagraph()
                OoxmlStyleHelper.applyParagraphSpacing(p0, beforeTwips = 25, afterTwips = 20, lineSpacing240ths = 240)

                // Vertical continuation cells carry empty content per OOXML specification
                if (vMergeEnum == STMerge.CONTINUE) continue

                val cellLines = rowCells.getOrNull(cIndex).orEmpty()
                if (cellLines.isEmpty()) continue

                // Preserve genuine multi-line cell breaks as distinct OOXML <w:p> paragraphs (never concatenated!)
                val cellVisualRows = DocxLayoutGeometry.groupLinesIntoVisualRows(cellLines)
                val fullCellText = cellVisualRows.joinToString(" ") { rRow -> rRow.joinToString(" ") { it.text } }

                val cellAlign = when {
                    isHeaderRow -> ParagraphAlignment.CENTER
                    DocxLayoutGeometry.isNumericOrCurrencyCell(fullCellText) -> ParagraphAlignment.RIGHT
                    else -> ParagraphAlignment.LEFT
                }
                p0.alignment = cellAlign

                // Dynamic font-size fit for translated/long cell text relative to column width
                val basePt = cellLines.first().fontSizePt.coerceIn(9, 12).toDouble()
                val approxCharsPerLine = (spanWidthTwips / 115.0).coerceAtLeast(6.0)
                val cellPt = when {
                    fullCellText.length > approxCharsPerLine * 5.0 -> (basePt - 1.5).coerceAtLeast(8.0)
                    fullCellText.length > approxCharsPerLine * 3.2 -> (basePt - 0.5).coerceAtLeast(8.5)
                    else -> basePt
                }

                var paraIdx = 0
                for (vRow in cellVisualRows) {
                    val rowRaw = vRow.joinToString(" ") { it.text }.trim()
                    if (rowRaw.isEmpty()) continue
                    val text = if (vRow.all { it.isOrthographicallyPolished }) {
                        rowRaw
                    } else {
                        val meanConf = vRow.map { it.confidence }.average().toFloat()
                        IndicOrthographicCorrector.correctText(rowRaw, meanConf)
                    }
                    val targetP = if (paraIdx == 0) {
                        p0
                    } else {
                        cell.addParagraph().also { extraP ->
                            extraP.alignment = cellAlign
                            OoxmlStyleHelper.applyParagraphSpacing(extraP, beforeTwips = 10, afterTwips = 20, lineSpacing240ths = 240)
                        }
                    }
                    paraIdx++
                    val r = targetP.createRun()
                    r.setText(text)
                    OoxmlStyleHelper.applyRunTypography(
                        run = r,
                        text = text,
                        fontSizePt = cellPt,
                        isBold = isHeaderRow || vRow.any { it.isHeading },
                        overrideLangCode = langOverride
                    )
                }
            }

            // Physically remove horizontally-covered trailing <w:tc> elements in reverse order so gridSpan validates cleanly
            val toRemoveCols = (0 until numCols).filter { Pair(rIndex, it) in coveredByHMerge }.sortedDescending()
            for (remCol in toRemoveCols) {
                try {
                    if (remCol < row.ctRow.sizeOfTcArray()) {
                        row.ctRow.removeTc(remCol)
                    }
                } catch (_: Exception) {
                }
            }
        }
        return numCols
    } // Close reconstructTableGrid
} // Close DocxTableWriter
