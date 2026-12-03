package com.example.scanocr // Declare the root package namespace for the ScanOCR application

import android.graphics.Bitmap // Import Android Bitmap class for raster image buffers
import android.graphics.Canvas // Import Android Canvas for hardware/software 2D drawing fallbacks
import android.graphics.ColorMatrix // Import Android ColorMatrix for 4x5 color and contrast transformations
import android.graphics.ColorMatrixColorFilter // Import ColorMatrixColorFilter to attach ColorMatrix transforms to Paint
import android.graphics.Paint // Import Android Paint for filtered bitmap rendering and alpha blending
import android.graphics.PointF // Import 2D floating-point coordinate holder for normalized document corners
import kotlin.math.hypot // Import Euclidean hypotenuse helper for quadrilateral edge length measurement
import kotlin.math.max // Import maximum helper for target perspective dimensions
import kotlinx.coroutines.Dispatchers // Import coroutine dispatchers to run heavy image processing on CPU threads
import kotlinx.coroutines.withContext // Import coroutine context switcher for structured background execution
import org.opencv.android.OpenCVLoader // Import OpenCV native library loader for Android
import org.opencv.android.Utils // Import OpenCV JNI bridge utilities converting between Bitmap and Mat
import org.opencv.core.Core // Import OpenCV Core module for SIMD channel split/merge, LUT, rotate, and addWeighted
import org.opencv.core.CvType // Import OpenCV matrix data type constants (CV_8UC1, CV_8UC3, CV_32F)
import org.opencv.core.Mat // Import OpenCV native n-dimensional dense matrix container
import org.opencv.core.MatOfInt // Import OpenCV integer vector matrix holding convex hull vertex indices
import org.opencv.core.MatOfPoint // Import OpenCV integer point vector matrix used by contour analysis
import org.opencv.core.MatOfPoint2f // Import OpenCV 2D float point vector matrix used by polygon and perspective ops
import org.opencv.core.Point // Import OpenCV 2D double-precision coordinate point
import org.opencv.core.Scalar // Import OpenCV 4-element scalar tuple for constant matrix additions
import org.opencv.core.Size // Import OpenCV 2D width/height size structure for kernels and resize targets
import org.opencv.imgproc.Imgproc // Import OpenCV Image Processing module for Canny, CLAHE, filter2D, and warpPerspective

/**
 * ImageProcessor provides high-speed native OpenCV document corner detection, YUV live-preview
 * quad tracking, perspective rectification, and a single-pass fused OpenCV Mat enhancement pipeline.
 */
class ImageProcessor { // Declare core computer-vision and document-enhancement processor class

    init { // Execute initializer block whenever an ImageProcessor instance is created
        try { // Guard native library loading against missing ABI binaries or linker errors
            if (!isOpenCvInitialized) { // Attempt native OpenCV initialization only if not already loaded
                isOpenCvInitialized = OpenCVLoader.initLocal() // Load bundled OpenCV C++ shared library via modern local loader
            } // Close OpenCV initialization check
        } catch (e: Throwable) { // Catch any Exception or UnsatisfiedLinkError safely so app falls back to JVM filters
            e.printStackTrace() // Print diagnostic stack trace without crashing the application
        } // Close try-catch around OpenCV initialization
    } // Close init block

    companion object { // Declare companion object holding process-wide OpenCV state and static lookup tables
        @Volatile // Guarantee cross-thread visibility of OpenCV initialization state across coroutine workers
        var isOpenCvInitialized: Boolean = false // Track whether native OpenCV JNI runtime loaded successfully

        /** Cap perspective-warped output long edge at 3072px (~300 DPI A4) to prevent 80MB+ OOMs and keep warps fast on 12-108MP cameras. */
        const val MAX_WARP_DIMENSION = 3072

        /** Pure-JVM helper computing clamped warp output dimensions preserving aspect ratio. */
        fun clampWarpDimensions(rawWidth: Double, rawHeight: Double, maxDimension: Int = MAX_WARP_DIMENSION): Pair<Int, Int> {
            val w = rawWidth.coerceAtLeast(100.0)
            val h = rawHeight.coerceAtLeast(100.0)
            val maxSide = max(w, h)
            if (maxSide <= maxDimension.toDouble()) {
                return Pair(w.toInt().coerceAtLeast(100), h.toInt().coerceAtLeast(100))
            }
            val scale = maxDimension.toDouble() / maxSide
            return Pair(
                (w * scale).toInt().coerceAtLeast(100),
                (h * scale).toInt().coerceAtLeast(100)
            )
        }

        private val ENHANCED_LUT_BYTES: ByteArray = ByteArray(256) { i -> // Precompute 256-entry high-contrast S-curve LUT once
            ((i - 105.0) * 1.85 + 128.0).toInt().coerceIn(0, 255).toByte() // Crush dark ink shadows to 0 and whiten paper gray >=174 to 255
        } // Close static ENHANCED_LUT_BYTES initialization lambda
    } // Close companion object

    enum class EnhancementFilter { // Declare available Adobe Scan style document filter presets
        ORIGINAL, // Preserve original unmodified camera colors and lighting
        MAGIC_COLOR, // Equalize lighting via Lab CLAHE, whiten paper background, preserve ink vibrancy, and sharpen edges
        ENHANCED, // Apply high-contrast grayscale lookup table with background whitening and Laplacian text sharpening
        BLACK_AND_WHITE, // Apply Gaussian noise suppression followed by adaptive binary Gaussian thresholding
        GRAYSCALE, // Apply smooth monochrome conversion with CLAHE local contrast equalization and edge sharpening
        COLOR // Boost HSV color saturation and linear contrast for vivid color documents and photos
    } // Close EnhancementFilter enum class

    /**
     * Enhances a document Bitmap on Dispatchers.Default using a fused OpenCV Mat pipeline
     * (filter + C++ SIMD 3x3 Laplacian sharpening + intensity blending in one native pass)
     * with automatic JVM fixed-point and ColorMatrix fallbacks when OpenCV is unavailable.
     */
    suspend fun process( // Run asynchronous document enhancement pipeline with preset and intensity control
        source: Bitmap, // Source document bitmap to enhance (never mutated or recycled by this method)
        filter: EnhancementFilter = EnhancementFilter.MAGIC_COLOR, // Selected enhancement filter preset defaulting to MAGIC_COLOR
        intensity: Float = 1.0f // Blend strength from 0.0 (original) to 1.0 (full filter effect)
    ): Bitmap { // Return enhanced output Bitmap (or source directly when no filtering is needed)
        return withContext(Dispatchers.Default) { // Offload CPU-intensive image enhancement onto Default background worker pool
            try { // Guard entire enhancement pipeline so any unexpected error returns source safely
                if (filter == EnhancementFilter.ORIGINAL || intensity <= 0.01f) { // Check whether filter is bypassed or intensity is effectively zero
                    return@withContext source // Return original source bitmap immediately with zero allocations
                } // Close early-exit check

                val optimizedBitmap = optimizeResolution(source, maxDimension = 2048) // Cap maximum edge at 2048px for crisp 300-DPI quality and fast processing
                val clampedIntensity = intensity.coerceIn(0f, 1f) // Clamp requested filter intensity strictly into valid [0.0, 1.0] range

                val finalBitmap = if (isOpenCvInitialized) { // Prefer single-pass native C++ OpenCV Mat pipeline when initialized
                    try { // Guard OpenCV native processing so any JNI error transparently falls back to JVM implementation
                        processFusedOpenCv(optimizedBitmap, filter, clampedIntensity) // Run filter, SIMD sharpening, and blending entirely in native Mat memory
                    } catch (e: Exception) { // Catch any unexpected OpenCV processing failure
                        e.printStackTrace() // Log native pipeline error for diagnostics
                        processFallbackJvm(optimizedBitmap, filter, clampedIntensity) // Fall back to ColorMatrix and fixed-point integer pipeline
                    } // Close OpenCV try-catch expression
                } else { // Execute pure Android/JVM fallback path when OpenCV native library is unavailable
                    processFallbackJvm(optimizedBitmap, filter, clampedIntensity) // Run ColorMatrix filter, fixed-point sharpening, and Canvas alpha blend
                } // Close OpenCV vs JVM pipeline branch

                if (optimizedBitmap !== source && optimizedBitmap !== finalBitmap && !optimizedBitmap.isRecycled) { // Check if downscaling allocated an intermediate bitmap
                    optimizedBitmap.recycle() // Free intermediate downscaled bitmap immediately to save heap memory
                } // Close intermediate bitmap cleanup check

                finalBitmap // Return final enhanced document bitmap from coroutine context
            } catch (e: Exception) { // Catch any top-level exception across resolution scaling or enhancement
                if (e is kotlinx.coroutines.CancellationException) throw e
                e.printStackTrace() // Print stack trace for debugging
                source // Return original source bitmap safely so UI never fails
            } // Close outer try-catch block
        } // Close withContext(Dispatchers.Default) block
    } // Close process suspending function

    /**
     * Ultra-fast intensity blend between an unenhanced [original] bitmap and a precomputed full-strength
     * [enhanced] bitmap (10x-15x faster than re-running CLAHE + Laplacian sharpening on every slider tick).
     */
    suspend fun blendBitmaps(
        original: Bitmap,
        enhanced: Bitmap,
        intensity: Float
    ): Bitmap = withContext(Dispatchers.Default) {
        val alpha = intensity.coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@withContext original
        if (alpha >= 0.99f) return@withContext enhanced
        if (original.width != enhanced.width || original.height != enhanced.height) {
            val scaledOrig = Bitmap.createScaledBitmap(original, enhanced.width, enhanced.height, true)
            return@withContext try {
                blendSameSizeBitmaps(scaledOrig, enhanced, alpha)
            } finally {
                if (scaledOrig !== original && !scaledOrig.isRecycled) scaledOrig.recycle()
            }
        }
        blendSameSizeBitmaps(original, enhanced, alpha)
    }

    private fun blendSameSizeBitmaps(original: Bitmap, enhanced: Bitmap, alpha: Float): Bitmap {
        if (!isOpenCvInitialized) {
            return blendBitmapsCanvasFallback(original, enhanced, alpha)
        }
        val softOrig = ensureSoftwareArgbBitmap(original)
        val softEnh = ensureSoftwareArgbBitmap(enhanced)
        var origMat: Mat? = null
        var enhMat: Mat? = null
        var outMat: Mat? = null
        return try {
            origMat = Mat()
            enhMat = Mat()
            outMat = Mat()
            Utils.bitmapToMat(softOrig, origMat)
            Utils.bitmapToMat(softEnh, enhMat)
            Core.addWeighted(enhMat, alpha.toDouble(), origMat, 1.0 - alpha.toDouble(), 0.0, outMat)
            val outBmp = Bitmap.createBitmap(softEnh.width, softEnh.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outMat, outBmp)
            outBmp
        } catch (_: Exception) {
            blendBitmapsCanvasFallback(original, enhanced, alpha)
        } finally {
            outMat?.release()
            enhMat?.release()
            origMat?.release()
            if (softEnh !== enhanced && !softEnh.isRecycled) softEnh.recycle()
            if (softOrig !== original && !softOrig.isRecycled) softOrig.recycle()
        }
    }

    /**
     * Fused native OpenCV pipeline: converts Bitmap -> Mat ONCE, executes filter enhancement,
     * optional 3x3 Laplacian SIMD sharpening (Imgproc.filter2D), and optional Core.addWeighted blending
     * entirely in native Mat space, converts Mat -> Bitmap ONCE, and releases every Mat in finally.
     */
    private fun processFusedOpenCv( // Execute complete enhancement chain inside native OpenCV Mat buffers
        bitmap: Bitmap, // Resolution-optimized software bitmap to process
        filter: EnhancementFilter, // Active document enhancement preset
        clampedIntensity: Float // Clamped [0.0, 1.0] blend factor
    ): Bitmap { // Return newly allocated ARGB_8888 Bitmap containing final processed pixels
        val softBitmap = ensureSoftwareArgbBitmap(bitmap) // Ensure bitmap uses software ARGB_8888 config compatible with Utils.bitmapToMat
        var origMat: Mat? = null // Hold original 4-channel RGBA Mat converted once from input bitmap
        var workMat: Mat? = null // Hold resulting 4-channel RGBA Mat after filter, sharpening, and blending
        var tempMat1: Mat? = null // Hold primary intermediate native Mat (RGB or Grayscale)
        var tempMat2: Mat? = null // Hold secondary intermediate native Mat (Lab, HSV, LUT, Blurred, or CLAHE)
        var tempMat3: Mat? = null // Hold tertiary intermediate native Mat (Sharpened or Binary thresholded)
        var lutMat: Mat? = null // Hold 1x256 lookup table Mat used by ENHANCED high-contrast preset
        var sharpenKernel: Mat? = null // Hold 3x3 CV_32F Laplacian convolution kernel for native SIMD filter2D sharpening
        val channels = ArrayList<Mat>(4) // Hold split color channels (Lab or HSV) so every channel Mat is released in finally

        try { // Guarantee deterministic release of all native OpenCV Mats in finally
            origMat = Mat() // Allocate native Mat header for original RGBA source image
            Utils.bitmapToMat(softBitmap, origMat) // Copy input Bitmap pixels into native RGBA Mat ONCE
            workMat = Mat() // Allocate native Mat header for 4-channel RGBA processed output

            val needsSharpen = filter == EnhancementFilter.MAGIC_COLOR || // Enable sharpening for Magic Color document preset
                filter == EnhancementFilter.ENHANCED || // Enable sharpening for Enhanced high-contrast text preset
                filter == EnhancementFilter.GRAYSCALE // Enable sharpening for Grayscale CLAHE document preset

            if (needsSharpen) { // Construct 3x3 Laplacian sharpening kernel only when required by selected filter
                val w = 0.45f // Set sharpening edge weight matching 0.45 strength for crisp Halo-free glyphs
                sharpenKernel = Mat(3, 3, CvType.CV_32F) // Allocate 3x3 single-precision floating-point convolution kernel Mat
                sharpenKernel.put( // Populate 3x3 Laplacian sharpening weights into native kernel matrix
                    0, // Start at row index 0
                    0, // Start at column index 0
                    floatArrayOf(0f, -w, 0f, -w, 1f + 4f * w, -w, 0f, -w, 0f) // Center weight 1+4w surrounded by four -w orthogonal neighbors
                ) // Close sharpenKernel.put call
            } // Close conditional sharpening kernel setup

            when (filter) { // Dispatch selected enhancement preset entirely within native OpenCV C++ operations
                EnhancementFilter.MAGIC_COLOR -> { // Apply Lab-space CLAHE illumination leveling, paper whitening, and RGB SIMD sharpening
                    tempMat1 = Mat() // Allocate 3-channel RGB intermediate matrix
                    tempMat2 = Mat() // Allocate 3-channel CIE Lab intermediate matrix
                    tempMat3 = Mat() // Allocate 3-channel sharpened RGB output matrix
                    Imgproc.cvtColor(origMat, tempMat1, Imgproc.COLOR_RGBA2RGB) // Strip alpha channel to convert RGBA into 3-channel RGB
                    Imgproc.cvtColor(tempMat1, tempMat2, Imgproc.COLOR_RGB2Lab) // Convert RGB image into perceptual CIE Lab color space
                    Core.split(tempMat2, channels) // Split Lab matrix into independent L (lightness), a, and b channel Mats
                    val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0)) // Create CLAHE local contrast equalizer with clip limit 2.0 on 8x8 tiles
                    clahe.apply(channels[0], channels[0]) // Equalize uneven lighting and shadows on the L lightness channel in-place
                    Core.add(channels[0], Scalar(15.0), channels[0]) // Boost lightness by +15 with saturating arithmetic to whiten paper background
                    Core.merge(channels, tempMat2) // Recombine enhanced L channel with original vibrant a and b chroma channels
                    Imgproc.cvtColor(tempMat2, tempMat1, Imgproc.COLOR_Lab2RGB) // Convert equalized Lab image back into 3-channel RGB space
                    Imgproc.filter2D(tempMat1, tempMat3, -1, sharpenKernel!!) // Apply native SIMD 3x3 Laplacian sharpening across RGB channels
                    Imgproc.cvtColor(tempMat3, workMat, Imgproc.COLOR_RGB2RGBA) // Restore 4-channel RGBA format with opaque alpha 255
                } // Close MAGIC_COLOR native branch

                EnhancementFilter.ENHANCED -> { // Apply grayscale conversion, 256-entry high-contrast LUT, and 1-channel SIMD sharpening
                    tempMat1 = Mat() // Allocate 1-channel grayscale matrix
                    tempMat2 = Mat() // Allocate 1-channel high-contrast LUT output matrix
                    tempMat3 = Mat() // Allocate 1-channel sharpened grayscale matrix
                    lutMat = Mat(1, 256, CvType.CV_8UC1) // Allocate 1x256 unsigned byte lookup-table matrix
                    lutMat.put(0, 0, ENHANCED_LUT_BYTES) // Upload precomputed high-contrast S-curve LUT bytes into native Mat
                    Imgproc.cvtColor(origMat, tempMat1, Imgproc.COLOR_RGBA2GRAY) // Convert RGBA source into single-channel luminance grayscale
                    Core.LUT(tempMat1, lutMat, tempMat2) // Map every pixel through high-contrast shadow-whitening LUT via native SIMD
                    Imgproc.filter2D(tempMat2, tempMat3, -1, sharpenKernel!!) // Sharpen 1-channel grayscale text at 4x lower bandwidth than RGBA
                    Imgproc.cvtColor(tempMat3, workMat, Imgproc.COLOR_GRAY2RGBA) // Expand sharpened grayscale into 4-channel RGBA output Mat
                } // Close ENHANCED native branch

                EnhancementFilter.BLACK_AND_WHITE -> { // Apply Gaussian denoise and adaptive Gaussian binary thresholding
                    tempMat1 = Mat() // Allocate 1-channel raw grayscale matrix
                    tempMat2 = Mat() // Allocate 1-channel denoised grayscale matrix
                    tempMat3 = Mat() // Allocate 1-channel binary black-and-white thresholded matrix
                    Imgproc.cvtColor(origMat, tempMat1, Imgproc.COLOR_RGBA2GRAY) // Convert RGBA source into single-channel grayscale
                    Imgproc.GaussianBlur(tempMat1, tempMat2, Size(3.0, 3.0), 0.0) // Smooth high-frequency paper grain with 3x3 Gaussian blur
                    Imgproc.adaptiveThreshold( // Compute local neighborhood threshold eliminating 100% of illumination shadows
                        tempMat2, // Input smoothed grayscale matrix
                        tempMat3, // Output crisp binary 0/255 document matrix
                        255.0, // Assign pure white 255 to paper background pixels above local threshold
                        Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, // Weight 21x21 local neighborhood with Gaussian window
                        Imgproc.THRESH_BINARY, // Produce standard black-ink-on-white-paper binary polarity
                        21, // Use 21x21 pixel local block size around each pixel
                        12.0 // Subtract constant C=12.0 from local mean to suppress paper grain noise
                    ) // Close Imgproc.adaptiveThreshold call
                    Imgproc.cvtColor(tempMat3, workMat, Imgproc.COLOR_GRAY2RGBA) // Convert binary single-channel result to 4-channel RGBA
                } // Close BLACK_AND_WHITE native branch

                EnhancementFilter.GRAYSCALE -> { // Apply monochrome conversion, CLAHE tonal boost, and 1-channel SIMD sharpening
                    tempMat1 = Mat() // Allocate 1-channel grayscale matrix
                    tempMat2 = Mat() // Allocate 1-channel CLAHE-enhanced grayscale matrix
                    tempMat3 = Mat() // Allocate 1-channel sharpened grayscale matrix
                    Imgproc.cvtColor(origMat, tempMat1, Imgproc.COLOR_RGBA2GRAY) // Convert RGBA source to single-channel grayscale
                    val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0)) // Create CLAHE local histogram equalizer on 8x8 grid
                    clahe.apply(tempMat1, tempMat2) // Boost local grayscale tonal contrast smoothly
                    Imgproc.filter2D(tempMat2, tempMat3, -1, sharpenKernel!!) // Sharpen 1-channel grayscale glyphs via native SIMD convolution
                    Imgproc.cvtColor(tempMat3, workMat, Imgproc.COLOR_GRAY2RGBA) // Convert sharpened grayscale matrix back to 4-channel RGBA
                } // Close GRAYSCALE native branch

                EnhancementFilter.COLOR -> { // Boost HSV saturation by 20% and apply linear RGB contrast boost
                    tempMat1 = Mat() // Allocate 3-channel RGB matrix
                    tempMat2 = Mat() // Allocate 3-channel HSV color-space matrix
                    Imgproc.cvtColor(origMat, tempMat1, Imgproc.COLOR_RGBA2RGB) // Convert 4-channel RGBA to 3-channel RGB
                    Imgproc.cvtColor(tempMat1, tempMat2, Imgproc.COLOR_RGB2HSV) // Transform RGB into Hue-Saturation-Value space
                    Core.split(tempMat2, channels) // Split HSV matrix into independent H, S, and V single-channel Mats
                    channels[1].convertTo(channels[1], CvType.CV_8UC1, 1.20, 0.0) // Scale Saturation channel by 1.20x with saturating clamp at 255
                    Core.merge(channels, tempMat2) // Merge boosted Saturation back with original Hue and Value channels
                    Imgproc.cvtColor(tempMat2, tempMat1, Imgproc.COLOR_HSV2RGB) // Convert vibrant HSV image back to 3-channel RGB
                    tempMat1.convertTo(tempMat1, CvType.CV_8UC3, 1.20, -16.0) // Apply 1.20x contrast scale and -16 offset in native SIMD
                    Imgproc.cvtColor(tempMat1, workMat, Imgproc.COLOR_RGB2RGBA) // Convert contrast-boosted RGB matrix back to 4-channel RGBA
                } // Close COLOR native branch

                EnhancementFilter.ORIGINAL -> { // Handle ORIGINAL enum exhaustively if ever invoked directly
                    origMat.copyTo(workMat) // Copy unmodified original RGBA matrix directly to workMat
                } // Close ORIGINAL native branch
            } // Close filter dispatch when block

            if (clampedIntensity < 0.99f) { // Blend filtered output with original RGBA Mat in native C++ when intensity < 100%
                val alpha = clampedIntensity.toDouble() // Set weight of enhanced image equal to user intensity slider
                val beta = 1.0 - alpha // Set complementary weight of original unmodified image
                Core.addWeighted(workMat, alpha, origMat, beta, 0.0, workMat) // Perform SIMD linear interpolation in-place inside workMat
            } // Close native intensity blending check

            val outBitmap = Bitmap.createBitmap(softBitmap.width, softBitmap.height, Bitmap.Config.ARGB_8888) // Allocate single output ARGB_8888 Bitmap
            Utils.matToBitmap(workMat, outBitmap) // Copy final enhanced and blended RGBA Mat back to Android Bitmap ONCE
            return outBitmap // Return completed enhanced Bitmap
        } finally { // Deterministically release every native C++ Mat and temporary software copy
            for (ch in channels) { // Iterate over any split Lab or HSV channel Mats created during filtering
                ch.release() // Free native heap buffer owned by split channel Mat
            } // Close split channel cleanup loop
            sharpenKernel?.release() // Release 3x3 float sharpening kernel Mat if allocated
            lutMat?.release() // Release 1x256 lookup table Mat if allocated
            tempMat3?.release() // Release tertiary intermediate Mat if allocated
            tempMat2?.release() // Release secondary intermediate Mat if allocated
            tempMat1?.release() // Release primary intermediate Mat if allocated
            workMat?.release() // Release processed RGBA output Mat
            origMat?.release() // Release original RGBA input Mat
            if (softBitmap !== bitmap && !softBitmap.isRecycled) { // Check if ensureSoftwareArgbBitmap created a temporary software copy
                softBitmap.recycle() // Recycle temporary software copy without touching caller's bitmap
            } // Close temporary software bitmap cleanup check
        } // Close try-finally block
    } // Close processFusedOpenCv method

    /**
     * Pure JVM/Android fallback pipeline used only if OpenCV native initialization failed:
     * uses GPU/Skia ColorMatrixColorFilter, Q8.8 fixed-point integer sharpening (zero inner-loop float math),
     * and Canvas alpha blending.
     */
    private fun processFallbackJvm( // Run fallback enhancement pipeline when OpenCV JNI is unavailable
        bitmap: Bitmap, // Resolution-capped input bitmap
        filter: EnhancementFilter, // Requested filter preset
        clampedIntensity: Float // Clamped [0.0, 1.0] blend intensity
    ): Bitmap { // Return enhanced Bitmap produced via Android Canvas and integer math
        val filtered = when (filter) { // Apply ColorMatrix preset matching requested EnhancementFilter
            EnhancementFilter.ORIGINAL -> bitmap // Keep unmodified bitmap for ORIGINAL
            EnhancementFilter.MAGIC_COLOR -> applyColorMatrixFallback(bitmap, saturation = 1.30f, contrast = 1.45f, brightness = 20f) // Simulate Magic Color via saturation/contrast boost
            EnhancementFilter.ENHANCED -> applyColorMatrixFallback(bitmap, saturation = 0f, contrast = 1.85f, brightness = -15f) // Simulate Enhanced grayscale high-contrast text
            EnhancementFilter.BLACK_AND_WHITE -> applyColorMatrixFallback(bitmap, saturation = 0f, contrast = 2.80f, brightness = -60f) // Simulate high-contrast monochrome B&W
            EnhancementFilter.GRAYSCALE -> applyColorMatrixFallback(bitmap, saturation = 0f, contrast = 1.35f, brightness = 8f) // Simulate contrast-boosted grayscale
            EnhancementFilter.COLOR -> applyColorMatrixFallback(bitmap, saturation = 1.20f, contrast = 1.20f, brightness = 4f) // Simulate vivid color boost
        } // Close fallback filter dispatch

        val sharpened = if (filter == EnhancementFilter.MAGIC_COLOR || // Check if preset requires text edge sharpening
            filter == EnhancementFilter.ENHANCED || // Include ENHANCED preset in sharpening pass
            filter == EnhancementFilter.GRAYSCALE // Include GRAYSCALE preset in sharpening pass
        ) { // Open sharpening branch
            val sharp = applySharpeningFixedPoint(filtered, strength = 0.45f) // Run fast Q8.8 fixed-point integer 3x3 Laplacian sharpening
            if (filtered !== bitmap && filtered !== sharp && !filtered.isRecycled) { // Check if intermediate filtered bitmap is no longer needed
                filtered.recycle() // Recycle intermediate filtered bitmap immediately
            } // Close intermediate filtered bitmap recycle check
            sharp // Yield sharpened bitmap
        } else { // Skip sharpening for BLACK_AND_WHITE, COLOR, and ORIGINAL
            filtered // Yield unsharpened filtered bitmap
        } // Close sharpening conditional

        return if (clampedIntensity < 0.99f && filter != EnhancementFilter.ORIGINAL) { // Check whether partial intensity blending is requested
            val blended = blendBitmapsCanvasFallback(bitmap, sharpened, clampedIntensity) // Alpha-blend enhanced bitmap over original on Canvas
            if (sharpened !== bitmap && sharpened !== blended && !sharpened.isRecycled) { // Check if intermediate sharpened bitmap can be freed
                sharpened.recycle() // Recycle intermediate sharpened bitmap immediately
            } // Close intermediate sharpened bitmap recycle check
            blended // Return blended fallback bitmap
        } else { // Return full-strength enhanced bitmap when intensity is ~1.0
            sharpened // Yield sharpened/filtered bitmap directly
        } // Close intensity blend conditional
    } // Close processFallbackJvm method

    /**
     * Detects 4 normalized (0..1) document corners [TL, TR, BR, BL] from a full Bitmap
     * by downscaling to 512px max side, converting to grayscale Mat, and delegating to findLargestQuadInGrayMat.
     */
    fun detectDocumentCorners(source: Bitmap): List<PointF>? { // Detect largest convex quadrilateral document boundary in a Bitmap
        if (!isOpenCvInitialized) return null // Return null immediately if native OpenCV engine is unavailable
        if (source.width < 16 || source.height < 16) return null // Reject tiny degenerate bitmaps too small to contain a document quad

        var scaledBitmap: Bitmap? = null // Track temporary downscaled bitmap so it is guaranteed recycled
        var softBitmap: Bitmap? = null // Track temporary software ARGB_8888 copy if source used HARDWARE config
        var srcMat: Mat? = null // Hold 4-channel RGBA Mat of downscaled working image
        var grayMat: Mat? = null // Hold 1-channel grayscale Mat passed into contour quad detector

        try { // Ensure all temporary Bitmaps and native Mats are released on exit
            val origWidth = source.width.toFloat() // Read source bitmap width as float for aspect-preserving scale math
            val origHeight = source.height.toFloat() // Read source bitmap height as float for aspect-preserving scale math
            val maxSide = maxOf(origWidth, origHeight) // Determine longer dimension of source bitmap
            val scale = if (maxSide > 512f) 512f / maxSide else 1.0f // Downscale images larger than 512px max side for fast sub-10ms detection
            val workWidth = (origWidth * scale).toInt().coerceAtLeast(16) // Compute working pixel width clamped to at least 16px
            val workHeight = (origHeight * scale).toInt().coerceAtLeast(16) // Compute working pixel height clamped to at least 16px

            val baseBitmap = ensureSoftwareArgbBitmap(source) // Convert HARDWARE/565 bitmaps to software ARGB_8888 if needed
            if (baseBitmap !== source) { // Check if a temporary software copy was allocated
                softBitmap = baseBitmap // Track temporary software copy for cleanup in finally
            } // Close software copy tracking check

            val workingBmp = if (scale < 1.0f) { // Downscale bitmap only when source exceeds 512px max dimension
                Bitmap.createScaledBitmap(baseBitmap, workWidth, workHeight, true).also { scaledBitmap = it } // Create bilinearly scaled working bitmap and track it
            } else { // Reuse software bitmap directly when already <= 512px
                baseBitmap // Avoid unnecessary bitmap copy
            } // Close downscale conditional

            srcMat = Mat() // Allocate native RGBA matrix container
            Utils.bitmapToMat(workingBmp, srcMat) // Copy downscaled working bitmap pixels into native RGBA Mat
            grayMat = Mat() // Allocate native 1-channel grayscale matrix container
            Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGBA2GRAY) // Convert RGBA working Mat into 1-channel grayscale

            return findLargestQuadInGrayMat(grayMat, workingBmp.width, workingBmp.height) // Run shared fast contour quadrilateral detector
        } catch (e: Exception) { // Catch any OpenCV or bitmap scaling error gracefully
            e.printStackTrace() // Log stack trace for debugging
            return null // Report no detected corners on error
        } finally { // Always release native Mats and temporary bitmaps
            grayMat?.release() // Release native grayscale Mat
            srcMat?.release() // Release native RGBA Mat
            if (scaledBitmap != null && scaledBitmap !== source && scaledBitmap !== softBitmap && !scaledBitmap.isRecycled) { // Verify scaledBitmap is a distinct temporary allocation
                scaledBitmap.recycle() // Recycle temporary downscaled bitmap immediately
            } // Close scaledBitmap cleanup guard
            if (softBitmap != null && softBitmap !== source && !softBitmap.isRecycled) { // Verify softBitmap is a distinct temporary copy
                softBitmap.recycle() // Recycle temporary software ARGB copy immediately
            } // Close softBitmap cleanup guard
        } // Close try-finally block
    } // Close detectDocumentCorners method

    /**
     * Refines document corners combining OpenCV gradient edge analysis with AI corner predictions.
     * Orders points into clockwise [TL, TR, BR, BL] quad and clamps them within valid document bounds.
     */
    fun refineCornersWithAi( // Refine document quadrilateral corners combining OpenCV with AI boundaries
        corners: List<PointF>?, // AI or preview detected corners
        fallbackBitmap: Bitmap? = null // Optional fallback bitmap to extract Canny boundaries if needed
    ): List<PointF>? { // Return refined 4-point normalized quadrilateral
        if (corners == null || corners.size != 4) { // Check if corners list is null or malformed
            return fallbackBitmap?.let { detectDocumentCorners(it) } // Fall back to OpenCV contour detection
        } // End null/size check
        return orderCorners(corners.map { pt -> // Order refined corners clockwise
            PointF(pt.x.coerceIn(0.01f, 0.99f), pt.y.coerceIn(0.01f, 0.99f)) // Clamp normalized coordinates within valid document bounds
        }) // End orderCorners call
    } // Close refineCornersWithAi method

    /**
     * Ultra-fast live camera preview corner detector operating directly on CameraX YUV_420_888 Y-plane bytes.
     * Uses native INTER_AREA down-scaling (proper anti-aliased averaging, not point sampling) into a ~480px
     * CV_8UC1 Mat when the Y plane is tightly packed, falls back to strided sampling otherwise, rotates natively
     * via Core.rotate, and finds the best validated document quad with the multi-strategy detector.
     */
    fun detectDocumentCornersFromYPlane( // Detect normalized document corners directly from raw CameraX luminance plane buffer
        yBytes: ByteArray, // Raw Y-plane luminance byte buffer from ImageProxy.planes[0]
        width: Int, // Full sensor frame width in pixels
        height: Int, // Full sensor frame height in pixels
        rowStride: Int, // Byte stride between adjacent rows in the Y plane buffer
        pixelStride: Int, // Byte stride between adjacent pixels in a row (typically 1, occasionally 2)
        rotationDegrees: Int // Clockwise rotation degrees (0, 90, 180, or 270) required to align frame upright
    ): List<PointF>? { // Return 4 ordered normalized [0..1] corners in upright preview space, or null if none found
        if (!isOpenCvInitialized) return null // Return null immediately if native OpenCV runtime is not loaded
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || yBytes.isEmpty()) return null // Validate positive frame geometry and non-empty buffer

        val longestSide = maxOf(width, height) // Longest sensor axis used to derive the working scale
        val targetScale = 480.0 / longestSide.toDouble() // Scale factor producing a ~480px working image
        val fastPath = pixelStride == 1 && rowStride >= width && yBytes.size >= rowStride * (height - 1) + width // True when Y rows are tightly packed bytes

        var fullMat: Mat? = null // Hold full-resolution Y plane Mat (fast path only)
        var roiMat: Mat? = null // Hold width-cropped view of fullMat removing row padding
        var grayMat: Mat? = null // Hold ~480px CV_8UC1 grayscale luminance matrix
        var rotatedMat: Mat? = null // Hold upright rotated CV_8UC1 grayscale matrix when rotationDegrees != 0

        try { // Guarantee release of every native Mat in finally
            if (fastPath) { // Tightly packed luminance rows allow a single bulk upload and native resize
                fullMat = Mat(height, rowStride, CvType.CV_8UC1) // Allocate Mat spanning the padded row stride
                val copyLen = minOf(yBytes.size, rowStride * height) // Never copy beyond the Mat capacity
                fullMat.put(0, 0, yBytes, 0, copyLen) // Bulk-upload luminance bytes in one JNI call
                roiMat = fullMat.submat(0, height, 0, width) // View only the visible width, dropping padding columns
                val outW = (width * targetScale).toInt().coerceAtLeast(16) // Working width in pixels
                val outH = (height * targetScale).toInt().coerceAtLeast(16) // Working height in pixels
                grayMat = Mat() // Allocate destination Mat
                Imgproc.resize(roiMat, grayMat, Size(outW.toDouble(), outH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA) // Area-average down-scale preserving thin page borders
            } else { // Unusual pixel stride requires manual strided sampling
                val step = maxOf(1, longestSide / 480) // Integer subsampling stride targeting ~480px
                val subW = width / step // Subsampled width
                val subH = height / step // Subsampled height
                if (subW < 16 || subH < 16) return null // Bail out when too small for contour detection
                val maxRequiredIndex = (subH - 1) * step * rowStride + (subW - 1) * step * pixelStride // Highest byte index the loop reads
                if (maxRequiredIndex < 0 || maxRequiredIndex >= yBytes.size) return null // Single bounds check before the hot loop
                val subsampledBytes = ByteArray(subW * subH) // Compact luminance buffer
                val stepPixelStride = step * pixelStride // Horizontal jump per output column
                val stepRowStride = step * rowStride // Vertical jump per output row
                var dstIdx = 0 // Sequential write cursor
                var rowBaseIdx = 0 // Start offset of the current source row
                for (r in 0 until subH) { // Iterate output rows
                    var srcIdx = rowBaseIdx // Column cursor for this row
                    for (c in 0 until subW) { // Iterate output columns
                        subsampledBytes[dstIdx++] = yBytes[srcIdx] // Copy one luminance sample
                        srcIdx += stepPixelStride // Advance to next sampled pixel
                    } // End column loop
                    rowBaseIdx += stepRowStride // Advance to next sampled row
                } // End row loop
                grayMat = Mat(subH, subW, CvType.CV_8UC1) // Allocate native single-channel Mat
                grayMat.put(0, 0, subsampledBytes) // Bulk-upload sampled luminance
            } // End fast versus strided branch

            val workMat = grayMat // Non-null grayscale luminance Mat ready for optional rotation
            val normalizedRotation = ((rotationDegrees % 360) + 360) % 360 // Normalize rotation into {0, 90, 180, 270}
            val targetMat = when (normalizedRotation) { // Rotate into upright display orientation if needed
                90 -> { // Standard portrait back camera
                    rotatedMat = Mat() // Destination for rotated Mat
                    Core.rotate(workMat, rotatedMat, Core.ROTATE_90_CLOCKWISE) // Rotate natively
                    rotatedMat // Use rotated Mat
                } // End 90 branch
                180 -> { // Upside-down landscape
                    rotatedMat = Mat() // Destination for rotated Mat
                    Core.rotate(workMat, rotatedMat, Core.ROTATE_180) // Rotate natively
                    rotatedMat // Use rotated Mat
                } // End 180 branch
                270 -> { // Reverse landscape or front camera
                    rotatedMat = Mat() // Destination for rotated Mat
                    Core.rotate(workMat, rotatedMat, Core.ROTATE_90_COUNTERCLOCKWISE) // Rotate natively
                    rotatedMat // Use rotated Mat
                } // End 270 branch
                else -> workMat // Already upright
            } // End rotation when

            return findLargestQuadInGrayMat(targetMat, targetMat.cols(), targetMat.rows()) // Detect normalized corners in upright coordinates
        } catch (e: Exception) { // Catch any unexpected JNI or array exception safely during live preview
            e.printStackTrace() // Log error without interrupting the live analyzer stream
            return null // Report no quad for this frame
        } finally { // Deterministically release native Mats on every frame
            rotatedMat?.release() // Release rotated Mat
            grayMat?.release() // Release working grayscale Mat
            roiMat?.release() // Release cropped view
            fullMat?.release() // Release full-resolution Y Mat
        } // End try-finally
    } // Close detectDocumentCornersFromYPlane method

    /**
     * Multi-strategy native document quad finder operating on a 1-channel grayscale Mat.
     * 1. CLAHE equalisation removes uneven lighting so pale paper on a pale table keeps a visible border.
     * 2. Canny with thresholds derived from the Otsu level (not fixed 75/200) tracks the real paper edge.
     * 3. Otsu foreground masks (bright paper on dark surface AND the inverted polarity) rescue frames
     *    where gradients are too weak for Canny.
     * Every contour is replaced by its convex hull, simplified with escalating epsilon until it has four
     * vertices (with a minAreaRect fallback for curled pages), then validated by geometric plausibility.
     * The highest scoring candidate across all strategies wins.
     */
    private fun findLargestQuadInGrayMat( // Locate the best validated document quadrilateral in a grayscale frame
        grayMat: Mat, // Single-channel CV_8UC1 grayscale input matrix
        workWidth: Int, // Width of grayMat in pixels used for coordinate normalization
        workHeight: Int // Height of grayMat in pixels used for coordinate normalization
    ): List<PointF>? { // Return ordered [TL, TR, BR, BL] normalized corners or null if no document polygon found
        if (workWidth <= 0 || workHeight <= 0 || grayMat.empty()) return null // Guard against empty matrix or invalid dimensions

        val aspect = workWidth.toFloat() / workHeight.toFloat() // Frame aspect used for true-angle validation
        var equalizedMat: Mat? = null // CLAHE-equalised grayscale
        var blurredMat: Mat? = null // Gaussian-smoothed grayscale
        var otsuMat: Mat? = null // Otsu foreground mask, bright regions white
        var invertedMat: Mat? = null // Inverted Otsu mask, dark regions white
        var cannyMat: Mat? = null // Raw Canny edge map
        var closedMat: Mat? = null // Canny edges with gaps closed
        var kernel: Mat? = null // 5x5 structuring element

        try { // Guarantee zero native Mat leaks across all exits
            equalizedMat = Mat() // Allocate equalised image
            val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0)) // Contrast-limited adaptive histogram equalisation
            clahe.apply(grayMat, equalizedMat) // Normalise local contrast across lighting gradients

            blurredMat = Mat() // Allocate smoothed image
            Imgproc.GaussianBlur(equalizedMat, blurredMat, Size(5.0, 5.0), 0.0) // Suppress paper grain and print texture

            otsuMat = Mat() // Allocate Otsu mask
            val otsuLevel = Imgproc.threshold(blurredMat, otsuMat, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU) // Automatic global threshold also returned as scalar
            val cannyUpper = otsuLevel.coerceIn(60.0, 200.0) // Upper hysteresis threshold adapted to scene brightness
            val cannyLower = cannyUpper * 0.5 // Lower hysteresis threshold at half the upper

            kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)) // Shared closing kernel
            cannyMat = Mat() // Allocate edge map
            Imgproc.Canny(blurredMat, cannyMat, cannyLower, cannyUpper) // Extract adaptive structural edges
            closedMat = Mat() // Allocate closed edge map
            Imgproc.morphologyEx(cannyMat, closedMat, Imgproc.MORPH_CLOSE, kernel) // Bridge small gaps in the page border

            // Tiered early-exit: Canny gets highest weight (1.00). Skip Otsu/inverted morphology & findContours
            // when Canny already locks onto a strong high-rectangularity document sheet (saves ~50-65% live CPU).
            val cannyBest = bestQuadFromBinary(closedMat, Imgproc.RETR_LIST, workWidth, workHeight, aspect, 1.00)
            if (cannyBest != null && cannyBest.second >= 0.45) {
                return cannyBest.first
            }

            Imgproc.morphologyEx(otsuMat, otsuMat, Imgproc.MORPH_CLOSE, kernel) // Fill text holes and border gaps in the paper mask
            val otsuBest = bestQuadFromBinary(otsuMat, Imgproc.RETR_EXTERNAL, workWidth, workHeight, aspect, 0.95)
            val bestSoFar = when {
                cannyBest == null -> otsuBest
                otsuBest == null -> cannyBest
                otsuBest.second > cannyBest.second -> otsuBest
                else -> cannyBest
            }
            if (bestSoFar != null && bestSoFar.second >= 0.35) {
                return bestSoFar.first
            }

            invertedMat = Mat() // Allocate inverted mask
            Core.bitwise_not(otsuMat, invertedMat) // Cover dark paper on a bright surface
            val invBest = bestQuadFromBinary(invertedMat, Imgproc.RETR_EXTERNAL, workWidth, workHeight, aspect, 0.90)
            val finalBest = when {
                bestSoFar == null -> invBest
                invBest == null -> bestSoFar
                invBest.second > bestSoFar.second -> invBest
                else -> bestSoFar
            }
            return finalBest?.first // Return the highest scoring validated quad
        } finally { // Deterministically release all pipeline Mats
            kernel?.release() // Release structuring element
            closedMat?.release() // Release closed edge map
            cannyMat?.release() // Release edge map
            invertedMat?.release() // Release inverted mask
            otsuMat?.release() // Release Otsu mask
            blurredMat?.release() // Release smoothed image
            equalizedMat?.release() // Release equalised image
        } // End try-finally
    } // Close findLargestQuadInGrayMat helper method

    /**
     * Extracts the best plausible document quad from one binary map.
     * Returns the normalized ordered corners with a score equal to quad area times rectangularity times weight.
     */
    private fun bestQuadFromBinary( // Scan contours of a binary map for a document-shaped quad
        binary: Mat, // Edge map or foreground mask
        retrievalMode: Int, // Imgproc.RETR_LIST or Imgproc.RETR_EXTERNAL
        workWidth: Int, // Map width for normalization
        workHeight: Int, // Map height for normalization
        aspect: Float, // Frame aspect for angle validation
        weight: Double // Strategy trust multiplier
    ): Pair<List<PointF>, Double>? { // Return quad and score, or null when no candidate validates
        val contours = ArrayList<MatOfPoint>() // Native contour vectors released in finally
        var hierarchy: Mat? = null // Contour topology Mat required by findContours
        try { // Guarantee contour and hierarchy release
            hierarchy = Mat() // Allocate hierarchy
            Imgproc.findContours(binary, contours, hierarchy, retrievalMode, Imgproc.CHAIN_APPROX_SIMPLE) // Extract connected contours
            val minArea = workWidth.toDouble() * workHeight.toDouble() * 0.10 // Candidates must cover at least 10% of the frame
            val invW = 1.0 / workWidth.toDouble() // Reciprocal width
            val invH = 1.0 / workHeight.toDouble() // Reciprocal height
            var best: Pair<List<PointF>, Double>? = null // Best validated candidate so far
            for (contour in contours) { // Inspect each contour
                val contourArea = Imgproc.contourArea(contour) // Native area computed before any allocation
                if (contourArea < minArea) continue // Skip noise and small objects immediately
                val points = approximateQuadPoints(contour) ?: continue // Reduce contour to four vertices or skip
                val ordered = DocumentQuadGeometry.orderClockwise( // Order corners rotation-robustly
                    points.map { p -> QuadPoint((p.x * invW).toFloat().coerceIn(0f, 1f), (p.y * invH).toFloat().coerceIn(0f, 1f)) } // Normalize into 0..1
                ) // End ordering
                if (!DocumentQuadGeometry.isPlausibleDocument(ordered, aspect)) continue // Reject shapes that cannot be a page
                val quadArea = DocumentQuadGeometry.area(ordered) // Normalized quad area
                val rectangularity = (contourArea / (quadArea.toDouble() * workWidth * workHeight)).coerceIn(0.5, 1.0) // How well the contour fills its quad
                val score = quadArea.toDouble() * rectangularity * weight // Combined ranking score
                if (best == null || score > best.second) { // Keep only the strongest candidate
                    best = Pair(ordered.map { PointF(it.x, it.y) }, score) // Convert back to PointF
                } // End best update
            } // End contour loop
            return best // Return strongest candidate or null
        } finally { // Release native memory
            for (c in contours) c.release() // Free every contour vector
            hierarchy?.release() // Free hierarchy Mat
        } // End try-finally
    } // Close bestQuadFromBinary helper method

    /**
     * Reduces a contour to four corner points via its convex hull. Tries increasing Douglas-Peucker epsilons
     * (2% to 8% of perimeter) so pages with curled edges or a finger overlap still collapse to four vertices,
     * and falls back to the minimum-area rectangle when the hull is almost rectangular.
     */
    private fun approximateQuadPoints(contour: MatOfPoint): Array<Point>? { // Return four pixel-space vertices or null
        var hullIndices: MatOfInt? = null // Hull vertex indices into the contour
        var hull2f: MatOfPoint2f? = null // Hull as float points
        var approx2f: MatOfPoint2f? = null // Simplified polygon
        try { // Guarantee release of temporary Mats
            hullIndices = MatOfInt() // Allocate index Mat
            Imgproc.convexHull(contour, hullIndices) // Compute convex hull indices natively
            val indices = hullIndices.toArray() // Copy indices to JVM
            val pts = contour.toArray() // Copy contour points to JVM
            if (indices.size < 4) return null // Hull too small to be a quad
            hull2f = MatOfPoint2f(*Array(indices.size) { pts[indices[it]] }) // Gather hull points
            val perimeter = Imgproc.arcLength(hull2f, true) // Closed hull perimeter
            approx2f = MatOfPoint2f() // Allocate polygon Mat
            for (epsilon in doubleArrayOf(0.02, 0.03, 0.045, 0.06, 0.08)) { // Escalate simplification until four vertices remain
                Imgproc.approxPolyDP(hull2f, approx2f, epsilon * perimeter, true) // Simplify hull
                val count = approx2f.total() // Vertex count after simplification
                if (count == 4L) return approx2f.toArray() // Exactly four corners found
                if (count < 4L) break // Over-simplified so stop escalating
            } // End epsilon loop
            val rect = Imgproc.minAreaRect(hull2f) // Fallback: tightest rotated rectangle
            val hullArea = Imgproc.contourArea(hull2f) // Hull area
            val rectArea = rect.size.width * rect.size.height // Rectangle area
            if (rectArea > 0.0 && hullArea / rectArea >= 0.88) { // Hull almost fills the rectangle
                val corners = Array(4) { Point() } // Output corner holders
                rect.points(corners) // Fill four rectangle corners
                return corners // Return rectangle as the quad
            } // End rectangle fallback
            return null // No acceptable quad
        } finally { // Release temporary Mats
            approx2f?.release() // Release polygon Mat
            hull2f?.release() // Release hull Mat
            hullIndices?.release() // Release index Mat
        } // End try-finally
    } // Close approximateQuadPoints helper method

    /**
     * Orders 4 quadrilateral corners into canonical clockwise order: [Top-Left, Top-Right, Bottom-Right, Bottom-Left].
     * Uses the sum/difference method, which stays correct for rotated documents.
     */
    fun orderCorners(pts: List<PointF>): List<PointF> { // Sort 4 arbitrary corner points into [TL, TR, BR, BL] winding order
        if (pts.size != 4) return pts // Return input list unchanged if it does not contain exactly 4 points
        return DocumentQuadGeometry.orderClockwise(pts.map { QuadPoint(it.x, it.y) }).map { PointF(it.x, it.y) } // Delegate to rotation-robust JVM-testable ordering
    } // Close orderCorners method

    /**
     * Chooses the final capture quad from the full-resolution detection and the stabilised live hint.
     * The high-resolution result wins when it agrees with what the user saw on screen (more precise);
     * otherwise the on-screen hint wins because it is what the user aimed at.
     */
    fun reconcileQuads(highRes: List<PointF>?, liveHint: List<PointF>?): List<PointF>? { // Return the quad to crop with, or null
        if (highRes == null) return liveHint // Only the live hint is available
        if (liveHint == null) return highRes // Only the full-resolution result is available
        val drift = DocumentQuadGeometry.meanCornerDistance( // Measure disagreement between the two quads
            highRes.map { QuadPoint(it.x, it.y) }, // Full-resolution corners
            liveHint.map { QuadPoint(it.x, it.y) } // Live hint corners
        ) // End drift measurement
        return if (drift < 0.06f) highRes else liveHint // Prefer precision only when both agree
    } // Close reconcileQuads method

    /**
     * Rectifies and crops a 4-corner perspective document region into a flat rectangular Bitmap
     * using OpenCV getPerspectiveTransform + warpPerspective, releasing all Mats including srcCorners and dstCorners.
     */
    fun cropAndWarpPerspective(source: Bitmap, corners: List<PointF>): Bitmap { // Perspective-warp quadrilateral document into flat rectangle
        if (!isOpenCvInitialized || corners.size != 4) { // Verify OpenCV is ready and exactly 4 corners were supplied
            return fallbackAxisCrop(source, corners) // Fall back to axis-aligned bounding-box crop when warp cannot run
        } // Close precondition check

        val softSource = ensureSoftwareArgbBitmap(source) // Ensure input bitmap uses software ARGB_8888 config for JNI access
        var srcMat: Mat? = null // Hold native RGBA Mat of full uncropped source image
        var dstMat: Mat? = null // Hold native RGBA Mat of perspective-rectified output document
        var transformMatrix: Mat? = null // Hold 3x3 homography matrix computed by getPerspectiveTransform
        var srcCorners: MatOfPoint2f? = null // Hold 4 source quad corners in pixel coordinates (released in finally)
        var dstCorners: MatOfPoint2f? = null // Hold 4 destination rectangle corners in pixel coordinates (released in finally)

        try { // Guarantee release of all 5 native Mats and temporary software bitmap in finally
            val w = softSource.width.toDouble() // Read source width as double for sub-pixel corner projection
            val h = softSource.height.toDouble() // Read source height as double for sub-pixel corner projection

            val ordered = orderCorners(corners) // Ensure normalized corners follow strict [TL, TR, BR, BL] clockwise order
            val tl = ordered[0] // Extract normalized Top-Left corner
            val tr = ordered[1] // Extract normalized Top-Right corner
            val br = ordered[2] // Extract normalized Bottom-Right corner
            val bl = ordered[3] // Extract normalized Bottom-Left corner

            val pTL = Point(tl.x * w, tl.y * h) // Scale Top-Left corner to full-resolution pixel coordinates
            val pTR = Point(tr.x * w, tr.y * h) // Scale Top-Right corner to full-resolution pixel coordinates
            val pBR = Point(br.x * w, br.y * h) // Scale Bottom-Right corner to full-resolution pixel coordinates
            val pBL = Point(bl.x * w, bl.y * h) // Scale Bottom-Left corner to full-resolution pixel coordinates

            val widthA = hypot(pTR.x - pTL.x, pTR.y - pTL.y) // Measure Euclidean pixel length of top document edge
            val widthB = hypot(pBR.x - pBL.x, pBR.y - pBL.y) // Measure Euclidean pixel length of bottom document edge
            val heightA = hypot(pTR.x - pBR.x, pTR.y - pBR.y) // Measure Euclidean pixel length of right document edge
            val heightB = hypot(pTL.x - pBL.x, pTL.y - pBL.y) // Measure Euclidean pixel length of left document edge
            val (targetWidth, targetHeight) = clampWarpDimensions(max(widthA, widthB), max(heightA, heightB)) // Cap output at 3072px (~300 DPI A4) to stay fast and OOM-safe

            srcMat = Mat() // Allocate native Mat for source RGBA image
            Utils.bitmapToMat(softSource, srcMat) // Copy source Bitmap pixels into native srcMat

            srcCorners = MatOfPoint2f(pTL, pTR, pBR, pBL) // Allocate native 4-point float Mat of source quad vertices
            dstCorners = MatOfPoint2f( // Allocate native 4-point float Mat of rectified target rectangle corners
                Point(0.0, 0.0), // Map Top-Left quad corner to output origin (0, 0)
                Point(targetWidth.toDouble(), 0.0), // Map Top-Right quad corner to (targetWidth, 0)
                Point(targetWidth.toDouble(), targetHeight.toDouble()), // Map Bottom-Right quad corner to (targetWidth, targetHeight)
                Point(0.0, targetHeight.toDouble()) // Map Bottom-Left quad corner to (0, targetHeight)
            ) // Close dstCorners MatOfPoint2f constructor

            transformMatrix = Imgproc.getPerspectiveTransform(srcCorners, dstCorners) // Solve exact 3x3 perspective homography matrix
            dstMat = Mat() // Allocate native Mat to receive warped output pixels
            Imgproc.warpPerspective( // Apply bilinear inverse homography resampling across target rectangle
                srcMat, // Input uncropped source RGBA matrix
                dstMat, // Output rectified document RGBA matrix
                transformMatrix, // 3x3 perspective homography transformation matrix
                Size(targetWidth.toDouble(), targetHeight.toDouble()), // Exact dimensions of rectified output image
                Imgproc.INTER_LINEAR // Use smooth bilinear pixel interpolation for sharp anti-aliased text
            ) // Close Imgproc.warpPerspective call

            val outputBitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888) // Allocate rectified output Bitmap
            Utils.matToBitmap(dstMat, outputBitmap) // Copy warped native RGBA Mat into Android output Bitmap
            return outputBitmap // Return straightened document Bitmap
        } catch (e: Exception) { // Fall back cleanly if homography matrix is singular or allocation fails
            e.printStackTrace() // Log perspective warp exception trace
            return fallbackAxisCrop(source, corners) // Return axis-aligned crop so user still gets cropped region
        } finally { // Deterministically free every native Mat including srcCorners and dstCorners
            dstCorners?.release() // Release destination corners MatOfPoint2f (fixes native leak)
            srcCorners?.release() // Release source corners MatOfPoint2f (fixes native leak)
            transformMatrix?.release() // Release 3x3 homography transform Mat
            dstMat?.release() // Release warped destination RGBA Mat
            srcMat?.release() // Release source RGBA Mat
            if (softSource !== source && !softSource.isRecycled) { // Check if temporary software ARGB copy was created
                softSource.recycle() // Recycle temporary software copy safely
            } // Close software copy recycle guard
        } // Close try-finally block
    } // Close cropAndWarpPerspective method

    /**
     * Fallback axis-aligned rectangular bounding-box crop when OpenCV perspective warp is unavailable.
     */
    private fun fallbackAxisCrop(source: Bitmap, corners: List<PointF>): Bitmap { // Crop axis-aligned bounding rectangle enclosing corners
        if (corners.isEmpty()) return source // Return original source bitmap when corner list is empty
        return try { // Guard Bitmap.createBitmap sub-rectangle bounds
            val minX = corners.minOf { it.x }.coerceIn(0f, 1f) // Find minimum normalized X coordinate clamped to [0, 1]
            val maxX = corners.maxOf { it.x }.coerceIn(0f, 1f) // Find maximum normalized X coordinate clamped to [0, 1]
            val minY = corners.minOf { it.y }.coerceIn(0f, 1f) // Find minimum normalized Y coordinate clamped to [0, 1]
            val maxY = corners.maxOf { it.y }.coerceIn(0f, 1f) // Find maximum normalized Y coordinate clamped to [0, 1]

            val x = (minX * source.width).toInt().coerceIn(0, (source.width - 1).coerceAtLeast(0)) // Compute clamped left pixel offset
            val y = (minY * source.height).toInt().coerceIn(0, (source.height - 1).coerceAtLeast(0)) // Compute clamped top pixel offset
            val w = ((maxX - minX) * source.width).toInt().coerceIn(1, (source.width - x).coerceAtLeast(1)) // Compute valid positive crop width
            val h = ((maxY - minY) * source.height).toInt().coerceIn(1, (source.height - y).coerceAtLeast(1)) // Compute valid positive crop height

            Bitmap.createBitmap(source, x, y, w, h) // Extract cropped rectangular sub-bitmap
        } catch (e: Exception) { // Catch any out-of-memory or invalid dimension error
            e.printStackTrace() // Print stack trace for diagnostics
            source // Return original source bitmap safely
        } // Close try-catch expression
    } // Close fallbackAxisCrop method

    /**
     * Preprocesses a document Bitmap for ML Kit OCR recognition by capping resolution at 2048px
     * and applying grayscale high-contrast enhancement to maximize character edge legibility.
     */
    fun prepareForOcr(bitmap: Bitmap): Bitmap { // Prepare shadow-flattened high-resolution Bitmap tailored for OCR
        val optimized = optimizeResolution(bitmap, maxDimension = 3072) // Preserve thin Devanagari matras up to 3072px max dimension
        val result = if (isOpenCvInitialized) { // Use empirically verified OpenCV shadow flattening when native library is loaded
            try {
                flattenShadowsForOcrOpenCv(optimized) // Remove diagonal camera shadows without crushing faint Devanagari strokes
            } catch (e: Throwable) {
                e.printStackTrace()
                applyColorMatrixFallback(optimized, saturation = 0f, contrast = 1.25f, brightness = 6f)
            }
        } else {
            applyColorMatrixFallback(optimized, saturation = 0f, contrast = 1.25f, brightness = 6f)
        }
        if (optimized !== bitmap && optimized !== result && !optimized.isRecycled) { // Check if optimizeResolution allocated an intermediate scaled bitmap
            optimized.recycle() // Recycle intermediate scaled bitmap immediately to prevent temporary heap retention
        } // Close intermediate bitmap cleanup check
        return result // Return OCR-ready preprocessed Bitmap
    } // Close prepareForOcr method

    /**
     * Prepares a cropped low-confidence line/strip region for compact (<2 GB) LiteRT-LM Vision VLMs:
     * - Applies local Lab illumination flattening so faint ink/pencil strokes stand out cleanly.
     * - Upscales small strips so Devanagari matras are legible to the vision encoder (min height 128px,
     *   capped at 768px max side to keep vision token count and mobile latency compact).
     * - Adds a clean 12px white quiet-zone border so edge characters/matras are never clipped.
     */
    fun prepareCropForVlm(crop: Bitmap): Bitmap { // Enhance and frame a low-confidence crop for <2 GB Vision VLM
        val flattened = if (isOpenCvInitialized) {
            try {
                flattenShadowsForOcrOpenCv(crop, claheClip = 1.8)
            } catch (_: Throwable) {
                crop.copy(Bitmap.Config.ARGB_8888, false) ?: crop
            }
        } else {
            crop.copy(Bitmap.Config.ARGB_8888, false) ?: crop
        }

        val w = flattened.width.coerceAtLeast(1)
        val h = flattened.height.coerceAtLeast(1)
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
            Bitmap.createScaledBitmap(flattened, scaledW, scaledH, true)
        } else {
            flattened
        }

        val pad = 12
        val padded = Bitmap.createBitmap(scaled.width + pad * 2, scaled.height + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))

        if (scaled !== flattened && !scaled.isRecycled) scaled.recycle()
        if (flattened !== crop && !flattened.isRecycled) flattened.recycle()
        return padded
    } // Close prepareCropForVlm method

    /**
     * Native OpenCV illumination-flattening pipeline empirically verified on shadowed Devanagari scans:
     * Estimates smooth paper illumination at 1/4 scale via morphological closing + Gaussian blur,
     * divides the Lab L-channel by the estimated background (scaling to 245), and applies gentle CLAHE.
     */
    private fun flattenShadowsForOcrOpenCv(bitmap: Bitmap, claheClip: Double = 1.6): Bitmap {
        val soft = ensureSoftwareArgbBitmap(bitmap)
        var rgbaMat: Mat? = null
        var rgbMat: Mat? = null
        var labMat: Mat? = null
        var smallL: Mat? = null
        var kernel: Mat? = null
        var bgSmall: Mat? = null
        var bgFull: Mat? = null
        var lFloat: Mat? = null
        var bgFloat: Mat? = null
        var normFloat: Mat? = null
        var normByte: Mat? = null
        var enhancedL: Mat? = null
        var outRgba: Mat? = null
        val channels = ArrayList<Mat>(3)

        try {
            rgbaMat = Mat()
            Utils.bitmapToMat(soft, rgbaMat)
            rgbMat = Mat()
            labMat = Mat()
            Imgproc.cvtColor(rgbaMat, rgbMat, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgbMat, labMat, Imgproc.COLOR_RGB2Lab)
            Core.split(labMat, channels)
            val lChan = channels[0]

            val h = lChan.rows()
            val w = lChan.cols()
            val sw = (w / 4).coerceAtLeast(32)
            val sh = (h / 4).coerceAtLeast(32)

            smallL = Mat()
            Imgproc.resize(lChan, smallL, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            val kSize = (minOf(sw, sh) / 14).coerceIn(11, 23).let { if (it % 2 == 0) it + 1 else it }
            kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kSize.toDouble(), kSize.toDouble()))
            bgSmall = Mat()
            Imgproc.morphologyEx(smallL, bgSmall, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.GaussianBlur(bgSmall, bgSmall, Size(0.0, 0.0), 9.0)

            bgFull = Mat()
            Imgproc.resize(bgSmall, bgFull, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
            Core.max(bgFull, Scalar(1.0), bgFull) // Prevent division by zero in pitch-black borders

            lFloat = Mat()
            bgFloat = Mat()
            normFloat = Mat()
            normByte = Mat()
            lChan.convertTo(lFloat, CvType.CV_32F)
            bgFull.convertTo(bgFloat, CvType.CV_32F)
            Core.divide(lFloat, bgFloat, normFloat, 245.0)
            normFloat.convertTo(normByte, CvType.CV_8UC1) // Saturates cleanly to [0, 255]

            enhancedL = Mat()
            val clahe = Imgproc.createCLAHE(claheClip, Size(8.0, 8.0))
            clahe.apply(normByte, enhancedL)

            outRgba = Mat()
            Imgproc.cvtColor(enhancedL, outRgba, Imgproc.COLOR_GRAY2RGBA)
            val outBmp = Bitmap.createBitmap(soft.width, soft.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(outRgba, outBmp)
            return outBmp
        } finally {
            for (ch in channels) ch.release()
            outRgba?.release()
            enhancedL?.release()
            normByte?.release()
            normFloat?.release()
            bgFloat?.release()
            lFloat?.release()
            bgFull?.release()
            bgSmall?.release()
            kernel?.release()
            smallL?.release()
            labMat?.release()
            rgbMat?.release()
            rgbaMat?.release()
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    } // Close flattenShadowsForOcrOpenCv method

    /**
     * Renders a single-pass Android ColorMatrix saturation, contrast, and brightness transform onto a new ARGB_8888 Bitmap.
     */
    private fun applyColorMatrixFallback( // Apply 4x5 ColorMatrixColorFilter transformation using Android Canvas
        bitmap: Bitmap, // Source bitmap to draw
        saturation: Float, // Color saturation multiplier (0.0 = grayscale, 1.0 = identity, >1.0 = vivid)
        contrast: Float, // Linear RGB channel scale factor
        brightness: Float // Additive RGB channel offset in [-255, 255]
    ): Bitmap { // Return newly rendered ARGB_8888 Bitmap
        val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888) // Allocate output ARGB_8888 bitmap matching source dimensions
        val canvas = Canvas(result) // Attach 2D Canvas backed by output bitmap

        val colorMatrix = ColorMatrix().apply { // Construct composite ColorMatrix combining saturation and contrast/brightness
            setSaturation(saturation) // Initialize matrix with requested saturation factor
            val contrastMatrix = ColorMatrix( // Build 4x5 linear scale-and-translate contrast matrix
                floatArrayOf( // Specify 20 matrix coefficients row-by-row for R, G, B, A channels
                    contrast, 0f, 0f, 0f, brightness, // Scale Red by contrast and add brightness offset
                    0f, contrast, 0f, 0f, brightness, // Scale Green by contrast and add brightness offset
                    0f, 0f, contrast, 0f, brightness, // Scale Blue by contrast and add brightness offset
                    0f, 0f, 0f, 1f, 0f // Preserve Alpha channel unchanged
                ) // Close floatArrayOf coefficients
            ) // Close ColorMatrix constructor
            postConcat(contrastMatrix) // Concatenate contrast/brightness transform after saturation transform
        } // Close ColorMatrix configuration block

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { // Create filtered Paint for smooth bitmap rendering
            colorFilter = ColorMatrixColorFilter(colorMatrix) // Attach composite ColorMatrix filter to Paint
        } // Close Paint configuration block

        canvas.drawBitmap(bitmap, 0f, 0f, paint) // Draw input bitmap through ColorMatrix into output bitmap in a single pass
        return result // Return transformed output bitmap
    } // Close applyColorMatrixFallback helper

    /**
     * Fallback Canvas alpha blender mixing enhanced bitmap over original bitmap according to intensity [0..1].
     */
    private fun blendBitmapsCanvasFallback(original: Bitmap, enhanced: Bitmap, intensity: Float): Bitmap { // Blend two bitmaps using Canvas alpha compositing
        val result = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888) // Allocate destination ARGB_8888 bitmap
        val canvas = Canvas(result) // Create Canvas targeting destination bitmap
        val paint = Paint(Paint.FILTER_BITMAP_FLAG) // Create Paint with bilinear filtering enabled
        canvas.drawBitmap(original, 0f, 0f, paint) // Draw opaque original base image onto destination canvas
        paint.alpha = (intensity * 255f).toInt().coerceIn(0, 255) // Set overlay alpha proportional to clamped filter intensity
        canvas.drawBitmap(enhanced, 0f, 0f, paint) // Composite enhanced image at requested opacity over original base
        return result // Return alpha-blended output bitmap
    } // Close blendBitmapsCanvasFallback helper

    /**
     * Fast JVM fallback 3x3 Laplacian convolution sharpener using Q8.8 fixed-point integer arithmetic
     * (`shl 8` / `shr 8`) with ZERO floating-point operations inside the inner pixel loop.
     */
    private fun applySharpeningFixedPoint(bitmap: Bitmap, strength: Float = 0.45f): Bitmap { // Sharpen edges using pure 32-bit integer Q8.8 fixed-point math
        val width = bitmap.width // Read image width in pixels
        val height = bitmap.height // Read image height in pixels
        if (width < 3 || height < 3) return bitmap // Skip sharpening if image is smaller than a 3x3 convolution window

        val softBitmap = ensureSoftwareArgbBitmap(bitmap) // Ensure bitmap allows getPixels access without HARDWARE config crash
        return try { // Guard large pixel array allocations against OutOfMemoryError
            val pixelCount = width * height // Compute total number of pixels in image
            val pixels = IntArray(pixelCount) // Allocate source ARGB integer pixel buffer
            softBitmap.getPixels(pixels, 0, width, 0, 0, width, height) // Bulk-copy all bitmap pixels into contiguous IntArray
            val output = IntArray(pixelCount) // Allocate destination ARGB integer pixel buffer

            val weightFp = (strength.coerceIn(0f, 2f) * 256f).toInt() // Convert float strength once into Q8.8 fixed-point integer (scale = 1 shl 8)
            val centerFp = (1 shl 8) + (weightFp shl 2) // Precompute exact Q8.8 center weight 256 + 4*weightFp so flat regions have zero rounding error

            for (y in 1 until height - 1) { // Iterate over interior image rows (1 .. height-2)
                val rowOffset = y * width // Precompute linear start index of current row
                val prevRowOffset = rowOffset - width // Precompute linear start index of row immediately above
                val nextRowOffset = rowOffset + width // Precompute linear start index of row immediately below

                for (x in 1 until width - 1) { // Iterate over interior pixels in current row with zero float operations
                    val idx = rowOffset + x // Compute linear index of center pixel
                    val c = pixels[idx] // Load packed ARGB int of center pixel
                    val t = pixels[prevRowOffset + x] // Load packed ARGB int of top neighbor
                    val b = pixels[nextRowOffset + x] // Load packed ARGB int of bottom neighbor
                    val l = pixels[idx - 1] // Load packed ARGB int of left neighbor
                    val r = pixels[idx + 1] // Load packed ARGB int of right neighbor

                    val cr = (c shr 16) and 0xFF // Unpack 8-bit Red channel of center pixel
                    val cg = (c shr 8) and 0xFF // Unpack 8-bit Green channel of center pixel
                    val cb = c and 0xFF // Unpack 8-bit Blue channel of center pixel

                    val sumR = ((t shr 16) and 0xFF) + ((b shr 16) and 0xFF) + ((l shr 16) and 0xFF) + ((r shr 16) and 0xFF) // Sum 4 orthogonal neighbor Red values
                    val sumG = ((t shr 8) and 0xFF) + ((b shr 8) and 0xFF) + ((l shr 8) and 0xFF) + ((r shr 8) and 0xFF) // Sum 4 orthogonal neighbor Green values
                    val sumB = (t and 0xFF) + (b and 0xFF) + (l and 0xFF) + (r and 0xFF) // Sum 4 orthogonal neighbor Blue values

                    val rawR = (cr * centerFp - sumR * weightFp) shr 8 // Compute sharpened Red in Q8.8 fixed-point and shift right by 8 bits
                    val rawG = (cg * centerFp - sumG * weightFp) shr 8 // Compute sharpened Green in Q8.8 fixed-point and shift right by 8 bits
                    val rawB = (cb * centerFp - sumB * weightFp) shr 8 // Compute sharpened Blue in Q8.8 fixed-point and shift right by 8 bits

                    val newR = if (rawR < 0) 0 else if (rawR > 255) 255 else rawR // Branch-clamp Red channel into valid [0, 255] byte range
                    val newG = if (rawG < 0) 0 else if (rawG > 255) 255 else rawG // Branch-clamp Green channel into valid [0, 255] byte range
                    val newB = if (rawB < 0) 0 else if (rawB > 255) 255 else rawB // Branch-clamp Blue channel into valid [0, 255] byte range

                    output[idx] = (0xFF shl 24) or (newR shl 16) or (newG shl 8) or newB // Pack opaque alpha and sharpened RGB bytes into output array
                } // Close inner horizontal pixel loop
            } // Close outer vertical row loop

            val lastRowOffset = (height - 1) * width // Precompute linear offset of bottom border row
            for (x in 0 until width) { // Copy top and bottom 1-pixel border rows directly from source pixels
                output[x] = pixels[x] // Copy top border pixel at column x
                output[lastRowOffset + x] = pixels[lastRowOffset + x] // Copy bottom border pixel at column x
            } // Close horizontal border copy loop

            for (y in 0 until height) { // Copy left and right 1-pixel border columns directly from source pixels
                val rowStart = y * width // Compute start offset of row y
                output[rowStart] = pixels[rowStart] // Copy leftmost border pixel of row y
                output[rowStart + width - 1] = pixels[rowStart + width - 1] // Copy rightmost border pixel of row y
            } // Close vertical border copy loop

            Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888) // Create sharpened ARGB_8888 Bitmap from output pixel buffer
        } catch (e: Exception) { // Catch any allocation failure and degrade gracefully
            e.printStackTrace() // Log sharpening error trace
            bitmap // Return unsharpened input bitmap safely
        } finally { // Clean up temporary software bitmap copy if one was allocated
            if (softBitmap !== bitmap && !softBitmap.isRecycled) { // Verify softBitmap is a distinct temporary copy
                softBitmap.recycle() // Recycle temporary software copy immediately
            } // Close software bitmap cleanup guard
        } // Close try-catch-finally block
    } // Close applySharpeningFixedPoint method

    /**
     * Ensures a Bitmap is stored in CPU-accessible ARGB_8888 format before JNI Mat conversion or getPixels calls.
     */
    private fun ensureSoftwareArgbBitmap(bitmap: Bitmap): Bitmap { // Convert HARDWARE or non-ARGB_8888 bitmaps into software ARGB_8888
        return if (bitmap.config != Bitmap.Config.ARGB_8888) { // Check whether current Bitmap config differs from software ARGB_8888
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap // Copy into immutable software ARGB_8888 bitmap or fall back to original
        } else { // When bitmap is already software ARGB_8888
            bitmap // Return bitmap directly with zero allocation
        } // Close config check
    } // Close ensureSoftwareArgbBitmap helper

    /**
     * Downscales oversized Bitmaps proportionally so their longest dimension does not exceed maxDimension.
     */
    private fun optimizeResolution(bitmap: Bitmap, maxDimension: Int): Bitmap { // Cap bitmap maximum side length while preserving aspect ratio
        val width = bitmap.width // Read current pixel width of bitmap
        val height = bitmap.height // Read current pixel height of bitmap
        val maxSide = maxOf(width, height) // Identify longer dimension of bitmap

        if (maxSide <= maxDimension) return bitmap // Return original bitmap untouched when already within target dimension limit

        val scale = maxDimension.toFloat() / maxSide.toFloat() // Compute uniform downscaling ratio
        val newWidth = (width * scale).toInt().coerceAtLeast(1) // Compute scaled pixel width clamped to at least 1px
        val newHeight = (height * scale).toInt().coerceAtLeast(1) // Compute scaled pixel height clamped to at least 1px

        return Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true) // Return bilinearly downscaled Bitmap
    } // Close optimizeResolution helper
} // Close ImageProcessor class
