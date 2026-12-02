package com.example.scanocr.ocr // Dedicated ML Kit OCR architecture package

import android.graphics.Bitmap // Android Bitmap buffer
import android.graphics.Canvas // Canvas fallback for rotation and padding
import android.graphics.Color // Color constants and HSV ink sampling
import android.graphics.Matrix // 2D rotation fallback
import android.graphics.Paint // Filtered bitmap drawing
import android.graphics.Rect // Pixel bounding box
import com.example.scanocr.ImageProcessor // OpenCV init flag and Lab shadow flattening
import org.opencv.android.Utils // OpenCV Bitmap <-> Mat bridge
import org.opencv.core.Core // SIMD math, reduce, min/max, divide
import org.opencv.core.CvType // OpenCV Mat types
import org.opencv.core.Mat // Native Mat container
import org.opencv.core.Point // 2D rotation center
import org.opencv.core.Scalar // Constant scalars
import org.opencv.core.Size // Kernel/resize dimensions
import org.opencv.imgproc.Imgproc // Adaptive threshold, morphology, bilateral filter, warpAffine
import org.opencv.photo.Photo // Telea inpainting for ruled notebook/form line removal
import kotlin.math.abs // Skew threshold comparisons
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards

/**
 * Optical image conditioner strictly serving **Google ML Kit Text Recognition**.
 *
 * IMPORTANT ARCHITECTURAL BOUNDARY:
 * - This class ONLY prepares clean pixel buffers (paper-border crop, deskew, blue-ink isolation,
 *   Sauvola conditioning, ruled-line inpainting, 2x line-crop framing, and ink/bold sampling).
 * - It NEVER extracts or recognizes text. 100% of text extraction is performed by Google ML Kit
 *   inside [MlKitDocumentOcrEngine].
 */
object MlKitImageConditioner { // Optical image prep helpers feeding ML Kit recognizers

    /**
     * Automatically trims dark outer desk/bedsheet photo borders from phone-scanned PDF pages while
     * leaving already-clean white PDF sheets completely untouched.
     */
    fun autoCropPaperBorder(bitmap: Bitmap): Bitmap { // Trim dark non-paper outer margins on photo scans
        if (!ImageProcessor.isOpenCvInitialized || bitmap.width < 200 || bitmap.height < 200) return bitmap
        val soft = ensureSoftwareArgb(bitmap)
        var rgba: Mat? = null
        var gray: Mat? = null
        var small: Mat? = null
        var rowMean: Mat? = null
        var colMean: Mat? = null
        try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val sw = 400
            val sh = max(200, (gray.rows().toDouble() * sw / gray.cols().toDouble()).toInt())
            small = Mat()
            Imgproc.resize(gray, small, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            val centerSub = small.submat((sh * 0.2).toInt(), (sh * 0.8).toInt(), (sw * 0.2).toInt(), (sw * 0.8).toInt())
            val centerMean = Core.mean(centerSub).`val`[0]
            centerSub.release()
            if (centerMean < 130.0) return bitmap // Dark photo or inverted scan: keep whole page

            // Only trim genuinely dark desk/table borders (< 138), never shaded white paper edges/headers!
            val paperThresh = (centerMean * 0.52).coerceIn(80.0, 138.0)
            val centralColStart = (sw * 0.15).toInt().coerceIn(0, sw - 16)
            val centralColEnd = (sw * 0.85).toInt().coerceIn(centralColStart + 16, sw)
            val centralRowStart = (sh * 0.12).toInt().coerceIn(0, sh - 16)
            val centralRowEnd = (sh * 0.88).toInt().coerceIn(centralRowStart + 16, sh)
            val rowsSub = small.submat(0, sh, centralColStart, centralColEnd)
            val colsSub = small.submat(centralRowStart, centralRowEnd, 0, sw)
            rowMean = Mat()
            colMean = Mat()
            try {
                Core.reduce(rowsSub, rowMean, 1, Core.REDUCE_AVG, CvType.CV_32F)
                Core.reduce(colsSub, colMean, 0, Core.REDUCE_AVG, CvType.CV_32F)
            } finally {
                colsSub.release()
                rowsSub.release()
            }

            val rowsF = FloatArray(sh)
            val colsF = FloatArray(sw)
            rowMean.get(0, 0, rowsF)
            colMean.get(0, 0, colsF)

            var top = 0
            while (top < (sh * 0.20).toInt() && rowsF[top] < paperThresh) top++
            var bottom = sh - 1
            while (bottom > (sh * 0.80).toInt() && rowsF[bottom] < paperThresh) bottom--
            var left = 0
            while (left < (sw * 0.20).toInt() && colsF[left] < paperThresh) left++
            var right = sw - 1
            while (right > (sw * 0.80).toInt() && colsF[right] < paperThresh) right--

            val trimmedFrac = 1.0 - ((right - left + 1).toDouble() * (bottom - top + 1).toDouble()) / (sw.toDouble() * sh.toDouble())
            if (trimmedFrac < 0.045 || trimmedFrac > 0.45) return bitmap

            val sx = bitmap.width.toFloat() / sw.toFloat()
            val sy = bitmap.height.toFloat() / sh.toFloat()
            val padPx = max(24, (min(bitmap.width, bitmap.height) * 0.025f).toInt())
            val cropL = ((left * sx).toInt() - padPx).coerceIn(0, bitmap.width - 100)
            val cropT = ((top * sy).toInt() - padPx).coerceIn(0, bitmap.height - 100)
            val cropR = ((right * sx).toInt() + padPx).coerceIn(cropL + 100, bitmap.width)
            val cropB = ((bottom * sy).toInt() + padPx).coerceIn(cropT + 100, bitmap.height)
            return Bitmap.createBitmap(soft, cropL, cropT, cropR - cropL, cropB - cropT)
        } catch (_: Throwable) {
            return bitmap
        } finally {
            colMean?.release()
            rowMean?.release()
            small?.release()
            gray?.release()
            rgba?.release()
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close autoCropPaperBorder

    /**
     * Straightens a tilted scan by [clockwiseDegrees] (e.g., pass `-mlKitLineAngle` to undo clockwise
     * line tilt reported by Google ML Kit `Text.Line.angle`) with crisp white border fill.
     */
    fun deskewBitmap(bitmap: Bitmap, clockwiseDegrees: Float): Bitmap { // Straighten rotated page with white background
        if (abs(clockwiseDegrees) < 0.4f || bitmap.width < 32 || bitmap.height < 32) return bitmap
        val soft = ensureSoftwareArgb(bitmap)
        if (ImageProcessor.isOpenCvInitialized) {
            var src: Mat? = null
            var dst: Mat? = null
            var rotMat: Mat? = null
            try {
                src = Mat()
                Utils.bitmapToMat(soft, src)
                val center = Point(src.cols() / 2.0, src.rows() / 2.0)
                // OpenCV getRotationMatrix2D positive = CCW -> negate for clockwise rotation
                rotMat = Imgproc.getRotationMatrix2D(center, -clockwiseDegrees.toDouble(), 1.0)
                dst = Mat()
                Imgproc.warpAffine(
                    src,
                    dst,
                    rotMat,
                    src.size(),
                    Imgproc.INTER_CUBIC,
                    Core.BORDER_CONSTANT,
                    Scalar(255.0, 255.0, 255.0, 255.0)
                )
                val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(dst, outBmp)
                return outBmp
            } catch (_: Throwable) {
                // Fall back to Android Canvas rotation
            } finally {
                rotMat?.release()
                dst?.release()
                src?.release()
                if (soft !== bitmap && !soft.isRecycled) soft.recycle()
            }
        }
        return try {
            val out = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.WHITE)
            val matrix = Matrix()
            matrix.postRotate(clockwiseDegrees, soft.width * 0.5f, soft.height * 0.5f)
            canvas.drawBitmap(soft, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            out
        } catch (_: Throwable) {
            bitmap
        } finally {
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close deskewBitmap

    /**
     * **Upgrade #4 — Interior Paper ROI Detection + Coarse-to-Fine Projection Skew Estimator**:
     * Isolates the bright paper sheet interior (excluding dark desk/camera borders), then searches
     * `[-12°, +12°]` (`1.0°` -> `0.25°` -> `0.1°`) maximizing squared first-difference row-projection
     * sharpness (requiring `> 2.5%` improvement over `0°`). Used when ML Kit detects `< 3` long lines.
     * Returns clockwise tilt in degrees (matching ML Kit `Text.Line.angle` sign convention).
     */
    fun estimateSkewAngleProjection(bitmap: Bitmap): Float { // Interior-ROI coarse-to-fine projection skew estimator
        if (!ImageProcessor.isOpenCvInitialized || bitmap.width < 120 || bitmap.height < 120) return 0f
        val soft = ensureSoftwareArgb(bitmap)
        var rgba: Mat? = null
        var gray: Mat? = null
        var roiCrop: Mat? = null
        var small: Mat? = null
        var bin: Mat? = null
        try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val roi = detectInteriorPaperRoi(gray)
            roiCrop = gray.submat(roi.top, roi.bottom, roi.left, roi.right)
            if (roiCrop.cols() < 32 || roiCrop.rows() < 32) return 0f

            val scale = min(1.0, 560.0 / max(1, roiCrop.cols()).toDouble())
            small = Mat()
            if (scale < 1.0) {
                Imgproc.resize(roiCrop, small, Size(max(64.0, roiCrop.cols() * scale), max(64.0, roiCrop.rows() * scale)), 0.0, 0.0, Imgproc.INTER_AREA)
            } else {
                roiCrop.copyTo(small)
            }
            bin = Mat()
            Imgproc.adaptiveThreshold(small, bin, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 15, 8.0)

            val center = Point(bin.cols() / 2.0, bin.rows() / 2.0)
            val cache = HashMap<Int, Double>(48)
            fun scoreCcwAngle(degCcw: Double): Double {
                val key = kotlin.math.round(degCcw * 100.0).toInt()
                cache[key]?.let { return it }
                val rot = Imgproc.getRotationMatrix2D(center, degCcw, 1.0)
                val warped = Mat()
                val proj = Mat()
                val score = try {
                    Imgproc.warpAffine(bin, warped, rot, bin.size(), Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0))
                    Core.reduce(warped, proj, 1, Core.REDUCE_SUM, CvType.CV_32F)
                    val arr = FloatArray(proj.rows())
                    proj.get(0, 0, arr)
                    // Squared first-difference energy peaks sharply when text rows are horizontal!
                    var energy = 0.0
                    for (i in 1 until arr.size) {
                        val diff = (arr[i] - arr[i - 1]).toDouble()
                        energy += diff * diff
                    }
                    energy
                } finally {
                    proj.release()
                    warped.release()
                    rot.release()
                }
                cache[key] = score
                return score
            }

            val zeroScore = scoreCcwAngle(0.0)
            var bestCcw = 0.0
            var bestScore = zeroScore
            // Coarse sweep: -12..+12 deg in 1.0 deg steps
            var d = -12.0
            while (d <= 12.0) {
                val s = scoreCcwAngle(d)
                if (s > bestScore) {
                    bestScore = s
                    bestCcw = d
                }
                d += 1.0
            }
            // Medium refinement: +/- 1.0 deg in 0.25 deg steps
            var medCcw = bestCcw
            for (k in -4..4) {
                val cand = bestCcw + k * 0.25
                val s = scoreCcwAngle(cand)
                if (s > bestScore) {
                    bestScore = s
                    medCcw = cand
                }
            }
            // Fine refinement: +/- 0.2 deg in 0.1 deg steps
            var fineCcw = medCcw
            for (k in -2..2) {
                val cand = medCcw + k * 0.1
                val s = scoreCcwAngle(cand)
                if (s > bestScore) {
                    bestScore = s
                    fineCcw = cand
                }
            }
            return if (zeroScore > 0.0 && bestScore >= zeroScore * 1.025 && abs(fineCcw) >= 0.4) {
                fineCcw.toFloat()
            } else {
                0f
            }
        } catch (_: Throwable) {
            return 0f
        } finally {
            bin?.release()
            small?.release()
            roiCrop?.release()
            gray?.release()
            rgba?.release()
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close estimateSkewAngleProjection

    /**
     * **Upgrade #4 — Adaptive Illumination Skip Guard + Interior-ROI Contrast Stretch & Unsharp Mask**:
     * Measures 1/8th-scale background brightness standard deviation strictly inside the interior paper ROI:
     * - If `bg_std < 8.0` (already clean uniform flatbed scan or born-digital PDF), SKIPS aggressive
     *   Lab illumination division (zero ink bleaching!) and applies only mild interior-ROI contrast stretch
     *   + gentle unsharp mask (`1.20 / -0.20`).
     * - If `bg_std >= 8.0` (shadowed phone photo / uneven book gutter), runs full Lab illumination
     *   flattening (`imageProcessor.prepareForOcr`) + interior-ROI clarity polish.
     */
    fun prepareAdaptiveForOcr( // Adaptive illumination guard + interior-ROI clarity conditioning
        bitmap: Bitmap,
        imageProcessor: ImageProcessor
    ): Bitmap {
        if (!ImageProcessor.isOpenCvInitialized || bitmap.width < 64 || bitmap.height < 64) {
            return try { imageProcessor.prepareForOcr(bitmap) } catch (_: Throwable) { bitmap }
        }
        val capped = capResolution(bitmap, 3072)
        val soft = ensureSoftwareArgb(capped)
        var rgba: Mat? = null
        var gray: Mat? = null
        var sm: Mat? = null
        var dilated: Mat? = null
        var bgSm: Mat? = null
        try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val roi = detectInteriorPaperRoi(gray)

            // 1/8th-scale background brightness uniformity test strictly inside paper ROI
            val f = 0.125
            val smW = max(8, (gray.cols() * f).toInt())
            val smH = max(8, (gray.rows() * f).toInt())
            sm = Mat()
            Imgproc.resize(gray, sm, Size(smW.toDouble(), smH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val dilK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
            dilated = Mat()
            try {
                Imgproc.dilate(sm, dilated, dilK)
            } finally {
                dilK.release()
            }
            bgSm = Mat()
            Imgproc.GaussianBlur(dilated, bgSm, Size(0.0, 0.0), 4.5)

            val rx0 = (roi.left * f).toInt().coerceIn(0, smW - 2)
            val ry0 = (roi.top * f).toInt().coerceIn(0, smH - 2)
            val rx1 = (roi.right * f).toInt().coerceIn(rx0 + 2, smW)
            val ry1 = (roi.bottom * f).toInt().coerceIn(ry0 + 2, smH)
            val roiBg = bgSm.submat(ry0, ry1, rx0, rx1)
            val meanMat = org.opencv.core.MatOfDouble()
            val stdMat = org.opencv.core.MatOfDouble()
            val bgStd = try {
                Core.meanStdDev(roiBg, meanMat, stdMat)
                stdMat.get(0, 0)?.get(0) ?: 12.0
            } finally {
                meanMat.release()
                stdMat.release()
                roiBg.release()
            }

            if (bgStd >= 16.0) {
                // Strongly non-uniform illumination (heavy shadow/book gutter): run full Lab shadow flattening!
                return try {
                    imageProcessor.prepareForOcr(capped)
                } catch (_: Throwable) {
                    capped
                }
            }

            // Uniform or mild-gradient page: preserve crisp serif/digit edges without aggressive Lab division
            return applyInteriorRoiClarityPolish(soft, roi) ?: capped
        } catch (_: Throwable) {
            return try { imageProcessor.prepareForOcr(capped) } catch (_: Throwable) { capped }
        } finally {
            bgSm?.release()
            dilated?.release()
            sm?.release()
            gray?.release()
            rgba?.release()
            if (soft !== capped && !soft.isRecycled) soft.recycle()
        }
    } // Close prepareAdaptiveForOcr

    private fun detectInteriorPaperRoi(gray: Mat): BoxBounds { // Isolate paper sheet interior excluding dark borders
        val w = gray.cols()
        val h = gray.rows()
        if (w < 64 || h < 64) return BoxBounds(0, 0, w, h)
        val sc = min(1.0, 400.0 / w.toDouble())
        val sm = Mat()
        val bw = Mat()
        val closed = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<org.opencv.core.MatOfPoint>()
        return try {
            if (sc < 1.0) {
                Imgproc.resize(gray, sm, Size(max(32.0, w * sc), max(32.0, h * sc)), 0.0, 0.0, Imgproc.INTER_AREA)
            } else {
                gray.copyTo(sm)
            }
            val otsu = Imgproc.threshold(sm, bw, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            val darkThresh = max(60.0, otsu * 0.65)
            val darkMask = Mat()
            val darkRatio = try {
                Core.compare(sm, Scalar(darkThresh), darkMask, Core.CMP_LT)
                Core.countNonZero(darkMask).toDouble() / (sm.rows().toDouble() * sm.cols().toDouble()).coerceAtLeast(1.0)
            } finally {
                darkMask.release()
            }
            if (darkRatio < 0.04) {
                val mx = (w * 0.06).toInt()
                val my = (h * 0.06).toInt()
                return BoxBounds(mx, my, max(mx + 16, w - mx), max(my + 16, h - my))
            }

            val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(15.0, 15.0))
            try {
                Imgproc.morphologyEx(bw, closed, Imgproc.MORPH_CLOSE, closeK)
            } finally {
                closeK.release()
            }
            Imgproc.findContours(closed, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            var bestArea = 0.0
            var bestRect: org.opencv.core.Rect? = null
            for (c in contours) {
                val area = Imgproc.contourArea(c)
                if (area > bestArea) {
                    bestArea = area
                    bestRect = Imgproc.boundingRect(c)
                }
            }
            if (bestRect != null && bestArea >= 0.35 * sm.rows() * sm.cols()) {
                val padX = (bestRect.width / sc * 0.03).toInt()
                val padY = (bestRect.height / sc * 0.03).toInt()
                val x0 = ((bestRect.x / sc).toInt() + padX).coerceIn(0, w - 32)
                val y0 = ((bestRect.y / sc).toInt() + padY).coerceIn(0, h - 32)
                val x1 = (((bestRect.x + bestRect.width) / sc).toInt() - padX).coerceIn(x0 + 32, w)
                val y1 = (((bestRect.y + bestRect.height) / sc).toInt() - padY).coerceIn(y0 + 32, h)
                if (x1 - x0 >= (w * 0.35).toInt() && y1 - y0 >= (h * 0.35).toInt()) {
                    return BoxBounds(x0, y0, x1, y1)
                }
            }
            val mx = (w * 0.08).toInt()
            val my = (h * 0.08).toInt()
            BoxBounds(mx, my, max(mx + 16, w - mx), max(my + 16, h - my))
        } catch (_: Throwable) {
            val mx = (w * 0.06).toInt()
            val my = (h * 0.06).toInt()
            BoxBounds(mx, my, max(mx + 16, w - mx), max(my + 16, h - my))
        } finally {
            for (c in contours) c.release()
            hierarchy.release()
            closed.release()
            bw.release()
            sm.release()
        }
    } // Close detectInteriorPaperRoi

    private fun applyInteriorRoiClarityPolish(soft: Bitmap, roi: BoxBounds): Bitmap? { // Interior 0.5-99% stretch + subtle unsharp mask
        var rgba: Mat? = null
        var rgb: Mat? = null
        var gray: Mat? = null
        var stretched: Mat? = null
        var blurred: Mat? = null
        var sharp: Mat? = null
        var outRgba: Mat? = null
        return try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            rgb = Mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            gray = Mat()
            Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)

            val sub = gray.submat(roi.top, roi.bottom, roi.left, roi.right)
            val hist = IntArray(256)
            var totalSamples = 0
            try {
                val stepY = max(1, sub.rows() / 160)
                val stepX = max(1, sub.cols() / 160)
                val rowBuf = ByteArray(sub.cols())
                var y = 0
                while (y < sub.rows()) {
                    sub.get(y, 0, rowBuf)
                    var x = 0
                    while (x < sub.cols()) {
                        hist[rowBuf[x].toInt() and 0xFF]++
                        totalSamples++
                        x += stepX
                    }
                    y += stepY
                }
            } finally {
                sub.release()
            }

            var loVal = 0
            var hiVal = 255
            if (totalSamples > 0) {
                val loTarget = (totalSamples * 0.005).toInt()
                val hiTarget = (totalSamples * 0.990).toInt()
                var cum = 0
                var foundLo = false
                for (b in 0..255) {
                    cum += hist[b]
                    if (!foundLo && cum >= loTarget) {
                        loVal = b
                        foundLo = true
                    }
                    if (cum >= hiTarget) {
                        hiVal = b
                        break
                    }
                }
            }

            stretched = Mat()
            if ((hiVal - loVal) >= 20 && (loVal > 4 || hiVal < 250)) {
                val alpha = 255.0 / (hiVal - loVal).toDouble()
                val beta = -loVal.toDouble() * alpha
                rgb.convertTo(stretched, -1, alpha, beta)
            } else {
                rgb.copyTo(stretched)
            }

            blurred = Mat()
            sharp = Mat()
            Imgproc.GaussianBlur(stretched, blurred, Size(0.0, 0.0), 1.0)
            Core.addWeighted(stretched, 1.20, blurred, -0.20, 0.0, sharp)
            outRgba = Mat()
            Imgproc.cvtColor(sharp, outRgba, Imgproc.COLOR_RGB2RGBA)
            val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBmp)
            outBmp
        } catch (_: Throwable) {
            null
        } finally {
            outRgba?.release()
            sharp?.release()
            blurred?.release()
            stretched?.release()
            gray?.release()
            rgb?.release()
            rgba?.release()
        }
    } // Close applyInteriorRoiClarityPolish

    /**
     * **Upgrade #1 — High-Resolution Zoomed Numeric/Date/Citation Crop Builder**:
     * Crops [cropBounds] from [pageBitmap], upscales smoothly to `minTargetHeightPx` (default `96 px`,
     * capped at `maxWidthPx`), and frames with a crisp 16px white quiet zone for ML Kit / VLM verification.
     */
    fun prepareZoomedWordCrop( // Build crisp zoomed word crop for numeric/date/citation verification
        pageBitmap: Bitmap,
        cropBounds: BoxBounds,
        minTargetHeightPx: Int = 96,
        maxWidthPx: Int = 640
    ): Bitmap? {
        if (pageBitmap.isRecycled || cropBounds.width < 8 || cropBounds.height < 6) return null
        val l = cropBounds.left.coerceIn(0, pageBitmap.width - 1)
        val t = cropBounds.top.coerceIn(0, pageBitmap.height - 1)
        val r = cropBounds.right.coerceIn(l + 1, pageBitmap.width)
        val b = cropBounds.bottom.coerceIn(t + 1, pageBitmap.height)
        val w = r - l
        val h = b - t
        if (w < 8 || h < 6) return null

        var rawCrop: Bitmap? = null
        var scaled: Bitmap? = null
        var crispScaled: Bitmap? = null
        return try {
            rawCrop = Bitmap.createBitmap(pageBitmap, l, t, w, h)
            var scale = (minTargetHeightPx.toFloat() / h.toFloat()).coerceIn(1.0f, 4.0f)
            if (w * scale > maxWidthPx.toFloat()) {
                scale = (maxWidthPx.toFloat() / w.toFloat()).coerceAtLeast(1.0f)
            }
            scaled = if (scale > 1.05f) {
                Bitmap.createScaledBitmap(
                    rawCrop,
                    max(1, (w * scale).toInt()),
                    max(1, (h * scale).toInt()),
                    true
                )
            } else {
                rawCrop
            }
            // Apply mild OpenCV unsharp clarity polish so decimal dots, slashes & ₹ glyphs sharpen cleanly
            val sharpInput = if (scaled.config == Bitmap.Config.ARGB_8888) scaled else scaled.copy(Bitmap.Config.ARGB_8888, false)
            crispScaled = try {
                val rgba = Mat()
                val blurred = Mat()
                val sharp = Mat()
                try {
                    Utils.bitmapToMat(sharpInput, rgba)
                    Imgproc.GaussianBlur(rgba, blurred, Size(0.0, 0.0), 0.9)
                    Core.addWeighted(rgba, 1.22, blurred, -0.22, 0.0, sharp)
                    Bitmap.createBitmap(sharpInput.width, sharpInput.height, Bitmap.Config.ARGB_8888).also {
                        Utils.matToBitmap(sharp, it)
                    }
                } finally {
                    sharp.release()
                    blurred.release()
                    rgba.release()
                    if (sharpInput !== scaled && !sharpInput.isRecycled) sharpInput.recycle()
                }
            } catch (_: Throwable) {
                if (sharpInput !== scaled && !sharpInput.isRecycled) sharpInput.recycle()
                null
            }
            val contentBmp = crispScaled ?: scaled
            val pad = 16
            val framed = Bitmap.createBitmap(contentBmp.width + pad * 2, contentBmp.height + pad * 2, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(framed)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(contentBmp, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            framed
        } catch (_: Throwable) {
            null
        } finally {
            if (crispScaled != null && !crispScaled.isRecycled) crispScaled.recycle()
            if (scaled != null && scaled !== rawCrop && !scaled.isRecycled) scaled.recycle()
            if (rawCrop != null && !rawCrop.isRecycled) rawCrop.recycle()
        }
    } // Close prepareZoomedWordCrop

    /**
     * **ML Kit Variant B** (Faint Ink / Blue Ballpoint Pen / Pencil / Faded Photocopy):
     * Darkens blue/violet/black pen strokes using `min(R,G,B)` + CIE Lab `b`-channel blue boost,
     * denoises paper grain via bilateral filter, applies fast vectorized Sauvola local adaptive
     * normalization blended with grayscale (preserving smooth anti-aliased glyph edges for ML Kit),
     * and bridges hairline broken Devanagari shirorekha top bars (`2x1` kernel).
     */
    fun prepareBlueInkAndSauvolaVariant(bitmap: Bitmap, imageProcessor: ImageProcessor): Bitmap { // Condition faint/blue ink strictly for ML Kit
        val capped = capResolution(bitmap, 2600)
        if (!ImageProcessor.isOpenCvInitialized) return imageProcessor.prepareForOcr(capped)
        val soft = ensureSoftwareArgb(capped)
        var rgba: Mat? = null
        var rgb: Mat? = null
        var lab: Mat? = null
        var minRg: Mat? = null
        var inkGray: Mat? = null
        var const124: Mat? = null
        var blueBoost: Mat? = null
        var denoised: Mat? = null
        var grayF: Mat? = null
        var meanF: Mat? = null
        var sqF: Mat? = null
        var meanSqF: Mat? = null
        var meanSquared: Mat? = null
        var varF: Mat? = null
        var stdF: Mat? = null
        var threshF: Mat? = null
        var binary: Mat? = null
        var bridged: Mat? = null
        var blended: Mat? = null
        var outRgba: Mat? = null
        val rgbCh = ArrayList<Mat>(3)
        val labCh = ArrayList<Mat>(3)
        try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            rgb = Mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Core.split(rgb, rgbCh)

            // min(R, G, B) makes blue/red/purple ballpoint handwriting crisp dark strokes instead of washed-out gray
            minRg = Mat()
            inkGray = Mat()
            Core.min(rgbCh[0], rgbCh[1], minRg)
            Core.min(minRg, rgbCh[2], inkGray)

            // Extra CIE Lab b-channel boost for blue ballpoint ink on yellowed/cream paper
            lab = Mat()
            Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
            Core.split(lab, labCh)
            const124 = Mat(labCh[2].size(), CvType.CV_8UC1, Scalar(124.0))
            blueBoost = Mat()
            Core.subtract(const124, labCh[2], blueBoost)
            Core.multiply(blueBoost, Scalar(1.5), blueBoost)
            Core.subtract(inkGray, blueBoost, inkGray)

            denoised = Mat()
            Imgproc.bilateralFilter(inkGray, denoised, 5, 35.0, 35.0)

            // Fast vectorized Sauvola local threshold: T = mean * (1 + 0.22 * (std / 128 - 1))
            val win = (min(denoised.cols(), denoised.rows()) / 38).coerceIn(19, 45).let { if (it % 2 == 0) it + 1 else it }
            grayF = Mat()
            denoised.convertTo(grayF, CvType.CV_32F)
            meanF = Mat()
            Imgproc.boxFilter(grayF, meanF, CvType.CV_32F, Size(win.toDouble(), win.toDouble()))
            sqF = Mat()
            Core.multiply(grayF, grayF, sqF)
            meanSqF = Mat()
            Imgproc.boxFilter(sqF, meanSqF, CvType.CV_32F, Size(win.toDouble(), win.toDouble()))
            meanSquared = Mat()
            Core.multiply(meanF, meanF, meanSquared)
            varF = Mat()
            Core.subtract(meanSqF, meanSquared, varF)
            Core.max(varF, Scalar(0.0), varF)
            stdF = Mat()
            Core.sqrt(varF, stdF)

            threshF = Mat()
            Core.multiply(stdF, Scalar(0.22 / 128.0), threshF)
            Core.add(threshF, Scalar(1.0 - 0.22), threshF)
            Core.multiply(meanF, threshF, threshF)

            binary = Mat()
            Core.compare(grayF, threshF, binary, Core.CMP_GT)

            // Gentle horizontal shirorekha bridge (2x1 erode on white background = close 1px gaps along dark top bar)
            val bridgeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0, 1.0))
            bridged = Mat()
            try {
                Imgproc.erode(binary, bridged, bridgeK)
            } finally {
                bridgeK.release()
            }

            // Blend 65% Sauvola crisp ink + 35% bilateral grayscale to preserve smooth glyph edges for ML Kit
            blended = Mat()
            Core.addWeighted(bridged, 0.65, denoised, 0.35, 0.0, blended)

            outRgba = Mat()
            Imgproc.cvtColor(blended, outRgba, Imgproc.COLOR_GRAY2RGBA)
            val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBmp)
            return outBmp
        } catch (_: Throwable) {
            return imageProcessor.prepareForOcr(capped)
        } finally {
            for (m in rgbCh) m.release()
            for (m in labCh) m.release()
            outRgba?.release()
            blended?.release()
            bridged?.release()
            binary?.release()
            threshF?.release()
            stdF?.release()
            varF?.release()
            meanSquared?.release()
            meanSqF?.release()
            sqF?.release()
            meanF?.release()
            grayF?.release()
            denoised?.release()
            blueBoost?.release()
            const124?.release()
            inkGray?.release()
            minRg?.release()
            lab?.release()
            rgb?.release()
            rgba?.release()
            if (soft !== capped && !soft.isRecycled) soft.recycle()
            if (capped !== bitmap && !capped.isRecycled) capped.recycle()
        }
    } // Close prepareBlueInkAndSauvolaVariant

    /**
     * **ML Kit Variant C** (Ruled Notebook / Form Underlines / Carbon Bleed-Through):
     * Detects thin long horizontal ruling lines (`>= pageWidth / 12`) that collide with Devanagari
     * shirorekha bars and inpaints them via OpenCV Telea inpainting before sending the clean image
     * to **Google ML Kit Text Recognition**.
     */
    fun prepareRuledLineRemovedVariant(bitmap: Bitmap, imageProcessor: ImageProcessor): Bitmap { // Remove ruled notebook/form lines for ML Kit
        val flattened = imageProcessor.prepareForOcr(capResolution(bitmap, 2600))
        if (!ImageProcessor.isOpenCvInitialized) return flattened
        val soft = ensureSoftwareArgb(flattened)
        var rgba: Mat? = null
        var gray: Mat? = null
        var binInv: Mat? = null
        var horizLines: Mat? = null
        var inpaintMask: Mat? = null
        var inpainted: Mat? = null
        var blur: Mat? = null
        var sharpened: Mat? = null
        var outRgba: Mat? = null
        try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            binInv = Mat()
            Imgproc.adaptiveThreshold(gray, binInv, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 17, 10.0)

            val ruleLen = max(65, gray.cols() / 12)
            val hk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(ruleLen.toDouble(), 1.0))
            val dilK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 3.0))
            horizLines = Mat()
            inpaintMask = Mat()
            try {
                Imgproc.morphologyEx(binInv, horizLines, Imgproc.MORPH_OPEN, hk)
                Imgproc.dilate(horizLines, inpaintMask, dilK)
            } finally {
                hk.release()
                dilK.release()
            }

            inpainted = Mat()
            if (Core.countNonZero(inpaintMask) > gray.cols() * 2) {
                try {
                    Photo.inpaint(gray, inpaintMask, inpainted, 2.0, Photo.INPAINT_TELEA)
                } catch (_: Throwable) {
                    gray.copyTo(inpainted)
                    inpainted.setTo(Scalar(248.0), inpaintMask)
                }
            } else {
                gray.copyTo(inpainted)
            }

            blur = Mat()
            sharpened = Mat()
            Imgproc.GaussianBlur(inpainted, blur, Size(0.0, 0.0), 1.4)
            Core.addWeighted(inpainted, 1.45, blur, -0.45, 0.0, sharpened)

            outRgba = Mat()
            Imgproc.cvtColor(sharpened, outRgba, Imgproc.COLOR_GRAY2RGBA)
            val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBmp)
            return outBmp
        } catch (_: Throwable) {
            return flattened
        } finally {
            outRgba?.release()
            sharpened?.release()
            blur?.release()
            inpainted?.release()
            inpaintMask?.release()
            horizLines?.release()
            binInv?.release()
            gray?.release()
            rgba?.release()
            if (soft !== flattened && !soft.isRecycled) soft.recycle()
            if (flattened !== bitmap && !flattened.isRecycled) flattened.recycle()
        }
    } // Close prepareRuledLineRemovedVariant

    /**
     * Conditions an isolated low-confidence line crop strictly for **Google ML Kit 2x Crop Re-OCR**:
     * pads 18%, deskews the individual slanted line by `-lineAngleDegrees`, enhances ink contrast,
     * bicubic-upscales to ML Kit's sweet-spot glyph height (~96px), and adds a 24px white quiet zone.
     */
    fun prepareLineCropForMlKit( // Condition isolated low-confidence line for ML Kit crop re-OCR
        pageBitmap: Bitmap,
        rect: Rect,
        lineAngleDegrees: Float,
        imageProcessor: ImageProcessor
    ): Bitmap? {
        if (pageBitmap.isRecycled || rect.width() < 12 || rect.height() < 8) return null
        val padX = max(12, (rect.width() * 0.08f).toInt())
        val padY = max(10, (rect.height() * 0.22f).toInt())
        val l = (rect.left - padX).coerceIn(0, pageBitmap.width - 1)
        val t = (rect.top - padY).coerceIn(0, pageBitmap.height - 1)
        val r = (rect.right + padX).coerceIn(l + 1, pageBitmap.width)
        val b = (rect.bottom + padY).coerceIn(t + 1, pageBitmap.height)
        val w = r - l
        val h = b - t
        if (w < 12 || h < 8) return null

        var rawCrop: Bitmap? = null
        var deskewed: Bitmap? = null
        var conditioned: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            rawCrop = Bitmap.createBitmap(pageBitmap, l, t, w, h)
            deskewed = if (abs(lineAngleDegrees) in 1.2f..18.0f) {
                deskewBitmap(rawCrop, -lineAngleDegrees)
            } else {
                rawCrop
            }
            conditioned = try {
                imageProcessor.prepareForOcr(deskewed)
            } catch (_: Throwable) {
                deskewed
            }

            val targetH = 96f
            var scale = if (conditioned.height < targetH) (targetH / conditioned.height.toFloat()).coerceIn(1.0f, 2.6f) else 1.0f
            if (conditioned.width * scale > 1400f) {
                scale = (1400f / conditioned.width.toFloat()).coerceAtLeast(1.0f)
            }
            scaled = if (scale > 1.05f) {
                Bitmap.createScaledBitmap(
                    conditioned,
                    max(1, (conditioned.width * scale).toInt()),
                    max(1, (conditioned.height * scale).toInt()),
                    true
                )
            } else {
                conditioned
            }

            val quietPad = 24
            val padded = Bitmap.createBitmap(scaled.width + quietPad * 2, scaled.height + quietPad * 2, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(padded)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(scaled, quietPad.toFloat(), quietPad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
            padded
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== conditioned && !scaled.isRecycled) scaled.recycle()
            if (conditioned != null && conditioned !== deskewed && !conditioned.isRecycled) conditioned.recycle()
            if (deskewed != null && deskewed !== rawCrop && !deskewed.isRecycled) deskewed.recycle()
            if (rawCrop != null && !rawCrop.isRecycled) rawCrop.recycle()
        }
    } // Close prepareLineCropForMlKit

    /**
     * Computes median dark-ink pixel density across body boxes as baseline for real bold detection.
     */
    fun computeMedianBodyInkDensity(bitmap: Bitmap?, rects: List<Rect>): Float { // Baseline ink density
        if (bitmap == null || bitmap.isRecycled || rects.isEmpty()) return 0.16f
        val densities = ArrayList<Float>(min(rects.size, 30))
        val step = max(1, rects.size / 30)
        var i = 0
        while (i < rects.size && densities.size < 30) {
            val d = measureBoxInkDensity(bitmap, rects[i])
            if (d in 0.03f..0.65f) densities.add(d)
            i += step
        }
        if (densities.isEmpty()) return 0.16f
        densities.sort()
        return densities[densities.size / 2]
    } // Close computeMedianBodyInkDensity

    /**
     * Samples the authentic ink color and bold stroke weight of [rect] on [bitmap].
     * Returns `(hexColorOrNull, isBold)` where `hexColorOrNull` is `null` for standard black/dark-gray
     * printed text (preventing synthetic blue headings on black-ink legal filings!).
     */
    fun sampleInkColorAndBoldness( // Sample real ink hex color & stroke boldness
        bitmap: Bitmap?,
        rect: Rect?,
        medianBodyInkDensity: Float
    ): Pair<String?, Boolean> {
        if (bitmap == null || bitmap.isRecycled || rect == null) return Pair(null, false)
        val l = rect.left.coerceIn(0, bitmap.width - 1)
        val t = rect.top.coerceIn(0, bitmap.height - 1)
        val r = rect.right.coerceIn(l + 1, bitmap.width)
        val b = rect.bottom.coerceIn(t + 1, bitmap.height)
        val w = r - l
        val h = b - t
        if (w < 8 || h < 6) return Pair(null, false)

        return try {
            val stepX = max(1, w / 48)
            val stepY = max(1, h / 16)
            var total = 0
            var darkCount = 0
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var colorCount = 0
            val hsv = FloatArray(3)
            val rowPixels = IntArray(w)

            var y = t
            while (y < b) {
                bitmap.getPixels(rowPixels, 0, w, l, y, w, 1)
                var xOff = 0
                while (xOff < w) {
                    val px = rowPixels[xOff]
                    val red = (px shr 16) and 0xFF
                    val green = (px shr 8) and 0xFF
                    val blue = px and 0xFF
                    val luma = (red * 299 + green * 587 + blue * 114) / 1000
                    total++
                    if (luma < 155) {
                        darkCount++
                        Color.RGBToHSV(red, green, blue, hsv)
                        if (hsv[1] >= 0.28f && hsv[2] <= 0.82f) {
                            rSum += red
                            gSum += green
                            bSum += blue
                            colorCount++
                        }
                    }
                    xOff += stepX
                }
                y += stepY
            }

            val density = if (total > 0) darkCount.toFloat() / total.toFloat() else 0f
            val isBold = medianBodyInkDensity > 0.04f && density > medianBodyInkDensity * 1.28f && density < 0.65f
            val hexColor = if (darkCount > 0 && colorCount.toFloat() / darkCount.toFloat() >= 0.45f) {
                val avgR = (rSum / colorCount).toInt().coerceIn(0, 255)
                val avgG = (gSum / colorCount).toInt().coerceIn(0, 255)
                val avgB = (bSum / colorCount).toInt().coerceIn(0, 255)
                String.format(java.util.Locale.US, "%02X%02X%02X", avgR, avgG, avgB)
            } else {
                null
            }
            Pair(hexColor, isBold)
        } catch (_: Throwable) {
            Pair(null, false)
        }
    } // Close sampleInkColorAndBoldness

    private fun measureBoxInkDensity(bitmap: Bitmap, rect: Rect): Float {
        val l = rect.left.coerceIn(0, bitmap.width - 1)
        val t = rect.top.coerceIn(0, bitmap.height - 1)
        val r = rect.right.coerceIn(l + 1, bitmap.width)
        val b = rect.bottom.coerceIn(t + 1, bitmap.height)
        val w = r - l
        val h = b - t
        if (w < 8 || h < 6) return 0f
        val stepX = max(1, w / 40)
        val stepY = max(1, h / 12)
        val rowPixels = IntArray(w)
        var total = 0
        var dark = 0
        var y = t
        while (y < b) {
            bitmap.getPixels(rowPixels, 0, w, l, y, w, 1)
            var xOff = 0
            while (xOff < w) {
                val px = rowPixels[xOff]
                val luma = (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
                total++
                if (luma < 155) dark++
                xOff += stepX
            }
            y += stepY
        }
        return if (total > 0) dark.toFloat() / total.toFloat() else 0f
    } // Close measureBoxInkDensity

    private fun ensureSoftwareArgb(bitmap: Bitmap): Bitmap {
        return if (bitmap.config != Bitmap.Config.ARGB_8888) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
        } else {
            bitmap
        }
    } // Close ensureSoftwareArgb

    private fun capResolution(bitmap: Bitmap, maxDim: Int): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= maxDim) return bitmap
        val s = maxDim.toFloat() / maxSide.toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            max(1, (bitmap.width * s).toInt()),
            max(1, (bitmap.height * s).toInt()),
            true
        )
    } // Close capResolution

    /**
     * Conditions a cropped low-confidence handwriting or degraded-print strip for on-device
     * **<2 GB Vision-Language Models** (Qwen2-VL 2B, InternVL3.5 1B/2B, FastVLM 0.5B):
     * - Darkens blue/violet ballpoint pen ink via `min(R,G,B)` + CIE Lab `b`-channel boost so pale
     *   blue handwriting stands out sharply instead of washing out in standard grayscale!
     * - Deskews slanted handwritten strips using ML Kit's `-lineAngleDegrees`.
     * - Preserves smooth anti-aliased grayscale gradients (NO harsh binarization, which hurts VLMs),
     *   upscales tiny strips to >= 128px height (capped at 768px max side), and adds a 16px white border.
     */
    fun prepareCropForVlm( // Blue-ink-aware, slant-deskewed, anti-aliased VLM crop conditioner
        crop: Bitmap,
        lineAngleDegrees: Float = 0f,
        imageProcessor: ImageProcessor? = null
    ): Bitmap {
        if (crop.isRecycled || crop.width < 8 || crop.height < 8) return crop
        val deskewed = if (abs(lineAngleDegrees) in 1.2f..18.0f) {
            deskewBitmap(crop, -lineAngleDegrees)
        } else {
            crop
        }

        val enhanced = if (ImageProcessor.isOpenCvInitialized) {
            enhanceBlueInkSmoothGrayscaleOpenCv(deskewed) ?: (imageProcessor?.prepareForOcr(deskewed) ?: deskewed)
        } else {
            imageProcessor?.prepareForOcr(deskewed) ?: deskewed
        }

        val w = enhanced.width.coerceAtLeast(1)
        val h = enhanced.height.coerceAtLeast(1)
        val maxSideCap = 768f
        val minTargetH = 128f
        var scale = 1.0f
        if (h < minTargetH && max(w, h) * (minTargetH / h) <= maxSideCap) {
            scale = (minTargetH / h).coerceAtMost(2.5f)
        }
        if (max(w, h) * scale > maxSideCap) {
            scale = maxSideCap / max(w, h).toFloat()
        }

        val scaledW = (w * scale).toInt().coerceAtLeast(1)
        val scaledH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = if (scaledW != w || scaledH != h) {
            Bitmap.createScaledBitmap(enhanced, scaledW, scaledH, true)
        } else {
            enhanced
        }

        val pad = 16
        val padded = Bitmap.createBitmap(scaled.width + pad * 2, scaled.height + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))

        if (scaled !== enhanced && !scaled.isRecycled) scaled.recycle()
        if (enhanced !== deskewed && !enhanced.isRecycled) enhanced.recycle()
        if (deskewed !== crop && !deskewed.isRecycled) deskewed.recycle()
        return padded
    } // Close prepareCropForVlm

    private fun enhanceBlueInkSmoothGrayscaleOpenCv(bitmap: Bitmap): Bitmap? { // Smooth blue-pen-preserving grayscale (zero binarization!)
        val soft = ensureSoftwareArgb(bitmap)
        var rgba: Mat? = null
        var rgb: Mat? = null
        var lab: Mat? = null
        var minRg: Mat? = null
        var inkGray: Mat? = null
        var const124: Mat? = null
        var blueBoost: Mat? = null
        var claheOut: Mat? = null
        var outRgba: Mat? = null
        val rgbCh = ArrayList<Mat>(3)
        val labCh = ArrayList<Mat>(3)
        return try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            rgb = Mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Core.split(rgb, rgbCh)
            minRg = Mat()
            inkGray = Mat()
            Core.min(rgbCh[0], rgbCh[1], minRg)
            Core.min(minRg, rgbCh[2], inkGray)

            lab = Mat()
            Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
            Core.split(lab, labCh)
            const124 = Mat(labCh[2].size(), CvType.CV_8UC1, Scalar(124.0))
            blueBoost = Mat()
            Core.subtract(const124, labCh[2], blueBoost)
            Core.multiply(blueBoost, Scalar(1.4), blueBoost)
            Core.subtract(inkGray, blueBoost, inkGray)

            claheOut = Mat()
            Imgproc.createCLAHE(1.8, Size(8.0, 8.0)).apply(inkGray, claheOut)

            // Gently attenuate long, razor-thin horizontal form underlines (>= 85px wide, <= 2px tall)
            // so handwritten fill-in descenders/matras separate cleanly without harming Devanagari shirorekhas
            if (claheOut.cols() >= 180 && claheOut.rows() >= 48) {
                val inv = Mat()
                val hMask = Mat()
                val hKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(max(85, claheOut.cols() / 4).toDouble(), 1.0))
                val vBridge = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 3.0))
                val strokeProtect = Mat()
                try {
                    Imgproc.adaptiveThreshold(claheOut, inv, 255.0, Imgproc.ADAPTIVE_THRESH_MEAN_C, Imgproc.THRESH_BINARY_INV, 21, 14.0)
                    Imgproc.morphologyEx(inv, hMask, Imgproc.MORPH_OPEN, hKernel)
                    // Protect vertical ink strokes crossing the underline so characters aren't broken
                    Imgproc.morphologyEx(inv, strokeProtect, Imgproc.MORPH_OPEN, vBridge)
                    Core.subtract(hMask, strokeProtect, hMask)
                    claheOut.setTo(Scalar(242.0), hMask)
                } finally {
                    strokeProtect.release()
                    vBridge.release()
                    hKernel.release()
                    hMask.release()
                    inv.release()
                }
            }

            outRgba = Mat()
            Imgproc.cvtColor(claheOut, outRgba, Imgproc.COLOR_GRAY2RGBA)
            val out = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, out)
            out
        } catch (_: Throwable) {
            null
        } finally {
            for (m in rgbCh) m.release()
            for (m in labCh) m.release()
            outRgba?.release()
            claheOut?.release()
            blueBoost?.release()
            const124?.release()
            inkGray?.release()
            minRg?.release()
            lab?.release()
            rgb?.release()
            rgba?.release()
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close enhanceBlueInkSmoothGrayscaleOpenCv

    /**
     * Detects **Missed Handwritten Ink Zones** on [pageBitmap] where Google ML Kit produced ZERO
     * bounding boxes (e.g., messy cursive Devanagari annotations or handwritten remarks) outside all
     * existing ML Kit lines, confirmed tables, and detected figures/maps/stamps.
     * Used exclusively by AI Mode (`AiInferenceService`) to recover un-boxed handwriting via VLM.
     */
    fun detectMissedInkZones( // OpenCV un-boxed cursive handwriting zone finder for AI Mode VLM recovery
        pageBitmap: Bitmap?,
        existingLineBoxes: List<BoxBounds>,
        tableBoxes: List<BoxBounds>,
        figureBoxes: List<BoxBounds>,
        maxZones: Int = 4
    ): List<BoxBounds> {
        if (!ImageProcessor.isOpenCvInitialized || pageBitmap == null || pageBitmap.isRecycled) return emptyList()
        if (pageBitmap.width < 200 || pageBitmap.height < 200) return emptyList()

        val origW = pageBitmap.width
        val origH = pageBitmap.height
        val scale = min(1f, 1000f / max(origW, origH).toFloat())
        val workW = max(1, (origW * scale).toInt())
        val workH = max(1, (origH * scale).toInt())
        val workBmp = if (scale < 0.99f) Bitmap.createScaledBitmap(pageBitmap, workW, workH, true) else pageBitmap
        val soft = ensureSoftwareArgb(workBmp)

        var rgba: Mat? = null
        var gray: Mat? = null
        var ink: Mat? = null
        var closed: Mat? = null
        var hierarchy: Mat? = null
        val contours = ArrayList<org.opencv.core.MatOfPoint>()
        return try {
            rgba = Mat()
            Utils.bitmapToMat(soft, rgba)
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            ink = Mat()
            Imgproc.adaptiveThreshold(gray, ink, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY_INV, 21, 13.0)

            // Suppress outer 2.5% page edge shadows
            val bx = max(6, (workW * 0.025f).toInt())
            val by = max(6, (workH * 0.025f).toInt())
            ink.rowRange(0, by).setTo(Scalar(0.0))
            ink.rowRange(workH - by, workH).setTo(Scalar(0.0))
            ink.colRange(0, bx).setTo(Scalar(0.0))
            ink.colRange(workW - bx, workW).setTo(Scalar(0.0))

            // Mask out ALL existing ML Kit lines, tables, and visual figures/maps/stamps
            val pad = max(8, (workW * 0.010f).toInt())
            for (b in existingLineBoxes + tableBoxes + figureBoxes) {
                val x1 = ((b.left * scale).toInt() - pad).coerceIn(0, workW - 1)
                val y1 = ((b.top * scale).toInt() - pad).coerceIn(0, workH - 1)
                val x2 = ((b.right * scale).toInt() + pad).coerceIn(x1 + 1, workW)
                val y2 = ((b.bottom * scale).toInt() + pad).coerceIn(y1 + 1, workH)
                ink.submat(y1, y2, x1, x2).setTo(Scalar(0.0))
            }

            // Strip pure horizontal & vertical table ruling bars so border lines aren't detected as missed text
            val hRuleK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(max(45, workW / 8).toDouble(), 1.0))
            val vRuleK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, max(35, workH / 16).toDouble()))
            val hRuleMask = Mat()
            val vRuleMask = Mat()
            val ruleDilK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
            try {
                Imgproc.morphologyEx(ink, hRuleMask, Imgproc.MORPH_OPEN, hRuleK)
                Imgproc.morphologyEx(ink, vRuleMask, Imgproc.MORPH_OPEN, vRuleK)
                Core.bitwise_or(hRuleMask, vRuleMask, hRuleMask)
                Imgproc.dilate(hRuleMask, hRuleMask, ruleDilK)
                Core.subtract(ink, hRuleMask, ink)
            } finally {
                hRuleK.release()
                vRuleK.release()
                hRuleMask.release()
                vRuleMask.release()
                ruleDilK.release()
            }

            // Connect nearby handwritten words horizontally into readable text line/strip candidates
            val openK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(2.0, 2.0))
            val closeK = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(max(18, workW / 26).toDouble(), max(8, workH / 90).toDouble()))
            closed = Mat()
            try {
                Imgproc.morphologyEx(ink, closed, Imgproc.MORPH_OPEN, openK)
                Imgproc.morphologyEx(closed, closed, Imgproc.MORPH_CLOSE, closeK)
            } finally {
                openK.release()
                closeK.release()
            }

            hierarchy = Mat()
            Imgproc.findContours(closed, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            val invScale = 1f / scale
            val zones = mutableListOf<Pair<BoxBounds, Double>>()
            for (c in contours) {
                val r = Imgproc.boundingRect(c)
                // Text-band proportions: reasonably wide, bounded height (not a giant drawing!)
                val wOrig = (r.width * invScale).toInt()
                val hOrig = (r.height * invScale).toInt()
                if (wOrig < max(90, (origW * 0.08f).toInt()) || hOrig < 22 || hOrig > (origH * 0.28f).toInt()) continue
                val aspect = wOrig.toFloat() / hOrig.toFloat().coerceAtLeast(1f)
                if (aspect < 1.3f) continue // Skip square stamps/sketches; keep horizontal text-line strips

                val sub = ink.submat(r)
                val nz = Core.countNonZero(sub)
                sub.release()
                val density = nz.toDouble() / (r.width.toDouble() * r.height.toDouble()).coerceAtLeast(1.0)
                if (density !in 0.028..0.46) continue

                val padX = max(12, (origW * 0.01f).toInt())
                val padY = max(10, (origH * 0.008f).toInt())
                val origBox = BoxBounds(
                    left = ((r.x * invScale).toInt() - padX).coerceIn(0, origW - 1),
                    top = ((r.y * invScale).toInt() - padY).coerceIn(0, origH - 1),
                    right = (((r.x + r.width) * invScale).toInt() + padX).coerceIn(1, origW),
                    bottom = (((r.y + r.height) * invScale).toInt() + padY).coerceIn(1, origH)
                )
                zones.add(Pair(origBox, density * wOrig.toDouble()))
            }

            zones.sortedByDescending { it.second }
                .take(maxZones)
                .map { it.first }
                .sortedBy { it.top }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            for (c in contours) c.release()
            hierarchy?.release()
            closed?.release()
            ink?.release()
            gray?.release()
            rgba?.release()
            if (soft !== workBmp && !soft.isRecycled) soft.recycle()
            if (workBmp !== pageBitmap && !workBmp.isRecycled) workBmp.recycle()
        }
    } // Close detectMissedInkZones
} // Close MlKitImageConditioner
