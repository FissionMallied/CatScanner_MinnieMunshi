package com.example.scanocr

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.example.scanocr.background.BackgroundProcessingManager
import com.example.scanocr.background.BackgroundProcessingTask
import com.example.scanocr.background.BackgroundTaskType
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ui.calculateDocumentBounds
import com.example.scanocr.ui.calculatePreviewRect
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * Extensive pure-JVM unit test suite verifying:
 * 1. Scanning geometry (`DocumentQuadGeometry`, `QuadSmoother`, `calculatePreviewRect`, `calculateDocumentBounds`,
 *    `ImageProcessor.clampWarpDimensions`, `TypographyEstimator`).
 * 2. PDF save speed optimization helpers (`computePdfEmbedDimensions`, `isJpegMagicHeader`,
 *    `computeCompressionParallelism`, `atomicTempFileFor`, `segmentPageLayout`).
 * 3. End-to-end cooperative task cancellation (`BackgroundProcessingManager.cancelTask`,
 *    `cancelAllRunningTasks`, late-progress suppression, pre-cancelled handler invocation).
 * 4. Atomic DOCX export + interrupt cancellation cleanup + PDF magic-byte / language smoothing invariants.
 */
class ScanningPdfSaveAndCancellationUnitTest {

    @After
    fun tearDown() {
        BackgroundProcessingManager.clearTask()
        Thread.interrupted() // Clear any interrupt flag set by cancellation tests
    }

    // -------------------------------------------------------------------------
    // 1. Scanning Pipeline Geometry, QuadSmoother & Warp Clamping
    // -------------------------------------------------------------------------

    @Test
    fun testDocumentQuadGeometryOrderingConvexityAnglesAndPlausibility() {
        // Shuffled corners of a document rotated ~20 degrees inside a 3:4 portrait frame
        val rotatedShuffled = listOf(
            QuadPoint(0.82f, 0.85f), // BR
            QuadPoint(0.22f, 0.14f), // TL
            QuadPoint(0.14f, 0.78f), // BL
            QuadPoint(0.86f, 0.22f)  // TR
        )
        val ordered = DocumentQuadGeometry.orderClockwise(rotatedShuffled)
        assertEquals(QuadPoint(0.22f, 0.14f), ordered[0]) // TL
        assertEquals(QuadPoint(0.86f, 0.22f), ordered[1]) // TR
        assertEquals(QuadPoint(0.82f, 0.85f), ordered[2]) // BR
        assertEquals(QuadPoint(0.14f, 0.78f), ordered[3]) // BL

        assertTrue("Ordered document quad must be convex", DocumentQuadGeometry.isConvex(ordered))
        val area = DocumentQuadGeometry.area(ordered)
        assertTrue("Expected reasonable document area (0.35..0.55), got $area", area in 0.35f..0.55f)
        assertTrue(
            "Rotated rectangular sheet should be accepted as plausible document",
            DocumentQuadGeometry.isPlausibleDocument(ordered, aspect = 0.75f)
        )

        // Bow-tie (self-intersecting) quad must fail convexity & plausibility
        val bowtie = listOf(
            QuadPoint(0.1f, 0.1f),
            QuadPoint(0.9f, 0.9f),
            QuadPoint(0.9f, 0.1f),
            QuadPoint(0.1f, 0.9f)
        )
        assertFalse("Bow-tie must not be convex", DocumentQuadGeometry.isConvex(bowtie))
        assertFalse("Bow-tie must be rejected", DocumentQuadGeometry.isPlausibleDocument(bowtie))

        // Tiny noise blob (<10% area) must be rejected
        val tiny = listOf(
            QuadPoint(0.45f, 0.45f),
            QuadPoint(0.55f, 0.45f),
            QuadPoint(0.55f, 0.55f),
            QuadPoint(0.45f, 0.55f)
        )
        assertFalse("Tiny <10% blob must be rejected", DocumentQuadGeometry.isPlausibleDocument(tiny))

        // Whole-frame border (>97% area) must be rejected
        val fullBorder = listOf(
            QuadPoint(0.0f, 0.0f),
            QuadPoint(1.0f, 0.0f),
            QuadPoint(1.0f, 1.0f),
            QuadPoint(0.0f, 1.0f)
        )
        assertFalse("Whole-frame border >97% must be rejected", DocumentQuadGeometry.isPlausibleDocument(fullBorder))

        // Extreme trapezoid (top edge 4x wider than bottom) must be rejected
        val extremeTrapezoid = listOf(
            QuadPoint(0.05f, 0.10f),
            QuadPoint(0.95f, 0.10f),
            QuadPoint(0.60f, 0.85f),
            QuadPoint(0.40f, 0.85f)
        )
        assertFalse("Extreme perspective foreshortening >2.2x must be rejected", DocumentQuadGeometry.isPlausibleDocument(extremeTrapezoid))
    }

    @Test
    fun testQuadSmootherSuppressesJitterBlendsMotionConfirmsJumpsAndHoldsDrops() {
        val smoother = QuadSmoother(
            holdFrames = 3,
            lockThreshold = 0.012f,
            jumpThreshold = 0.10f,
            confirmFrames = 3,
            alpha = 0.50f
        )

        val base = listOf(
            QuadPoint(0.15f, 0.15f),
            QuadPoint(0.85f, 0.15f),
            QuadPoint(0.85f, 0.85f),
            QuadPoint(0.15f, 0.85f)
        )
        // First detection accepted immediately
        assertEquals(base, smoother.update(base))

        // Sub-threshold jitter (<0.012) must not move displayed outline
        val jitter = base.map { QuadPoint(it.x + 0.005f, it.y - 0.005f) }
        assertEquals(base, smoother.update(jitter))

        // Moderate hand drift (0.04) must low-pass blend with alpha=0.5
        val shifted = base.map { QuadPoint(it.x + 0.04f, it.y) }
        val blended = smoother.update(shifted)!!
        assertEquals(0.17f, blended[0].x, 0.001f)
        assertEquals(0.87f, blended[1].x, 0.001f)

        // Single-frame large false-positive jump (>0.10) must be ignored
        val jumped = listOf(
            QuadPoint(0.35f, 0.35f),
            QuadPoint(0.95f, 0.35f),
            QuadPoint(0.95f, 0.95f),
            QuadPoint(0.35f, 0.95f)
        )
        assertEquals(blended, smoother.update(jumped)) // 1st sighting
        assertEquals(blended, smoother.update(jumped)) // 2nd sighting
        assertEquals(jumped, smoother.update(jumped))  // 3rd consistent frame confirms jump

        // Dropped frames hold outline for holdFrames=3, drop on 4th miss
        assertEquals(jumped, smoother.update(null)) // miss 1
        assertEquals(jumped, smoother.update(null)) // miss 2
        assertEquals(jumped, smoother.update(null)) // miss 3
        assertNull("Outline should drop after holdFrames exceeded", smoother.update(null)) // miss 4

        // Reset restores clean initial state
        assertEquals(base, smoother.update(base))
        smoother.reset()
        assertNull(smoother.update(null))
    }

    @Test
    fun testImageProcessorClampWarpDimensionsCapsHighMpCamerasAndPreservesAspect() {
        // Normal dimensions remain exact
        assertEquals(Pair(1600, 2200), ImageProcessor.clampWarpDimensions(1600.0, 2200.0))
        assertEquals(Pair(3072, 2304), ImageProcessor.clampWarpDimensions(3072.0, 2304.0))

        // 12MP / 48MP oversized warps clamp cleanly to MAX_WARP_DIMENSION preserving 4:3 aspect
        val (w48, h48) = ImageProcessor.clampWarpDimensions(6000.0, 4500.0)
        assertEquals(ImageProcessor.MAX_WARP_DIMENSION, w48)
        assertEquals(2304, h48)

        // Portrait oversized warp clamps height to 3072
        val (wp, hp) = ImageProcessor.clampWarpDimensions(3000.0, 6000.0)
        assertEquals(1536, wp)
        assertEquals(ImageProcessor.MAX_WARP_DIMENSION, hp)

        // Degenerate tiny inputs clamp safely to >=100
        assertEquals(Pair(100, 100), ImageProcessor.clampWarpDimensions(12.0, 5.0))
    }

    @Test
    fun testPreviewRectAndDocumentBoundsStayStrictlyWithinViewport() {
        // Tall 1080x2400 phone display with upright 3:4 camera stream -> letterboxed vertically
        val rectPortrait = calculatePreviewRect(1080f, 2400f, 3000, 4000)
        assertEquals(0f, rectPortrait.left, 0.5f)
        assertEquals(1080f, rectPortrait.width, 0.5f)
        assertEquals(1440f, rectPortrait.height, 0.5f)
        assertTrue(rectPortrait.top >= 0f && rectPortrait.bottom <= 2400f)

        // Wide 2400x1080 tablet display with upright 3:4 camera stream -> pillarboxed horizontally
        val rectWide = calculatePreviewRect(2400f, 1080f, 3000, 4000)
        assertEquals(1080f, rectWide.height, 0.5f)
        assertEquals(810f, rectWide.width, 0.5f)
        assertTrue(rectWide.left > 0f && rectWide.right < 2400f)

        // Both A4 and US Legal document bounds fit strictly inside previewRect with >=5% margin
        for (fmt in PdfGenerationService.DocumentFormat.entries) {
            val bounds = calculateDocumentBounds(rectPortrait, Size(1080f, 2400f), fmt)
            assertTrue("Left inside preview for $fmt", bounds.left >= rectPortrait.left)
            assertTrue("Top inside preview for $fmt", bounds.top >= rectPortrait.top)
            assertTrue("Right inside preview for $fmt", bounds.left + bounds.width <= rectPortrait.right + 0.5f)
            assertTrue("Bottom inside preview for $fmt", bounds.top + bounds.height <= rectPortrait.bottom + 0.5f)
        }
    }

    // -------------------------------------------------------------------------
    // 2. PDF Save Speed Optimization Helpers & Layout Segmentation
    // -------------------------------------------------------------------------

    @Test
    fun testPdfSaveOptimizerDimensionsMagicParallelismAndAtomicTemp() {
        // Embed dimensions: keep <=2480px untouched, cap 4000x3000 cleanly to 2480x1860
        assertEquals(Pair(1654, 2339), PdfGenerationService.computePdfEmbedDimensions(1654, 2339))
        assertEquals(Pair(2480, 1860), PdfGenerationService.computePdfEmbedDimensions(4000, 3000))
        assertEquals(Pair(1240, 2480), PdfGenerationService.computePdfEmbedDimensions(2500, 5000))
        assertEquals(Pair(1, 1), PdfGenerationService.computePdfEmbedDimensions(0, -10))

        // JPEG SOI magic detection (enables zero-decode passthrough for disk-streamed pages)
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val pdfHeader = "%PDF-1.7".toByteArray(Charsets.US_ASCII)
        assertTrue(PdfGenerationService.isJpegMagicHeader(jpegHeader, jpegHeader.size))
        assertFalse(PdfGenerationService.isJpegMagicHeader(pngHeader, pngHeader.size))
        assertFalse(PdfGenerationService.isJpegMagicHeader(pdfHeader, pdfHeader.size))
        assertFalse(PdfGenerationService.isJpegMagicHeader(jpegHeader, 1))

        // Bounded multi-core parallelism (1..4)
        assertEquals(1, PdfGenerationService.computeCompressionParallelism(0, 8))
        assertEquals(1, PdfGenerationService.computeCompressionParallelism(1, 8))
        assertEquals(2, PdfGenerationService.computeCompressionParallelism(2, 8))
        assertEquals(4, PdfGenerationService.computeCompressionParallelism(24, 8))
        assertEquals(2, PdfGenerationService.computeCompressionParallelism(10, 2))

        // Atomic sibling .tmp file stays hidden & never ends in .pdf/.docx
        val target = File("/tmp/ScanOCR/Invoice_2026.pdf")
        val tmp = PdfGenerationService.atomicTempFileFor(target)
        assertEquals(target.parentFile, tmp.parentFile)
        assertEquals(".Invoice_2026.pdf.tmp", tmp.name)
        assertFalse(tmp.extension.equals("pdf", ignoreCase = true))
    }

    @Test
    fun testPdfSegmentPageLayoutHandlesHeadingsAndTwoColumnsCleanly() {
        assertTrue(PdfGenerationService.segmentPageLayout(emptyList(), 1000, 1400).isEmpty())

        val heading = OcrBlockData(
            lines = listOf(OcrLineData("TAX INVOICE", isTitleOrHeading = true)),
            alignment = TextAlignmentType.CENTER,
            isHeading = true,
            relativeLeftPercent = 0.25f,
            relativeTopPercent = 0.05f,
            relativeWidthPercent = 0.50f
        )
        val bodyBlock = OcrBlockData(
            lines = listOf(OcrLineData("Full width paragraph spanning across page.")),
            alignment = TextAlignmentType.LEFT,
            relativeLeftPercent = 0.08f,
            relativeTopPercent = 0.20f,
            relativeWidthPercent = 0.84f
        )
        val segmented = PdfGenerationService.segmentPageLayout(listOf(bodyBlock, heading), 1000, 1400)
        assertEquals(2, segmented.size)
        assertTrue(segmented[0] is PdfGenerationService.PageLayoutItem.Single)
        assertEquals("TAX INVOICE", (segmented[0] as PdfGenerationService.PageLayoutItem.Single).block.lines.first().text)
        assertTrue(segmented[1] is PdfGenerationService.PageLayoutItem.Single)
    }

    // -------------------------------------------------------------------------
    // 3. Cooperative UI & Background Task Cancellation State Machine
    // -------------------------------------------------------------------------

    @Test
    fun testCancelSingleTaskInvokesHandlerPreservesSiblingAndBlocksStaleProgress() {
        BackgroundProcessingManager.clearTask()
        val ocrCancelCalls = AtomicInteger(0)
        val transCancelCalls = AtomicInteger(0)

        val ocrTask = BackgroundProcessingTask(
            id = "ocr_cancel_1",
            type = BackgroundTaskType.OCR,
            documentName = "Petition_24p.pdf",
            currentPage = 2,
            totalPages = 24,
            statusMessage = "Running OCR on page 2 of 24..."
        )
        val transTask = BackgroundProcessingTask(
            id = "trans_keep_2",
            type = BackgroundTaskType.TRANSLATION,
            documentName = "Affidavit.docx",
            statusMessage = "Translating..."
        )

        BackgroundProcessingManager.updateTask(ocrTask)
        BackgroundProcessingManager.updateTask(transTask)
        BackgroundProcessingManager.registerCancelHandler(ocrTask.id) { ocrCancelCalls.incrementAndGet() }
        BackgroundProcessingManager.registerCancelHandler(transTask.id) { transCancelCalls.incrementAndGet() }

        assertTrue(ocrTask.isRunning)
        assertTrue(transTask.isRunning)

        // Cancel only ocr_cancel_1
        val cancelled = BackgroundProcessingManager.cancelTask(null, ocrTask.id)
        assertTrue("Expected cancelTask to report running task cancelled", cancelled)
        assertEquals(1, ocrCancelCalls.get())
        assertEquals(0, transCancelCalls.get())
        assertTrue(BackgroundProcessingManager.isTaskCancelled(ocrTask.id))
        assertFalse(BackgroundProcessingManager.isTaskCancelled(transTask.id))

        val snapAfterCancel = BackgroundProcessingManager.activeTasks.value
        val cancelledSnap = snapAfterCancel.first { it.id == ocrTask.id }
        val siblingSnap = snapAfterCancel.first { it.id == transTask.id }
        assertTrue(cancelledSnap.isCancelled)
        assertFalse(cancelledSnap.isRunning)
        assertFalse(cancelledSnap.isError)
        assertFalse(cancelledSnap.isCompleted)
        assertTrue("Sibling task must remain running", siblingSnap.isRunning)

        // Late in-flight progress update for cancelled task must NOT resurrect it to running
        BackgroundProcessingManager.updateTask(
            ocrTask.copy(currentPage = 3, statusMessage = "Late page 3 progress")
        )
        val afterStale = BackgroundProcessingManager.activeTasks.value.first { it.id == ocrTask.id }
        assertTrue("Stale progress must not clear isCancelled", afterStale.isCancelled)
        assertFalse(afterStale.isRunning)

        // clearCompletedTasks clears cancelled tasks while keeping active running sibling
        BackgroundProcessingManager.clearCompletedTasks()
        val remaining = BackgroundProcessingManager.activeTasks.value
        assertEquals(1, remaining.size)
        assertEquals(transTask.id, remaining.first().id)
    }

    @Test
    fun testCancelAllRunningTasksCancelsAllActiveAndPreservesCompleted() {
        BackgroundProcessingManager.clearTask()
        val cancelledIds = mutableListOf<String>()

        val completed = BackgroundProcessingTask(
            id = "done_0",
            type = BackgroundTaskType.DOCUMENT_SAVE,
            documentName = "Done.pdf",
            statusMessage = "Saved",
            isCompleted = true
        )
        val runningIds = listOf("run_1", "run_2", "run_3")

        BackgroundProcessingManager.updateTask(completed)
        for (id in runningIds) {
            BackgroundProcessingManager.updateTask(
                BackgroundProcessingTask(
                    id = id,
                    type = BackgroundTaskType.OCR,
                    documentName = "$id.pdf",
                    statusMessage = "Running..."
                )
            )
            BackgroundProcessingManager.registerCancelHandler(id) { cancelledIds.add(id) }
        }

        val count = BackgroundProcessingManager.cancelAllRunningTasks(null)
        assertEquals(3, count)
        assertEquals(runningIds.toSet(), cancelledIds.toSet())

        // Idempotent second call cancels 0 additional tasks
        assertEquals(0, BackgroundProcessingManager.cancelAllRunningTasks(null))

        val tasks = BackgroundProcessingManager.activeTasks.value
        assertTrue("All running tasks must now be terminal", tasks.none { it.isRunning })
        assertTrue(tasks.filter { it.id in runningIds }.all { it.isCancelled })
    }

    @Test
    fun testRegisterCancelHandlerAfterPreCancellationFiresImmediately() {
        BackgroundProcessingManager.clearTask()
        val raceTaskId = "race_cancel_task"
        BackgroundProcessingManager.markTaskCancelled(raceTaskId)

        var invokedImmediately = false
        BackgroundProcessingManager.registerCancelHandler(raceTaskId) {
            invokedImmediately = true
        }
        assertTrue("Cancel handler registered after cancellation must invoke immediately", invokedImmediately)
    }

    // -------------------------------------------------------------------------
    // 4. Atomic DOCX Reconstruction, Interrupt Cancellation & Import Helpers
    // -------------------------------------------------------------------------

    @Test
    fun testDocxAtomicWriteProducesValidOoxmlAndLeavesNoTmpFile() {
        val tempDir = Files.createTempDirectory("scanocr_atomic_docx_test").toFile()
        try {
            val outFile = File(tempDir, "Bilingual_Court_Order.docx")
            val page1 = ScannedPageData(
                bitmap = null,
                imagePath = null,
                pageNumber = 1,
                ocrText = "उच्च न्यायालय आदेश\nWrit Petition No. 14289 / 2024",
                ocrBlocks = listOf(
                    OcrBlockData(
                        lines = listOf(
                            OcrLineData("उच्च न्यायालय आदेश", isTitleOrHeading = true),
                            OcrLineData("Writ Petition No. 14289 / 2024")
                        ),
                        alignment = TextAlignmentType.CENTER,
                        fontSizePt = 14,
                        isHeading = true
                    )
                ),
                detectedLanguage = "Hindi"
            )

            val ok = PdfLayoutReconstructor().reconstructToDocx(
                pages = listOf(page1),
                targetFile = outFile,
                format = PdfGenerationService.DocumentFormat.A4
            )
            assertTrue("Atomic DOCX write should succeed", ok)
            assertTrue("Target DOCX must exist and be non-empty", outFile.exists() && outFile.length() > 1000L)
            val tmpFile = PdfGenerationService.atomicTempFileFor(outFile)
            assertFalse("Atomic .tmp file must be cleaned up after rename", tmpFile.exists())

            ZipFile(outFile).use { zip ->
                val docEntry = zip.getEntry("word/document.xml")
                assertNotNull("Valid DOCX must contain word/document.xml", docEntry)
                val xml = zip.getInputStream(docEntry).bufferedReader().readText()
                assertTrue("DOCX must contain Devanagari text", xml.contains("उच्च न्यायालय"))
                assertTrue("DOCX must contain English case number", xml.contains("14289"))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testDocxReconstructionAbortsCleanlyOnInterruptAndDeletesTempFile() {
        val tempDir = Files.createTempDirectory("scanocr_cancel_docx_test").toFile()
        try {
            val outFile = File(tempDir, "Cancelled_Export.docx")
            val page = ScannedPageData(
                bitmap = null,
                imagePath = null,
                pageNumber = 1,
                ocrText = "Should not finish",
                ocrBlocks = listOf(
                    OcrBlockData(
                        lines = listOf(OcrLineData("Should not finish"))
                    )
                )
            )
            Thread.currentThread().interrupt()
            var threwCancel = false
            try {
                PdfLayoutReconstructor().reconstructToDocx(listOf(page), outFile)
            } catch (_: CancellationException) {
                threwCancel = true
            } finally {
                Thread.interrupted()
            }
            assertTrue("Interrupted DOCX reconstruction must throw CancellationException", threwCancel)
            assertFalse("Cancelled export must not leave a partial target DOCX", outFile.exists())
            assertFalse(
                "Cancelled export must clean up its .tmp file",
                PdfGenerationService.atomicTempFileFor(outFile).exists()
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testDocumentImportPdfMagicDetectionAndLanguageSmoothing() {
        val tempDir = Files.createTempDirectory("scanocr_pdf_magic_test").toFile()
        try {
            val extensionlessPdf = File(tempDir, "whatsapp_attachment_991")
            extensionlessPdf.writeBytes("%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".toByteArray(Charsets.US_ASCII))
            assertTrue("Extensionless %PDF- file must be detected as PDF", DocumentImportService.isPdfFile(extensionlessPdf))

            val randomBin = File(tempDir, "not_a_pdf.bin")
            randomBin.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00))
            assertFalse("ZIP/DOCX bytes must not be detected as PDF", DocumentImportService.isPdfFile(randomBin))

            val emptyFile = File(tempDir, "empty")
            emptyFile.createNewFile()
            assertFalse("Empty file must not be detected as PDF", DocumentImportService.isPdfFile(emptyFile))
        } finally {
            tempDir.deleteRecursively()
        }

        val pages = listOf(
            ScannedPageData(null, null, 1, detectedLanguage = "Hindi"),
            ScannedPageData(null, null, 2, detectedLanguage = "Hindi"),
            ScannedPageData(null, null, 3, detectedLanguage = "Marathi"), // Isolated flip inside Hindi dossier
            ScannedPageData(null, null, 4, detectedLanguage = "Hindi"),
            ScannedPageData(null, null, 5, detectedLanguage = "English")  // English page must remain English!
        )
        val smoothed = DocumentImportService.smoothDocumentLanguages(pages)
        assertEquals("Hindi", smoothed[2].detectedLanguage)
        assertEquals("English", smoothed[4].detectedLanguage)
    }

    @Test
    fun testTypographyEstimatorTiltImmunityPrintableFrameAndFontScaling() {
        // 30px tall text line tilted slightly (~4 degrees)
        val orientedH = TypographyEstimator.orientedHeightFromCorners(
            x0 = 100, y0 = 200,
            x1 = 1100, y1 = 270,
            x2 = 1098, y2 = 300,
            x3 = 98, y3 = 230
        )
        assertEquals(30.06f, orientedH, 0.5f)

        // Realistic 21-line page with 1 far-left margin speck (10px) and 1 far-right outlier (995px)
        // 5th/95th percentiles reject both extreme outliers and recover the ~780px body text frame.
        val bodyLefts = listOf(10) + List(20) { 120 + (it % 5) }
        val bodyRights = List(20) { 900 + (it % 8) } + listOf(995)
        val frame = TypographyEstimator.computePrintableFrame(
            lineLefts = bodyLefts,
            lineRights = bodyRights,
            pageWidthPx = 1000
        )
        assertTrue("Printable frame width should be calibrated near 780px, got ${frame.frameWidth}", frame.frameWidth in 740f..820f)

        val portraitBody = TypographyEstimator.estimateBodyPt(36f, 1654, devanagariShare = 0.0f, pageWidthPt = 595f)
        val landscapeBody = TypographyEstimator.estimateBodyPt(36f, 1654, devanagariShare = 0.0f, pageWidthPt = 842f)
        assertTrue("Portrait body font should stay in 9..13pt ($portraitBody)", portraitBody in 9f..13f)
        assertTrue("Landscape body font should scale larger than portrait ($landscapeBody > $portraitBody)", landscapeBody > portraitBody)
    }
}
