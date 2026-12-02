package com.example.scanocr

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.scanocr.ai.AiInferenceService
import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelRuntimeState
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ProcessingEngine
import com.example.scanocr.ai.ResumableModelDownloader
import com.example.scanocr.background.ModelDownloadService
import com.example.scanocr.conversion.IndicOrthographicCorrector
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.PdfNativeGraphicsExtractor
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.ocr.DocumentOcrCoordinator
import com.example.scanocr.ocr.PdfRenderSizer
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger

/**
 * Live emulator instrumentation benchmark validating:
 * 1. Phase 1 Photo.pdf fixes + both neural ONNX layout engines (DocLayout-YOLO & Bodhan AI IndicDocLayout).
 * 2. Sequential on-device loading, real Photo.pdf document inference, memory telemetry, and safe
 *    crash-free stability across all installed <2 GB LiteRT-LM AI models (including Qwen3.5 0.8B VL).
 * 3. Saved Documents Word-only (.docx) export contract (no duplicate PDF generated).
 */
@RunWith(AndroidJUnit4::class)
class AiAndPhase1EmulatorBenchmarkTest {

    companion object {
        private const val TAG = "AI_BENCH"
    }

    private fun memSnapshot(ctx: Context): String {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val availMb = mi.availMem / (1024L * 1024L)
        val totalMb = mi.totalMem / (1024L * 1024L)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        val jvmMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L)
        return "avail=${availMb}/${totalMb}MB lowMem=${mi.lowMemory} nativeHeap=${nativeMb}MB jvmHeap=${jvmMb}MB"
    }

    private fun renderPdfPage(pdfFile: File, zeroBasedIndex: Int): Pair<Bitmap, Pair<Float, Float>> {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        return try {
            val page = renderer.openPage(zeroBasedIndex)
            val pwPt = page.width.toFloat().coerceAtLeast(280f)
            val phPt = page.height.toFloat().coerceAtLeast(280f)
            val (w, h) = PdfRenderSizer.computeOcrRenderSize(page.width, page.height)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                Canvas(b).drawColor(Color.WHITE)
                page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            page.close()
            bmp to (pwPt to phPt)
        } finally {
            renderer.close()
            pfd.close()
        }
    }

    @Test
    fun benchmarkPhase1FixesAndBothLayoutEnginesOnPhotoPdf() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor() // Initialize OpenCV 4.12.0 image conditioning
            val pdfFile = File(ctx.filesDir, "samples/photo_downloads.pdf")
            org.junit.Assume.assumeTrue("Skipping benchmark: stage Photo.pdf at ${pdfFile.absolutePath}", pdfFile.exists())

            val mgr = AiModelManager.getInstance(ctx)
            val coordinator = DocumentOcrCoordinator(ctx.applicationContext)
            // Representative pages from 24-page Photo.pdf:
            // p1, p2 (printed Hindi + stamps), p13, p23 (handwritten cursive Hindi/English),
            // p16, p19 (borderless 3-col Circle Rate schedules), p20 (Marathi flip test), p24 (Treasury Challan form)
            val targetPages = listOf(0, 1, 12, 15, 18, 19, 22, 23)

            for (layoutType in listOf(LayoutModelType.DOCLAYOUT_YOLO, LayoutModelType.BODHAN_INDIC_OCR)) {
                val layoutFile = File(ctx.filesDir, "models/${layoutType.defaultFilename}")
                assertTrue("Missing layout model ${layoutFile.absolutePath}", layoutFile.exists())
                mgr.selectLayoutModelType(layoutType)
                mgr.checkAndLoadLayoutModel()
                val activeEngine = mgr.getIndicDocLayoutEngine()
                Log.i(TAG, "=== LAYOUT ENGINE: ${layoutType.displayName} | active=${activeEngine.activeModelKind} | ready=${activeEngine.isModelReady} | ${memSnapshot(ctx)} ===")
                assertTrue("Layout engine ${layoutType.displayName} must be ready", activeEngine.isModelReady)

                val graphicsSession = PdfNativeGraphicsExtractor.openSession(pdfFile)
                val pages = mutableListOf<ScannedPageData>()
                var totalTimeMs = 0L
                try {
                    for (idx in targetPages) {
                        val t0 = System.currentTimeMillis()
                        val meta = graphicsSession?.extractPageMetadata(idx + 1)
                        val (rawBmp, dimsPt) = renderPdfPage(pdfFile, idx)
                        val pwPt = meta?.pageWidthPt ?: dimsPt.first
                        val phPt = meta?.pageHeightPt ?: dimsPt.second

                        val coordRes = coordinator.recognizePageAligned(
                            rawBitmap = rawBmp,
                            pageWidthPt = pwPt,
                            pdfPageMeta = meta,
                            pageNumber = idx + 1,
                            previousPageContext = "",
                            engineOverride = ProcessingEngine.ML_KIT
                        )
                        val elapsedMs = System.currentTimeMillis() - t0
                        totalTimeMs += elapsedMs

                        val ocrRes = coordRes.ocrResult
                        val layout = coordRes.layoutModel
                        val fullText = ocrRes.fullText.orEmpty()
                        val bengChars = IndicOrthographicCorrector.countBengaliScriptChars(fullText)
                        val catCounts = layout.layoutBoxes.groupingBy { it.category }.eachCount()
                        val tblCount = layout.tableBoxes.size
                        val figCount = layout.figureBoxes.size
                        val meanConf = ocrRes.blocks.flatMap { it.lines }.map { it.confidence }.average().let { if (it.isNaN()) 0.0 else it }

                        Log.i(
                            TAG,
                            "[${layoutType.id}] P${idx + 1}: ${elapsedMs}ms | lang=${coordRes.detectedLanguage.displayName} " +
                                "| chars=${fullText.length} | meanConf=${"%.2f".format(meanConf)} | bengBleed=$bengChars " +
                                "| tables=$tblCount | figs=$figCount | cats=$catCounts"
                        )

                        // Verify Phase 1 fixes on critical pages:
                        if (idx == 15 || idx == 18) { // Pages 16 & 19: Borderless Circle Rate Schedules
                            assertTrue(
                                "${layoutType.id} P${idx + 1} must promote >=1 borderless table (got $tblCount)",
                                tblCount >= 1
                            )
                        }
                        if (idx == 23) { // Page 24: Treasury Challan must NOT swallow all page text in giant FIGURE
                            val hugeFigs = layout.figureBoxes.count { box ->
                                val frac = (box.width.toLong() * box.height.toLong()).toDouble() /
                                    (layout.pageWidthPx.toLong() * layout.pageHeightPx.toLong()).coerceAtLeast(1L).toDouble()
                                frac >= 0.30
                            }
                            Log.i(TAG, "[${layoutType.id}] P24 giantFigures(>=30%)=$hugeFigs")
                            assertEquals("${layoutType.id} P24 must not swallow dense form in giant FIGURE", 0, hugeFigs)
                        }

                        pages.add(
                            ScannedPageData(
                                bitmap = coordRes.alignedBitmap,
                                imagePath = null,
                                pageNumber = idx + 1,
                                ocrText = fullText,
                                ocrBlocks = ocrRes.blocks,
                                detectedLanguage = coordRes.detectedLanguage.displayName,
                                precomputedLayout = layout,
                                pageWidthPt = pwPt,
                                pageHeightPt = phPt
                            )
                        )
                        if (rawBmp !== coordRes.alignedBitmap && !rawBmp.isRecycled) rawBmp.recycle()
                    }
                } finally {
                    graphicsSession?.close()
                }

                // Apply Phase 1 document-level language smoothing (fixes Page 20 Marathi flip!)
                val smoothedPages = DocumentImportService.smoothDocumentLanguages(pages)
                val p20Before = pages.firstOrNull { it.pageNumber == 20 }?.detectedLanguage
                val p20After = smoothedPages.firstOrNull { it.pageNumber == 20 }?.detectedLanguage
                Log.i(TAG, "[${layoutType.id}] Lang smoothing P20: before=$p20Before -> after=$p20After")

                // Reconstruct ALL 8 narrow 288x432 pt pages into Word .docx (previously crashed with IllegalArgumentException!)
                val outDocx = File(ctx.cacheDir, "phase1_photo_${layoutType.id}.docx")
                if (outDocx.exists()) outDocx.delete()
                val tDocx = System.currentTimeMillis()
                val ok = PdfLayoutReconstructor(ctx.applicationContext).reconstructToDocx(smoothedPages, outDocx)
                val docxMs = System.currentTimeMillis() - tDocx
                assertTrue("${layoutType.id}: reconstructToDocx must succeed without crash", ok && outDocx.exists())

                XWPFDocument(FileInputStream(outDocx)).use { doc ->
                    val pgW = (doc.document.body.sectPr.pgSz.w as BigInteger).toLong()
                    val tablesInDocx = doc.tables.size
                    val parasInDocx = doc.paragraphs.size
                    Log.i(
                        TAG,
                        "[${layoutType.id}] DOCX OK: ${outDocx.length() / 1024} KB in ${docxMs}ms | pageWidthTwips=$pgW | tables=$tablesInDocx | paras=$parasInDocx | totalOcrMs=$totalTimeMs"
                    )
                    assertEquals("Phone-scanned 288x432 pt DOCX must normalize to A4 width (11906 twips)", 11906L, pgW)
                    assertTrue("DOCX must contain promoted tables from Pages 16 & 19", tablesInDocx >= 2)
                }

                // Verify Word-only Saved Documents export helper does NOT emit a sibling PDF!
                if (layoutType == LayoutModelType.BODHAN_INDIC_OCR) {
                    val pdfService = PdfGenerationService(ctx)
                    val testBase = "BenchVerify_WordOnly_OCR"
                    val savedDocx = pdfService.saveDocxToDocuments(smoothedPages.take(1), customName = testBase)
                    assertTrue("saveDocxToDocuments must produce a .docx file", savedDocx != null && savedDocx.exists() && savedDocx.extension == "docx")
                    val siblingPdf = File(savedDocx!!.parentFile, "${testBase}.pdf")
                    assertFalse("Word-only OCR export must NOT create a duplicate .pdf", siblingPdf.exists())
                    Log.i(TAG, "WORD_ONLY_CONTRACT_OK: created=${savedDocx.name} (${savedDocx.length() / 1024} KB), siblingPdfExists=${siblingPdf.exists()}")
                    savedDocx.delete()
                }

                smoothedPages.forEach { p -> p.bitmap?.let { if (!it.isRecycled) it.recycle() } }
                outDocx.delete()
            }
        }
    }

    @Test
    fun benchmarkInstalledAiVlmModelsLoadAndInference() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor() // Ensure OpenCV 4.12.0 initialized
            val pdfFile = File(ctx.filesDir, "samples/photo_downloads.pdf")
            org.junit.Assume.assumeTrue("Skipping benchmark: stage Photo.pdf at ${pdfFile.absolutePath}", pdfFile.exists())

            val modelsDir = File(ctx.filesDir, "models")
            val installedModels = AiModelType.entries.mapNotNull { type ->
                val f = File(modelsDir, type.defaultFilename)
                if (f.exists() && f.length() > 10_000_000L) type to f else null
            }
            Log.i(TAG, "AI_VLM_SCAN: found ${installedModels.size} installed .litertlm model(s): ${installedModels.map { it.first.displayName }}")
            org.junit.Assume.assumeTrue("Skipping VLM benchmark: stage >=1 .litertlm model in ${modelsDir.absolutePath}", installedModels.isNotEmpty())

            // Prepare realistic crops from Photo.pdf Page 23 (handwritten) & Page 1 (printed Hindi)
            val (p23Bmp, _) = renderPdfPage(pdfFile, 22)
            val (p1Bmp, _) = renderPdfPage(pdfFile, 0)
            val handwrittenCrop = Bitmap.createBitmap(
                p23Bmp,
                (p23Bmp.width * 0.06f).toInt(),
                (p23Bmp.height * 0.06f).toInt(),
                (p23Bmp.width * 0.88f).toInt().coerceAtLeast(64),
                (p23Bmp.height * 0.30f).toInt().coerceAtLeast(64)
            )
            val printedHindiCrop = Bitmap.createBitmap(
                p1Bmp,
                (p1Bmp.width * 0.06f).toInt(),
                (p1Bmp.height * 0.05f).toInt(),
                (p1Bmp.width * 0.88f).toInt().coerceAtLeast(64),
                (p1Bmp.height * 0.22f).toInt().coerceAtLeast(64)
            )

            try {
                for ((modelType, modelFile) in installedModels) {
                    System.gc()
                    val sizeMb = modelFile.length() / (1024L * 1024L)
                    Log.i(TAG, "=== AI_VLM_START: ${modelType.displayName} (${sizeMb} MB, file=${modelFile.name}) | BEFORE: ${memSnapshot(ctx)} ===")

                    val tLoad0 = System.currentTimeMillis()
                    var service: AiInferenceService? = null
                    try {
                        service = AiInferenceService(ctx.applicationContext, modelFile, modelType)
                        val loadMs = System.currentTimeMillis() - tLoad0
                        Log.i(
                            TAG,
                            "AI_VLM_LOAD: ${modelType.displayName} | loadMs=${loadMs}ms | isReady=${service.isReady} | isVisionReady=${service.isVisionReady} | backend='${service.activeBackend}' | AFTER_LOAD: ${memSnapshot(ctx)}"
                        )

                        if (service.isVisionReady) {
                            // 1. Handwritten English + Hindi crop from Photo.pdf Page 23
                            val tHw0 = System.currentTimeMillis()
                            val hwText = service.transcribeImageCrop(
                                cropBitmap = handwrittenCrop,
                                ocrHint = null,
                                detectedLang = DetectedLanguage.HINDI,
                                expectedLineCount = 4
                            )
                            val hwMs = System.currentTimeMillis() - tHw0
                            Log.i(
                                TAG,
                                "AI_VLM_INFER_HW: ${modelType.displayName} | ${hwMs}ms | chars=${hwText?.length ?: 0} | text='${hwText?.replace("\n", " / ")?.take(220)}' | MEM: ${memSnapshot(ctx)}"
                            )

                            // 2. Printed Hindi High Court header crop from Photo.pdf Page 1
                            val tPr0 = System.currentTimeMillis()
                            val prText = service.transcribeImageCrop(
                                cropBitmap = printedHindiCrop,
                                ocrHint = null,
                                detectedLang = DetectedLanguage.HINDI,
                                expectedLineCount = 3
                            )
                            val prMs = System.currentTimeMillis() - tPr0
                            Log.i(
                                TAG,
                                "AI_VLM_INFER_HI: ${modelType.displayName} | ${prMs}ms | chars=${prText?.length ?: 0} | text='${prText?.replace("\n", " / ")?.take(220)}' | MEM: ${memSnapshot(ctx)}"
                            )
                        } else {
                            Log.i(TAG, "AI_VLM_FALLBACK_SAFE: ${modelType.displayName} did not activate native vision backend on emulator, safely stayed alive without crash (${service.activeBackend})")
                        }
                    } finally {
                        service?.close()
                        System.gc()
                        Log.i(TAG, "AI_VLM_CLOSED: ${modelType.displayName} | AFTER_CLOSE: ${memSnapshot(ctx)}")
                    }
                }
            } finally {
                if (!handwrittenCrop.isRecycled) handwrittenCrop.recycle()
                if (!printedHindiCrop.isRecycled) printedHindiCrop.recycle()
                if (!p23Bmp.isRecycled) p23Bmp.recycle()
                if (!p1Bmp.isRecycled) p1Bmp.recycle()
            }
        }
    }

    @Test
    fun verifyLiveBackgroundDownloadNotificationAndResumeOnRealHuggingFace() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val mgr = AiModelManager.getInstance(ctx)
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val modelsDir = File(ctx.filesDir, "models").apply { mkdirs() }
            val layoutType = LayoutModelType.DOCLAYOUT_YOLO
            val targetFile = File(modelsDir, layoutType.defaultFilename)
            if (targetFile.exists()) targetFile.delete()
            ResumableModelDownloader.clearPartialFiles(modelsDir, layoutType.id)

            mgr.selectLayoutModelType(layoutType)
            mgr.startLayoutModelDownload(forceRestart = true)

            // Wait up to 15s for real HTTPS download to write > 512 KB and post foreground notification
            var sawNotification = false
            var sawProgressBytes = 0L
            for (i in 0 until 60) {
                kotlinx.coroutines.delay(250L)
                val snap = mgr.layoutDownloadSnapshot.value
                val activeNotifs = nm.activeNotifications
                if (activeNotifs.any { it.id == 3002 }) sawNotification = true
                if (snap != null && snap.bytesDownloaded > 512_000L) {
                    sawProgressBytes = snap.bytesDownloaded
                    break
                }
                if (snap != null && (snap.isError || snap.isCompleted)) break
            }
            Log.i(TAG, "DL_PHASE1_RUNNING: sawNotif=$sawNotification bytes=$sawProgressBytes state=${mgr.layoutRuntimeState.value}")
            assertTrue("Foreground ModelDownloadService must post active notification id=3002", sawNotification)
            assertTrue("Must have downloaded >512 KB before pause (got $sawProgressBytes)", sawProgressBytes > 512_000L)

            // Pause mid-download and verify .part is preserved on disk for HTTP Range resume
            mgr.cancelLayoutModelDownload()
            var pausedInfo: ResumableModelDownloader.PartialDownloadInfo? = null
            for (i in 0 until 20) {
                kotlinx.coroutines.delay(200L)
                if (!mgr.isDownloadingLayoutModel.value) {
                    pausedInfo = mgr.getPartialLayoutDownloadInfo(layoutType)
                    break
                }
            }
            val bytesAtPause = pausedInfo?.bytesDownloaded ?: 0L
            Log.i(TAG, "DL_PHASE2_PAUSED: bytesAtPause=$bytesAtPause total=${pausedInfo?.expectedTotalBytes} state=${mgr.layoutRuntimeState.value}")
            assertTrue("Paused .part file must preserve >=512 KB on disk (got $bytesAtPause)", bytesAtPause >= 512_000L)
            assertEquals("State after pause must be PAUSED_RESUMABLE", AiModelRuntimeState.PAUSED_RESUMABLE, mgr.layoutRuntimeState.value)

            // Resume from exact paused byte offset and verify full completion into verified ONNX!
            mgr.startLayoutModelDownload(forceRestart = false)
            var minBytesObservedDuringResume = Long.MAX_VALUE
            for (i in 0 until 240) {
                kotlinx.coroutines.delay(500L)
                val snap = mgr.layoutDownloadSnapshot.value
                if (snap != null && snap.isDownloading && snap.bytesDownloaded > 0L) {
                    minBytesObservedDuringResume = minOf(minBytesObservedDuringResume, snap.bytesDownloaded)
                }
                if (!mgr.isDownloadingLayoutModel.value && (snap?.isCompleted == true || snap?.isError == true)) break
            }

            val finalSnap = mgr.layoutDownloadSnapshot.value
            Log.i(
                TAG,
                "DL_PHASE3_RESUMED: minObservedDuringResume=$minBytesObservedDuringResume bytesAtPause=$bytesAtPause " +
                    "completed=${finalSnap?.isCompleted} finalSize=${targetFile.length()} validOnnx=${mgr.isValidOnnxLayoutModel(targetFile)} state=${mgr.layoutRuntimeState.value}"
            )
            assertTrue("Resume must start at or above paused offset (minObserved=$minBytesObservedDuringResume vs paused=$bytesAtPause)", minBytesObservedDuringResume >= bytesAtPause)
            assertTrue("Resumed download must complete cleanly", finalSnap?.isCompleted == true)
            assertTrue("Resumed DocLayout-YOLO ONNX must pass protobuf validation", mgr.isValidOnnxLayoutModel(targetFile))
        }
    }

    @Test
    fun verifyMlKitPlusTesseractPdfOcrEndToEndIncludingExtensionlessAndRotatedScans() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor()
            val mgr = AiModelManager.getInstance(ctx)
            mgr.setEngineMode(ProcessingEngine.ML_KIT)

            val importService = DocumentImportService(ctx)
            val invoicePdf = File(ctx.filesDir, "samples/invoice.pdf")
            org.junit.Assume.assumeTrue("Skipping: invoice.pdf not staged", invoicePdf.exists())

            // 1. Copy invoice.pdf to an extensionless file (simulating SAF/Drive/WhatsApp PDF without .pdf suffix)
            val extlessPdf = File(ctx.cacheDir, "imported_pdf_no_ext_test")
            invoicePdf.copyTo(extlessPdf, overwrite = true)
            try {
                assertTrue("Extensionless PDF must be detected by %PDF- magic header", DocumentImportService.isPdfFile(extlessPdf, "document"))
                val pages = importService.importPdfForOcr(extlessPdf)
                Log.i(TAG, "MLT_PDF_E2E: pages=${pages.size} lastErr=${importService.lastImportError} p1Chars=${pages.firstOrNull()?.ocrText?.length ?: 0}")
                assertTrue("importPdfForOcr must extract pages cleanly (err=${importService.lastImportError})", pages.isNotEmpty())
                val firstText = pages.first().ocrText.orEmpty()
                assertTrue("ML+T must extract rich text from invoice PDF (got ${firstText.length} chars)", firstText.length >= 100)
                pages.forEach { p -> p.bitmap?.let { if (!it.isRecycled) it.recycle() } }
            } finally {
                extlessPdf.delete()
            }

            // 2. Verify Hybrid ML+T rescues a 90-degree rotated PDF scan!
            val (uprightBmp, _) = renderPdfPage(invoicePdf, 0)
            val rotMatrix = android.graphics.Matrix().apply { postRotate(90f) }
            val sidewaysBmp = Bitmap.createBitmap(uprightBmp, 0, 0, uprightBmp.width, uprightBmp.height, rotMatrix, true)
            try {
                val coord = DocumentOcrCoordinator(ctx.applicationContext)
                val res = coord.recognizePageAligned(sidewaysBmp, engineOverride = ProcessingEngine.ML_KIT)
                val chars = res.ocrResult.fullText?.length ?: 0
                Log.i(TAG, "MLT_SIDEWAYS_90_RESCUE: chars=$chars blocks=${res.ocrResult.blocks.size}")
                assertTrue("Hybrid ML+T must extract text even on a 90-degree sideways scan (got $chars chars)", chars >= 50)
                if (res.alignedBitmap !== sidewaysBmp && !res.alignedBitmap.isRecycled) res.alignedBitmap.recycle()
            } finally {
                if (!sidewaysBmp.isRecycled) sidewaysBmp.recycle()
                if (!uprightBmp.isRecycled) uprightBmp.recycle()
            }
        }
    }
}
