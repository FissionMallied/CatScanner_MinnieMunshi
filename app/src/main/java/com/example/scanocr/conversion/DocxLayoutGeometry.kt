package com.example.scanocr.conversion // Declare conversion package for pure-JVM Word layout geometry algorithms

import com.example.scanocr.data.OcrLineData // Spatial OCR line with per-word bounding boxes
import kotlin.math.abs // Absolute value for alignment tolerances
import kotlin.math.max // Coordinate union helper
import kotlin.math.min // Coordinate intersection helper
import kotlin.math.roundToInt // Proportional twips rounding

/**
 * Pure-JVM spatial text line geometry used for table column alignment, split tab-stop rows,
 * and multi-column band ordering without any Android Rect or OpenCV dependency.
 */
data class TextLineBox( // Platform-independent spatial OCR line descriptor
    val text: String, // Recognized line text
    val left: Int, // Left pixel coordinate
    val top: Int, // Top pixel coordinate
    val right: Int, // Right pixel coordinate
    val bottom: Int, // Bottom pixel coordinate
    val isHeading: Boolean = false, // True if marked as title/heading
    val fontSizePt: Int = 11, // Estimated typographic font size in points
    val confidence: Float = 0.85f, // OCR recognition confidence
    val isOrthographicallyPolished: Boolean = false // True when already polished/translated (skip redundant spellcheck!)
) {
    val width: Int get() = max(0, right - left)
    val height: Int get() = max(0, bottom - top)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
} // Close TextLineBox

/**
 * Horizontal pixel interval representing one discovered table column.
 */
data class ColumnInterval( // One vertical column's X-range across a table
    val left: Int,
    val right: Int
) {
    val width: Int get() = max(1, right - left)
    val centerX: Float get() = (left + right) * 0.5f
} // Close ColumnInterval

/**
 * Rectangular merged cell span discovered from OpenCV internal ruling-line discontinuities.
 * Origin `(row, col)` spans `colSpan` columns horizontally (`w:gridSpan`) and `rowSpan` rows
 * vertically (`w:vMerge`).
 */
data class CellMergeSpan( // Pure-JVM OOXML merged-cell descriptor
    val row: Int, // 0-based starting row index
    val col: Int, // 0-based starting column index
    val colSpan: Int = 1, // Number of columns spanned (>= 1)
    val rowSpan: Int = 1 // Number of rows spanned (>= 1)
) // Close CellMergeSpan

/**
 * Detected numbered legal clause or bullet list prefix (e.g., `"1."`, `"(क)"`, `"•"`, `"(a)"`)
 * used to emit native OOXML hanging indents instead of breaking lines or mis-indenting paragraphs.
 */
data class ListPrefixMatch( // Parsed bullet/numbered clause marker
    val marker: String, // Exact marker text (e.g., "1.", "(क)", "•")
    val body: String // Remaining text following the marker
) // Close ListPrefixMatch

/**
 * Detected inline bold lead-in label prefix (e.g., `"विषय:"`, `"Subject:"`, `"आदेश:"`, `"Note:"`)
 * so Word emits a bold run for [label] followed by a regular body run for [body].
 */
data class LeadingLabelSplit( // Parsed inline bold lead-in label + remaining paragraph text
    val label: String, // Exact label including colon/dash (e.g., "विषय:", "Subject:")
    val body: String // Remaining text on the line (including leading space separator)
) // Close LeadingLabelSplit

/**
 * Exact ruled table grid coordinates discovered by OpenCV morphological line detection.
 * [horizontalYs] and [verticalXs] are sorted ascending in page pixel coordinates.
 */
data class RuledTableGrid( // Physical ruled table boundaries and internal grid line positions
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val horizontalYs: List<Int>, // Sorted Y-coordinates of horizontal ruling lines (including top & bottom)
    val verticalXs: List<Int>, // Sorted X-coordinates of vertical ruling lines (including left & right)
    val hasVisibleBorders: Boolean = true, // Physical ruling lines confirmed on page image
    val cellMerges: List<CellMergeSpan> = emptyList() // Optional merged cells detected from internal line discontinuities
) {
    val rowCount: Int get() = max(1, horizontalYs.size - 1)
    val colCount: Int get() = max(1, verticalXs.size - 1)
} // Close RuledTableGrid

/**
 * Result of mapping OCR lines into a 2D table grid with exact X-aligned column intervals.
 */
data class AlignedTableGrid( // Structured 2D cell matrix + proportional column intervals
    val rows: List<List<List<TextLineBox>>>, // rows[r][c] = ordered lines inside cell (r, c)
    val columns: List<ColumnInterval>, // Exact horizontal intervals for each column
    val hasVisibleBorders: Boolean, // Whether table should render visible grid borders
    val cellMerges: List<CellMergeSpan> = emptyList() // Merged cell spans mapped to rows/columns indices
) // Close AlignedTableGrid

/**
 * Result of detecting a single visual row with left-aligned text and flush-right text
 * (e.g., letter reference number on left + date on right, or signature line) that should
 * be rendered using a native OOXML right-aligned tab stop instead of space-padding.
 */
data class SplitTabRow( // Left/right split row mapped to a Word right-aligned tab stop
    val leftLines: List<TextLineBox>, // Lines positioned on the left segment
    val rightLines: List<TextLineBox>, // Lines positioned on the right segment
    val tabPosTwips: Int // Right tab stop position in twips
) // Close SplitTabRow

/**
 * Semantic layout hint inferred from unmistakable Indian court, affidavit, annexure, and legal
 * pleading structural patterns (ported from `PdfOcrWordStudio`), used gently when scan curvature
 * or skew makes geometric alignment ambiguous.
 */
data class LegalStyleHint( // Semantic Indian legal layout refinement hint
    val alignment: com.example.scanocr.data.TextAlignmentType,
    val isBold: Boolean,
    val minFontSizePt: Int = 11,
    val keepWithNext: Boolean = false
) // Close LegalStyleHint

/**
 * Pure-JVM layout reconstruction geometry helpers:
 * 1. X-coordinate column clustering (prevents sparse cells from shifting left into wrong columns).
 * 2. Exact ruled-grid cell assignment from OpenCV line coordinates.
 * 3. Proportional twips column width computation.
 * 4. Single-row left/right split detection for native OOXML right-aligned tab stops.
 * 5. Band-based multi-column XY-cut reading order (reads left column top-to-bottom before right column).
 */
object DocxLayoutGeometry { // Stateless geometry algorithms for format-accurate Word reconstruction

    /**
     * Vertical overlap ratio of two intervals relative to the shorter height.
     */
    fun verticalOverlapRatio(topA: Int, bottomA: Int, topB: Int, bottomB: Int): Float {
        val ov = max(0, min(bottomA, bottomB) - max(topA, topB))
        val minH = min(max(1, bottomA - topA), max(1, bottomB - topB))
        return ov.toFloat() / minH.toFloat()
    } // Close verticalOverlapRatio

    /**
     * Groups [lines] into visual horizontal row bands sorted top-to-bottom, with each row sorted left-to-right.
     */
    fun groupLinesIntoVisualRows(lines: List<TextLineBox>): List<List<TextLineBox>> { // Band lines sharing vertical span
        if (lines.isEmpty()) return emptyList()
        val sorted = lines.sortedWith(compareBy<TextLineBox> { it.top }.thenBy { it.left })
        val rows = mutableListOf<MutableList<TextLineBox>>()

        for (line in sorted) {
            var placed = false
            for (row in rows) {
                // Compare against row's mean vertical band
                val rowTop = row.minOf { it.top }
                val rowBottom = row.maxOf { it.bottom }
                val ov = verticalOverlapRatio(line.top, line.bottom, rowTop, rowBottom)
                val rowMidY = (rowTop + rowBottom) * 0.5f
                val rowH = max(1, rowBottom - rowTop)
                if (ov >= 0.42f || abs(line.centerY - rowMidY) <= rowH * 0.40f) {
                    row.add(line)
                    placed = true
                    break
                }
            }
            if (!placed) {
                rows.add(mutableListOf(line))
            }
        }

        rows.sortBy { row -> row.minOf { it.top } }
        for (row in rows) {
            row.sortBy { it.left }
        }
        return rows
    } // Close groupLinesIntoVisualRows

    /**
     * Discovers consistent vertical column X-intervals from [lines] inside a table region.
     * Uses horizontal projection / gap clustering across rows so columns align strictly by X-coordinate
     * even when individual rows have empty cells.
     */
    fun clusterColumnBins( // Discover true vertical column intervals across all rows of a table
        lines: List<TextLineBox>,
        pageWidth: Int
    ): List<ColumnInterval> {
        if (lines.isEmpty()) return emptyList()
        val safePageW = max(1, pageWidth)
        val minGutterPx = max(14, (safePageW * 0.018f).roundToInt())

        // 1. Primary: horizontal X-projection interval merging across all table lines.
        // Any vertical whitespace gutter not crossed by any cell forms a true column boundary,
        // so sparse rows with empty cells NEVER create phantom columns or shift right cells left!
        val sortedByLeft = lines.sortedBy { it.left }
        val projectedCols = mutableListOf<ColumnInterval>()
        for (line in sortedByLeft) {
            val last = projectedCols.lastOrNull()
            if (last != null && line.left <= last.right + minGutterPx) {
                projectedCols[projectedCols.lastIndex] = ColumnInterval(min(last.left, line.left), max(last.right, line.right))
            } else {
                projectedCols.add(ColumnInterval(line.left, max(line.left + 1, line.right)))
            }
        }
        if (projectedCols.size >= 2) {
            return projectedCols
        }

        // 2. Fallback when one spanning banner/header line bridges two columns in X-projection:
        // collect same-row inter-cell splits that do NOT slice through the majority of non-spanning cells.
        val rows = groupLinesIntoVisualRows(lines)
        val sameRowSplits = mutableListOf<Int>()
        for (row in rows) {
            if (row.size >= 2) {
                for (i in 0 until row.size - 1) {
                    val gap = row[i + 1].left - row[i].right
                    if (gap >= minGutterPx / 2) {
                        sameRowSplits.add((row[i].right + row[i + 1].left) / 2)
                    }
                }
            }
        }
        if (sameRowSplits.isNotEmpty()) {
            val mergeTol = max(24, (safePageW * 0.04f).roundToInt())
            val splitClusters = mutableListOf<MutableList<Int>>()
            for (sx in sameRowSplits.sorted()) {
                val last = splitClusters.lastOrNull()
                if (last != null && abs(sx - last.average()) <= mergeTol) {
                    last.add(sx)
                } else {
                    splitClusters.add(mutableListOf(sx))
                }
            }
            val tableMinX = sortedByLeft.minOf { it.left }
            val tableMaxX = sortedByLeft.maxOf { it.right }
            val validCuts = splitClusters
                .map { it.average().roundToInt() }
                .filter { cutX ->
                    val crossCount = lines.count { cutX > it.left + 8 && cutX < it.right - 8 }
                    crossCount <= 1 && cutX > tableMinX + minGutterPx && cutX < tableMaxX - minGutterPx
                }
                .sorted()
            if (validCuts.isNotEmpty()) {
                val cuts = listOf(tableMinX) + validCuts + listOf(tableMaxX)
                return (0 until cuts.size - 1).map { idx ->
                    ColumnInterval(cuts[idx], max(cuts[idx] + 1, cuts[idx + 1]))
                }
            }
        }
        return projectedCols
    } // Close clusterColumnBins

    /**
     * Maps a [TextLineBox] to its best matching column index in [columns] using maximum horizontal
     * overlap (falling back to nearest column center X).
     */
    fun mapLineToColumnIndex(line: TextLineBox, columns: List<ColumnInterval>): Int { // Exact X-based column assignment
        if (columns.isEmpty()) return 0
        var bestIdx = 0
        var bestOverlap = -1
        for ((idx, col) in columns.withIndex()) {
            val ov = max(0, min(line.right, col.right) - max(line.left, col.left))
            if (ov > bestOverlap) {
                bestOverlap = ov
                bestIdx = idx
            }
        }
        if (bestOverlap > 0) return bestIdx

        // Fallback: nearest column center
        var minDist = Float.MAX_VALUE
        for ((idx, col) in columns.withIndex()) {
            val d = abs(line.centerX - col.centerX)
            if (d < minDist) {
                minDist = d
                bestIdx = idx
            }
        }
        return bestIdx
    } // Close mapLineToColumnIndex

    /**
     * Builds an X-aligned 2D table matrix from [lines] without shifting sparse rows left.
     */
    fun alignLinesToColumnGrid( // Map table lines into exact (row, col) grid preserving empty cells
        lines: List<TextLineBox>,
        pageWidth: Int,
        hasVisibleBorders: Boolean
    ): AlignedTableGrid {
        if (lines.isEmpty()) {
            return AlignedTableGrid(emptyList(), emptyList(), hasVisibleBorders)
        }
        val columns = clusterColumnBins(lines, pageWidth).ifEmpty {
            listOf(ColumnInterval(lines.minOf { it.left }, lines.maxOf { it.right }))
        }
        val visualRows = groupLinesIntoVisualRows(lines)
        val matrix = visualRows.map { rowLines ->
            val cells = List(columns.size) { mutableListOf<TextLineBox>() }
            for (line in rowLines) {
                val colIdx = mapLineToColumnIndex(line, columns).coerceIn(0, columns.lastIndex)
                cells[colIdx].add(line)
            }
            cells.map { cellLines -> cellLines.sortedWith(compareBy<TextLineBox> { it.top }.thenBy { it.left }) }
        }
        return AlignedTableGrid(matrix, columns, hasVisibleBorders)
    } // Close alignLinesToColumnGrid

    /**
     * Splits a wide table row [OcrLineData] whose individual `words` span across `>= 2` physical
     * vertical columns in [grid] into separate per-cell [TextLineBox] entries using each word's
     * exact X-bounds — stopping ML Kit row-merging from dumping Unit Price / Qty / Tax / Total
     * into the Description column!
     */
    fun splitLineByRuledColumns(
        line: OcrLineData,
        isHeading: Boolean,
        fontSizePt: Int,
        grid: RuledTableGrid?
    ): List<TextLineBox> {
        val b = line.boxBounds ?: return emptyList()
        if (line.text.isBlank()) return emptyList()
        if (grid == null || grid.verticalXs.size < 3 || line.words.size < 2) {
            return listOf(
                TextLineBox(
                    text = line.text.trim(),
                    left = b.left,
                    top = b.top,
                    right = b.right,
                    bottom = b.bottom,
                    isHeading = isHeading,
                    fontSizePt = fontSizePt,
                    confidence = line.confidence,
                    isOrthographicallyPolished = line.isOrthographicallyPolished
                )
            )
        }
        val xs = grid.verticalXs.sorted()
        val ys = grid.horizontalYs.sorted()
        val numCols = xs.size - 1
        val numRows = (ys.size - 1).coerceAtLeast(1)
        val wordsWithBounds = line.words.mapNotNull { w ->
            val wb = w.boxBounds ?: return@mapNotNull null
            if (w.text.isBlank()) null else Pair(w, wb)
        }
        if (wordsWithBounds.size < 2) {
            return listOf(TextLineBox(line.text.trim(), b.left, b.top, b.right, b.bottom, isHeading, fontSizePt, line.confidence, line.isOrthographicallyPolished))
        }

        // Determine row index of this line so we respect horizontal cellMerges and never split inside a merged cell!
        var rowIdx = 0
        val cy = b.centerY
        for (r in 0 until numRows) {
            if (r + 1 < ys.size && cy >= ys[r] && cy <= ys[r + 1]) {
                rowIdx = r
                break
            }
            if (r + 1 < ys.size && cy > ys[r + 1]) rowIdx = r
        }

        // Map each column to its horizontal merge-origin column on this row
        val effectiveCol = IntArray(numCols) { it }
        for (span in grid.cellMerges) {
            if (rowIdx in span.row until (span.row + span.rowSpan)) {
                for (dc in 0 until span.colSpan) {
                    val cc = span.col + dc
                    if (cc in effectiveCol.indices) effectiveCol[cc] = span.col
                }
            }
        }

        // Only allow splitting at vertical dividers that do NOT slice right through a word!
        val grouped = LinkedHashMap<Int, MutableList<Pair<com.example.scanocr.data.OcrWordData, com.example.scanocr.ocr.BoxBounds>>>()
        val splitBlocked = BooleanArray(numCols)
        for ((_, wb) in wordsWithBounds) {
            for (c in 1 until numCols) {
                if (wb.left < xs[c] - 4 && wb.right > xs[c] + 4) {
                    splitBlocked[c] = true
                }
            }
        }
        // Collapse adjacent columns across any blocked divider
        for (c in 1 until numCols) {
            if (splitBlocked[c]) {
                val target = effectiveCol[c - 1]
                val old = effectiveCol[c]
                for (k in effectiveCol.indices) {
                    if (effectiveCol[k] == old) effectiveCol[k] = target
                }
            }
        }

        for ((w, wb) in wordsWithBounds) {
            val cx = wb.centerX
            var colIdx = 0
            for (c in 0 until numCols) {
                if (cx >= xs[c] && cx <= xs[c + 1]) {
                    colIdx = c
                    break
                }
                if (cx > xs[c + 1]) colIdx = c
            }
            val mergedKey = effectiveCol[colIdx.coerceIn(0, numCols - 1)]
            grouped.getOrPut(mergedKey) { mutableListOf() }.add(Pair(w, wb))
        }
        if (grouped.size <= 1) {
            return listOf(TextLineBox(line.text.trim(), b.left, b.top, b.right, b.bottom, isHeading, fontSizePt, line.confidence, line.isOrthographicallyPolished))
        }

        return grouped.entries.sortedBy { it.key }.mapNotNull { (_, cellWords) ->
            val joined = cellWords.joinToString(" ") { it.first.text.trim() }.trim()
            if (joined.isEmpty()) return@mapNotNull null
            TextLineBox(
                text = joined,
                left = cellWords.minOf { it.second.left },
                top = cellWords.minOf { it.second.top },
                right = cellWords.maxOf { it.second.right },
                bottom = cellWords.maxOf { it.second.bottom },
                isHeading = isHeading,
                fontSizePt = fontSizePt,
                confidence = cellWords.map { it.first.confidence }.average().toFloat(),
                isOrthographicallyPolished = line.isOrthographicallyPolished
            )
        }
    } // Close splitLineByRuledColumns

    /**
     * Maps OCR [lines] directly into the physical cells of an OpenCV-detected [RuledTableGrid].
     * Uses the actual horizontal and vertical ruling line coordinates so multi-line cell text
     * stays grouped inside its exact cell even when neighboring cells are blank.
     */
    fun assignLinesToRuledGrid( // Exact physical grid cell binning using OpenCV ruling coordinates
        lines: List<TextLineBox>,
        grid: RuledTableGrid
    ): AlignedTableGrid {
        val ys = grid.horizontalYs.sorted()
        val xs = grid.verticalXs.sorted()
        if (ys.size < 2 || xs.size < 2) {
            return alignLinesToColumnGrid(lines, max(1, grid.right), grid.hasVisibleBorders)
        }

        val numRows = ys.size - 1
        val numCols = xs.size - 1
        val cells = List(numRows) { List(numCols) { mutableListOf<TextLineBox>() } }

        for (line in lines) {
            val cy = line.centerY
            val cx = line.centerX

            var rowIdx = 0
            for (r in 0 until numRows) {
                if (cy >= ys[r] && cy <= ys[r + 1]) {
                    rowIdx = r
                    break
                }
                if (cy > ys[r + 1]) rowIdx = r
            }
            rowIdx = rowIdx.coerceIn(0, numRows - 1)

            var colIdx = 0
            for (c in 0 until numCols) {
                if (cx >= xs[c] && cx <= xs[c + 1]) {
                    colIdx = c
                    break
                }
                if (cx > xs[c + 1]) colIdx = c
            }
            colIdx = colIdx.coerceIn(0, numCols - 1)
            cells[rowIdx][colIdx].add(line)
        }

        // Track kept row indices when dropping empty outer border rows so cellMerges remap cleanly!
        val keptRowIndices = mutableListOf<Int>()
        val nonEmptyRows = mutableListOf<List<List<TextLineBox>>>()
        for (r in 0 until numRows) {
            val rowCells = cells[r].map { cellLines -> cellLines.sortedWith(compareBy<TextLineBox> { it.top }.thenBy { it.left }) }
            if (rowCells.any { it.isNotEmpty() }) {
                keptRowIndices.add(r)
                nonEmptyRows.add(rowCells)
            }
        }

        val finalRows = if (nonEmptyRows.isNotEmpty()) nonEmptyRows else cells.map { r -> r.map { it.toList() } }
        val finalRowIndexMap = if (nonEmptyRows.isNotEmpty()) {
            keptRowIndices.withIndex().associate { (newIdx, oldIdx) -> oldIdx to newIdx }
        } else {
            (0 until numRows).associateWith { it }
        }

        val remappedMerges = grid.cellMerges.mapNotNull { span ->
            val newStartRow = finalRowIndexMap[span.row] ?: return@mapNotNull null
            val coveredNewRows = (span.row until span.row + span.rowSpan).mapNotNull { finalRowIndexMap[it] }
            val newRowSpan = coveredNewRows.size.coerceAtLeast(1)
            val clampedColSpan = span.colSpan.coerceIn(1, numCols - span.col)
            if (clampedColSpan > 1 || newRowSpan > 1) {
                CellMergeSpan(newStartRow, span.col, clampedColSpan, newRowSpan)
            } else {
                null
            }
        }

        val rawCols = (0 until numCols).map { c -> ColumnInterval(xs[c], max(xs[c] + 1, xs[c + 1])) }
        val gridTotalWidth = max(1, grid.right - grid.left)
        val sliverMaxPx = max(20, (gridTotalWidth * 0.06f).roundToInt())

        // Trim leading/trailing completely empty outer margin slivers when safe (not referenced by cellMerges)
        val keepCol = BooleanArray(numCols) { true }
        var leftC = 0
        while (leftC < numCols && keepCol.count { it } >= 2) {
            val emptyEveryRow = finalRows.all { row -> row.getOrNull(leftC).orEmpty().isEmpty() }
            val touchesMerge = remappedMerges.any { leftC in it.col until (it.col + it.colSpan) }
            if (emptyEveryRow && !touchesMerge && rawCols[leftC].width <= sliverMaxPx) {
                keepCol[leftC] = false
                leftC++
            } else {
                break
            }
        }
        var rightC = numCols - 1
        while (rightC >= 0 && keepCol.count { it } >= 2) {
            if (!keepCol[rightC]) break
            val emptyEveryRow = finalRows.all { row -> row.getOrNull(rightC).orEmpty().isEmpty() }
            val touchesMerge = remappedMerges.any { rightC in it.col until (it.col + it.colSpan) }
            if (emptyEveryRow && !touchesMerge && rawCols[rightC].width <= sliverMaxPx) {
                keepCol[rightC] = false
                rightC--
            } else {
                break
            }
        }

        val keptColIndices = (0 until numCols).filter { keepCol[it] }
        val newColIndexMap = keptColIndices.withIndex().associate { (newIdx, oldIdx) -> oldIdx to newIdx }
        val columns = keptColIndices.map { rawCols[it] }
        val trimmedMerges = remappedMerges.mapNotNull { span ->
            val mappedCol = newColIndexMap[span.col] ?: return@mapNotNull null
            val maxSpan = (columns.size - mappedCol).coerceAtLeast(1)
            val mappedSpan = span.colSpan.coerceIn(1, maxSpan)
            if (mappedSpan > 1 || span.rowSpan > 1) span.copy(col = mappedCol, colSpan = mappedSpan) else null
        }

        // Consolidate OCR lines that landed inside covered cells into the merge origin cell!
        val consolidatedRows = finalRows.map { r -> keptColIndices.map { c -> r[c].toMutableList() } }
        for (span in trimmedMerges) {
            val originCell = consolidatedRows[span.row][span.col]
            for (dr in 0 until span.rowSpan) {
                for (dc in 0 until span.colSpan) {
                    if (dr == 0 && dc == 0) continue
                    val rr = span.row + dr
                    val cc = span.col + dc
                    if (rr in consolidatedRows.indices && cc in consolidatedRows[rr].indices) {
                        originCell.addAll(consolidatedRows[rr][cc])
                        consolidatedRows[rr][cc].clear()
                    }
                }
            }
            originCell.sortWith(compareBy<TextLineBox> { it.top }.thenBy { it.left })
        }

        return AlignedTableGrid(
            rows = consolidatedRows.map { r -> r.map { it.toList() } },
            columns = columns,
            hasVisibleBorders = grid.hasVisibleBorders,
            cellMerges = trimmedMerges
        )
    } // Close assignLinesToRuledGrid

    /**
     * Pure-JVM rectangular merged-cell resolver from internal ruling divider matrices:
     * - `hasVerticalDivider[r][c]` = true if a physical vertical border separates `(r, c)` from `(r, c + 1)`.
     * - `hasHorizontalDivider[r][c]` = true if a physical horizontal border separates `(r, c)` from `(r + 1, c)`.
     * Safely produces non-overlapping rectangular [CellMergeSpan]s suitable for OOXML `gridSpan` & `vMerge`.
     */
    fun computeMergedCellSpans( // Resolve non-overlapping rectangular colspan/rowspan merges from divider grids
        numRows: Int,
        numCols: Int,
        hasVerticalDivider: Array<BooleanArray>,
        hasHorizontalDivider: Array<BooleanArray>
    ): List<CellMergeSpan> {
        if (numRows <= 0 || numCols <= 0) return emptyList()
        val visited = Array(numRows) { BooleanArray(numCols) }
        val spans = mutableListOf<CellMergeSpan>()

        for (r in 0 until numRows) {
            for (c in 0 until numCols) {
                if (visited[r][c]) continue
                // Expand horizontally across missing vertical dividers
                var colSpan = 1
                while (c + colSpan < numCols &&
                    !visited[r][c + colSpan] &&
                    r < hasVerticalDivider.size &&
                    (c + colSpan - 1) < hasVerticalDivider[r].size &&
                    !hasVerticalDivider[r][c + colSpan - 1]
                ) {
                    colSpan++
                }
                // Expand vertically ONLY when every column in [c .. c + colSpan - 1] lacks the horizontal divider
                var rowSpan = 1
                while (r + rowSpan < numRows) {
                    val rowBelow = r + rowSpan
                    val canExtendDown = (0 until colSpan).all { dc ->
                        val cc = c + dc
                        !visited[rowBelow][cc] &&
                            (rowBelow - 1) < hasHorizontalDivider.size &&
                            cc < hasHorizontalDivider[rowBelow - 1].size &&
                            !hasHorizontalDivider[rowBelow - 1][cc]
                    }
                    // Also require matching internal horizontal merge continuity on rowBelow
                    val internalOpen = (0 until colSpan - 1).all { dc ->
                        rowBelow < hasVerticalDivider.size &&
                            (c + dc) < hasVerticalDivider[rowBelow].size &&
                            !hasVerticalDivider[rowBelow][c + dc]
                    }
                    if (!canExtendDown || !internalOpen) break
                    rowSpan++
                }

                for (dr in 0 until rowSpan) {
                    for (dc in 0 until colSpan) {
                        visited[r + dr][c + dc] = true
                    }
                }
                if (colSpan > 1 || rowSpan > 1) {
                    spans.add(CellMergeSpan(row = r, col = c, colSpan = colSpan, rowSpan = rowSpan))
                }
            }
        }
        return spans
    } // Close computeMergedCellSpans

    private val LIST_CLAUSE_REGEX = Regex(
        "^\\s*((?:\\d{1,3}|[०-९]{1,3})[\\.\\)]|\\((?:\\d{1,3}|[a-zA-Z]|[\\u0915-\\u0939]|[०-९]{1,3})\\)|[•▪●■►\\-–—])\\s+(.+)$"
    )

    /**
     * Detects numbered legal clauses (`1.`, `2)`, `(क)`, `(a)`) or bullet points (`•`, `-`) at the
     * start of a paragraph so `PdfLayoutReconstructor` emits a clean native OOXML hanging indent.
     */
    fun detectListOrClausePrefix(text: String): ListPrefixMatch? { // Parse leading clause/bullet marker
        val m = LIST_CLAUSE_REGEX.matchEntire(text.trim()) ?: return null
        return ListPrefixMatch(marker = m.groupValues[1], body = m.groupValues[2].trim())
    } // Close detectListOrClausePrefix

    private val KNOWN_LEAD_IN_LABELS = setOf(
        // Hindi / Marathi legal, government & office memos
        "विषय", "संदर्भ", "सन्दर्भ", "आदेश", "दिनांक", "पत्रांक", "क्रमांक", "संख्या",
        "नोट", "टिप्पणी", "प्रति", "सेवा में", "प्रेषक", "प्रार्थी", "वादी", "प्रतिवादी",
        "विपक्षी", "द्वारा", "स्थान", "संलग्नक", "संलग्न", "प्रतिलिपि", "परिपत्र",
        "अधिसूचना", "विज्ञप्ति", "महोदय", "विषयः", "संदर्भः", "दिनांकः",
        // English legal, court & administrative memos
        "subject", "sub", "ref", "reference", "order", "date", "dated", "note",
        "to", "from", "memo no", "memo no.", "letter no", "letter no.", "file no",
        "file no.", "case no", "case no.", "notice", "attention", "copy to", "encl",
        "enclosure", "place", "sir", "madam", "petitioner", "respondent", "office order"
    )

    private val LEADING_LABEL_REGEX = Regex(
        "^\\s*([^:\\n\\r]{2,28}:\\s*-?)\\s+(.+)$"
    )

    /**
     * Detects an inline lead-in label (`"विषय:"`, `"Subject:"`, `"आदेश:"`, `"Note:"`, `"Ref:-"`)
     * at the start of a paragraph so Word emits a crisp bold run for the label and regular weight
     * for the rest of the line. Strictly rejects timestamps (`10:30`), ratios (`1:500`), and URLs.
     */
    fun splitLeadingLabelPrefix(text: String): LeadingLabelSplit? { // Split inline bold lead-in label from body
        val trimmed = text.trim()
        if (trimmed.length < 6 || trimmed.contains("://")) return null
        val match = LEADING_LABEL_REGEX.matchEntire(trimmed) ?: return null
        val fullLabel = match.groupValues[1].trim()
        val body = match.groupValues[2].trim()
        if (body.length < 2) return null

        val rawHead = fullLabel.substringBefore(':').trim()
        if (rawHead.length !in 2..26) return null

        // Require at least 2 alphabetic or Indic letters and disallow pure digit prefixes (times/ratios)
        val letterCount = rawHead.count { it.isLetter() || it.code in 0x0900..0x0D7F }
        if (letterCount < 2) return null
        if (rawHead.first().isDigit() || rawHead.first().code in 0x0966..0x096F) return null

        val normalizedKey = rawHead.lowercase().replace(Regex("\\s+"), " ")
        val isKnown = normalizedKey in KNOWN_LEAD_IN_LABELS
        if (!isKnown) {
            // Allow concise 1-3 word pure alphabetic/Indic/dot labels (e.g. "District Magistrate:", "थाना प्रभारी:")
            val words = normalizedKey.split(' ')
            if (words.size > 3) return null
            val validCharsOnly = rawHead.all { ch ->
                ch.isLetter() || ch.code in 0x0900..0x0D7F || ch == ' ' || ch == '.' || ch == '/' || ch == '-'
            }
            if (!validCharsOnly || body.length < 4) return null
        }

        return LeadingLabelSplit(label = fullLabel, body = " $body")
    } // Close splitLeadingLabelPrefix

    private val COURT_BANNER_MARKERS = listOf(
        "माननीय उच्च न्यायालय", "उच्चतम न्यायालय", "न्यायालय इलाहाबाद", "माननीय न्यायालय",
        "before the", "in the high court", "in the supreme court", "in the court of", "hon'ble high court"
    )
    private val SECTION_BANNER_MARKERS = listOf(
        "संलग्नकों का विवरण", "प्रतिशपथ पत्र", "शपथ पत्र", "सत्यापन", "अनुक्रमणिका",
        "annexures", "affidavit", "counter affidavit", "verification", "index of annexures"
    )
    private val ANNEXURE_ITEM_MARKERS = listOf(
        "संलग्नक संख्या", "संलग्नक-", "annexure no.", "annexure-"
    )
    private val SIGNATURE_BLOCK_MARKERS = listOf(
        "ह०/-", "ह./-", "sd/-", "deponent", "शपथकर्ता", "शपथायुक्त", "अधिवक्ता",
        "advocate for", "counsel for", "standing counsel", "हस्ताक्षर"
    )
    private val LEGAL_CLAUSE_START_REGEX = Regex(
        "^\\s*(?:\\d{1,3}|[०-९]{1,3})\\s*[-\\.]\\s*(?:यह\\s+कि|कि\\s+|that\\s+|whereas\\s+).+",
        RegexOption.IGNORE_CASE
    )

    /**
     * **Upgrade #7 — Indian Legal / Court Semantic Layout Fallback Classifier**:
     * Gently snaps unmistakable court titles, affidavit/verification headers, signature/counsel
     * blocks, and numbered legal pleadings when phone scan curvature shifts geometric bounds.
     */
    fun classifyIndianLegalSemanticStyle( // Deterministic Indian legal semantic style hint
        text: String,
        isAlreadyHeading: Boolean = false
    ): LegalStyleHint? {
        val clean = text.trim()
        if (clean.length < 3) return null
        val lower = clean.lowercase()

        // Never hijack inline lead-in label lines ("विषय: ...", "Subject: ...") into centered banners
        val hasLeadInLabel = splitLeadingLabelPrefix(clean) != null
        val endsLikeSentence = clean.endsWith("।") || clean.endsWith("॥") ||
            (clean.endsWith(".") && !lower.endsWith("no.") && !lower.endsWith("pvt.") && !lower.endsWith("ltd.")) ||
            clean.endsWith(",") || clean.endsWith(";") || clean.endsWith("?") || clean.endsWith("!")
        val wordCount = clean.split(Regex("\\s+")).size

        // 1. Standalone Court / Bench Banner Titles (never full sentences or mid-sentence "...before the court.")
        if (!hasLeadInLabel && !endsLikeSentence && clean.length <= 95 && wordCount <= 12) {
            val isCourtBanner = COURT_BANNER_MARKERS.any { marker ->
                lower.startsWith(marker) || (wordCount <= 8 && lower.contains(marker))
            }
            if (isCourtBanner) {
                return LegalStyleHint(
                    alignment = com.example.scanocr.data.TextAlignmentType.CENTER,
                    isBold = true,
                    minFontSizePt = 13,
                    keepWithNext = true
                )
            }
        }
        // 2. Standalone Affidavit / Annexure Schedule / Verification Banners (concise <= 55 chars, <= 6 words)
        if (!hasLeadInLabel && !endsLikeSentence && clean.length <= 55 && wordCount <= 6 &&
            SECTION_BANNER_MARKERS.any { lower.contains(it) }
        ) {
            return LegalStyleHint(
                alignment = com.example.scanocr.data.TextAlignmentType.CENTER,
                isBold = true,
                minFontSizePt = 13,
                keepWithNext = true
            )
        }
        // 3. Individual Annexure Header (concise left bold)
        if (!endsLikeSentence && clean.length <= 70 && wordCount <= 8 &&
            ANNEXURE_ITEM_MARKERS.any { lower.startsWith(it) || (wordCount <= 5 && lower.contains(it)) }
        ) {
            return LegalStyleHint(
                alignment = com.example.scanocr.data.TextAlignmentType.LEFT,
                isBold = true,
                minFontSizePt = 12,
                keepWithNext = true
            )
        }
        // 4. Concise Right-Aligned Signature / Deponent / Counsel Blocks (never prose sentences!)
        if (!hasLeadInLabel && !endsLikeSentence && clean.length <= 65 && wordCount <= 7 &&
            SIGNATURE_BLOCK_MARKERS.any { lower.contains(it) }
        ) {
            return LegalStyleHint(
                alignment = com.example.scanocr.data.TextAlignmentType.RIGHT,
                isBold = true,
                minFontSizePt = 11,
                keepWithNext = false
            )
        }
        // 5. Legal Numbered Pleadings ("1- यह कि...", "1. That...") -> Justify multi-word body paragraphs
        if (!isAlreadyHeading && clean.length >= 40 && LEGAL_CLAUSE_START_REGEX.matches(clean)) {
            return LegalStyleHint(
                alignment = com.example.scanocr.data.TextAlignmentType.JUSTIFY,
                isBold = false,
                minFontSizePt = 11,
                keepWithNext = false
            )
        }
        return null
    } // Close classifyIndianLegalSemanticStyle

    private val TABLE_HEADER_KEYWORDS = listOf(
        "क्र.सं", "क्रम", "विवरण", "दिनांक", "संलग्नक", "पृष्ठ", "नाम", "राशि", "खाता", "खसरा", "अभ्युक्ति",
        "sl.", "s.no", "sr.", "serial", "particulars", "description", "date", "annexure", "page", "name", "amount", "remarks"
    )
    private val CONTINUATION_SERIAL_REGEX = Regex("^\\s*(?:[2-9]|[1-9]\\d{1,3}|[२-९]|[१-९][०-९]{1,3})[\\.\\)\\-]?\\s*$")

    /**
     * **Upgrade #6 — Multi-Page Continuation Table Detector**:
     * Returns `true` when the previous page ended with a table having [prevPageTrailingTableCols]
     * columns matching [currentColCount], AND Row 0 of the current page's leading table contains
     * continuation data (e.g., serial `"6."` or dates/amounts) rather than repeated column headers!
     */
    fun isLikelyContinuationTableFirstRow( // Detect multi-page continuation table lacking repeated header row
        firstRowCellTexts: List<String>,
        prevPageTrailingTableCols: Int?,
        currentColCount: Int
    ): Boolean {
        if (prevPageTrailingTableCols == null || currentColCount < 2 || prevPageTrailingTableCols != currentColCount) {
            return false
        }
        val nonBlank = firstRowCellTexts.map { it.trim() }.filter { it.isNotEmpty() }
        if (nonBlank.isEmpty()) return false
        val joinedLower = nonBlank.joinToString(" ").lowercase()
        if (TABLE_HEADER_KEYWORDS.any { joinedLower.contains(it) }) return false

        val firstCell = firstRowCellTexts.firstOrNull()?.trim().orEmpty()
        if (CONTINUATION_SERIAL_REGEX.matches(firstCell)) return true
        // Also accept continuation when any cell is a pure date/currency/numeric value
        return nonBlank.any { isNumericOrCurrencyCell(it) }
    } // Close isLikelyContinuationTableFirstRow

    private val NUMERIC_CURRENCY_CELL_REGEX = Regex(
        "^[₹\$€£Rs\\.,\\d/\\-\\s%:\\(\\)+०-९]+$"
    )

    /**
     * Returns true when a table cell contains strictly numbers, currency amounts, percentages, or dates
     * (e.g., `"5000/-"`, `"12/05/2024"`, `"0.450"`, `"₹1,250.00"`), which should be right-aligned in Word.
     */
    fun isNumericOrCurrencyCell(text: String): Boolean { // Identify right-aligned numeric/amount table cells
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > 26) return false
        val hasDigit = clean.any { it.isDigit() || it.code in 0x0966..0x096F }
        return hasDigit && NUMERIC_CURRENCY_CELL_REGEX.matches(clean)
    } // Close isNumericOrCurrencyCell

    /**
     * Computes calibrated OOXML `<w:spacing w:line="..."/>` (in 240ths of a single line) from the
     * median vertical baseline-to-baseline pitch across consecutive body rows (clamped `240..384`,
     * i.e. `1.0x` to `1.6x` line spacing).
     */
    fun computeLineSpacing240ths( // Calibrate real Word line spacing from OCR row pitch
        visualRows: List<List<TextLineBox>>
    ): Int {
        if (visualRows.size < 2) return 264 // Clean default 1.1x line spacing
        val ratios = ArrayList<Float>(visualRows.size)
        for (i in 0 until visualRows.size - 1) {
            val r1Top = visualRows[i].minOf { it.top }
            val r1Bot = visualRows[i].maxOf { it.bottom }
            val r2Top = visualRows[i + 1].minOf { it.top }
            val h1 = max(1, r1Bot - r1Top)
            val pitch = r2Top - r1Top
            // Only measure genuine intra-paragraph consecutive rows (skip large paragraph breaks)
            if (pitch in (h1 * 0.9f).toInt()..(h1 * 2.1f).toInt()) {
                ratios.add(pitch.toFloat() / h1.toFloat())
            }
        }
        if (ratios.isEmpty()) return 264
        ratios.sort()
        val medianRatio = ratios[ratios.size / 2]
        // Empirical conversion: bounding-box pitch / boxHeight ~= 1.15 for 1.0x Word single spacing
        val wordMultiplier = (medianRatio / 1.12f).coerceIn(1.0f, 1.6f)
        return (wordMultiplier * 240f).roundToInt().coerceIn(240, 384)
    } // Close computeLineSpacing240ths

    private val MAP_CAPTION_KEYWORDS = listOf(
        "नजरी नक्शा", "नजरी नक़्शा", "स्थल मानचित्र", "मानचित्र", "नक्शा", "नक़्शा", "नकाशा",
        "चौहद्दी", "चित्र", "आरेख", "site plan", "location map", "sketch map", "site map",
        "layout plan", "figure", "fig.", "diagram", "chart", "map"
    )

    /**
     * Returns true when an OCR line is likely a map, site plan, figure, or diagram caption/heading
     * (used to anchor labeled maps in `OpenCvTableAndFigureDetector` and glue captions via `KeepWithNext`).
     */
    fun isMapOrFigureCaptionLine(text: String): Boolean { // Match Hindi/Marathi/English map & figure caption keywords
        val clean = text.trim()
        if (clean.length < 3 || clean.length > 110) return false
        val lower = clean.lowercase()
        return MAP_CAPTION_KEYWORDS.any { kw -> lower.contains(kw) }
    } // Close isMapOrFigureCaptionLine

    /**
     * Computes exact proportional OOXML column widths in twips summing strictly to [usableWidthTwips].
     */
    fun computeProportionalColumnWidths( // Convert column pixel intervals into proportional twips widths
        columns: List<ColumnInterval>,
        usableWidthTwips: Int
    ): IntArray {
        val count = columns.size
        if (count == 0) return IntArray(0)
        if (count == 1) return intArrayOf(usableWidthTwips)

        val totalSpanPx = columns.sumOf { it.width }.coerceAtLeast(1)
        val minColTwips = min(720, usableWidthTwips / (count * 2).coerceAtLeast(1)).coerceAtLeast(360)
        val widths = IntArray(count)
        var assigned = 0

        for (i in 0 until count - 1) {
            val raw = ((columns[i].width.toDouble() / totalSpanPx.toDouble()) * usableWidthTwips).roundToInt()
            val maxAllowed = usableWidthTwips - assigned - minColTwips * (count - 1 - i)
            val clamped = raw.coerceIn(minColTwips, max(minColTwips, maxAllowed))
            widths[i] = clamped
            assigned += clamped
        }
        widths[count - 1] = (usableWidthTwips - assigned).coerceAtLeast(minColTwips)
        return widths
    } // Close computeProportionalColumnWidths

    /**
     * Detects whether a single visual row of lines represents a left + flush-right split header/footer
     * or metadata row (e.g., `"पत्रांक: 142"` on left + `"दिनांक: 12/05/2024"` on right) that should
     * use a native OOXML right-aligned tab stop instead of space-padding or a cramped table.
     */
    fun detectSplitTabRow( // Identify single-row left/right split suitable for OOXML right tab stop
        rowLines: List<TextLineBox>,
        pageWidth: Int,
        usableWidthTwips: Int
    ): SplitTabRow? {
        if (rowLines.size < 2 || pageWidth <= 0) return null
        val sorted = rowLines.sortedBy { it.left }

        // Find the largest horizontal whitespace gap between adjacent fragments on this visual row
        var maxGap = 0
        var splitIdx = -1
        for (i in 0 until sorted.size - 1) {
            val gap = sorted[i + 1].left - sorted[i].right
            if (gap > maxGap) {
                maxGap = gap
                splitIdx = i
            }
        }
        if (splitIdx < 0) return null

        // Require a genuine wide separation (>= 14% of page width) and right fragment ending near right half
        if (maxGap < pageWidth * 0.14f) return null
        val leftGroup = sorted.subList(0, splitIdx + 1)
        val rightGroup = sorted.subList(splitIdx + 1, sorted.size)

        // Ensure there isn't a second large gap indicating 3+ tabular columns instead of a 2-sided tab row
        for (i in 0 until sorted.size - 1) {
            if (i == splitIdx) continue
            val otherGap = sorted[i + 1].left - sorted[i].right
            if (otherGap >= pageWidth * 0.12f) return null
        }

        val rightEndRatio = (rightGroup.maxOf { it.right }.toFloat() / pageWidth.toFloat()).coerceIn(0.55f, 1.0f)
        val tabPosTwips = (usableWidthTwips * rightEndRatio).roundToInt()
            .coerceIn((usableWidthTwips * 0.55f).roundToInt(), usableWidthTwips)

        return SplitTabRow(
            leftLines = leftGroup,
            rightLines = rightGroup,
            tabPosTwips = tabPosTwips
        )
    } // Close detectSplitTabRow

    /**
     * Real topological band-based multi-column XY-cut reading order:
     * 1. Headers always come first; footers/page numbers always come last.
     * 2. Full-width body elements (titles, headings, wide tables, wide paragraphs/figures) act as
     *    horizontal band separators.
     * 3. Within each band between two full-width barriers, if left-column and right-column boxes
     *    are separated by a genuine vertical whitespace gutter, reads ALL left-column boxes
     *    top-to-bottom first, then ALL right-column boxes top-to-bottom (fixing interleaving!).
     */
    fun orderMultiColumnBands( // Band-based XY-cut reading order preserving true column flow
        boxes: List<LayoutBoundingBox>,
        pageWidth: Int,
        pageHeight: Int
    ): List<LayoutBoundingBox> {
        if (boxes.size <= 1) return boxes

        val headers = boxes.filter { it.category == LayoutCategory.HEADER }.sortedBy { it.top }
        val footers = boxes.filter {
            it.category.isHeaderFooterClass && it.category != LayoutCategory.HEADER
        }.sortedBy { it.top }
        val body = boxes.filter { !it.category.isHeaderFooterClass }
        if (body.isEmpty()) {
            return (headers + footers).onEachIndexed { i, b -> b.readingOrder = i }
        }

        val safeW = max(1, pageWidth)
        val midX = safeW * 0.5f

        // Partition body into full-width barriers vs narrow column candidates
        val fullWidth = mutableListOf<LayoutBoundingBox>()
        val narrow = mutableListOf<LayoutBoundingBox>()
        for (b in body) {
            val crossesCenterSignificantly = b.left < safeW * 0.42f && b.right > safeW * 0.58f
            val isBarrier = b.width > safeW * 0.62f ||
                (b.category.isHeadingClass && b.width > safeW * 0.50f) ||
                b.category.isTableClass ||
                crossesCenterSignificantly
            if (isBarrier) {
                b.columnIndex = 0
                fullWidth.add(b)
            } else {
                narrow.add(b)
            }
        }
        fullWidth.sortBy { it.top }

        // Helper ordering a horizontal band via classic XY-cut: first split across full-width horizontal
        // whitespace valleys (so stacked sections like Amount in Words -> Signatory -> Payment Footer stay
        // in true top-to-bottom order), then order genuinely side-by-side left/right columns within each sub-band!
        fun orderSingleBand(bandBoxes: List<LayoutBoundingBox>): List<LayoutBoundingBox> {
            if (bandBoxes.size <= 1) {
                bandBoxes.forEach { it.columnIndex = 0 }
                return bandBoxes.sortedBy { it.top }
            }
            val leftCol = mutableListOf<LayoutBoundingBox>()
            val rightCol = mutableListOf<LayoutBoundingBox>()
            for (b in bandBoxes) {
                if (b.centerX < midX) {
                    b.columnIndex = 0
                    leftCol.add(b)
                } else {
                    b.columnIndex = 1
                    rightCol.add(b)
                }
            }
            if (leftCol.isEmpty() || rightCol.isEmpty()) {
                bandBoxes.forEach { it.columnIndex = 0 }
                return bandBoxes.sortedWith(compareBy<LayoutBoundingBox> { it.top }.thenBy { it.left })
            }
            // Confirm genuine vertical gutter (left column boxes don't deeply overlap right column boxes in X)
            val leftMaxRight = leftCol.maxOf { it.right }
            val rightMinLeft = rightCol.minOf { it.left }
            val hasCleanGutter = rightMinLeft >= leftMaxRight - (safeW * 0.04f)
            return if (hasCleanGutter) {
                leftCol.sortedBy { it.top } + rightCol.sortedBy { it.top }
            } else {
                bandBoxes.forEach { it.columnIndex = 0 }
                bandBoxes.sortedWith(compareBy<LayoutBoundingBox> { it.top }.thenBy { it.left })
            }
        }

        fun orderBand(bandBoxes: List<LayoutBoundingBox>): List<LayoutBoundingBox> {
            if (bandBoxes.size <= 1) return orderSingleBand(bandBoxes)
            val sortedY = bandBoxes.sortedBy { it.top }
            val subBands = mutableListOf<MutableList<LayoutBoundingBox>>()
            var currentSub = mutableListOf(sortedY.first())
            var currentMaxBottom = sortedY.first().bottom
            val minValleyPx = max(14, (pageHeight * 0.008f).roundToInt())
            for (k in 1 until sortedY.size) {
                val b = sortedY[k]
                // Full-width horizontal whitespace valley across BOTH columns -> start a new vertical sub-band!
                if (b.top > currentMaxBottom + minValleyPx) {
                    val leftInCur = currentSub.any { it.centerX < midX }
                    val rightInCur = currentSub.any { it.centerX >= midX }
                    // Keep cohesive multi-block 2-column sections (like Seller/Billing/Shipping) together when valley is small
                    val bigValley = (b.top - currentMaxBottom) > max(48, (pageHeight * 0.025f).roundToInt())
                    if (!(leftInCur && rightInCur) || bigValley) {
                        subBands.add(currentSub)
                        currentSub = mutableListOf(b)
                        currentMaxBottom = b.bottom
                        continue
                    }
                }
                currentSub.add(b)
                if (b.bottom > currentMaxBottom) currentMaxBottom = b.bottom
            }
            subBands.add(currentSub)
            return subBands.flatMap { orderSingleBand(it) }
        }

        val orderedBody = mutableListOf<LayoutBoundingBox>()
        val consumedNarrow = BooleanArray(narrow.size)

        // Emit bands interleaved cleanly between full-width barriers (never dropping boxes beside a barrier to tailBand!)
        for (barrier in fullWidth) {
            val bandAbove = mutableListOf<LayoutBoundingBox>()
            for (idx in narrow.indices) {
                if (!consumedNarrow[idx] && narrow[idx].centerY < barrier.top) {
                    bandAbove.add(narrow[idx])
                    consumedNarrow[idx] = true
                }
            }
            orderedBody.addAll(orderBand(bandAbove))
            orderedBody.add(barrier)
        }

        // Remaining narrow boxes below the final barrier (or on pages with no barriers)
        val tailBand = mutableListOf<LayoutBoundingBox>()
        for (idx in narrow.indices) {
            if (!consumedNarrow[idx]) {
                tailBand.add(narrow[idx])
            }
        }
        orderedBody.addAll(orderBand(tailBand))

        val result = headers + orderedBody + footers
        for ((index, box) in result.withIndex()) {
            box.readingOrder = index
        }
        return result
    } // Close orderMultiColumnBands
} // Close DocxLayoutGeometry
