package com.example.scanocr.conversion // Declare conversion package for pure-JVM Word layout geometry algorithms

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
    val confidence: Float = 0.85f // OCR recognition confidence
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
    val hasVisibleBorders: Boolean = true // Physical ruling lines confirmed on page image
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
    val hasVisibleBorders: Boolean // Whether table should render visible grid borders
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
        val columns = (0 until numCols).map { c -> ColumnInterval(xs[c], max(xs[c] + 1, xs[c + 1])) }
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

        // Drop completely empty trailing/leading border rows if OpenCV detected outer margin lines
        val nonEmptyRows = cells.map { row ->
            row.map { cellLines -> cellLines.sortedWith(compareBy<TextLineBox> { it.top }.thenBy { it.left }) }
        }.filter { row -> row.any { it.isNotEmpty() } }

        val finalRows = if (nonEmptyRows.isNotEmpty()) nonEmptyRows else cells.map { r -> r.map { it.toList() } }
        return AlignedTableGrid(finalRows, columns, grid.hasVisibleBorders)
    } // Close assignLinesToRuledGrid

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
                b.category.isHeadingClass ||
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

        // Helper ordering a horizontal band of narrow boxes into true left-then-right columns
        fun orderBand(bandBoxes: List<LayoutBoundingBox>): List<LayoutBoundingBox> {
            if (bandBoxes.size <= 1) return bandBoxes.sortedBy { it.top }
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
                return bandBoxes.sortedWith(compareBy<LayoutBoundingBox> { it.top }.thenBy { it.left })
            }
            // Confirm genuine vertical gutter (left column boxes don't deeply overlap right column boxes in X)
            val leftMaxRight = leftCol.maxOf { it.right }
            val rightMinLeft = rightCol.minOf { it.left }
            val hasCleanGutter = rightMinLeft >= leftMaxRight - (safeW * 0.04f)
            return if (hasCleanGutter) {
                leftCol.sortedBy { it.top } + rightCol.sortedBy { it.top }
            } else {
                bandBoxes.sortedWith(compareBy<LayoutBoundingBox> { it.top }.thenBy { it.left })
            }
        }

        val orderedBody = mutableListOf<LayoutBoundingBox>()
        val consumedNarrow = BooleanArray(narrow.size)

        // Emit bands interleaved cleanly between full-width barriers
        var prevBarrierBottom = Int.MIN_VALUE
        for (barrier in fullWidth) {
            val bandAbove = mutableListOf<LayoutBoundingBox>()
            for (idx in narrow.indices) {
                if (!consumedNarrow[idx] && narrow[idx].centerY >= prevBarrierBottom && narrow[idx].centerY < barrier.top) {
                    bandAbove.add(narrow[idx])
                    consumedNarrow[idx] = true
                }
            }
            orderedBody.addAll(orderBand(bandAbove))
            orderedBody.add(barrier)
            prevBarrierBottom = barrier.bottom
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
