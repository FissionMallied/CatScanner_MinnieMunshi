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
import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelRuntimeState
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ProcessingEngine
import com.example.scanocr.conversion.HindiLexicon
import com.example.scanocr.conversion.IndicOrthographicCorrector
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.PdfNativeGraphicsExtractor
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.ocr.DevanagariTextQuality
import com.example.scanocr.ocr.DocumentOcrCoordinator
import com.example.scanocr.ocr.OcrEngineSource
import com.example.scanocr.ocr.PdfRenderSizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger
import java.util.Locale

/**
 * Comprehensive live-emulator matrix benchmark on real 24-page `Photo.pdf` covering:
 * 1. All 6 non-AI configurations (`ML_KIT` & `TESSERACT` x `HEURISTIC`, `DOCLAYOUT_YOLO`, `BODHAN_INDIC_OCR`)
 *    on 8 diverse representative pages (`P1, P2, P13, P16, P19, P20, P23, P24`) with real `.docx` generation & POI audit.
 * 2. Full 24-page end-to-end streaming `DocumentImportService.importPdfForOcr` + `.docx` output.
 * 3. Full `✦ AI` mode (`DocumentOcrCoordinator` Stage 2 VLM escalation + `.docx` output) + direct crop comparison
 *    for whichever `<2 GB` `.litertlm` AI Vision model is staged in `files/models/`.
 */
@RunWith(AndroidJUnit4::class)
class PhotoPdfFullMatrixBenchmarkTest {

    companion object {
        private const val TAG = "MATRIX_BENCH"

        // 8 diverse representative pages from 24-page Photo.pdf (0-based):
        // P1 (printed Hindi affidavit + stamp + English), P2 (dense printed Hindi),
        // P13 (handwritten Hindi), P16 & P19 (borderless 3-col Circle Rate schedules),
        // P20 (borderless table Marathi-flip test), P23 (handwritten English+Hindi Annexure IV),
        // P24 (Treasury Challan printed+handwritten form with color stamp).
        private val REPRESENTATIVE_PAGES = listOf(0, 1, 12, 15, 18, 19, 22, 23)

        // 4 archetype pages for full AI Mode VLM escalation (printed Hindi, handwritten Hindi,
        // handwritten English+Hindi Annexure IV, Treasury Challan mixed form).
        private val AI_PIPELINE_PAGES = listOf(0, 12, 22, 23)

        // Domain keywords known to appear across the 8 representative pages of Photo.pdf.
        private val DOMAIN_KEYWORDS = listOf(
            "माननीय", "उच्च न्यायालय", "इलाहाबाद", "शपथ", "याचिका",
            "प्रतिवादी", "उत्तर प्रदेश", "वर्ग मीटर", "रुपये", "तहसील",
            "Hon", "ANNEXURE", "Challan", "Treasury", "ग्राम"
        )
    }

    private data class MemTelemetry(
        val availMb: Long,
        val totalMb: Long,
        val nativeMb: Long,
        val jvmMb: Long,
        val lowMem: Boolean
    ) {
        fun fmt(): String = "avail=${availMb}/${totalMb}MB native=${nativeMb}MB jvm=${jvmMb}MB lowMem=$lowMem"
    }

    private data class DocxAuditResult(
        val validZipAndPoi: Boolean,
        val sizeBytes: Long,
        val pageWidthTwips: Long,
        val pageHeightTwips: Long,
        val paragraphCount: Int,
        val tableCount: Int,
        val totalTableRows: Int,
        val totalTableCells: Int,
        val embeddedPictures: Int,
        val totalChars: Int,
        val totalWords: Int,
        val devanagariChars: Int,
        val latinChars: Int,
        val digitChars: Int,
        val devanagariQuality: Float,
        val hindiLexiconHitRate: Float,
        val bengaliBleedChars: Int,
        val keywordHits: Int,
        val matchedKeywords: List<String>,
        val error: String? = null
    )

    private fun readMem(ctx: Context): MemTelemetry {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return MemTelemetry(
            availMb = mi.availMem / (1024L * 1024L),
            totalMb = mi.totalMem / (1024L * 1024L),
            nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L),
            jvmMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L),
            lowMem = mi.lowMemory
        )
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

    private fun auditDocx(docxFile: File): DocxAuditResult {
        if (!docxFile.exists() || docxFile.length() == 0L) {
            return DocxAuditResult(false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0f, 0f, 0, 0, emptyList(), "File missing or empty")
        }
        return try {
            XWPFDocument(FileInputStream(docxFile)).use { doc ->
                val pgSz = doc.document.body.sectPr?.pgSz
                val pgW = (pgSz?.w as? BigInteger)?.toLong() ?: 0L
                val pgH = (pgSz?.h as? BigInteger)?.toLong() ?: 0L

                val sb = StringBuilder()
                for (p in doc.paragraphs) {
                    val t = p.text.orEmpty().trim()
                    if (t.isNotEmpty()) sb.append(t).append('\n')
                }
                var totalRows = 0
                var totalCells = 0
                for (tbl in doc.tables) {
                    totalRows += tbl.rows.size
                    for (row in tbl.rows) {
                        totalCells += row.tableCells.size
                        val rowText = row.tableCells.joinToString(" | ") { it.text.orEmpty().trim() }.trim()
                        if (rowText.isNotEmpty()) sb.append(rowText).append('\n')
                    }
                }
                val fullText = sb.toString()
                val words = fullText.split(Regex("\\s+")).filter { it.isNotBlank() }
                val devaChars = fullText.count { it.code in 0x0900..0x097F }
                val latinChars = fullText.count { it in 'A'..'Z' || it in 'a'..'z' }
                val digitChars = fullText.count { it in '0'..'9' || it.code in 0x0966..0x096F }
                val devaQ = DevanagariTextQuality.score(fullText)
                val lexHit = HindiLexicon.lexiconHitRate(fullText)
                val bengBleed = IndicOrthographicCorrector.countBengaliScriptChars(fullText)
                val matched = DOMAIN_KEYWORDS.filter { kw -> fullText.contains(kw, ignoreCase = true) }

                DocxAuditResult(
                    validZipAndPoi = true,
                    sizeBytes = docxFile.length(),
                    pageWidthTwips = pgW,
                    pageHeightTwips = pgH,
                    paragraphCount = doc.paragraphs.size,
                    tableCount = doc.tables.size,
                    totalTableRows = totalRows,
                    totalTableCells = totalCells,
                    embeddedPictures = doc.allPictures.size,
                    totalChars = fullText.length,
                    totalWords = words.size,
                    devanagariChars = devaChars,
                    latinChars = latinChars,
                    digitChars = digitChars,
                    devanagariQuality = devaQ,
                    hindiLexiconHitRate = lexHit,
                    bengaliBleedChars = bengBleed,
                    keywordHits = matched.size,
                    matchedKeywords = matched
                )
            }
        } catch (t: Throwable) {
            DocxAuditResult(false, docxFile.length(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0f, 0f, 0, 0, emptyList(), "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun snippet(text: String, maxLen: Int = 180): String =
        text.replace(Regex("\\s+"), " ").trim().take(maxLen)

    @Test
    fun benchmarkSixNonAiConfigurationsOnPhotoPdf() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor() // Initialize OpenCV 4.12.0 image conditioning
            HindiLexicon.initialize(ctx)
            val pdfFile = File(ctx.filesDir, "samples/photo_downloads.pdf")
            Assume.assumeTrue("Skipping: stage Photo.pdf at ${pdfFile.absolutePath}", pdfFile.exists())

            val outDir = File(ctx.filesDir, "bench_outputs").apply { mkdirs() }
            val modelsDir = File(ctx.filesDir, "models").apply { mkdirs() }
            val onnxStashDir = File(ctx.filesDir, "models_onnx_stash").apply { mkdirs() }
            val mgr = AiModelManager.getInstance(ctx)
            mgr.unloadInference()
            val coordinator = DocumentOcrCoordinator(ctx.applicationContext)

            fun restoreStashedOnnx() {
                onnxStashDir.listFiles()?.forEach { f ->
                    val dst = File(modelsDir, f.name)
                    if (!f.renameTo(dst)) {
                        f.copyTo(dst, overwrite = true)
                        f.delete()
                    }
                }
            }

            fun stashAllOnnx() {
                modelsDir.listFiles()?.filter { it.extension.equals("onnx", ignoreCase = true) }?.forEach { f ->
                    val dst = File(onnxStashDir, f.name)
                    if (!f.renameTo(dst)) {
                        f.copyTo(dst, overwrite = true)
                        f.delete()
                    }
                }
            }

            // Ensure any leftover stashed ONNX is restored before starting
            restoreStashedOnnx()

            data class ConfigSpec(val id: String, val engine: ProcessingEngine, val layout: LayoutModelType?)
            val configs = listOf(
                ConfigSpec("mlt_heuristic", ProcessingEngine.ML_KIT, null),
                ConfigSpec("mlt_doclayout_yolo", ProcessingEngine.ML_KIT, LayoutModelType.DOCLAYOUT_YOLO),
                ConfigSpec("mlt_bodhan_indic", ProcessingEngine.ML_KIT, LayoutModelType.BODHAN_INDIC_OCR),
                ConfigSpec("tess_heuristic", ProcessingEngine.TESSERACT, null),
                ConfigSpec("tess_doclayout_yolo", ProcessingEngine.TESSERACT, LayoutModelType.DOCLAYOUT_YOLO),
                ConfigSpec("tess_bodhan_indic", ProcessingEngine.TESSERACT, LayoutModelType.BODHAN_INDIC_OCR)
            )

            try {
                for (cfg in configs) {
                    System.gc()
                    mgr.setEngineMode(cfg.engine)
                    val tLayout0 = System.currentTimeMillis()
                    if (cfg.layout == null) {
                        stashAllOnnx()
                        mgr.selectLayoutModelType(LayoutModelType.DOCLAYOUT_YOLO)
                        mgr.checkAndLoadLayoutModel()
                    } else {
                        restoreStashedOnnx()
                        val expectedOnnx = File(modelsDir, cfg.layout.defaultFilename)
                        assertTrue("Missing ONNX file ${expectedOnnx.absolutePath}", expectedOnnx.exists())
                        mgr.selectLayoutModelType(cfg.layout)
                        mgr.checkAndLoadLayoutModel()
                    }
                    val activeLayoutEngine = mgr.getIndicDocLayoutEngine()
                    val layoutInitMs = System.currentTimeMillis() - tLayout0

                    if (cfg.layout == null) {
                        assertFalse("Heuristic mode must NOT have ONNX model ready", activeLayoutEngine.isModelReady)
                    } else {
                        assertTrue("${cfg.layout.displayName} must be ready", activeLayoutEngine.isModelReady)
                    }

                    val startMem = readMem(ctx)
                    var peakNativeMb = startMem.nativeMb
                    var minAvailMb = startMem.availMb
                    var pageErrors = 0
                    var totalOcrMs = 0L
                    var totalTablesDetected = 0
                    var totalFigsDetected = 0
                    var totalTessAttempts = 0
                    var totalTessUpgrades = 0
                    var p24GiantFigs = -1

                    Log.i(
                        TAG,
                        "=== CONFIG_START: ${cfg.id} | engine=${cfg.engine.name} | layoutKind='${activeLayoutEngine.activeModelKind}' " +
                            "| layoutReady=${activeLayoutEngine.isModelReady} | layoutInitMs=$layoutInitMs | MEM: ${startMem.fmt()} ==="
                    )

                    val graphicsSession = PdfNativeGraphicsExtractor.openSession(pdfFile)
                    val pages = mutableListOf<ScannedPageData>()
                    try {
                        for (idx in REPRESENTATIVE_PAGES) {
                            val pageNum = idx + 1
                            val t0 = System.currentTimeMillis()
                            try {
                                val meta = graphicsSession?.extractPageMetadata(pageNum)
                                val (rawBmp, dimsPt) = renderPdfPage(pdfFile, idx)
                                val pwPt = meta?.pageWidthPt ?: dimsPt.first
                                val phPt = meta?.pageHeightPt ?: dimsPt.second

                                val res = coordinator.recognizePageAligned(
                                    rawBitmap = rawBmp,
                                    pageWidthPt = pwPt,
                                    pdfPageMeta = meta,
                                    pageNumber = pageNum,
                                    previousPageContext = "",
                                    engineOverride = cfg.engine
                                )
                                val elapsedMs = System.currentTimeMillis() - t0
                                totalOcrMs += elapsedMs

                                val m = readMem(ctx)
                                if (m.nativeMb > peakNativeMb) peakNativeMb = m.nativeMb
                                if (m.availMb < minAvailMb) minAvailMb = m.availMb

                                val ocr = res.ocrResult
                                val layout = res.layoutModel
                                val fullText = ocr.fullText.orEmpty()
                                val lineCount = ocr.blocks.sumOf { it.lines.size }
                                val meanConf = ocr.blocks.flatMap { it.lines }.map { it.confidence }.average().let { if (it.isNaN()) 0.0 else it }
                                val devaQ = DevanagariTextQuality.score(fullText)
                                val lexHit = HindiLexicon.lexiconHitRate(fullText)
                                val bengBleed = IndicOrthographicCorrector.countBengaliScriptChars(fullText)
                                val tblCount = layout.tableBoxes.size
                                val figCount = layout.figureBoxes.size
                                totalTablesDetected += tblCount
                                totalFigsDetected += figCount
                                val tr = ocr.trace
                                totalTessAttempts += tr?.tesseractCropsAttempted ?: 0
                                totalTessUpgrades += tr?.tesseractLinesUpgraded ?: 0

                                if (pageNum == 24) {
                                    p24GiantFigs = layout.figureBoxes.count { box ->
                                        val frac = (box.width.toLong() * box.height.toLong()).toDouble() /
                                            (layout.pageWidthPx.toLong() * layout.pageHeightPx.toLong()).coerceAtLeast(1L).toDouble()
                                        frac >= 0.30
                                    }
                                }

                                Log.i(
                                    TAG,
                                    "[${cfg.id}] P$pageNum: ${elapsedMs}ms | lang=${res.detectedLanguage.displayName} | chars=${fullText.length} " +
                                        "| lines=$lineCount | meanConf=${String.format(Locale.US, "%.2f", meanConf)} " +
                                        "| devaQ=${String.format(Locale.US, "%.3f", devaQ)} | lexHit=${String.format(Locale.US, "%.3f", lexHit)} " +
                                        "| bengBleed=$bengBleed | tables=$tblCount | figs=$figCount " +
                                        "| tess=${tr?.tesseractLinesUpgraded ?: 0}/${tr?.tesseractCropsAttempted ?: 0} " +
                                        "| deskew=${String.format(Locale.US, "%.1f", res.appliedDeskewDegrees)}"
                                )
                                if (pageNum in setOf(1, 13, 16, 23, 24)) {
                                    Log.i(TAG, "[${cfg.id}] P${pageNum}_SNIP: '${snippet(fullText, 200)}'")
                                }

                                pages.add(
                                    ScannedPageData(
                                        bitmap = res.alignedBitmap,
                                        imagePath = null,
                                        pageNumber = pageNum,
                                        ocrText = fullText,
                                        ocrBlocks = ocr.blocks,
                                        detectedLanguage = res.detectedLanguage.displayName,
                                        precomputedLayout = layout,
                                        pageWidthPt = pwPt,
                                        pageHeightPt = phPt
                                    )
                                )
                                if (rawBmp !== res.alignedBitmap && !rawBmp.isRecycled) rawBmp.recycle()
                            } catch (t: Throwable) {
                                pageErrors++
                                Log.e(TAG, "[${cfg.id}] P$pageNum ERROR: ${t.javaClass.simpleName}: ${t.message}", t)
                            }
                        }
                    } finally {
                        graphicsSession?.close()
                    }

                    val p20Before = pages.firstOrNull { it.pageNumber == 20 }?.detectedLanguage
                    val smoothed = DocumentImportService.smoothDocumentLanguages(pages)
                    val p20After = smoothed.firstOrNull { it.pageNumber == 20 }?.detectedLanguage

                    val outDocx = File(outDir, "matrix_${cfg.id}.docx")
                    if (outDocx.exists()) outDocx.delete()
                    val tDocx0 = System.currentTimeMillis()
                    val docxOk = try {
                        PdfLayoutReconstructor(ctx.applicationContext).reconstructToDocx(smoothed, outDocx)
                    } catch (t: Throwable) {
                        pageErrors++
                        Log.e(TAG, "[${cfg.id}] DOCX ERROR: ${t.javaClass.simpleName}: ${t.message}", t)
                        false
                    }
                    val docxMs = System.currentTimeMillis() - tDocx0
                    val audit = auditDocx(outDocx)

                    val endMem = readMem(ctx)
                    if (endMem.nativeMb > peakNativeMb) peakNativeMb = endMem.nativeMb
                    if (endMem.availMb < minAvailMb) minAvailMb = endMem.availMb

                    Log.i(
                        TAG,
                        "=== CONFIG_SUMMARY: ${cfg.id} | pagesOk=${pages.size}/8 | errors=$pageErrors | layoutInitMs=$layoutInitMs " +
                            "| totalOcrMs=$totalOcrMs | avgPageMs=${if (pages.isNotEmpty()) totalOcrMs / pages.size else 0} | docxMs=$docxMs " +
                            "| totalMs=${totalOcrMs + docxMs} | peakNativeMB=$peakNativeMb | minAvailMB=$minAvailMb " +
                            "| layoutTables=$totalTablesDetected | layoutFigs=$totalFigsDetected | p24GiantFigs=$p24GiantFigs " +
                            "| p20Lang=${p20Before}->${p20After} | tessUpgrades=${totalTessUpgrades}/${totalTessAttempts} " +
                            "| docxOk=$docxOk | poiValid=${audit.validZipAndPoi} | docxKB=${audit.sizeBytes / 1024} " +
                            "| pgW=${audit.pageWidthTwips} | pgH=${audit.pageHeightTwips} " +
                            "| paras=${audit.paragraphCount} | docxTables=${audit.tableCount} | tblRows=${audit.totalTableRows} | tblCells=${audit.totalTableCells} " +
                            "| pics=${audit.embeddedPictures} | docxChars=${audit.totalChars} | words=${audit.totalWords} " +
                            "| devaChars=${audit.devanagariChars} | latinChars=${audit.latinChars} | digits=${audit.digitChars} " +
                            "| devaQ=${String.format(Locale.US, "%.4f", audit.devanagariQuality)} | lexHit=${String.format(Locale.US, "%.4f", audit.hindiLexiconHitRate)} " +
                            "| bengBleed=${audit.bengaliBleedChars} | kwHits=${audit.keywordHits}/${DOMAIN_KEYWORDS.size} | kwMatched=${audit.matchedKeywords} " +
                            "| auditErr=${audit.error} ==="
                    )

                    assertTrue("${cfg.id} DOCX must be created and valid OOXML (${audit.error})", docxOk && audit.validZipAndPoi)
                    assertEquals("${cfg.id} must normalize narrow 288x432pt Photo.pdf to A4 width", 11906L, audit.pageWidthTwips)

                    smoothed.forEach { p -> p.bitmap?.let { if (!it.isRecycled) it.recycle() } }
                }
            } finally {
                restoreStashedOnnx()
                mgr.selectLayoutModelType(LayoutModelType.BODHAN_INDIC_OCR)
                mgr.checkAndLoadLayoutModel()
            }
        }
    }

    @Test
    fun benchmarkFull24PagePhotoPdfStreamingEndToEnd() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor()
            HindiLexicon.initialize(ctx)
            val pdfFile = File(ctx.filesDir, "samples/photo_downloads.pdf")
            Assume.assumeTrue("Skipping: stage Photo.pdf at ${pdfFile.absolutePath}", pdfFile.exists())

            val outDir = File(ctx.filesDir, "bench_outputs").apply { mkdirs() }
            val mgr = AiModelManager.getInstance(ctx)
            mgr.unloadInference()
            mgr.setEngineMode(ProcessingEngine.ML_KIT)
            mgr.selectLayoutModelType(LayoutModelType.BODHAN_INDIC_OCR)
            mgr.checkAndLoadLayoutModel()

            val startMem = readMem(ctx)
            var peakNativeMb = startMem.nativeMb
            var minAvailMb = startMem.availMb

            Log.i(TAG, "=== FULL24_START: Photo.pdf (24 pages) | engine=ML_KIT | layout=BODHAN_INDIC_OCR | MEM: ${startMem.fmt()} ===")
            val importService = DocumentImportService(ctx)
            val tImport0 = System.currentTimeMillis()
            val pages = importService.importPdfForOcr(pdfFile) { cur, tot ->
                val m = readMem(ctx)
                if (m.nativeMb > peakNativeMb) peakNativeMb = m.nativeMb
                if (m.availMb < minAvailMb) minAvailMb = m.availMb
                if (cur == 1 || cur == 12 || cur == 24) {
                    Log.i(TAG, "FULL24_PROGRESS: $cur/$tot | elapsedMs=${System.currentTimeMillis() - tImport0} | MEM: ${m.fmt()}")
                }
            }
            val importMs = System.currentTimeMillis() - tImport0

            val diskBackedCount = pages.count { it.bitmap == null && !it.imagePath.isNullOrBlank() }
            val nonEmptyPages = pages.count { !it.ocrText.isNullOrBlank() }
            val langDist = pages.groupingBy { it.detectedLanguage ?: "Unknown" }.eachCount()
            val p20Lang = pages.firstOrNull { it.pageNumber == 20 }?.detectedLanguage

            val outDocx = File(outDir, "full24_photo_mlt_bodhan.docx")
            if (outDocx.exists()) outDocx.delete()
            val tDocx0 = System.currentTimeMillis()
            val docxOk = PdfLayoutReconstructor(ctx.applicationContext).reconstructToDocx(pages, outDocx)
            val docxMs = System.currentTimeMillis() - tDocx0
            val audit = auditDocx(outDocx)

            val endMem = readMem(ctx)
            if (endMem.nativeMb > peakNativeMb) peakNativeMb = endMem.nativeMb
            if (endMem.availMb < minAvailMb) minAvailMb = endMem.availMb

            Log.i(
                TAG,
                "=== FULL24_SUMMARY: pages=${pages.size}/24 | nonEmptyPages=$nonEmptyPages | diskBacked=$diskBackedCount " +
                    "| lastImportErr=${importService.lastImportError} | importMs=$importMs | avgPageMs=${if (pages.isNotEmpty()) importMs / pages.size else 0} " +
                    "| docxMs=$docxMs | totalMs=${importMs + docxMs} | peakNativeMB=$peakNativeMb | minAvailMB=$minAvailMb " +
                    "| p20Lang=$p20Lang | langDist=$langDist | docxOk=$docxOk | poiValid=${audit.validZipAndPoi} " +
                    "| docxKB=${audit.sizeBytes / 1024} | pgW=${audit.pageWidthTwips} | paras=${audit.paragraphCount} " +
                    "| docxTables=${audit.tableCount} | tblRows=${audit.totalTableRows} | tblCells=${audit.totalTableCells} " +
                    "| pics=${audit.embeddedPictures} | docxChars=${audit.totalChars} | words=${audit.totalWords} " +
                    "| devaChars=${audit.devanagariChars} | latinChars=${audit.latinChars} | digits=${audit.digitChars} " +
                    "| devaQ=${String.format(Locale.US, "%.4f", audit.devanagariQuality)} | lexHit=${String.format(Locale.US, "%.4f", audit.hindiLexiconHitRate)} " +
                    "| bengBleed=${audit.bengaliBleedChars} | kwHits=${audit.keywordHits}/${DOMAIN_KEYWORDS.size} | auditErr=${audit.error} ==="
            )

            assertEquals("Full 24-page import must return all 24 pages", 24, pages.size)
            assertTrue("Full 24-page import must activate disk-backed streaming (>12 pages)", diskBackedCount == 24)
            assertTrue("Full 24-page DOCX must succeed and pass POI audit", docxOk && audit.validZipAndPoi)
            assertEquals("Full 24-page DOCX must normalize to A4 width", 11906L, audit.pageWidthTwips)
        }
    }

    @Test
    fun benchmarkStagedAiVlmFullPipelineOnPhotoPdf() {
        runBlocking {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            ImageProcessor()
            HindiLexicon.initialize(ctx)
            val pdfFile = File(ctx.filesDir, "samples/photo_downloads.pdf")
            Assume.assumeTrue("Skipping: stage Photo.pdf at ${pdfFile.absolutePath}", pdfFile.exists())

            val modelsDir = File(ctx.filesDir, "models").apply { mkdirs() }
            val outDir = File(ctx.filesDir, "bench_outputs").apply { mkdirs() }
            val installed = AiModelType.entries.mapNotNull { type ->
                val f = File(modelsDir, type.defaultFilename)
                if (f.exists() && f.length() > 10_000_000L) type to f else null
            }
            Assume.assumeTrue("Skipping: stage 1 .litertlm model in ${modelsDir.absolutePath}", installed.isNotEmpty())

            val mgr = AiModelManager.getInstance(ctx)
            mgr.selectLayoutModelType(LayoutModelType.BODHAN_INDIC_OCR)
            mgr.checkAndLoadLayoutModel()
            val coordinator = DocumentOcrCoordinator(ctx.applicationContext)

            // Prepare standardized crops from P23 (handwritten) & P1 (printed Hindi) for controlled head-to-head comparison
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
                for ((modelType, modelFile) in installed) {
                    System.gc()
                    val beforeLoadMem = readMem(ctx)
                    val sizeMb = modelFile.length() / (1024L * 1024L)
                    Log.i(TAG, "=== AI_CONFIG_START: ${modelType.id} (${modelType.displayName}, ${sizeMb}MB) | BEFORE: ${beforeLoadMem.fmt()} ===")

                    // Load through real AiModelManager lifecycle (verifying UI state transitions LOADING -> ACTIVE/ERROR)
                    val tLoad0 = System.currentTimeMillis()
                    mgr.unloadInference()
                    delay(400L)
                    mgr.selectModelType(modelType)
                    delay(200L)
                    mgr.loadSelectedModel(activateAiMode = true)
                    var sawLoading = false
                    for (step in 0 until 720) { // up to 180s load wait
                        val st = mgr.runtimeState.value
                        if (st == AiModelRuntimeState.LOADING) sawLoading = true
                        if (st == AiModelRuntimeState.ACTIVE && mgr.loadedModelType.value == modelType) break
                        if (st == AiModelRuntimeState.ERROR) break
                        if (step > 12 && st != AiModelRuntimeState.LOADING && st != AiModelRuntimeState.INSTALLED_NOT_LOADED) break
                        delay(250L)
                    }
                    val loadMs = System.currentTimeMillis() - tLoad0
                    val afterLoadMem = readMem(ctx)
                    val svc = mgr.inferenceService
                    val isVisionReady = mgr.isVisionModelReady && svc != null && svc.modelType == modelType

                    Log.i(
                        TAG,
                        "AI_MODEL_LOAD: ${modelType.id} | loadMs=$loadMs | sawLoading=$sawLoading | state=${mgr.runtimeState.value} " +
                            "| isVisionReady=$isVisionReady | backend='${mgr.activeBackendState.value}' | AFTER_LOAD: ${afterLoadMem.fmt()}"
                    )

                    var peakNativeMb = maxOf(beforeLoadMem.nativeMb, afterLoadMem.nativeMb)
                    var minAvailMb = minOf(beforeLoadMem.availMb, afterLoadMem.availMb)

                    // Part A: Controlled Head-to-Head Direct Crop OCR on P23 (Handwritten) & P1 (Printed Hindi)
                    if (isVisionReady && svc != null) {
                        val tHw0 = System.currentTimeMillis()
                        val hwOut = svc.transcribeImageCrop(handwrittenCrop, null, DetectedLanguage.HINDI, expectedLineCount = 4)
                        val hwMs = System.currentTimeMillis() - tHw0
                        val hwMem = readMem(ctx)
                        peakNativeMb = maxOf(peakNativeMb, hwMem.nativeMb)
                        minAvailMb = minOf(minAvailMb, hwMem.availMb)
                        Log.i(TAG, "AI_CROP_HW [${modelType.id}]: ${hwMs}ms | chars=${hwOut?.length ?: 0} | devaQ=${String.format(Locale.US, "%.3f", DevanagariTextQuality.score(hwOut.orEmpty()))} | text='${snippet(hwOut.orEmpty(), 260)}'")

                        val tPr0 = System.currentTimeMillis()
                        val prOut = svc.transcribeImageCrop(printedHindiCrop, null, DetectedLanguage.HINDI, expectedLineCount = 3)
                        val prMs = System.currentTimeMillis() - tPr0
                        val prMem = readMem(ctx)
                        peakNativeMb = maxOf(peakNativeMb, prMem.nativeMb)
                        minAvailMb = minOf(minAvailMb, prMem.availMb)
                        Log.i(TAG, "AI_CROP_HI [${modelType.id}]: ${prMs}ms | chars=${prOut?.length ?: 0} | devaQ=${String.format(Locale.US, "%.3f", DevanagariTextQuality.score(prOut.orEmpty()))} | text='${snippet(prOut.orEmpty(), 260)}'")
                    }

                    // Part B: Full End-to-End ✦ AI Mode DocumentOcrCoordinator + DOCX Output on P1, P13, P23, P24
                    val graphicsSession = PdfNativeGraphicsExtractor.openSession(pdfFile)
                    val pages = mutableListOf<ScannedPageData>()
                    var totalPipelineMs = 0L
                    var totalVlmAttempted = 0
                    var totalVlmAccepted = 0
                    var totalVlmLinesInOutput = 0
                    var pageErrors = 0
                    try {
                        var slidingCtx = ""
                        for (idx in AI_PIPELINE_PAGES) {
                            val pageNum = idx + 1
                            val t0 = System.currentTimeMillis()
                            try {
                                val meta = graphicsSession?.extractPageMetadata(pageNum)
                                val (rawBmp, dimsPt) = renderPdfPage(pdfFile, idx)
                                val pwPt = meta?.pageWidthPt ?: dimsPt.first
                                val phPt = meta?.pageHeightPt ?: dimsPt.second

                                val res = coordinator.recognizePageAligned(
                                    rawBitmap = rawBmp,
                                    pageWidthPt = pwPt,
                                    pdfPageMeta = meta,
                                    pageNumber = pageNum,
                                    previousPageContext = slidingCtx,
                                    engineOverride = ProcessingEngine.AI
                                )
                                val elapsedMs = System.currentTimeMillis() - t0
                                totalPipelineMs += elapsedMs
                                slidingCtx = res.trailingContext

                                val m = readMem(ctx)
                                peakNativeMb = maxOf(peakNativeMb, m.nativeMb)
                                minAvailMb = minOf(minAvailMb, m.availMb)

                                val ocr = res.ocrResult
                                val tr = ocr.trace
                                val vlmLines = ocr.blocks.flatMap { it.lines }.count { it.engineSource == OcrEngineSource.VLM_VISION }
                                totalVlmAttempted += tr?.vlmRegionsAttempted ?: 0
                                totalVlmAccepted += tr?.vlmRegionsAccepted ?: 0
                                totalVlmLinesInOutput += vlmLines
                                val fullText = ocr.fullText.orEmpty()

                                Log.i(
                                    TAG,
                                    "[ai_${modelType.id}] P$pageNum: ${elapsedMs}ms | chars=${fullText.length} " +
                                        "| vlmStrips=${tr?.vlmRegionsAccepted ?: 0}/${tr?.vlmRegionsAttempted ?: 0} | vlmLines=$vlmLines " +
                                        "| devaQ=${String.format(Locale.US, "%.3f", DevanagariTextQuality.score(fullText))} " +
                                        "| lexHit=${String.format(Locale.US, "%.3f", HindiLexicon.lexiconHitRate(fullText))} " +
                                        "| bengBleed=${IndicOrthographicCorrector.countBengaliScriptChars(fullText)} " +
                                        "| tables=${res.layoutModel.tableBoxes.size} | figs=${res.layoutModel.figureBoxes.size} | MEM: ${m.fmt()}"
                                )
                                Log.i(TAG, "[ai_${modelType.id}] P${pageNum}_SNIP: '${snippet(fullText, 220)}'")

                                pages.add(
                                    ScannedPageData(
                                        bitmap = res.alignedBitmap,
                                        imagePath = null,
                                        pageNumber = pageNum,
                                        ocrText = fullText,
                                        ocrBlocks = ocr.blocks,
                                        detectedLanguage = res.detectedLanguage.displayName,
                                        precomputedLayout = res.layoutModel,
                                        pageWidthPt = pwPt,
                                        pageHeightPt = phPt
                                    )
                                )
                                if (rawBmp !== res.alignedBitmap && !rawBmp.isRecycled) rawBmp.recycle()
                            } catch (t: Throwable) {
                                pageErrors++
                                Log.e(TAG, "[ai_${modelType.id}] P$pageNum ERROR: ${t.javaClass.simpleName}: ${t.message}", t)
                            }
                        }
                    } finally {
                        graphicsSession?.close()
                    }

                    val smoothed = DocumentImportService.smoothDocumentLanguages(pages)
                    val outDocx = File(outDir, "ai_${modelType.id}_bodhan.docx")
                    if (outDocx.exists()) outDocx.delete()
                    val tDocx0 = System.currentTimeMillis()
                    val docxOk = PdfLayoutReconstructor(ctx.applicationContext).reconstructToDocx(smoothed, outDocx)
                    val docxMs = System.currentTimeMillis() - tDocx0
                    val audit = auditDocx(outDocx)

                    smoothed.forEach { p -> p.bitmap?.let { if (!it.isRecycled) it.recycle() } }
                    mgr.unloadInference()
                    delay(1000L)
                    System.gc()
                    val afterCloseMem = readMem(ctx)

                    Log.i(
                        TAG,
                        "=== AI_CONFIG_SUMMARY: ai_${modelType.id} (${modelType.displayName}) | visionReady=$isVisionReady " +
                            "| loadMs=$loadMs | pipelineMs=$totalPipelineMs | avgPageMs=${if (pages.isNotEmpty()) totalPipelineMs / pages.size else 0} " +
                            "| docxMs=$docxMs | errors=$pageErrors | vlmAccepted=${totalVlmAccepted}/${totalVlmAttempted} | vlmLines=$totalVlmLinesInOutput " +
                            "| peakNativeMB=$peakNativeMb | minAvailMB=$minAvailMb | postCloseNativeMB=${afterCloseMem.nativeMb} | postCloseAvailMB=${afterCloseMem.availMb} " +
                            "| docxOk=$docxOk | poiValid=${audit.validZipAndPoi} | docxKB=${audit.sizeBytes / 1024} | pgW=${audit.pageWidthTwips} " +
                            "| paras=${audit.paragraphCount} | docxTables=${audit.tableCount} | tblCells=${audit.totalTableCells} | pics=${audit.embeddedPictures} " +
                            "| docxChars=${audit.totalChars} | words=${audit.totalWords} | devaChars=${audit.devanagariChars} | latinChars=${audit.latinChars} " +
                            "| devaQ=${String.format(Locale.US, "%.4f", audit.devanagariQuality)} | lexHit=${String.format(Locale.US, "%.4f", audit.hindiLexiconHitRate)} " +
                            "| bengBleed=${audit.bengaliBleedChars} | kwHits=${audit.keywordHits}/${DOMAIN_KEYWORDS.size} | auditErr=${audit.error} ==="
                    )

                    assertTrue("ai_${modelType.id} DOCX must succeed and pass POI audit", docxOk && audit.validZipAndPoi)
                    assertEquals("ai_${modelType.id} DOCX must normalize to A4 width", 11906L, audit.pageWidthTwips)
                }
            } finally {
                if (!handwrittenCrop.isRecycled) handwrittenCrop.recycle()
                if (!printedHindiCrop.isRecycled) printedHindiCrop.recycle()
                if (!p23Bmp.isRecycled) p23Bmp.recycle()
                if (!p1Bmp.isRecycled) p1Bmp.recycle()
                mgr.unloadInference()
            }
        }
    }
}
