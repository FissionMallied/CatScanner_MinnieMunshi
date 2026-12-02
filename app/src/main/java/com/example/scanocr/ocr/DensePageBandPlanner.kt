package com.example.scanocr.ocr // Dedicated OCR utilities package

import kotlin.math.abs // Distance to ideal cut target
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards
import kotlin.math.roundToInt // Pixel coordinate rounding

/**
 * Horizontal slice of a dense scanned page (`[topPx, bottomPx)` with overlap padding)
 * strictly cut along whitespace gaps outside tables and figures so tiny Devanagari matras
 * stay `>= 22 px` tall inside ML Kit / Vision encoders.
 */
data class HorizontalBand( // Overlapping horizontal band slice for dense-page high-clarity OCR
    val index: Int,
    val topPx: Int,
    val bottomPx: Int
) {
    val height: Int get() = max(0, bottomPx - topPx)
} // Close HorizontalBand

/**
 * Pure-JVM **Dense-Page Safe Whitespace Band Slicer** ported from `PdfOcrWordStudio` (`plan_bands`):
 * - Evaluates effective glyph height after encoder scaling (`medianLineH * (encoderMaxDim / max(W, H))`).
 * - Activates ONLY on genuinely dense pages (`scaledLineH < 22 px` for Indic / `< 17 px` for Latin,
 *   or `> 55` lines).
 * - Places cuts strictly inside horizontal whitespace gaps **outside all `tableBoxes` and `figureBoxes`**
 *   with `24 px` overlap padding so top/bottom Devanagari matras are never clipped at band seams.
 */
object DensePageBandPlanner { // Pure-JVM dense-page horizontal band planner (100% unit-testable)

    const val MIN_SCALED_INDIC_LINE_PX = 22f // Indic matras & nuktas need >= 22 px inside vision encoder
    const val MIN_SCALED_LATIN_LINE_PX = 17f // Latin small print needs >= 17 px
    const val DENSE_LINE_COUNT_THRESHOLD = 42 // Dense invoices/tables (>= 42 lines) benefit from banding
    const val BAND_OVERLAP_PX = 24 // Overlap padding so edge glyphs never clip across cuts

    fun planBands( // Plan 2-3 safe overlapping horizontal bands for dense small-font pages
        lineBoxes: List<BoxBounds>,
        tableBoxes: List<BoxBounds>,
        figureBoxes: List<BoxBounds>,
        imgW: Int,
        imgH: Int,
        encoderMaxDim: Int = 1280,
        isIndic: Boolean = true
    ): List<HorizontalBand> {
        if (lineBoxes.size < 12 || imgW <= 0 || imgH <= 0) return emptyList()

        val heights = lineBoxes.map { it.height }.filter { it >= 6 }.sorted()
        val refH = if (heights.isNotEmpty()) heights[heights.size / 2].toFloat() else 36f
        val fullScale = encoderMaxDim.toFloat() / max(1, max(imgW, imgH)).toFloat()
        val scaledLineH = refH * fullScale
        val minScaledH = if (isIndic) MIN_SCALED_INDIC_LINE_PX else MIN_SCALED_LATIN_LINE_PX

        // Comfortably sized moderate pages need zero slicing
        if (scaledLineH >= minScaledH && lineBoxes.size <= DENSE_LINE_COUNT_THRESHOLD) {
            return emptyList()
        }

        val desiredBands = if (scaledLineH >= (minScaledH - 6f) && lineBoxes.size <= 90) 2 else 3

        // Collect all vertical occupied spans (lines + protected tables + protected figures)
        val spans = ArrayList<Pair<Int, Int>>(lineBoxes.size + tableBoxes.size + figureBoxes.size)
        for (b in lineBoxes) spans.add(Pair(b.top, b.bottom))
        for (t in tableBoxes) spans.add(Pair(t.top, t.bottom))
        for (f in figureBoxes) spans.add(Pair(f.top, f.bottom))
        spans.sortBy { it.first }

        // Find genuine horizontal whitespace gaps between occupied spans
        val minGapPx = max(4f, refH * 0.25f)
        val gaps = mutableListOf<Float>()
        var reach: Int? = null
        for ((y0, y1) in spans) {
            val prevReach = reach
            if (prevReach != null && (y0 - prevReach) > minGapPx) {
                gaps.add((prevReach + y0) * 0.5f)
            }
            reach = if (prevReach == null) y1 else max(prevReach, y1)
        }
        if (gaps.isEmpty()) return emptyList()

        // Protected intervals that cuts must NEVER slice through
        val protectedZones = tableBoxes + figureBoxes
        val safeGaps = gaps.filter { g ->
            protectedZones.none { z -> g >= z.top && g <= z.bottom }
        }
        if (safeGaps.isEmpty()) return emptyList()

        val cuts = mutableListOf<Float>()
        for (k in 1 until desiredBands) {
            val target = k * imgH.toFloat() / desiredBands.toFloat()
            val bestGap = safeGaps.minByOrNull { g -> abs(g - target) } ?: continue
            val withinTarget = abs(bestGap - target) < imgH * 0.18f
            val farFromPrev = cuts.isEmpty() || (bestGap - cuts.last()) > imgH * 0.15f
            if (withinTarget && farFromPrev) {
                cuts.add(bestGap)
            }
        }
        if (cuts.isEmpty()) return emptyList()

        val edges = listOf(0f) + cuts + listOf(imgH.toFloat())
        return (0 until edges.size - 1).map { i ->
            val top = (edges[i] - if (i > 0) BAND_OVERLAP_PX else 0).roundToInt().coerceIn(0, imgH - 1)
            val bottom = (edges[i + 1] + if (i + 1 < edges.size - 1) BAND_OVERLAP_PX else 0).roundToInt().coerceIn(top + 1, imgH)
            HorizontalBand(index = i, topPx = top, bottomPx = bottom)
        }
    } // Close planBands
} // Close DensePageBandPlanner
