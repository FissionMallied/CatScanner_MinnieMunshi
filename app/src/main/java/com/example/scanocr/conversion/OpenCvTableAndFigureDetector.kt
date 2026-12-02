package com.example.scanocr.conversion // Declare conversion package for OpenCV table & figure layout detection

import android.graphics.Bitmap // Android Bitmap for OpenCV Mat conversion
import android.graphics.Rect // Android Rect for pixel bounding boxes
import com.example.scanocr.ocr.BoxBounds // Pure-Kotlin bounding box geometry
import org.opencv.android.Utils // OpenCV Android Bitmap <-> Mat converter
import org.opencv.core.Core // OpenCV bitwise ops and projections
import org.opencv.core.CvType // OpenCV Mat data types
import org.opencv.core.Mat // OpenCV matrix container
import org.opencv.core.MatOfPoint // OpenCV contour point list
import org.opencv.core.Scalar // Constant scalars
import org.opencv.core.Size // OpenCV morphological kernel dimensions
import org.opencv.imgproc.Imgproc // OpenCV adaptive threshold, morphology, CC stats, HoughLinesP, HSV
import kotlin.math.abs // Coordinate merging tolerance & angle checks
import kotlin.math.atan2 // Diagonal stroke angle calculation
import kotlin.math.hypot // Hough segment Euclidean length
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards

/**
 * OpenCV non-text visual structure analyzer (STRICTLY layout/graphics — NEVER performs OCR!):
 * 1. Physical ruled tables with exact horizontal (`horizontalYs`), vertical (`verticalXs`), AND
 *    internal ruling-line discontinuity merged-cell spans (`cellMerges`: `gridSpan` / `vMerge`).
 * 2. **4-Signal Map, Diagram, Stamp & Figure Detector**:
 *    - Signal 1: Non-character large connected strokes (`connectedComponentsWithStats`, `>= 3.2x`
 *      median text height) on the UNMASKED ink image so labeled site maps are NEVER punched full
 *      of holes by text masking!
 *    - Signal 2: Diagonal & geometric strokes (`HoughLinesP` angles `12°..78°`) distinguishing maps,
 *      diagrams, arrows, and sketches from horizontal text lines.
 *    - Signal 3: HSV Color-Saturation channel (`S > 48, V < 235`) isolating blue/red/purple court
 *      stamps, notary seals, color photos, and colored maps even when stamped over black text!
 *    - Signal 4: Caption & map-keyword anchoring (`नजरी नक्शा`, `नक्शा`, `मानचित्र`, `Site Plan`,
 *      `Map`, `Figure`, `Diagram`, etc.) allowing up to `68%` internal text overlap for densely
 *      labeled maps (fixing the `textOverlap > 0.22` bug that rejected labeled maps!).
 *    - Fuses cleanly with native embedded PDF image/vector rects extracted by `PdfNativeGraphicsExtractor`.
 */
object OpenCvTableAndFigureDetector { // OpenCV-backed physical table grid & 4-signal map/figure detector

    private const val MAX_ANALYSIS_LONG_SIDE = 1600 // Downscale huge scans for <35ms OpenCV analysis

    /**
     * Detects physically ruled tables on [bitmap] using OpenCV adaptive thresholding plus
     * horizontal/vertical morphological line opening and internal divider coverage analysis for
     * horizontal (`gridSpan`) and vertical (`vMerge`) merged cells.
     */
    fun detectRuledTables(bitmap: Bitmap?): List<RuledTableGrid> { // Extract ruled table grids + merged cell spans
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
                    8.0
                )

                val w = bin.cols()
                val h = bin.rows()
                // Mask outer 3.5% photo border so dark desk edges cannot fuse into table borders
                val bMarginX = max(4, (w * 0.035f).toInt())
                val bMarginY = max(4, (h * 0.035f).toInt())
                bin.rowRange(0, bMarginY).setTo(Scalar(0.0))
                bin.rowRange(h - bMarginY, h).setTo(Scalar(0.0))
                bin.colRange(0, bMarginX).setTo(Scalar(0.0))
                bin.colRange(w - bMarginX, w).setTo(Scalar(0.0))

                // Horizontal kernel must exceed dense multi-word English/Devanagari lines (15% width); vertical kernel ignores tall glyphs
                val horizLen = max(80, (w * 0.15f).toInt())
                val vertLen = max(40, (h * 0.035f).toInt())

                val hk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(horizLen.toDouble(), 1.0))
                val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, vertLen.toDouble()))
                hk.copyTo(hKernel)
                vk.copyTo(vKernel)
                hk.release()
                vk.release()

                // Gentle 3x1 horizontal bridge & 1x5 vertical bridge prevent dense text lines from fusing into fake grid rules!
                val hBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 1.0))
                val vBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 5.0))
                val binH = Mat()
                val binV = Mat()
                val houghRules = Mat()
                try {
                    Imgproc.morphologyEx(bin, binH, Imgproc.MORPH_CLOSE, hBridge)
                    Imgproc.morphologyEx(bin, binV, Imgproc.MORPH_CLOSE, vBridge)
                    Imgproc.morphologyEx(binH, horizMask, Imgproc.MORPH_OPEN, hKernel)
                    Imgproc.morphologyEx(binV, vertMask, Imgproc.MORPH_OPEN, vKernel)

                    // Upgrade #5: Probabilistic Hough Line augmentation for faint/slightly-tilted (+/- 3.5 deg) photocopied table dividers
                    val minHLen = max(110.0, w * 0.20)
                    val minVLen = max(40.0, h * 0.032)
                    Imgproc.HoughLinesP(
                        bin,
                        houghRules,
                        1.0,
                        Math.PI / 180.0,
                        max(38, (min(w, h) * 0.042f).toInt()),
                        min(minHLen, minVLen),
                        8.0
                    )
                    for (hi in 0 until houghRules.rows()) {
                        val seg = houghRules.get(hi, 0) ?: continue
                        val x1 = seg[0]
                        val y1 = seg[1]
                        val x2 = seg[2]
                        val y2 = seg[3]
                        val dx = abs(x2 - x1)
                        val dy = abs(y2 - y1)
                        val segLen = hypot(dx, dy)
                        if (dx > 0.0 && dy <= dx * 0.055 && segLen >= minHLen) {
                            Imgproc.line(horizMask, org.opencv.core.Point(x1, y1), org.opencv.core.Point(x2, y2), Scalar(255.0), 2)
                        } else if (dy > 0.0 && dx <= dy * 0.065 && segLen >= minVLen) {
                            Imgproc.line(vertMask, org.opencv.core.Point(x1, y1), org.opencv.core.Point(x2, y2), Scalar(255.0), 2)
                        }
                    }
                } finally {
                    houghRules.release()
                    hBridge.release()
                    vBridge.release()
                    binH.release()
                    binV.release()
                }
                Core.bitwise_or(horizMask, vertMask, gridMask)

                val ck = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
                ck.copyTo(closeKernel)
                ck.release()
                Imgproc.dilate(gridMask, gridMask, closeKernel)

                Imgproc.findContours(gridMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

                val invScale = 1f / scale
                val grids = mutableListOf<RuledTableGrid>()

                for (contour in contours) {
                    val r = Imgproc.boundingRect(contour)
                    if (r.width < w * 0.25f || r.height < h * 0.08f) continue
                    if (r.width > w * 0.96f && r.height > h * 0.94f) continue

                    val hSub = horizMask.submat(r)
                    val vSub = vertMask.submat(r)
                    val rawLocalYs = extractLinePositions(hSub, isHorizontal = true, minCoverageRatio = 0.42f)
                    if (rawLocalYs.size < 2) {
                        hSub.release()
                        vSub.release()
                        continue
                    }

                    // Clamp strictly to actual physical top & bottom horizontal rules so stray vertical creases
                    // or legal margin lines sticking above/below the table NEVER create phantom giant rows!
                    var trimTop = rawLocalYs.first().coerceIn(0, r.height - 2)
                    var trimBot = rawLocalYs.last().coerceIn(trimTop + 1, r.height)

                    // Trim leading/trailing open non-tabular bands (e.g. court title banners or signature boxes
                    // enclosed inside outer borders) that lack real interior vertical column dividers!
                    if (rawLocalYs.size >= 3) {
                        val bandCount = rawLocalYs.size - 1
                        val bandHasInnerVert = BooleanArray(bandCount) { bIdx ->
                            val by0 = rawLocalYs[bIdx].coerceIn(0, r.height - 1)
                            val by1 = rawLocalYs[bIdx + 1].coerceIn(by0 + 1, r.height)
                            val bh = by1 - by0
                            if (bh < 10) false else {
                                val vBand = vSub.rowRange(by0, by1)
                                try {
                                    val bandXs = extractLinePositions(vBand, isHorizontal = false, minCoverageRatio = 0.32f)
                                    val innerCount = bandXs.count { it > r.width * 0.08f && it < r.width * 0.92f }
                                    // Compact merged header/TOTAL summary rows (<= 8% page height) are genuine table rows;
                                    // tall open banners/signatures (> 8% height) must have interior column dividers!
                                    when {
                                        bh <= h * 0.08f -> true
                                        bh > h * 0.35f -> innerCount >= 2
                                        else -> innerCount >= 1
                                    }
                                } finally {
                                    vBand.release()
                                }
                            }
                        }
                        val firstTabBand = bandHasInnerVert.indexOfFirst { it }
                        val lastTabBand = bandHasInnerVert.indexOfLast { it }
                        if (firstTabBand >= 0 && lastTabBand >= firstTabBand) {
                            trimTop = rawLocalYs[firstTabBand].coerceIn(0, r.height - 2)
                            trimBot = rawLocalYs[lastTabBand + 1].coerceIn(trimTop + 1, r.height)
                        }
                    }

                    // Clamp horizontally using the UNION of horizontal + vertical rules inside [trimTop..trimBot]
                    // so curved right-edge horizontal breaks NEVER chop off real right-hand vertical columns!
                    val clampedHBand = hSub.rowRange(trimTop, trimBot)
                    val clampedVBand = vSub.rowRange(trimTop, trimBot)
                    val clampedGridBand = Mat()
                    var trimLeft = 0
                    var trimRight = r.width
                    val colAny = Mat()
                    try {
                        Core.bitwise_or(clampedHBand, clampedVBand, clampedGridBand)
                        Core.reduce(clampedGridBand, colAny, 0, Core.REDUCE_MAX)
                        val colBytes = ByteArray(colAny.cols())
                        colAny.get(0, 0, colBytes)
                        val firstInkX = colBytes.indexOfFirst { it != 0.toByte() }
                        val lastInkX = colBytes.indexOfLast { it != 0.toByte() }
                        if (firstInkX >= 0 && lastInkX > firstInkX + 20) {
                            trimLeft = firstInkX.coerceIn(0, r.width - 2)
                            trimRight = (lastInkX + 1).coerceIn(trimLeft + 1, r.width)
                        }
                    } finally {
                        colAny.release()
                        clampedGridBand.release()
                        clampedVBand.release()
                        clampedHBand.release()
                    }

                    val effHeight = trimBot - trimTop
                    val effWidth = trimRight - trimLeft
                    if (effWidth < w * 0.22f || effHeight < h * 0.05f) {
                        hSub.release()
                        vSub.release()
                        continue
                    }

                    val effHSub = hSub.submat(trimTop, trimBot, trimLeft, trimRight)
                    val effVSub = vSub.submat(trimTop, trimBot, trimLeft, trimRight)
                    val localYs = extractLinePositions(effHSub, isHorizontal = true, minCoverageRatio = 0.56f)
                    val localXs = extractLinePositions(effVSub, isHorizontal = false, minCoverageRatio = 0.44f)

                    val hasInnerCol = localXs.any { it > effWidth * 0.10f && it < effWidth * 0.90f }
                    val hasInnerRow = localYs.any { it > effHeight * 0.14f && it < effHeight * 0.86f }
                    val hasGrid = (localYs.size >= 2 && localXs.size >= 2 && (hasInnerCol || localYs.size >= 3)) ||
                        (localYs.size >= 3 && hasInnerCol)
                    val spansPageFrameWithoutGrid = effWidth > w * 0.75f && effHeight > h * 0.45f && !hasInnerCol && localYs.size < 4 && !hasInnerRow
                    if (!hasGrid || spansPageFrameWithoutGrid) {
                        effHSub.release()
                        effVSub.release()
                        hSub.release()
                        vSub.release()
                        continue
                    }

                    val ysWithBounds = ensureBoundaryCoords(localYs, 0, effHeight, mergeTol = max(8, effHeight / 35))
                    val xsWithBounds = ensureBoundaryCoords(localXs, 0, effWidth, mergeTol = max(6, effWidth / 45))
                    if (ysWithBounds.size < 2 || xsWithBounds.size < 2) {
                        effHSub.release()
                        effVSub.release()
                        hSub.release()
                        vSub.release()
                        continue
                    }

                    // Detect horizontal & vertical merged cells from internal ruling discontinuities
                    val cellMerges = detectMergedCellsInGrid(effHSub, effVSub, ysWithBounds, xsWithBounds)
                    effHSub.release()
                    effVSub.release()
                    hSub.release()
                    vSub.release()

                    val effRX = r.x + trimLeft
                    val effRY = r.y + trimTop
                    val origLeft = (effRX * invScale).toInt().coerceIn(0, origW - 1)
                    val origTop = (effRY * invScale).toInt().coerceIn(0, origH - 1)
                    val origRight = ((effRX + effWidth) * invScale).toInt().coerceIn(origLeft + 1, origW)
                    val origBottom = ((effRY + effHeight) * invScale).toInt().coerceIn(origTop + 1, origH)

                    grids.add(
                        RuledTableGrid(
                            left = origLeft,
                            top = origTop,
                            right = origRight,
                            bottom = origBottom,
                            horizontalYs = ysWithBounds.map { ((effRY + it) * invScale).toInt().coerceIn(origTop, origBottom) },
                            verticalXs = xsWithBounds.map { ((effRX + it) * invScale).toInt().coerceIn(origLeft, origRight) },
                            hasVisibleBorders = true,
                            cellMerges = cellMerges
                        )
                    )
                }

                // 1. Discard enclosing outer photocopy/page-border frames that strictly wrap a smaller confirmed table grid
                val nonEnclosingGrids = grids.filter { outer ->
                    val outerArea = (outer.right - outer.left).toLong() * (outer.bottom - outer.top).toLong()
                    val outerBox = BoxBounds(outer.left, outer.top, outer.right, outer.bottom)
                    grids.none { inner ->
                        if (inner === outer) false else {
                            val innerArea = (inner.right - inner.left).toLong() * (inner.bottom - inner.top).toLong()
                            val innerBox = BoxBounds(inner.left, inner.top, inner.right, inner.bottom)
                            outerArea >= (innerArea * 1.65).toLong() &&
                                PageLayoutModel.intersectionOverMinArea(innerBox, outerBox) >= 0.85f
                        }
                    }
                }
                // 2. Deduplicate near-identical overlapping contours of the same physical table (keep more complete grid)
                val deduplicatedGrids = mutableListOf<RuledTableGrid>()
                for (cand in nonEnclosingGrids.sortedByDescending { (it.right - it.left).toLong() * (it.bottom - it.top).toLong() }) {
                    val cBox = BoxBounds(cand.left, cand.top, cand.right, cand.bottom)
                    val isDup = deduplicatedGrids.any { ex ->
                        val eBox = BoxBounds(ex.left, ex.top, ex.right, ex.bottom)
                        cBox.iou(eBox) >= 0.50f || PageLayoutModel.intersectionOverMinArea(cBox, eBox) >= 0.80f
                    }
                    if (!isDup) deduplicatedGrids.add(cand)
                }
                deduplicatedGrids.sortedBy { it.top }
            } finally {
                for (c in contours) c.release()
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
            emptyList()
        }
    } // Close detectRuledTables

    /**
     * Inspects internal vertical and horizontal divider line coverage along every cell boundary
     * in a ruled table submat and resolves rectangular `colSpan` / `rowSpan` merges.
     */
    private fun detectMergedCellsInGrid( // Detect missing internal grid dividers for merged Word cells
        hSub: Mat,
        vSub: Mat,
        ys: List<Int>,
        xs: List<Int>
    ): List<CellMergeSpan> {
        val numRows = ys.size - 1
        val numCols = xs.size - 1
        if (numRows < 1 || numCols < 1 || (numRows == 1 && numCols == 1)) return emptyList()

        val hasV = Array(numRows) { BooleanArray(max(0, numCols - 1)) { true } }
        val hasH = Array(max(0, numRows - 1)) { BooleanArray(numCols) { true } }
        val bandRadius = 4

        // Check internal vertical dividers between col c and col c+1 across each row r
        for (r in 0 until numRows) {
            val y1 = (ys[r] + 3).coerceIn(0, vSub.rows() - 1)
            val y2 = (ys[r + 1] - 3).coerceIn(y1 + 1, vSub.rows())
            val segLen = (y2 - y1).coerceAtLeast(1)
            if (segLen < 8) continue
            for (c in 0 until numCols - 1) {
                val xCenter = xs[c + 1]
                val x1 = (xCenter - bandRadius).coerceIn(0, vSub.cols() - 1)
                val x2 = (xCenter + bandRadius + 1).coerceIn(x1 + 1, vSub.cols())
                val strip = vSub.submat(y1, y2, x1, x2)
                val rowMax = Mat()
                try {
                    Core.reduce(strip, rowMax, 1, Core.REDUCE_MAX)
                    val coveredRows = Core.countNonZero(rowMax)
                    hasV[r][c] = (coveredRows.toFloat() / segLen.toFloat()) >= 0.24f
                } finally {
                    rowMax.release()
                    strip.release()
                }
            }
        }

        // Check internal horizontal dividers between row r and row r+1 across each col c
        for (r in 0 until numRows - 1) {
            val yCenter = ys[r + 1]
            val y1 = (yCenter - bandRadius).coerceIn(0, hSub.rows() - 1)
            val y2 = (yCenter + bandRadius + 1).coerceIn(y1 + 1, hSub.rows())
            for (c in 0 until numCols) {
                val x1 = (xs[c] + 3).coerceIn(0, hSub.cols() - 1)
                val x2 = (xs[c + 1] - 3).coerceIn(x1 + 1, hSub.cols())
                val segLen = (x2 - x1).coerceAtLeast(1)
                if (segLen < 8) continue
                val strip = hSub.submat(y1, y2, x1, x2)
                val colMax = Mat()
                try {
                    Core.reduce(strip, colMax, 0, Core.REDUCE_MAX)
                    val coveredCols = Core.countNonZero(colMax)
                    hasH[r][c] = (coveredCols.toFloat() / segLen.toFloat()) >= 0.24f
                } finally {
                    colMax.release()
                    strip.release()
                }
            }
        }

        // Guard header row (r == 0): if >= 50% of columns show a physical header bottom rule, never let a faded/curled edge vMerge body data into the header!
        if (numRows >= 2 && numCols >= 2) {
            val headerRuleHits = hasH[0].count { it }
            if (headerRuleHits * 2 >= numCols) {
                for (c in 0 until numCols) hasH[0][c] = true
            }
        }

        return DocxLayoutGeometry.computeMergedCellSpans(numRows, numCols, hasV, hasH)
    } // Close detectMergedCellsInGrid

    /**
     * Fast OpenCV check verifying whether physical ruling borders exist inside [rect] on [bitmap].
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
     * **4-Signal Map, Diagram, Stamp & Figure Detector**:
     * Detects labeled site maps (e.g. `Photo.pdf` Page 13), architectural sketches, hand-drawn
     * diagrams, color court stamps/seals, and photographs WITHOUT punching holes in labeled maps or
     * rejecting valid maps due to internal text labels!
     */
    fun detectNonTextFigureRegions( // 4-signal map, diagram, stamp & native-PDF figure detector
        bitmap: Bitmap?,
        textBoxes: List<Rect>,
        tableBoxes: List<Rect> = emptyList(),
        ocrTextLines: List<TextLineBox> = emptyList(),
        nativePdfFigureRects: List<Rect> = emptyList()
    ): List<LayoutBoundingBox> {
        val nativeFigures = nativePdfFigureRects.map { r ->
            LayoutBoundingBox(r, LayoutCategory.FIGURE, confidence = 0.96f)
        }
        if (bitmap == null || bitmap.isRecycled || bitmap.width < 200 || bitmap.height < 200) {
            return nativeFigures
        }

        return try {
            val origW = bitmap.width
            val origH = bitmap.height
            val longSide = max(origW, origH)
            val scale = if (longSide > 1200) 1200f / longSide else 1f
            val workW = max(1, (origW * scale).toInt())
            val workH = max(1, (origH * scale).toInt())
            val workBmp = if (scale < 0.99f) Bitmap.createScaledBitmap(bitmap, workW, workH, true) else bitmap

            // Estimate median character/line height in working scale to separate normal text glyphs from large drawing strokes
            val medianTextHOrig = if (ocrTextLines.isNotEmpty()) {
                val hs = ocrTextLines.map { it.height }.filter { it > 6 }.sorted()
                if (hs.isNotEmpty()) hs[hs.size / 2].toFloat() else (origH * 0.022f)
            } else if (textBoxes.isNotEmpty()) {
                val hs = textBoxes.map { it.height() }.filter { it in 8..(origH / 8) }.sorted()
                if (hs.isNotEmpty()) hs[hs.size / 2].toFloat() else (origH * 0.022f)
            } else {
                origH * 0.022f
            }
            val medianTextHWork = (medianTextHOrig * scale).coerceIn(10f, workH * 0.06f)

            // Collect caption/map-keyword anchors (e.g., "नजरी नक्शा", "Site Plan", "Figure 1")
            val captionAnchorRects = ocrTextLines
                .filter { DocxLayoutGeometry.isMapOrFigureCaptionLine(it.text) }
                .map { Rect(it.left, it.top, it.right, it.bottom) }

            val rgba = Mat()
            val rgb = Mat()
            val gray = Mat()
            val hsv = Mat()
            val ink = Mat()
            val largeStrokeMask = Mat.zeros(workH, workW, CvType.CV_8UC1)
            val colorMask = Mat()
            val combinedMask = Mat()
            val closed = Mat()
            val labels = Mat()
            val stats = Mat()
            val centroids = Mat()
            val houghLines = Mat()
            val hierarchy = Mat()
            val contours = ArrayList<MatOfPoint>()
            val colorContours = ArrayList<MatOfPoint>()

            try {
                Utils.bitmapToMat(workBmp, rgba)
                Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.adaptiveThreshold(
                    gray,
                    ink,
                    255.0,
                    Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                    Imgproc.THRESH_BINARY_INV,
                    21,
                    11.0
                )

                // Trim noisy 1.5% outer shadow edge
                val borderX = max(4, (workW * 0.015f).toInt())
                val borderY = max(4, (workH * 0.015f).toInt())
                ink.rowRange(0, borderY).setTo(Scalar(0.0))
                ink.rowRange(workH - borderY, workH).setTo(Scalar(0.0))
                ink.colRange(0, borderX).setTo(Scalar(0.0))
                ink.colRange(workW - borderX, workW).setTo(Scalar(0.0))

                // Exclude already-confirmed ruled/borderless tables from figure detection
                val tablePad = max(4, (workW * 0.004f).toInt())
                for (tBox in tableBoxes) {
                    val x1 = ((tBox.left * scale).toInt() - tablePad).coerceIn(0, workW - 1)
                    val y1 = ((tBox.top * scale).toInt() - tablePad).coerceIn(0, workH - 1)
                    val x2 = ((tBox.right * scale).toInt() + tablePad).coerceIn(x1 + 1, workW)
                    val y2 = ((tBox.bottom * scale).toInt() + tablePad).coerceIn(y1 + 1, workH)
                    ink.submat(y1, y2, x1, x2).setTo(Scalar(0.0))
                }

                // SIGNAL 1: Connected-component stroke isolation on UNMASKED ink!
                // Individual printed characters have height ~1x medianTextH and width < 3.2x medianTextH;
                // map roads, plot outlines, arrows, and diagram frames exceed 3.2x medianTextH!
                val dil1 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
                val inkConn = Mat()
                try {
                    Imgproc.dilate(ink, inkConn, dil1)
                    val numLabels = Imgproc.connectedComponentsWithStats(inkConn, labels, stats, centroids, 8, CvType.CV_32S)
                    val minGraphicSpan = max(36, (medianTextHWork * 3.1f).toInt())
                    val minGraphicHeight = max(24, (medianTextHWork * 2.1f).toInt())

                    for (lbl in 1 until numLabels) {
                        val cx = stats.get(lbl, Imgproc.CC_STAT_LEFT)[0].toInt()
                        val cy = stats.get(lbl, Imgproc.CC_STAT_TOP)[0].toInt()
                        val cw = stats.get(lbl, Imgproc.CC_STAT_WIDTH)[0].toInt()
                        val ch = stats.get(lbl, Imgproc.CC_STAT_HEIGHT)[0].toInt()
                        val carea = stats.get(lbl, Imgproc.CC_STAT_AREA)[0]

                        // Skip thin page-spanning horizontal/vertical decorative rules
                        val isThinDivider = (cw > workW * 0.45f && ch < max(10, (medianTextHWork * 0.7f).toInt())) ||
                            (ch > workH * 0.45f && cw < max(10, (medianTextHWork * 0.7f).toInt()))
                        if (isThinDivider) continue
                        // Skip full-page outer frame border
                        if (cw > workW * 0.92f && ch > workH * 0.88f) continue

                        val isLargeGraphicStroke = (cw >= minGraphicSpan && ch >= minGraphicHeight) ||
                            (ch >= minGraphicSpan && cw >= max(12, (medianTextHWork * 0.8f).toInt())) ||
                            (carea >= minGraphicSpan.toDouble() * minGraphicHeight.toDouble() * 0.14 && max(cw, ch) >= minGraphicSpan)

                        if (isLargeGraphicStroke) {
                            Imgproc.rectangle(
                                largeStrokeMask,
                                org.opencv.core.Point(cx.toDouble(), cy.toDouble()),
                                org.opencv.core.Point((cx + cw).toDouble(), (cy + ch).toDouble()),
                                Scalar(255.0),
                                -1
                            )
                        }
                    }
                } finally {
                    dil1.release()
                    inkConn.release()
                }

                // SIGNAL 2: Diagonal & geometric line segments via HoughLinesP (12°..78° = maps/sketches/arrows!)
                Imgproc.HoughLinesP(
                    ink,
                    houghLines,
                    1.0,
                    Math.PI / 180.0,
                    48,
                    max(28.0, medianTextHWork * 1.8),
                    10.0
                )
                val marginDiagX = max(6, (workW * 0.045f).toInt())
                val marginDiagY = max(6, (workH * 0.035f).toInt())
                val diagonalSegments = mutableListOf<Rect>()
                for (i in 0 until houghLines.rows()) {
                    val seg = houghLines.get(i, 0) ?: continue
                    val x1 = seg[0]
                    val y1 = seg[1]
                    val x2 = seg[2]
                    val y2 = seg[3]
                    val midX = (x1 + x2) * 0.5
                    val midY = (y1 + y2) * 0.5
                    if (midX < marginDiagX || midX > workW - marginDiagX || midY < marginDiagY || midY > workH - marginDiagY) {
                        continue
                    }
                    val deg = abs(Math.toDegrees(atan2(y2 - y1, x2 - x1)))
                    val normDeg = if (deg > 90.0) 180.0 - deg else deg
                    if (normDeg in 12.0..78.0) {
                        val lx = min(x1, x2).toInt().coerceIn(0, workW - 1)
                        val ly = min(y1, y2).toInt().coerceIn(0, workH - 1)
                        val rx = max(x1, x2).toInt().coerceIn(lx + 1, workW)
                        val ry = max(y1, y2).toInt().coerceIn(ly + 1, workH)
                        diagonalSegments.add(Rect(lx, ly, rx, ry))
                        Imgproc.line(
                            largeStrokeMask,
                            org.opencv.core.Point(x1, y1),
                            org.opencv.core.Point(x2, y2),
                            Scalar(255.0),
                            6
                        )
                    }
                }

                // SIGNAL 3: HSV Color-Saturation mask (captures blue/red/purple court stamps, seals, color maps & photos!)
                Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)
                Core.inRange(hsv, Scalar(0.0, 52.0, 28.0), Scalar(180.0, 255.0, 232.0), colorMask)
                // Remove outer border & confirmed tables from color mask too
                colorMask.rowRange(0, borderY).setTo(Scalar(0.0))
                colorMask.rowRange(workH - borderY, workH).setTo(Scalar(0.0))
                colorMask.colRange(0, borderX).setTo(Scalar(0.0))
                colorMask.colRange(workW - borderX, workW).setTo(Scalar(0.0))
                for (tBox in tableBoxes) {
                    val x1 = ((tBox.left * scale).toInt() - tablePad).coerceIn(0, workW - 1)
                    val y1 = ((tBox.top * scale).toInt() - tablePad).coerceIn(0, workH - 1)
                    val x2 = ((tBox.right * scale).toInt() + tablePad).coerceIn(x1 + 1, workW)
                    val y2 = ((tBox.bottom * scale).toInt() + tablePad).coerceIn(y1 + 1, workH)
                    colorMask.submat(y1, y2, x1, x2).setTo(Scalar(0.0))
                }
                val stampOpen = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0))
                val stampClose = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(14.0, 14.0))
                try {
                    Imgproc.morphologyEx(colorMask, colorMask, Imgproc.MORPH_OPEN, stampOpen)
                    Imgproc.morphologyEx(colorMask, colorMask, Imgproc.MORPH_CLOSE, stampClose)
                } finally {
                    stampOpen.release()
                    stampClose.release()
                }

                // Combine Signal 1 + Signal 2 into cohesive map/diagram regions
                val mapCloseK = Imgproc.getStructuringElement(
                    Imgproc.MORPH_RECT,
                    Size(max(22, workW / 28).toDouble(), max(22, workH / 36).toDouble())
                )
                try {
                    Imgproc.morphologyEx(largeStrokeMask, closed, Imgproc.MORPH_CLOSE, mapCloseK)
                } finally {
                    mapCloseK.release()
                }
                Core.bitwise_or(closed, colorMask, combinedMask)

                Imgproc.findContours(combinedMask, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

                val invScale = 1f / scale
                val pageArea = workW.toDouble() * workH.toDouble()
                val candidates = mutableListOf<LayoutBoundingBox>()
                val tableRectBounds = tableBoxes.map { com.example.scanocr.ocr.BoxBounds(it.left, it.top, it.right, it.bottom) }

                for (contour in contours) {
                    val r = Imgproc.boundingRect(contour)

                    val areaRatio = (r.width.toDouble() * r.height.toDouble()) / pageArea
                    val aspect = r.width.toDouble() / r.height.toDouble().coerceAtLeast(1.0)
                    val touchesEdge = r.x <= borderX + 4 || r.y <= borderY + 4 ||
                        (r.x + r.width) >= (workW - borderX - 4) || (r.y + r.height) >= (workH - borderY - 4)
                    // Reject thin edge shadow strips while still permitting genuine wide maps!
                    if (touchesEdge && (aspect > 4.2 || aspect < 0.24 || areaRatio > 0.65)) continue
                    if (r.width < workW * 0.08f || r.height < workH * 0.05f) continue
                    if (r.height > workH * 0.80f || areaRatio < 0.012 || areaRatio > 0.65) continue
                    if (aspect > 4.8 || aspect < 0.22) continue

                    // Check real foreground ink or color density
                    val inkSub = ink.submat(r)
                    val inkNz = Core.countNonZero(inkSub)
                    inkSub.release()
                    val colorSub = colorMask.submat(r)
                    val colorNz = Core.countNonZero(colorSub)
                    colorSub.release()
                    val rArea = (r.width.toDouble() * r.height.toDouble()).coerceAtLeast(1.0)
                    val inkDensity = inkNz.toDouble() / rArea
                    val colorDensity = colorNz.toDouble() / rArea
                    val isColorStampOrPhoto = colorDensity >= 0.055

                    if (!isColorStampOrPhoto && (inkDensity < 0.032 || inkDensity > 0.62 || inkNz < max(90, (rArea * 0.025).toInt()))) continue
                    if (touchesEdge && !isColorStampOrPhoto && (inkDensity < 0.048 || areaRatio > 0.48)) continue

                    // Count diagonal Hough segments inside this region
                    val diagCount = diagonalSegments.count { seg ->
                        seg.left >= r.x - 8 && seg.right <= r.x + r.width + 8 &&
                            seg.top >= r.y - 8 && seg.bottom <= r.y + r.height + 8
                    }

                    val padOrigX = max(8, (origW * 0.008f).toInt())
                    val padOrigY = max(8, (origH * 0.008f).toInt())
                    val origRect = Rect(
                        ((r.x * invScale).toInt() - padOrigX).coerceIn(0, origW - 1),
                        ((r.y * invScale).toInt() - padOrigY).coerceIn(0, origH - 1),
                        (((r.x + r.width) * invScale).toInt() + padOrigX).coerceIn(1, origW),
                        (((r.y + r.height) * invScale).toInt() + padOrigY).coerceIn(1, origH)
                    )

                    // SIGNAL 4: Check proximity to map/figure caption anchors (above, below, or inside)
                    val nearCaptionAnchor = captionAnchorRects.any { cap ->
                        val horizAligned = cap.right >= origRect.left - origW * 0.15f && cap.left <= origRect.right + origW * 0.15f
                        val vertProximity = abs(cap.top - origRect.bottom) <= origH * 0.14f ||
                            abs(origRect.top - cap.bottom) <= origH * 0.14f ||
                            (cap.centerY() in origRect.top..origRect.bottom)
                        horizAligned && vertProximity
                    }

                    // Guard: Reject uncaptioned text-dense blocks / forms / tables from turning into FIGURE crops
                    // (even when a stamp overlaps a full-page form, never swallow >= 30% page with >= 8 text lines!)
                    val origBounds = com.example.scanocr.ocr.BoxBounds(origRect.left, origRect.top, origRect.right, origRect.bottom)
                    val origPageArea = origW.toLong() * origH.toLong()
                    val swallowsFullForm = PageLayoutModel.isTextDenseFalseFigure(
                        figBounds = origBounds,
                        ocrLines = ocrTextLines,
                        tableBoxes = tableRectBounds,
                        nearCaptionAnchor = nearCaptionAnchor,
                        pageAreaPx = origPageArea
                    )
                    if (swallowsFullForm && (!isColorStampOrPhoto || areaRatio >= 0.30)) {
                        continue
                    }

                    // Compute internal text overlap ratio (labeled maps & stamps with explicit caption/color are allowed)
                    val textOverlapArea = textBoxes.sumOf { tb ->
                        val ox = max(0, min(origRect.right, tb.right) - max(origRect.left, tb.left))
                        val oy = max(0, min(origRect.bottom, tb.bottom) - max(origRect.top, tb.top))
                        ox.toLong() * oy.toLong()
                    }
                    val origArea = origRect.width().toLong() * origRect.height().toLong()
                    val textOverlapRatio = if (origArea > 0) textOverlapArea.toDouble() / origArea.toDouble() else 0.0

                    val maxAllowedTextOverlap = when {
                        nearCaptionAnchor -> 0.68 // Anchored site maps/plans packed with street & plot labels!
                        isColorStampOrPhoto -> 0.58 // Court seals/stamps stamped right over black text!
                        diagCount >= 4 -> 0.44 // Strong diagonal geometry (sketches, arrows, maps)
                        else -> 0.30 // Plain monochrome diagram
                    }
                    if (textOverlapRatio > maxAllowedTextOverlap) continue

                    // Small pure-color stamp/seal classification vs full map/figure
                    val isSmallStamp = isColorStampOrPhoto && areaRatio < 0.065 && !nearCaptionAnchor && diagCount < 3
                    val cat = if (isSmallStamp) LayoutCategory.STAMP else LayoutCategory.FIGURE
                    val conf = when {
                        nearCaptionAnchor && diagCount >= 2 -> 0.94f
                        isColorStampOrPhoto -> 0.90f
                        diagCount >= 4 -> 0.88f
                        else -> 0.84f
                    }
                    candidates.add(LayoutBoundingBox(origRect, cat, confidence = conf))
                }

                // Merge with native PDF image/vector figure regions (preferring native bounds when overlapping)
                val merged = mergeFigureBoxes(nativeFigures, candidates)
                merged.sortedByDescending { it.width.toLong() * it.height.toLong() }
                    .take(4)
                    .sortedBy { it.top }
            } finally {
                for (c in contours) c.release()
                for (c in colorContours) c.release()
                rgba.release()
                rgb.release()
                gray.release()
                hsv.release()
                ink.release()
                largeStrokeMask.release()
                colorMask.release()
                combinedMask.release()
                closed.release()
                labels.release()
                stats.release()
                centroids.release()
                houghLines.release()
                hierarchy.release()
                if (workBmp !== bitmap && !workBmp.isRecycled) workBmp.recycle()
            }
        } catch (_: Throwable) {
            nativeFigures
        }
    } // Close detectNonTextFigureRegions

    private fun mergeFigureBoxes( // Fuse native PDF figures & OpenCV detections without duplicates
        nativeFigures: List<LayoutBoundingBox>,
        opencvFigures: List<LayoutBoundingBox>
    ): List<LayoutBoundingBox> {
        val out = nativeFigures.toMutableList()
        for (cand in opencvFigures) {
            val overlapsExisting = out.any { ex ->
                val ox = max(0, min(ex.right, cand.right) - max(ex.left, cand.left))
                val oy = max(0, min(ex.bottom, cand.bottom) - max(ex.top, cand.top))
                val inter = ox.toLong() * oy.toLong()
                val minArea = min(ex.width.toLong() * ex.height.toLong(), cand.width.toLong() * cand.height.toLong()).coerceAtLeast(1L)
                inter.toDouble() / minArea.toDouble() >= 0.35
            }
            if (!overlapsExisting) out.add(cand)
        }
        return out
    } // Close mergeFigureBoxes

    /**
     * **Upgrade #2 — Shirorekha-Safe Vertical-Only Table Rule Whitening**:
     * Whitens ONLY vertical ruling lines strictly inside confirmed [ruledGrids] (`dilate(3x1)` -> 255)
     * so vertical borders touching Devanagari glyphs never cause spurious `।` / `1` / `|` OCR artifacts,
     * while leaving all horizontal Devanagari shirorekha top-bars 100% intact!
     * Returns `null` if no vertical table rules were found or OpenCV is unavailable.
     */
    fun createVerticalTableRuleWhitenedBitmap( // Shirorekha-safe vertical-only table border whitening for ML Kit
        bitmap: Bitmap?,
        ruledGrids: List<RuledTableGrid>
    ): Bitmap? {
        if (bitmap == null || bitmap.isRecycled || ruledGrids.isEmpty()) return null
        val soft = if (bitmap.config != Bitmap.Config.ARGB_8888) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }
        val rgba = Mat()
        val gray = Mat()
        val bin = Mat()
        val binV = Mat()
        val ver = Mat()
        val safeMask = Mat()
        val dilatedMask = Mat()
        val outRgba = Mat()
        return try {
            Utils.bitmapToMat(soft, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val w = gray.cols()
            val h = gray.rows()
            Imgproc.adaptiveThreshold(gray, bin, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 15, 8.0)

            val vBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 9.0))
            val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, max(32, (h * 0.028f).toInt()).toDouble()))
            val houghV = Mat()
            try {
                Imgproc.morphologyEx(bin, binV, Imgproc.MORPH_CLOSE, vBridge)
                Imgproc.morphologyEx(binV, ver, Imgproc.MORPH_OPEN, vk)
                // Capture 1-2.5 deg tilted vertical column lines cleanly with thin 1px stroke so adjacent digits are never clipped
                val minVLen = max(48.0, h * 0.032)
                Imgproc.HoughLinesP(bin, houghV, 1.0, Math.PI / 180.0, 40, minVLen, 5.0)
                for (i in 0 until houghV.rows()) {
                    val seg = houghV.get(i, 0) ?: continue
                    val dx = abs(seg[2] - seg[0])
                    val dy = abs(seg[3] - seg[1])
                    if (dy >= minVLen && dx <= dy * 0.045) {
                        Imgproc.line(ver, org.opencv.core.Point(seg[0], seg[1]), org.opencv.core.Point(seg[2], seg[3]), Scalar(255.0), 1)
                    }
                }
            } finally {
                houghV.release()
                vBridge.release()
                vk.release()
            }

            // Copy vertical rules STRICTLY inside confirmed ruled table bounding boxes!
            Mat.zeros(h, w, CvType.CV_8UC1).copyTo(safeMask)
            for (g in ruledGrids) {
                val x1 = g.left.coerceIn(0, w - 1)
                val y1 = g.top.coerceIn(0, h - 1)
                val x2 = g.right.coerceIn(x1 + 1, w)
                val y2 = g.bottom.coerceIn(y1 + 1, h)
                val srcSub = ver.submat(y1, y2, x1, x2)
                val dstSub = safeMask.submat(y1, y2, x1, x2)
                srcSub.copyTo(dstSub)
                srcSub.release()
                dstSub.release()
            }
            if (Core.countNonZero(safeMask) < 40) return null

            val dilK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0, 1.0))
            try {
                Imgproc.dilate(safeMask, dilatedMask, dilK)
            } finally {
                dilK.release()
            }

            rgba.copyTo(outRgba)
            outRgba.setTo(Scalar(255.0, 255.0, 255.0, 255.0), dilatedMask)
            val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBmp)
            outBmp
        } catch (_: Throwable) {
            null
        } finally {
            outRgba.release()
            dilatedMask.release()
            safeMask.release()
            ver.release()
            binV.release()
            bin.release()
            gray.release()
            rgba.release()
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close createVerticalTableRuleWhitenedBitmap

    /**
     * Projects a binary horizontal-line or vertical-line mask along its axis using 1-D sliding-window
     * profile smoothing (so slightly tilted 1-2 deg photocopied rules peak cleanly) and extracts centers.
     */
    private fun extractLinePositions(
        mask: Mat,
        isHorizontal: Boolean,
        minCoverageRatio: Float
    ): List<Int> {
        val rows = mask.rows()
        val cols = mask.cols()
        if (rows <= 0 || cols <= 0) return emptyList()

        // Use 1-D morphological max-dilation perpendicular to the line axis (3..5 px) before single-line
        // REDUCE_SUM so 1-2 deg tilted rules register their true [0..1] column/row coverage WITHOUT
        // inflating thick short text strokes by 5x like a moving-sum box filter!
        val tiltSpan = if (isHorizontal) max(3, (rows / 180) or 1).coerceAtMost(5) else max(3, (cols / 180) or 1).coerceAtMost(5)
        val dilK = if (isHorizontal) {
            Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, tiltSpan.toDouble()))
        } else {
            Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(tiltSpan.toDouble(), 1.0))
        }
        val tiltedSafe = Mat()
        val reduced = Mat()
        return try {
            Imgproc.dilate(mask, tiltedSafe, dilK)
            if (isHorizontal) {
                Core.reduce(tiltedSafe, reduced, 1, Core.REDUCE_SUM, CvType.CV_32F)
                val minSum = cols * 255f * minCoverageRatio
                val buf = FloatArray(rows)
                reduced.get(0, 0, buf)
                clusterAxisPeaks(buf, minSum, mergeGap = max(8, rows / 35))
            } else {
                Core.reduce(tiltedSafe, reduced, 0, Core.REDUCE_SUM, CvType.CV_32F)
                val minSum = rows * 255f * minCoverageRatio
                val buf = FloatArray(cols)
                reduced.get(0, 0, buf)
                clusterAxisPeaks(buf, minSum, mergeGap = max(6, cols / 45))
            }
        } finally {
            dilK.release()
            tiltedSafe.release()
            reduced.release()
        }
    } // Close extractLinePositions

    /**
     * Pure-JVM 1-D sliding-window moving-sum smoother for table rule projections (from `PdfOcrWordStudio`).
     * Accumulates ink energy across a narrow `(windowSize)` pixel strip so 1-2 deg tilted photocopied
     * table dividers register a clean peak instead of fragmenting across adjacent scanlines.
     */
    fun smoothAxisProfile(profile: FloatArray, windowSize: Int = 7): FloatArray { // 1-D box-sum smoothing for tilted rules
        val n = profile.size
        if (n == 0 || windowSize <= 1) return profile.copyOf()
        val half = windowSize / 2
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) {
            prefix[i + 1] = prefix[i] + profile[i]
        }
        val out = FloatArray(n)
        for (i in 0 until n) {
            val lo = max(0, i - half)
            val hi = min(n, i + half + 1)
            out[i] = (prefix[hi] - prefix[lo]).toFloat()
        }
        return out
    } // Close smoothAxisProfile

    fun clusterAxisPeaks(projection: FloatArray, threshold: Float, mergeGap: Int): List<Int> {
        val raw = mutableListOf<Int>()
        for (i in projection.indices) {
            if (projection[i] >= threshold) raw.add(i)
        }
        if (raw.isEmpty()) return emptyList()
        val merged = mutableListOf<Int>()
        var groupStart = raw[0]
        var groupPrev = raw[0]
        for (k in 1 until raw.size) {
            if (raw[k] - groupPrev <= mergeGap) {
                groupPrev = raw[k]
            } else {
                merged.add((groupStart + groupPrev) / 2)
                groupStart = raw[k]
                groupPrev = raw[k]
            }
        }
        merged.add((groupStart + groupPrev) / 2)
        return merged
    } // Close clusterAxisPeaks

    private fun ensureBoundaryCoords(coords: List<Int>, start: Int, end: Int, mergeTol: Int): List<Int> {
        val sorted = coords.sorted().toMutableList()
        if (sorted.isEmpty() || abs(sorted.first() - start) > mergeTol) {
            sorted.add(0, start)
        }
        if (abs(sorted.last() - end) > mergeTol) {
            sorted.add(end)
        }
        val clean = mutableListOf<Int>()
        for (v in sorted) {
            if (clean.isEmpty() || v - clean.last() > mergeTol) {
                clean.add(v)
            }
        }
        return clean
    } // Close ensureBoundaryCoords
} // Close OpenCvTableAndFigureDetector
