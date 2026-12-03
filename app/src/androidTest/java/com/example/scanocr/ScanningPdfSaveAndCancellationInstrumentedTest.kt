package com.example.scanocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.scanocr.background.BackgroundProcessingManager
import com.example.scanocr.background.BackgroundProcessingTask
import com.example.scanocr.background.BackgroundTaskType
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.itextpdf.kernel.pdf.PdfDocument
import com.itextpdf.kernel.pdf.PdfReader
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureTimeMillis

/**
 * Comprehensive on-device / emulator instrumentation test & benchmark suite validating:
 * 1. Live Scanning Pipeline: OpenCV initialization, full-bitmap & zero-Bitmap Y-plane corner
 *    detection (including 90-degree portrait sensor rotation + QuadSmoother + 20-frame throughput),
 *    perspective homography warp + 3072px cap, all 6 EnhancementFilter presets, and fast
 *    cached `blendBitmaps()` speedup vs full `process()`.
 * 2. PDF Saving Speed & Fidelity: 10-page fast in-memory PDF save, 10-page zero-decode disk JPEG
 *    passthrough PDF save, 10-page searchable sandwich PDF save with document-scoped `PdfFont`
 *    reuse & iText7 text extraction verification, plus dual PDF+DOCX save.
 * 3. End-to-End Cooperative Cancellation: mid-flight PDF save cancellation (zero corrupt/tmp files),
 *    and live `BackgroundProcessingService` OCR cancellation via `BackgroundProcessingManager.cancelTask()`
 *    followed by clean recovery on a fresh task.
 * 4. Multi-Image Fast Import (`runOcr = false`), Gallery Listing, & Path-Traversal Delete Guard.
 */
@RunWith(AndroidJUnit4::class)
class ScanningPdfSaveAndCancellationInstrumentedTest {

    companion object {
        private const val TAG = "ScanOCR_OptBench"
    }

    private lateinit var context: Context
    private lateinit var pdfService: PdfGenerationService
    private lateinit var importService: DocumentImportService
    private val createdFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        pdfService = PdfGenerationService(context)
        importService = DocumentImportService(context)
        BackgroundProcessingManager.clearTask()
    }

    @After
    fun tearDown() {
        BackgroundProcessingManager.clearTask()
        for (f in createdFiles) {
            try { if (f.exists()) f.delete() } catch (_: Throwable) {}
            try {
                val tmp = PdfGenerationService.atomicTempFileFor(f)
                if (tmp.exists()) tmp.delete()
            } catch (_: Throwable) {}
        }
        createdFiles.clear()
        importService.close()
        pdfService.close()
    }

    // -------------------------------------------------------------------------
    // 1. Scanning Pipeline: Edge Detection, Y-Plane, Warp, 6 Filters & Fast Blend
    // -------------------------------------------------------------------------

    @Test
    fun testScanningPipelineOpenCvQuadDetectionWarpAllSixFiltersAndFastBlend(): Unit = runBlocking {
        val processor = ImageProcessor()
        assertTrue("OpenCV native library must initialize on device/emulator", ImageProcessor.isOpenCvInitialized)

        // Create a realistic synthetic desk + tilted bright paper sheet with printed text (1600x1200 landscape sensor)
        val sensorW = 1600
        val sensorH = 1200
        val cameraFrame = createDeskWithTiltedDocumentBitmap(sensorW, sensorH)
        try {
            // A. Full-bitmap document corner detection
            val bmpCorners = processor.detectDocumentCorners(cameraFrame)
            assertNotNull("OpenCV must detect document quad on desk frame", bmpCorners)
            assertEquals(4, bmpCorners!!.size)
            val ordered = bmpCorners.map { QuadPoint(it.x, it.y) }
            assertTrue("Detected quad must be plausible", DocumentQuadGeometry.isPlausibleDocument(ordered, sensorW.toFloat() / sensorH.toFloat()))

            // B. Zero-Bitmap Y-plane corner detection (90-degree portrait sensor rotation + 20-frame speed benchmark)
            val yPlane = bitmapToTightlyPackedYPlane(cameraFrame)
            val smoother = QuadSmoother()
            var detectedCount = 0
            val yPlaneMs = measureTimeMillis {
                repeat(20) {
                    val raw = processor.detectDocumentCornersFromYPlane(
                        yBytes = yPlane,
                        width = sensorW,
                        height = sensorH,
                        rowStride = sensorW,
                        pixelStride = 1,
                        rotationDegrees = 90
                    )
                    val smoothed = smoother.update(raw?.map { QuadPoint(it.x, it.y) })
                    if (smoothed != null && smoothed.size == 4) detectedCount++
                }
            }
            val avgFrameMs = yPlaneMs / 20.0
            Log.i(TAG, "SCAN_BENCH Y-plane 20 frames (1600x1200 rot=90): total=${yPlaneMs}ms avg=${"%.1f".format(avgFrameMs)}ms/frame detected=$detectedCount/20")
            assertTrue("Y-plane detector should detect quad across >=18/20 frames, got $detectedCount", detectedCount >= 18)

            // C. Reconcile high-res vs live hint
            val reconciled = processor.reconcileQuads(bmpCorners, bmpCorners)
            assertNotNull(reconciled)
            assertEquals(4, reconciled!!.size)

            // D. Perspective warp + 3072px dimension cap stress check
            var warped: Bitmap? = null
            val warpMs = measureTimeMillis {
                warped = processor.cropAndWarpPerspective(cameraFrame, bmpCorners)
            }
            assertNotNull(warped)
            val baseDoc = warped!!
            assertTrue("Warped bitmap must be >=200px wide", baseDoc.width >= 200)
            assertTrue("Warped bitmap must be <= 3072px", maxOf(baseDoc.width, baseDoc.height) <= ImageProcessor.MAX_WARP_DIMENSION)
            Log.i(TAG, "SCAN_BENCH warpPerspective: ${baseDoc.width}x${baseDoc.height} in ${warpMs}ms")

            // Test oversized 4200x3200 source warp enforces 3072px cap
            val hugeBmp = Bitmap.createBitmap(4200, 3200, Bitmap.Config.ARGB_8888)
            try {
                hugeBmp.eraseColor(Color.WHITE)
                val fullCorners = listOf(PointF(0.02f, 0.02f), PointF(0.98f, 0.02f), PointF(0.98f, 0.98f), PointF(0.02f, 0.98f))
                val cappedWarp = processor.cropAndWarpPerspective(hugeBmp, fullCorners)
                try {
                    assertTrue(
                        "Oversized warp must be capped at ${ImageProcessor.MAX_WARP_DIMENSION}px, got ${cappedWarp.width}x${cappedWarp.height}",
                        maxOf(cappedWarp.width, cappedWarp.height) <= ImageProcessor.MAX_WARP_DIMENSION
                    )
                } finally {
                    if (!cappedWarp.isRecycled) cappedWarp.recycle()
                }
            } finally {
                if (!hugeBmp.isRecycled) hugeBmp.recycle()
            }

            // E. All 6 EnhancementFilter presets + fast blendBitmaps speedup verification
            var magicFull: Bitmap? = null
            for (filter in ImageProcessor.EnhancementFilter.entries) {
                var out: Bitmap? = null
                val ms = measureTimeMillis {
                    out = processor.process(baseDoc, filter, 1.0f)
                }
                assertNotNull("Filter $filter must return non-null bitmap", out)
                val filteredBmp = out!!
                assertTrue("Filter $filter must preserve positive dims", filteredBmp.width > 0 && filteredBmp.height > 0)
                Log.i(TAG, "SCAN_BENCH filter=$filter (${baseDoc.width}x${baseDoc.height}): ${ms}ms")
                if (filter == ImageProcessor.EnhancementFilter.MAGIC_COLOR) {
                    magicFull = filteredBmp
                } else if (filteredBmp !== baseDoc && !filteredBmp.isRecycled) {
                    filteredBmp.recycle()
                }
            }

            // Compare 5 slider ticks using full process() vs cached blendBitmaps()
            assertNotNull(magicFull)
            val cachedMagic = magicFull!!
            val fullRecomputeMs = measureTimeMillis {
                for (i in 1..5) {
                    val b = processor.process(baseDoc, ImageProcessor.EnhancementFilter.MAGIC_COLOR, i * 0.18f)
                    if (b !== baseDoc && !b.isRecycled) b.recycle()
                }
            }
            val fastBlendMs = measureTimeMillis {
                for (i in 1..5) {
                    val b = processor.blendBitmaps(baseDoc, cachedMagic, i * 0.18f)
                    if (b !== baseDoc && b !== cachedMagic && !b.isRecycled) b.recycle()
                }
            }
            Log.i(TAG, "SCAN_BENCH 5x intensity ticks: fullProcess=${fullRecomputeMs}ms vs fastBlend=${fastBlendMs}ms (speedup=${"%.2f".format(fullRecomputeMs.toDouble() / fastBlendMs.coerceAtLeast(1L))}x)")
            assertTrue("Fast blend should be faster than full CLAHE+sharpen recompute ($fastBlendMs vs $fullRecomputeMs)", fastBlendMs <= fullRecomputeMs)

            if (cachedMagic !== baseDoc && !cachedMagic.isRecycled) cachedMagic.recycle()
            if (!baseDoc.isRecycled) baseDoc.recycle()
        } finally {
            if (!cameraFrame.isRecycled) cameraFrame.recycle()
        }
    }

    // -------------------------------------------------------------------------
    // 2. PDF Saving Speed Benchmark (Fast, Disk Passthrough, Searchable, Dual)
    // -------------------------------------------------------------------------

    @Test
    fun testPdfSavingSpeedBenchmarkFastDiskPassthroughSearchableAndDual(): Unit = runBlocking {
        val pageCount = 10
        val bitmaps = mutableListOf<Bitmap>()
        val cacheJpegs = mutableListOf<File>()

        try {
            // Prepare 10 realistic 1654x2339 (~200 DPI A4) pages with printed English + Hindi text
            val inMemPages = mutableListOf<ScannedPageData>()
            val diskStreamPages = mutableListOf<ScannedPageData>()
            val searchablePages = mutableListOf<ScannedPageData>()

            for (i in 1..pageCount) {
                val bmp = createDocumentPageBitmap(1654, 2339, i)
                bitmaps.add(bmp)

                val diskFile = File(context.cacheDir, "bench_disk_p${i}_${System.nanoTime()}.jpg")
                BufferedOutputStream(FileOutputStream(diskFile), 131_072).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
                }
                cacheJpegs.add(diskFile)
                createdFiles.add(diskFile)

                inMemPages.add(
                    ScannedPageData(
                        bitmap = bmp,
                        originalBitmap = bmp,
                        imagePath = diskFile.absolutePath,
                        pageNumber = i
                    )
                )
                // Disk-streamed page: bitmap == null, imagePath -> existing JPEG on disk (zero-decode path!)
                diskStreamPages.add(
                    ScannedPageData(
                        bitmap = null,
                        originalBitmap = null,
                        imagePath = diskFile.absolutePath,
                        pageNumber = i
                    )
                )
                // Searchable page with both Latin & Devanagari OCR blocks
                val line1 = OcrLineData(
                    text = "ScanOCR Benchmark Page $i - High Court Order",
                    boundingBox = Rect(120, 140, 1450, 210)
                )
                val line2 = OcrLineData(
                    text = "उच्च न्यायालय रिट याचिका संख्या 14289 / 2024 पृष्ठ $i",
                    boundingBox = Rect(120, 260, 1450, 330)
                )
                val blk = OcrBlockData(
                    lines = listOf(line1, line2),
                    boundingBox = Rect(120, 140, 1450, 330),
                    alignment = TextAlignmentType.LEFT,
                    fontSizePt = 12
                )
                searchablePages.add(
                    ScannedPageData(
                        bitmap = bmp,
                        originalBitmap = bmp,
                        imagePath = diskFile.absolutePath,
                        pageNumber = i,
                        ocrText = "${line1.text}\n${line2.text}",
                        ocrBlocks = listOf(blk),
                        detectedLanguage = "Hindi"
                    )
                )
            }

            // (A) Fast 10-page in-memory PDF save (parallel batched JPEG encoding, no unnecessary OCR)
            val progressTicks = AtomicInteger(0)
            var fastPdf: File? = null
            val fastMs = measureTimeMillis {
                fastPdf = pdfService.savePdfToDocuments(
                    pages = inMemPages,
                    customName = "Bench_Fast_10p_${System.currentTimeMillis()}",
                    format = PdfGenerationService.DocumentFormat.A4,
                    includeOcrTextLayer = false
                ) { _, _, _ -> progressTicks.incrementAndGet() }
            }
            assertNotNull("Fast 10-page PDF must be saved", fastPdf)
            val savedFastPdf = fastPdf!!
            createdFiles.add(savedFastPdf)
            assertTrue("Fast PDF must be non-empty", savedFastPdf.length() > 10_000L)
            assertEquals("Progress callback must tick for all 10 pages", pageCount, progressTicks.get())
            assertFalse("No atomic .tmp artifact may remain", PdfGenerationService.atomicTempFileFor(savedFastPdf).exists())
            PdfReader(savedFastPdf).use { r ->
                PdfDocument(r).use { doc ->
                    assertEquals("Fast PDF must have 10 pages", pageCount, doc.numberOfPages)
                }
            }
            Log.i(TAG, "PDF_BENCH Fast 10p in-memory: ${fastMs}ms (${"%.1f".format(fastMs / 10.0)}ms/page) size=${savedFastPdf.length() / 1024}KB")

            // (B) Zero-decode 10-page disk-streamed JPEG passthrough PDF save
            var diskPdf: File? = null
            val diskMs = measureTimeMillis {
                diskPdf = pdfService.savePdfToDocuments(
                    pages = diskStreamPages,
                    customName = "Bench_DiskPass_10p_${System.currentTimeMillis()}",
                    format = PdfGenerationService.DocumentFormat.A4,
                    includeOcrTextLayer = false
                )
            }
            assertNotNull("Zero-decode disk-streamed PDF must be saved", diskPdf)
            val savedDiskPdf = diskPdf!!
            createdFiles.add(savedDiskPdf)
            PdfReader(savedDiskPdf).use { r ->
                PdfDocument(r).use { doc ->
                    assertEquals("Zero-decode PDF must have 10 pages", pageCount, doc.numberOfPages)
                }
            }
            Log.i(TAG, "PDF_BENCH Zero-decode 10p disk JPEG: ${diskMs}ms (${"%.1f".format(diskMs / 10.0)}ms/page) size=${savedDiskPdf.length() / 1024}KB")

            // (C) Searchable 10-page sandwich PDF with document-scoped PdfFont reuse
            var searchablePdf: File? = null
            val searchMs = measureTimeMillis {
                searchablePdf = pdfService.savePdfToDocuments(
                    pages = searchablePages,
                    customName = "Bench_Searchable_10p_${System.currentTimeMillis()}",
                    format = PdfGenerationService.DocumentFormat.A4,
                    includeOcrTextLayer = false // Pre-populated ocrBlocks are embedded automatically!
                )
            }
            assertNotNull("Searchable 10-page PDF must be saved", searchablePdf)
            val savedSearchablePdf = searchablePdf!!
            createdFiles.add(savedSearchablePdf)
            PdfReader(savedSearchablePdf).use { r ->
                PdfDocument(r).use { doc ->
                    assertEquals(pageCount, doc.numberOfPages)
                    assertEquals("HINDI", doc.documentInfo.getMoreInfo("OcrLanguage"))
                    val p1Text = PdfTextExtractor.getTextFromPage(doc.getPage(1))
                    val p10Text = PdfTextExtractor.getTextFromPage(doc.getPage(10))
                    assertTrue("Page 1 must carry searchable text, got '$p1Text'", p1Text.contains("Page 1"))
                    assertTrue("Page 10 must carry searchable text, got '$p10Text'", p10Text.contains("Page 10"))
                }
            }
            Log.i(TAG, "PDF_BENCH Searchable 10p (font reused): ${searchMs}ms (${"%.1f".format(searchMs / 10.0)}ms/page) size=${savedSearchablePdf.length() / 1024}KB")

            // (D) Parallel dual PDF + DOCX save (3 pages)
            var dualPair: Pair<File?, File?> = Pair(null, null)
            val dualMs = measureTimeMillis {
                dualPair = pdfService.saveBothPdfAndDocxToDocuments(
                    pages = searchablePages.take(3),
                    customName = "Bench_Dual_3p_${System.currentTimeMillis()}",
                    format = PdfGenerationService.DocumentFormat.A4
                )
            }
            assertNotNull("Dual PDF must succeed", dualPair.first)
            assertNotNull("Dual DOCX must succeed", dualPair.second)
            createdFiles.add(dualPair.first!!)
            createdFiles.add(dualPair.second!!)
            assertEquals(dualPair.first!!.nameWithoutExtension, dualPair.second!!.nameWithoutExtension)
            Log.i(TAG, "PDF_BENCH Dual 3p PDF+DOCX parallel: ${dualMs}ms pdf=${dualPair.first!!.length() / 1024}KB docx=${dualPair.second!!.length() / 1024}KB")
        } finally {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Cooperative Mid-Flight PDF Save & Background Service Task Cancellation
    // -------------------------------------------------------------------------

    @Test
    fun testMidFlightPdfSaveCancellationCleansUpTmpAndLeavesNoCorruptFile(): Unit = runBlocking {
        val pages = mutableListOf<ScannedPageData>()
        val bitmaps = mutableListOf<Bitmap>()
        val baseName = "Bench_CancelMidSave_${System.currentTimeMillis()}"
        val expectedFile = File(pdfService.getDocumentsDirectory(), "$baseName.pdf")
        createdFiles.add(expectedFile)

        try {
            repeat(12) { idx ->
                val bmp = createDocumentPageBitmap(1654, 2339, idx + 1)
                bitmaps.add(bmp)
                pages.add(ScannedPageData(bitmap = bmp, imagePath = null, pageNumber = idx + 1))
            }

            val taskId = "test_cancel_save_${System.currentTimeMillis()}"
            BackgroundProcessingManager.updateTask(
                BackgroundProcessingTask(
                    id = taskId,
                    type = BackgroundTaskType.DOCUMENT_SAVE,
                    documentName = baseName,
                    totalPages = pages.size,
                    statusMessage = "Saving..."
                )
            )

            var caughtCancellation = false
            val saveJob = launch(Dispatchers.IO) {
                try {
                    pdfService.savePdfToDocuments(
                        pages = pages,
                        customName = baseName,
                        format = PdfGenerationService.DocumentFormat.A4,
                        includeOcrTextLayer = false
                    ) { cur, _, _ ->
                        if (cur >= 2) {
                            // Trigger cancellation via the exact UI manager entry point mid-save!
                            BackgroundProcessingManager.cancelTask(null, taskId)
                        }
                    }
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
            }
            BackgroundProcessingManager.registerCancelHandler(taskId) {
                saveJob.cancel(CancellationException("Cancelled by test"))
            }

            withTimeout(15_000L) { saveJob.join() }

            assertTrue("Save coroutine must cancel cooperatively mid-flight", caughtCancellation || saveJob.isCancelled)
            assertFalse("Cancelled save must NOT leave a partial target PDF", expectedFile.exists())
            assertFalse(
                "Cancelled save must clean up atomic .tmp file",
                PdfGenerationService.atomicTempFileFor(expectedFile).exists()
            )
            val snap = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.id == taskId }
            assertNotNull(snap)
            assertTrue("Task state must reflect isCancelled=true", snap!!.isCancelled)
            assertFalse("Cancelled task must not be flagged as isError", snap.isError)
            Log.i(TAG, "CANCEL_BENCH Mid-flight PDF save cancelled cleanly with zero corrupt/tmp artifacts")
        } finally {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test
    fun testBackgroundProcessingServiceOcrCancellationAndCleanRecovery(): Unit = runBlocking {
        // Create a real 6-page PDF on disk, start live BackgroundProcessingService OCR, cancel mid-flight,
        // then verify a subsequent 1-page OCR completes cleanly with zero wedged state.
        val bitmaps = (1..6).map { createDocumentPageBitmap(1240, 1754, it) }
        val srcPdf: File
        val singlePdf: File
        try {
            val pages6 = bitmaps.mapIndexed { idx, bmp -> ScannedPageData(bitmap = bmp, imagePath = null, pageNumber = idx + 1) }
            srcPdf = pdfService.savePdfToDocuments(
                pages = pages6,
                customName = "Bench_BgCancelSrc_${System.currentTimeMillis()}",
                includeOcrTextLayer = false
            )!!
            createdFiles.add(srcPdf)
            createdFiles.add(File(pdfService.getDocumentsDirectory(), "${srcPdf.nameWithoutExtension}_OCR.docx"))

            singlePdf = pdfService.savePdfToDocuments(
                pages = pages6.take(1),
                customName = "Bench_BgRecoverSrc_${System.currentTimeMillis()}",
                includeOcrTextLayer = false
            )!!
            createdFiles.add(singlePdf)
            createdFiles.add(File(pdfService.getDocumentsDirectory(), "${singlePdf.nameWithoutExtension}_OCR.docx"))
        } finally {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }

        // 1. Start live BackgroundProcessingService OCR on 6-page PDF
        BackgroundProcessingManager.startBackgroundOcr(context, srcPdf, runDocxExport = true)
        val startedTask = withTimeout(10_000L) {
            while (BackgroundProcessingManager.activeTasks.value.none { it.documentName == srcPdf.name }) {
                delay(50)
            }
            BackgroundProcessingManager.activeTasks.value.first { it.documentName == srcPdf.name }
        }

        // Wait briefly until page 1 starts processing, then cancel via BackgroundProcessingManager.cancelTask(context, id)
        withTimeout(15_000L) {
            while (true) {
                val cur = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.id == startedTask.id }
                if (cur != null && (cur.currentPage >= 1 || !cur.isRunning)) break
                delay(100)
            }
        }
        val cancelMs = measureTimeMillis {
            BackgroundProcessingManager.cancelTask(context, startedTask.id)
            // Confirm UI state transitions immediately to isCancelled
            val snap = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.id == startedTask.id }
            assertNotNull(snap)
            assertTrue("Live background task must mark isCancelled=true immediately", snap!!.isCancelled)
            assertFalse("Cancelled task must not be error", snap.isError)
        }
        // Give service coroutine a moment to wind down cleanly
        delay(800)
        val afterSettle = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.id == startedTask.id }
        assertTrue("Task must remain cancelled after service unwind", afterSettle == null || afterSettle.isCancelled)
        assertFalse(
            "Cancelled background OCR must not leave a .tmp DOCX file",
            PdfGenerationService.atomicTempFileFor(
                File(pdfService.getDocumentsDirectory(), "${srcPdf.nameWithoutExtension}_OCR.docx")
            ).exists()
        )
        Log.i(TAG, "CANCEL_BENCH Live BackgroundProcessingService OCR cancelled cleanly in ${cancelMs}ms")

        // 2. Verify recovery: launch a fresh 1-page background OCR and verify it completes cleanly!
        BackgroundProcessingManager.startBackgroundOcr(context, singlePdf, runDocxExport = true)
        val recoverTask = withTimeout(60_000L) {
            while (true) {
                val t = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.documentName == singlePdf.name }
                if (t != null && !t.isRunning) return@withTimeout t
                delay(200)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        assertTrue(
            "Recovery OCR after cancellation must complete cleanly (status=${recoverTask.statusMessage})",
            recoverTask.isCompleted && !recoverTask.isError && !recoverTask.isCancelled
        )
        val recoveredDocx = File(pdfService.getDocumentsDirectory(), "${singlePdf.nameWithoutExtension}_OCR.docx")
        assertTrue("Recovery OCR must output valid .docx", recoveredDocx.exists() && recoveredDocx.length() > 1000L)
        Log.i(TAG, "CANCEL_BENCH Recovery OCR succeeded cleanly (${recoveredDocx.length() / 1024}KB)")
    }

    // -------------------------------------------------------------------------
    // 4. Multi-Image Fast Import, Saved Documents Listing & Delete Containment
    // -------------------------------------------------------------------------

    @Test
    fun testFastMultiImageImportGalleryListingAndDeletePathContainment(): Unit = runBlocking {
        // Create 3 JPEG image files and import with runOcr = false (fast Images-to-PDF path)
        val imgFiles = (1..3).map { idx ->
            val bmp = createDocumentPageBitmap(1240, 1754, idx)
            val f = File(context.cacheDir, "bench_img_import_${idx}_${System.nanoTime()}.jpg")
            try {
                BufferedOutputStream(FileOutputStream(f), 65_536).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            createdFiles.add(f)
            f
        }
        val uris = imgFiles.map { Uri.fromFile(it) }

        var importedPages: List<ScannedPageData> = emptyList()
        val importMs = measureTimeMillis {
            importedPages = importService.importImagesForPdf(uris, runOcr = false)
        }
        assertEquals(3, importedPages.size)
        assertTrue("Fast image import (runOcr=false) should not waste time running OCR", importedPages.all { it.ocrText == null })
        Log.i(TAG, "IMPORT_BENCH 3 images fast import (runOcr=false): ${importMs}ms")

        val savedPdf = pdfService.savePdfToDocuments(
            pages = importedPages,
            customName = "Bench_ImagesToPdf_${System.currentTimeMillis()}",
            includeOcrTextLayer = false
        )
        importedPages.forEach { p -> p.bitmap?.let { if (!it.isRecycled) it.recycle() } }
        assertNotNull(savedPdf)
        createdFiles.add(savedPdf!!)

        // Saved documents listing must include newly saved PDF and never include .tmp files
        val listed = pdfService.getSavedDocuments()
        assertTrue("Saved PDF must appear in getSavedDocuments()", listed.any { it.file.absolutePath == savedPdf.absolutePath })
        assertTrue("No .tmp files may ever appear in gallery listing", listed.none { it.name.endsWith(".tmp") })

        // OWASP MASVS-STORAGE-1 path traversal delete guard: must refuse deleting files outside Documents/ScanOCR
        val outsideFile = File(context.cacheDir, "outside_guard_${System.nanoTime()}.pdf").apply { writeText("keep") }
        createdFiles.add(outsideFile)
        assertFalse("Must refuse deleting file outside Documents/ScanOCR", pdfService.deleteSavedDocument(outsideFile))
        assertTrue("Outside file must still exist", outsideFile.exists())

        // Valid deletion inside Documents/ScanOCR must succeed
        assertTrue("Deleting saved PDF inside Documents/ScanOCR must succeed", pdfService.deleteSavedDocument(savedPdf))
        assertFalse("Deleted PDF must no longer exist", savedPdf.exists())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun createDeskWithTiltedDocumentBitmap(width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // Dark walnut desk backdrop
        canvas.drawColor(Color.rgb(38, 30, 24))

        // Slightly tilted white document sheet covering ~55% of frame
        val paperPath = Path().apply {
            moveTo(width * 0.16f, height * 0.12f)
            lineTo(width * 0.85f, height * 0.15f)
            lineTo(width * 0.82f, height * 0.88f)
            lineTo(width * 0.13f, height * 0.85f)
            close()
        }
        val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(245, 243, 238)
            style = Paint.Style.FILL
        }
        canvas.drawPath(paperPath, paperPaint)

        // Add crisp black printed lines on the paper
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(25, 25, 25)
            textSize = 36f
            isFakeBoldText = true
        }
        canvas.drawText("HIGH COURT ORDER — WRIT PETITION", width * 0.22f, height * 0.28f, textPaint)
        textPaint.isFakeBoldText = false
        textPaint.textSize = 28f
        for (lineIdx in 0..8) {
            canvas.drawText(
                "Line ${lineIdx + 1}: ScanOCR On-Device Perspective Verification Test",
                width * 0.21f,
                height * (0.36f + lineIdx * 0.055f),
                textPaint
            )
        }
        return bmp
    }

    private fun bitmapToTightlyPackedYPlane(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val y = ByteArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val lum = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
            y[i] = lum.coerceIn(0, 255).toByte()
        }
        return y
    }

    private fun createDocumentPageBitmap(width: Int, height: Int, pageNum: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 48f
            isFakeBoldText = true
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 30, 30)
            textSize = 32f
        }
        val rulePaint = Paint().apply {
            color = Color.DKGRAY
            strokeWidth = 3f
            style = Paint.Style.STROKE
        }

        canvas.drawText("SCANOCR BENCHMARK DOCUMENT - PAGE $pageNum", 100f, 160f, titlePaint)
        canvas.drawLine(100f, 190f, width - 100f, 190f, rulePaint)
        for (row in 0 until 18) {
            val y = 260f + row * 72f
            canvas.drawText(
                "Paragraph ${row + 1}: Invoice No. INV-2026-00$pageNum | Amount Rs. 12,450.00 | Date 03/12/2026",
                100f,
                y,
                bodyPaint
            )
        }
        // Simple 3x2 ruled table at bottom
        val tableTop = 1620f
        val tableBot = 1980f
        canvas.drawRect(100f, tableTop, width - 100f, tableBot, rulePaint)
        canvas.drawLine(100f, 1740f, width - 100f, 1740f, rulePaint)
        canvas.drawLine(100f, 1860f, width - 100f, 1860f, rulePaint)
        canvas.drawLine(width * 0.45f, tableTop, width * 0.45f, tableBot, rulePaint)
        canvas.drawLine(width * 0.72f, tableTop, width * 0.72f, tableBot, rulePaint)
        canvas.drawText("Item Description", 120f, 1695f, bodyPaint)
        canvas.drawText("Qty", width * 0.48f, 1695f, bodyPaint)
        canvas.drawText("Total", width * 0.75f, 1695f, bodyPaint)
        canvas.drawText("Legal Dossier Scan $pageNum", 120f, 1815f, bodyPaint)
        canvas.drawText("10", width * 0.48f, 1815f, bodyPaint)
        canvas.drawText("12,450.00", width * 0.75f, 1815f, bodyPaint)
        return bmp
    }
}
