package com.example.scanocr.conversion // Declare conversion package for OpenCV table & figure layout detection

import android.graphics.Bitmap // Android Bitmap for OpenCV Mat conversion
import android.graphics.Rect // Android Rect for pixel bounding boxes
import org.opencv.android.Utils // OpenCV Android Bitmap <-> Mat converter
import org.opencv.core.Core // OpenCV bitwise ops and projections
import org.opencv.core.Mat // OpenCV matrix container
import org.opencv.core.MatOfPoint // OpenCV contour point list
import org.opencv.core.Size // OpenCV morphological kernel dimensions
import org.opencv.imgproc.Imgproc // OpenCV adaptive threshold, morphology, and contour extraction
import kotlin.math.abs // Coordinate merging tolerance
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards

/**
 * OpenCV morphological layout analyzer detecting:
 * 1. Physical ruled tables with exact horizontal (`horizontalYs`) and vertical (`verticalXs`) grid
 *    coordinates so `PdfLayoutReconstructor` populates real OOXML table cells accurately.
 * 2. Genuine non-text visual figures, hand-drawn diagrams, maps (e.g., land survey sketches), and
 *    stamps/seals by masking out OCR text regions and clustering remaining drawing strokes.
 *
 * All native OpenCV calls are guarded so host JVM unit tests or devices without OpenCV loaded
 * degrade gracefully to safe defaults without crashing.
 */
object OpenCvTableAndFigureDetector { // OpenCV-backed physical table grid & non-text figure detector

    private const val MAX_ANALYSIS_LONG_SIDE = 1600 // Downscale huge scans for <30ms OpenCV morphology

    /**
     * Detects physically ruled tables on [bitmap] using OpenCV adaptive thresholding plus
     * horizontal and vertical morphological opening kernels, returning exact pixel grid coordinates.
     */
    fun detectRuledTables(bitmap: Bitmap?): List<RuledTableGrid> { // Extract ruled table grids with exact row/column coordinates
        if (bitmap == null || bitmap.isRecycled || bitmap.width < 120 || bitmap.height < 120) return emptyList()
        return try {
            val origW = bitmap.width
            val origH = bitmap.height
            val longSide = max(origW, origH)
            val scale = if (longSide > MAX_ANALYSIS_LONG_SIDE) MAX_ANALYSIS_LONG_SIDE.toFloat() / longSide else 1f
            val workBmp = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    max(1, (origW * scale).toInt()),
                    max(1, (origH * scale).toInt()),
                    true
                )
            } else {
                bitmap
            }

            val rgba = Mat()
            val gray = Mat()
            val bin = Mat()
            val horizMask = Mat()
            val vertMask = Mat()
            val gridMask = Mat()
            val hKernel = Mat()
            val vKernel = Mat()
            val closeKernel = Mat()
            val hierarchy = Mat()
            val contours = ArrayList<MatOfPoint>()

            try {
                Utils.bitmapToMat(workBmp, rgba)
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.adaptiveThreshold(
                    gray,
                    bin,
                    255.0,
                    Imgproc.ADAPTIVE_THRESH_MEAN_C,
                    Imgproc.THRESH_BINARY_INV,
                    15,
                    10.0
                )

                val w = bin.cols()
                val h = bin.rows()
                // Kernels long enough to suppress Devanagari shirorekha headers & character stems while keeping real table rules
                val horizLen = max(40, w / 16)
                val vertLen = max(40, h / 20)

                val hk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(horizLen.toDouble(), 1.0))
                val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, vertLen.toDouble()))
                hk.copyTo(hKernel)
                vk.copyTo(vKernel)
                hk.release()
                vk.release()

                // Bridge tiny 1..5px scan/photocopy breaks along thin ruling lines before morphological line opening
                val hBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 1.0))
                val vBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 9.0))
                val binH = Mat()
                val binV = Mat()
                try {
                    Imgproc.morphologyEx(bin, binH, Imgproc.MORPH_CLOSE, hBridge)
                    Imgproc.morphologyEx(bin, binV, Imgproc.MORPH_CLOSE, vBridge)
                    Imgproc.morphologyEx(binH, horizMask, Imgproc.MORPH_OPEN, hKernel)
                    Imgproc.morphologyEx(binV, vertMask, Imgproc.MORPH_OPEN, vKernel)
                } finally {
                    hBridge.release()
                    vBridge.release()
                    binH.release()
                    binV.release()
                }
                Core.bitwise_or(horizMask, vertMask, gridMask)

                // Gently connect tiny scan breaks at corners
                val ck = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
                ck.copyTo(closeKernel)
                ck.release()
                Imgproc.dilate(gridMask, gridMask, closeKernel)

                Imgproc.findContours(gridMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

                val invScale = 1f / scale
                val grids = mutableListOf<RuledTableGrid>()

                for (contour in contours) {
                    val r = Imgproc.boundingRect(contour)
                    contour.release()
                    // Must cover a meaningful table footprint (avoid small boxed stamps or page borders)
                    if (r.width < w * 0.25f || r.height < h * 0.08f) continue
                    if (r.width > w * 0.96f && r.height > h * 0.94f) continue // Skip outer decorative page frame

                    // Extract horizontal line Y peaks inside this candidate contour
                    val hSub = horizMask.submat(r)
                    val vSub = vertMask.submat(r)
                    val localYs = extractLinePositions(hSub, isHorizontal = true, minCoverageRatio = 0.35f)
                    val localXs = extractLinePositions(vSub, isHorizontal = false, minCoverageRatio = 0.35f)
                    hSub.release()
                    vSub.release()

                    // Genuine ruled table requires at least 2 horizontal + 2 vertical lines (or >=3 horizontal + >=1 internal vertical)
                    val hasGrid = (localYs.size >= 2 && localXs.size >= 2) || (localYs.size >= 3 && localXs.size >= 1)
                    if (!hasGrid) continue

                    // Ensure outer boundaries are included in grid coordinates
                    val ysWithBounds = ensureBoundaryCoords(localYs, 0, r.height, mergeTol = max(8, r.height / 35))
                    val xsWithBounds = ensureBoundaryCoords(localXs, 0, r.width, mergeTol = max(8, r.width / 35))
                    if (ysWithBounds.size < 2 || xsWithBounds.size < 2) continue

                    val origLeft = ((r.x) * invScale).toInt().coerceIn(0, origW - 1)
                    val origTop = ((r.y) * invScale).toInt().coerceIn(0, origH - 1)
                    val origRight = ((r.x + r.width) * invScale).toInt().coerceIn(origLeft + 1, origW)
                    val origBottom = ((r.y + r.height) * invScale).toInt().coerceIn(origTop + 1, origH)

                    grids.add(
                        RuledTableGrid(
                            left = origLeft,
                            top = origTop,
                            right = origRight,
                            bottom = origBottom,
                            horizontalYs = ysWithBounds.map { ((r.y + it) * invScale).toInt().coerceIn(origTop, origBottom) },
                            verticalXs = xsWithBounds.map { ((r.x + it) * invScale).toInt().coerceIn(origLeft, origRight) },
                            hasVisibleBorders = true
                        )
                    )
                }

                grids.sortedBy { it.top }
            } finally {
                rgba.release()
                gray.release()
                bin.release()
                horizMask.release()
                vertMask.release()
                gridMask.release()
                hKernel.release()
                vKernel.release()
                closeKernel.release()
                hierarchy.release()
                if (workBmp !== bitmap && !workBmp.isRecycled) workBmp.recycle()
            }
        } catch (_: Throwable) {
            // OpenCV native library unavailable (e.g., host JVM tests)
            emptyList()
        }
    } // Close detectRuledTables

    /**
     * Fast OpenCV check verifying whether physical ruling borders exist inside [rect] on [bitmap].
     * Returns `null` when OpenCV is unavailable so callers can fall back cleanly.
     */
    fun hasVisibleGridLinesOpenCv(bitmap: Bitmap?, rect: Rect): Boolean? { // Fast morphological ruling check
        if (bitmap == null || bitmap.isRecycled) return false
        val l = rect.left.coerceIn(0, bitmap.width - 1)
        val t = rect.top.coerceIn(0, bitmap.height - 1)
        val r = rect.right.coerceIn(l + 1, bitmap.width)
        val b = rect.bottom.coerceIn(t + 1, bitmap.height)
        val w = r - l
        val h = b - t
        if (w < 30 || h < 30) return false

        return try {
            val crop = Bitmap.createBitmap(bitmap, l, t, w, h)
            val rgba = Mat()
            val gray = Mat()
            val bin = Mat()
            val hMask = Mat()
            val vMask = Mat()
            try {
                Utils.bitmapToMat(crop, rgba)
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.adaptiveThreshold(gray, bin, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 15, 10.0)
                val hk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(max(25, w / 4).toDouble(), 1.0))
                val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, max(25, h / 4).toDouble()))
                try {
                    Imgproc.morphologyEx(bin, hMask, Imgproc.MORPH_OPEN, hk)
                    Imgproc.morphologyEx(bin, vMask, Imgproc.MORPH_OPEN, vk)
                } finally {
                    hk.release()
                    vk.release()
                }
                val hLines = extractLinePositions(hMask, isHorizontal = true, minCoverageRatio = 0.35f)
                val vLines = extractLinePositions(vMask, isHorizontal = false, minCoverageRatio = 0.35f)
                (hLines.size >= 2 && vLines.size >= 1) || hLines.size >= 3
            } finally {
                rgba.release()
                gray.release()
                bin.release()
                hMask.release()
                vMask.release()
                if (!crop.isRecycled) crop.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    } // Close hasVisibleGridLinesOpenCv

    /**
     * Detects genuine non-text visual figures, hand-drawn diagrams, land survey maps, and institutional
     * graphics on [bitmap] by masking out OCR text bounding boxes and ruled tables, then locating
     * substantial connected drawing clusters.
     */
    fun detectNonTextFigureRegions( // Locate maps, drawings, and diagrams to crop & embed in editable Word docs
        bitmap: Bitmap?,
        textBoxes: List<Rect>,
        tableBoxes: List<Rect> = emptyList()
    ): List<LayoutBoundingBox> {
        if (bitmap == null || bitmap.isRecycled || bitmap.width < 200 || bitmap.height < 200) return emptyList()
        return try {
            val origW = bitmap.width
            val origH = bitmap.height
            val longSide = max(origW, origH)
            val scale = if (longSide > 1200) 1200f / longSide else 1f
            val workW = max(1, (origW * scale).toInt())
            val workH = max(1, (origH * scale).toInt())
            val workBmp = if (scale < 0.99f) Bitmap.createScaledBitmap(bitmap, workW, workH, true) else bitmap

            val rgba = Mat()
            val gray = Mat()
            val ink = Mat()
            val closed = Mat()
            val hierarchy = Mat()
            val contours = ArrayList<MatOfPoint>()

            try {
                Utils.bitmapToMat(workBmp, rgba)
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.adaptiveThreshold(
                    gray,
                    ink,
                    255.0,
                    Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                    Imgproc.THRESH_BINARY_INV,
                    21,
                    12.0
                )

                // Erase noisy outer 2% page-edge shadow borders
                val borderX = max(6, (workW * 0.02f).toInt())
                val borderY = max(6, (workH * 0.02f).toInt())
                ink.rowRange(0, borderY).setTo(org.opencv.core.Scalar(0.0))
                ink.rowRange(workH - borderY, workH).setTo(org.opencv.core.Scalar(0.0))
                ink.colRange(0, borderX).setTo(org.opencv.core.Scalar(0.0))
                ink.colRange(workW - borderX, workW).setTo(org.opencv.core.Scalar(0.0))

                // Mask out all OCR text boxes (with slight padding) & table regions so only non-text graphics remain
                val padPx = max(6, (workW * 0.006f).toInt())
                for (box in textBoxes + tableBoxes) {
                    val x1 = ((box.left * scale).toInt() - padPx).coerceIn(0, workW - 1)
                    val y1 = ((box.top * scale).toInt() - padPx).coerceIn(0, workH - 1)
                    val x2 = ((box.right * scale).toInt() + padPx).coerceIn(x1 + 1, workW)
                    val y2 = ((box.bottom * scale).toInt() + padPx).coerceIn(y1 + 1, workH)
                    ink.submat(y1, y2, x1, x2).setTo(org.opencv.core.Scalar(0.0))
                }

                // Remove isolated scan speckles, then bridge drawing strokes into cohesive diagram regions
                val openK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
                val closeK = Imgproc.getStructuringElement(
                    Imgproc.MORPH_RECT,
                    Size(max(18, workW / 35).toDouble(), max(18, workH / 45).toDouble())
                )
                try {
                    Imgproc.morphologyEx(ink, closed, Imgproc.MORPH_OPEN, openK)
                    Imgproc.morphologyEx(closed, closed, Imgproc.MORPH_CLOSE, closeK)
                } finally {
                    openK.release()
                    closeK.release()
                }

                Imgproc.findContours(closed, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                val invScale = 1f / scale
                val pageArea = workW.toDouble() * workH.toDouble()
                val figures = mutableListOf<LayoutBoundingBox>()

                for (contour in contours) {
                    val r = Imgproc.boundingRect(contour)
                    contour.release()

                    val areaRatio = (r.width.toDouble() * r.height.toDouble()) / pageArea
                    val aspect = r.width.toDouble() / r.height.toDouble().coerceAtLeast(1.0)
                    val touchesOuterBorder = r.x <= borderX + 6 ||
                        r.y <= borderY + 6 ||
                        (r.x + r.width) >= (workW - borderX - 6) ||
                        (r.y + r.height) >= (workH - borderY - 6)

                    // Reject desk/bedsheet photo margins, full-height edge strips, and oversized page wraps
                    if (touchesOuterBorder) continue
                    if (r.width < workW * 0.14f || r.height < workH * 0.08f) continue
                    if (r.height > workH * 0.72f || areaRatio < 0.025 || areaRatio > 0.55) continue
                    if (aspect > 4.2 || aspect < 0.24) continue

                    // Check actual ink density inside unclosed ink mask to reject empty shadow bands
                    val inkSub = ink.submat(r)
                    val nonZero = Core.countNonZero(inkSub)
                    inkSub.release()
                    val inkDensity = nonZero.toDouble() / (r.width.toDouble() * r.height.toDouble()).coerceAtLeast(1.0)
                    if (inkDensity < 0.020 || inkDensity > 0.55) continue

                    // Skip regions overlapping significant OCR text (true diagrams/maps live in non-text zones)
                    val origRect = Rect(
                        (r.x * invScale).toInt().coerceIn(0, origW - 1),
                        (r.y * invScale).toInt().coerceIn(0, origH - 1),
                        ((r.x + r.width) * invScale).toInt().coerceIn(1, origW),
                        ((r.y + r.height) * invScale).toInt().coerceAtLeast(1).coerceAtMost(origH)
                    )
                    val textOverlapArea = textBoxes.sumOf { tb ->
                        val ox = max(0, min(origRect.right, tb.right) - max(origRect.left, tb.left))
                        val oy = max(0, min(origRect.bottom, tb.bottom) - max(origRect.top, tb.top))
                        ox.toLong() * oy.toLong()
                    }
                    val origArea = origRect.width().toLong() * origRect.height().toLong()
                    if (origArea > 0 && textOverlapArea.toDouble() / origArea.toDouble() > 0.22) continue

                    figures.add(LayoutBoundingBox(origRect, LayoutCategory.FIGURE, confidence = 0.85f))
                }

                // Cap to top 3 largest non-overlapping figure regions per page
                figures.sortedByDescending { it.width.toLong() * it.height.toLong() }
                    .take(3)
                    .sortedBy { it.top }
            } finally {
                rgba.release()
                gray.release()
                ink.release()
                closed.release()
                hierarchy.release()
                if (workBmp !== bitmap && !workBmp.isRecycled) workBmp.recycle()
            }
        } catch (_: Throwable) {
            emptyList()
        }
    } // Close detectNonTextFigureRegions

    /**
     * Projects a binary horizontal-line or vertical-line mask along its axis and extracts merged peak coordinates.
     */
    private fun extractLinePositions(
        mask: Mat,
        isHorizontal: Boolean,
        minCoverageRatio: Float
    ): List<Int> {
        val rows = mask.rows()
        val cols = mask.cols()
        if (rows <= 0 || cols <= 0) return emptyList()

        val dim = if (isHorizontal) rows else cols
        val span = if (isHorizontal) cols else rows
        val threshold = (span * minCoverageRatio).toInt().coerceAtLeast(10)
        val rawHits = mutableListOf<Int>()

        for (i in 0 until dim) {
            val slice = if (isHorizontal) mask.row(i) else mask.col(i)
            val count = Core.countNonZero(slice)
            slice.release()
            if (count >= threshold) {
                rawHits.add(i)
            }
        }
        if (rawHits.isEmpty()) return emptyList()

        // Collapse thick multi-pixel lines into single centered coordinates
        val mergeGap = max(6, dim / 60)
        val merged = mutableListOf<Int>()
        var groupStart = rawHits[0]
        var groupEnd = rawHits[0]
        for (idx in 1 until rawHits.size) {
            val pos = rawHits[idx]
            if (pos - groupEnd <= mergeGap) {
                groupEnd = pos
            } else {
                merged.add((groupStart + groupEnd) / 2)
                groupStart = pos
                groupEnd = pos
            }
        }
        merged.add((groupStart + groupEnd) / 2)
        return merged
    } // Close extractLinePositions

    private fun ensureBoundaryCoords(coords: List<Int>, start: Int, end: Int, mergeTol: Int): List<Int> {
        val sorted = coords.sorted().toMutableList()
        if (sorted.isEmpty() || abs(sorted.first() - start) > mergeTol) {
            sorted.add(0, start)
        }
        if (abs(sorted.last() - end) > mergeTol) {
            sorted.add(end)
        }
        return sorted
    } // Close ensureBoundaryCoords
} // Close OpenCvTableAndFigureDetector
