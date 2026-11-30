package com.example.scanocr.ocr // Declare dedicated on-device OCR utilities package

import kotlin.math.max // Import max for long-side dimension calculation
import kotlin.math.min // Import min for safe pixel budget clamping
import kotlin.math.roundToInt // Import roundToInt for exact integer pixel dimensions
import kotlin.math.sqrt // Import sqrt for proportional pixel-cap scaling

/**
 * Computes optimal rasterization dimensions for Android PdfRenderer pages prior to OCR.
 *
 * Many phone-scanned PDFs (e.g., 4x6 inch / 288x432 pt pages wrapping 12-24MP camera photos)
 * use small PDF point dimensions. Naive `page.width * 2` rendering produces ~576x864 px bitmaps
 * where small Devanagari glyphs collapse to 6-9 px height and become unreadable.
 *
 * PdfRenderSizer scales the page so its longer edge targets ~2800 px (~300 DPI for A4),
 * while strictly capping both long edge and total pixel count to prevent OOM on Android devices.
 */
object PdfRenderSizer { // Singleton helper computing safe high-DPI PDF render dimensions

    const val DEFAULT_TARGET_LONG_SIDE_PX = 2800 // Target ~300 DPI long side for crisp Devanagari matras
    const val DEFAULT_MAX_LONG_SIDE_PX = 3200 // Hard upper bound on any single bitmap dimension
    const val DEFAULT_MAX_PIXELS = 9_500_000 // ~38 MB max ARGB_8888 bitmap allocation safety ceiling
    private const val MIN_SCALE = 2.0f // Never render below 2x native PDF points for vector sharpness
    private const val MAX_SCALE = 8.0f // Prevent extreme upscaling on tiny stamp-sized PDF pages

    /**
     * Returns a Pair(widthPx, heightPx) suitable for PdfRenderer.Page.render().
     */
    fun computeOcrRenderSize( // Compute crisp, OOM-safe pixel dimensions for a PDF page
        pageWidthPt: Int, // Native PdfRenderer.Page.width in 1/72-inch points
        pageHeightPt: Int, // Native PdfRenderer.Page.height in 1/72-inch points
        targetLongSidePx: Int = DEFAULT_TARGET_LONG_SIDE_PX, // Desired long-edge pixel length
        maxLongSidePx: Int = DEFAULT_MAX_LONG_SIDE_PX, // Maximum allowed long-edge pixel length
        maxPixels: Int = DEFAULT_MAX_PIXELS // Maximum total pixel count (width * height)
    ): Pair<Int, Int> { // Return (widthPx, heightPx) both >= 1
        val safeW = pageWidthPt.coerceAtLeast(1) // Guard against degenerate zero/negative width
        val safeH = pageHeightPt.coerceAtLeast(1) // Guard against degenerate zero/negative height
        val longSide = max(safeW, safeH).toFloat() // Determine native longer edge in PDF points

        var scale = (targetLongSidePx.toFloat() / longSide).coerceIn(MIN_SCALE, MAX_SCALE) // Compute target DPI scale factor

        // Enforce maximum single-edge dimension bound
        if (longSide * scale > maxLongSidePx.toFloat()) { // Clamp if scale exceeds maxLongSidePx
            scale = maxLongSidePx.toFloat() / longSide // Reduce scale proportionally
        } // End maxLongSidePx check

        // Enforce total pixel budget to prevent ARGB_8888 OutOfMemoryError on wide/square pages
        val estimatedPixels = (safeW * scale).toDouble() * (safeH * scale).toDouble() // Estimate total pixel area
        if (estimatedPixels > maxPixels.toDouble()) { // Scale down uniformly if total area exceeds budget
            val areaFactor = sqrt(maxPixels.toDouble() / estimatedPixels).toFloat() // Compute uniform linear downscale factor
            scale *= min(1.0f, areaFactor) // Apply area cap
        } // End maxPixels budget check

        val outW = (safeW * scale).roundToInt().coerceAtLeast(1) // Compute final integer width
        val outH = (safeH * scale).roundToInt().coerceAtLeast(1) // Compute final integer height
        return Pair(outW, outH) // Return safe high-DPI render dimensions
    } // Close computeOcrRenderSize
} // Close PdfRenderSizer object
