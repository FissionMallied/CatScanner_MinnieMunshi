package com.example.scanocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.scanocr.ai.ProcessingEngine
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.PdfNativeGraphicsExtractor
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.ocr.DocumentOcrCoordinator
import com.example.scanocr.ocr.PdfRenderSizer
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * End-to-end on-device instrumentation benchmark & regression suite running the REAL
 * OpenCV + Google ML Kit + DocLayout-YOLO/Layout + Apache POI pipeline on real user samples.
 */
@RunWith(AndroidJUnit4::class)
class SampleDocumentAccuracyAndFormatTest {

    companion object {
        private const val TAG = "SampleOcrTest"
    }

    private fun renderAndProcessPdfPages(
        pdfFile: File,
        pageIndicesZeroBased: List<Int>,
        engine: ProcessingEngine = ProcessingEngine.ML_KIT,
        outPrefix: String = "diag"
    ): Pair<List<ScannedPageData>, File> = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ImageProcessor() // Ensure OpenCVLoader.initLocal() is loaded for preserved image conditioning
        val coordinator = DocumentOcrCoordinator(context.applicationContext)
        val graphicsSession = PdfNativeGraphicsExtractor.openSession(pdfFile)
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = PdfRenderer(pfd)
        val pages = mutableListOf<ScannedPageData>()
        var rollingCtx = ""
        try {
            for (idx in pageIndicesZeroBased) {
                if (idx !in 0 until renderer.pageCount) continue
                val meta = graphicsSession?.extractPageMetadata(idx + 1)
                val page = renderer.openPage(idx)
                val pwPt = meta?.pageWidthPt ?: page.width.toFloat().coerceAtLeast(280f)
                val phPt = meta?.pageHeightPt ?: page.height.toFloat().coerceAtLeast(280f)
                val rawBmp = try {
                    val (w, h) = PdfRenderSizer.computeOcrRenderSize(page.width, page.height)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                } finally {
                    page.close()
                }
                val coordRes = coordinator.recognizePageAligned(
                    rawBitmap = rawBmp,
                    pageWidthPt = pwPt,
                    pdfPageMeta = meta,
                    pageNumber = idx + 1,
                    previousPageContext = rollingCtx,
                    engineOverride = engine
                )
                if (coordRes.alignedBitmap !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()
                if (coordRes.trailingContext.isNotBlank()) rollingCtx = coordRes.trailingContext

                pages.add(
                    ScannedPageData(
                        bitmap = coordRes.alignedBitmap,
                        imagePath = null,
                        pageNumber = idx + 1,
                        ocrText = coordRes.ocrResult.fullText,
                        ocrBlocks = coordRes.ocrResult.blocks,
                        detectedLanguage = coordRes.detectedLanguage.displayName,
                        pageWidthPt = pwPt,
                        pageHeightPt = phPt,
                        embeddedFigureRects = coordRes.nativeFigureRects.ifEmpty { null },
                        precomputedLayout = coordRes.layoutModel
                    )
                )
            }
        } finally {
            try { renderer.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
            try { graphicsSession?.close() } catch (_: Throwable) {}
        }

        val outDocx = File(context.cacheDir, "${outPrefix}_${pdfFile.nameWithoutExtension}.docx")
        if (outDocx.exists()) outDocx.delete()
        val ok = PdfLayoutReconstructor(context.applicationContext).reconstructToDocx(pages, outDocx)
        assertTrue("DOCX reconstruction must succeed for ${pdfFile.name}", ok)
        Pair(pages, outDocx)
    }

    private fun extractAllDocxText(docxFile: File): String {
        val sb = StringBuilder()
        FileInputStream(docxFile).use { fis ->
            XWPFDocument(fis).use { doc ->
                for (elem in doc.bodyElements) {
                    when (elem) {
                        is org.apache.poi.xwpf.usermodel.XWPFParagraph -> {
                            val t = elem.text.trim()
                            if (t.isNotEmpty()) sb.append(t).append('\n')
                        }
                        is org.apache.poi.xwpf.usermodel.XWPFTable -> {
                            for (r in elem.rows) {
                                val rowStr = r.tableCells.joinToString(" | ") { cell ->
                                    cell.paragraphs.joinToString(" / ") { it.text.trim() }.trim()
                                }
                                if (rowStr.isNotBlank()) sb.append("[TBL] ").append(rowStr).append('\n')
                            }
                        }
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun computeNormalizedCer(reference: String, hypothesis: String): Double {
        val a = reference.lowercase().replace(Regex("\\s+"), " ").trim()
        val b = hypothesis.lowercase().replace(Regex("\\s+"), " ").trim()
        if (a.isEmpty()) return 0.0
        val prev = IntArray(b.length + 1) { it }
        val cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return prev[b.length].toDouble() / a.length.toDouble()
    }

    private fun resolveSample(name: String): File? {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val candidates = listOf(
            File(context.filesDir, "samples/$name"),
            File(context.getExternalFilesDir(null), "samples/$name")
        )
        return candidates.firstOrNull { it.exists() && it.length() > 0L }
    }

    @Test
    fun benchmarkAmazonInvoiceSampleAccuracyAndLayout() {
        val sample = resolveSample("invoice.pdf")
        if (sample == null) {
            Log.w(TAG, "Skipping benchmarkAmazonInvoiceSampleAccuracyAndLayout: invoice.pdf not present")
            return
        }

        val (pages, outDocx) = renderAndProcessPdfPages(sample, listOf(0))
        val ocrFullText = pages.firstOrNull()?.ocrText.orEmpty()
        val docxFullText = extractAllDocxText(outDocx)

        FileInputStream(outDocx).use { fis ->
            XWPFDocument(fis).use { doc ->
                val pics = doc.allPictures.size
                val tblCount = doc.tables.size
                val paraCount = doc.paragraphs.size
                val p0Layout = pages.firstOrNull()?.precomputedLayout
                Log.i(TAG, "INVOICE_SUMMARY: paras=$paraCount tables=$tblCount pictures=$pics img=${p0Layout?.pageWidthPx}x${p0Layout?.pageHeightPx} boxes=${p0Layout?.layoutBoxes?.size} grids=${p0Layout?.ruledGrids?.size}")
                p0Layout?.ruledGrids?.forEachIndexed { gi, g ->
                    Log.i(TAG, "INVOICE_GRID[$gi]: rect=(${g.left},${g.top},${g.right},${g.bottom}) ys=${g.horizontalYs} xs=${g.verticalXs} merges=${g.cellMerges.size}")
                }
                p0Layout?.layoutBoxes?.forEachIndexed { bi, lb ->
                    Log.i(TAG, "INVOICE_BOX[$bi]: ${lb.category} (${lb.left},${lb.top},${lb.right},${lb.bottom})")
                }
                Log.i(TAG, "INVOICE_OCR:\n$ocrFullText")
                Log.i(TAG, "INVOICE_DOCX:\n$docxFullText")

                // Assert ZERO critical field omissions in generated DOCX
                val requiredFields = listOf(
                    "Tax Invoice",
                    "KANISH RAJNISH GUPTA",
                    "Sold By",
                    "Billing Address",
                    "Shipping Address",
                    "Divyanshu Mishra",
                    "ALLAHABAD",
                    "211002",
                    "400043",
                    "AABPG2211L",
                    "27AABPG2211L1Z4",
                    "11515008000128",
                    "404-8063103-4588318",
                    "24.11.2026",
                    "TCNM-3639",
                    "MH-TCNM-168584021-2627",
                    "Golden Curry",
                    "21039090",
                    "Authorized Signatory",
                    "One Thousand Five Hundred Ninety-nine only"
                )
                val missing = requiredFields.filter { key -> !docxFullText.contains(key, ignoreCase = true) }
                Log.i(TAG, "INVOICE_MISSING_FIELDS=$missing")
                assertTrue("DOCX missing critical invoice fields: $missing\nDOCX:\n$docxFullText", missing.isEmpty())

                // Assert previously observed duplicated tokens do NOT appear
                val badDuplicates = listOf("Sold By By", "Redy Ready", "Cook Cook", "Japan Japan", "Flakes Flakes")
                for (dup in badDuplicates) {
                    assertFalse("Duplicate artifact '$dup' still present in DOCX", docxFullText.contains(dup, ignoreCase = true))
                }

                // Compute honest field-level & header-block Character Error Rate against visual invoice ground truth
                val gtUpperFields = listOf(
                    "Tax Invoice/Bill of Supply/Cash Memo (Duplicate for Transporter)",
                    "Sold By KANISH RAJNISH GUPTA",
                    "NR. HOUSE, PLOT NO. 90,91,BASEMENT",
                    "DEONAR ANCIALLARY INDUSTRIAL ESTATE, GOVANDI",
                    "Mumbai, Maharashtra, 400043",
                    "PAN No: AABPG2211L",
                    "GST Registration No: 27AABPG2211L1Z4",
                    "FSSAI License No. 11515008000128",
                    "Order Number: 404-8063103-4588318",
                    "Order Date: 24.11.2026",
                    "Billing Address: Divyanshu Mishra 9/29 Motilal Nehru Road ALLAHABAD, UTTAR PRADESH, 211002",
                    "Shipping Address: Divyanshu Mishra Divyanshu Mishra 9/29 Motilal Nehru Road ALLAHABAD, UTTAR PRADESH, 211002",
                    "Invoice Number: TCNM-3639",
                    "Invoice Details: MH-TCNM-168584021-2627",
                    "Invoice Date: 25.11.2026",
                    "One Thousand Five Hundred Ninety-nine only",
                    "For KANISH RAJNISH GUPTA: Authorized Signatory"
                )
                val exactHitFields = gtUpperFields.count { field ->
                    val normalizedDoc = docxFullText.replace("[TBL]", "").replace("|", " ").replace("/", " ").replace(Regex("\\s+"), " ")
                    val normalizedField = field.replace("/", " ").replace(Regex("\\s+"), " ")
                    normalizedDoc.contains(normalizedField, ignoreCase = true)
                }
                val gtFull = "amazon.in Tax Invoice/Bill of Supply/Cash Memo (Duplicate for Transporter) " +
                    "Sold By: KANISH RAJNISH GUPTA N.R. HOUSE, PLOT NO. 90,91,BASEMENT, DEONAR ANCIALLARY,INDUSTRIAL ESTATE, GOVANDI Mumbai, Maharashtra, 400043 IN " +
                    "PAN No: AABPG2211L GST Registration No: 27AABPG2211L1Z4 FSSAI License No. 11515008000128 Order Number: 404-8063103-4588318 Order Date: 24.11.2026 " +
                    "Billing Address : Divyanshu Mishra 9/29 Motilal Nehru Road ALLAHABAD, UTTAR PRADESH, 211002 IN " +
                    "Shipping Address : Divyanshu Mishra Divyanshu Mishra 9/29 Motilal Nehru Road ALLAHABAD, UTTAR PRADESH, 211002 IN " +
                    "Invoice Number : TCNM-3639 Invoice Details : MH-TCNM-168584021-2627 Invoice Date : 25.11.2026 " +
                    "Sl. No Description Unit Price Discount Qty Net Amount Tax Rate Tax Type Tax Amount Total Amount " +
                    "1 S&B Golden Curry Sauce Mix Flake 1kg | Authentic Japanese Curry Mix | Mild Curry Roux Flakes | Restaurant Style Curry Base | Ready to Cook | Ideal for Chicken, Beef, Vegetables & Seafood | No Artificial Flavours | Product of Japan | Food Service Pack | B001B5RR5E ( S&B Curry Flakes ) HSN:21039090 ₹1,522.86 ₹0.00 1 ₹1,522.86 5% IGST ₹76.14 ₹1,599.00 " +
                    "Shipping Charges ₹38.10 -₹38.10 ₹0.00 5% IGST ₹0.00 ₹0.00 TOTAL: ₹76.14 ₹1,599.00 " +
                    "Amount in Words: One Thousand Five Hundred Ninety-nine only For KANISH RAJNISH GUPTA: Authorized Signatory " +
                    "Payment Transaction ID: 44X5LiugYUjM6yfV9WZ Date & Time: 24/11/2026, 20:59:53 hrs Invoice Value: 1,599.00 Mode of Payment: Credit Card"
                val cleanDocxFlat = docxFullText.replace("[TBL]", "").replace(" | ", " ").replace(" / ", " ")
                val overallCer = computeNormalizedCer(gtFull, cleanDocxFlat)
                Log.i(TAG, "INVOICE_METRICS: exactCoreFields=$exactHitFields/${gtUpperFields.size}, fullPageCER=${String.format(java.util.Locale.US, "%.4f", overallCer * 100.0)}%")

                // Multi-run determinism check on emulator: 3 consecutive runs must match cleanly!
                val (_, outDocxRun2) = renderAndProcessPdfPages(sample, listOf(0))
                val docxTextRun2 = extractAllDocxText(outDocxRun2)
                val run12DiffCer = computeNormalizedCer(docxFullText, docxTextRun2)
                val (_, outDocxRun3) = renderAndProcessPdfPages(sample, listOf(0))
                val docxTextRun3 = extractAllDocxText(outDocxRun3)
                val run13DiffCer = computeNormalizedCer(docxFullText, docxTextRun3)
                Log.i(
                    TAG,
                    "INVOICE_MULTIRUN_DIFF_CER: run1_vs_run2=${String.format(java.util.Locale.US, "%.4f", run12DiffCer * 100.0)}%, " +
                        "run1_vs_run3=${String.format(java.util.Locale.US, "%.4f", run13DiffCer * 100.0)}%"
                )
                assertTrue("Multi-run emulator output must be deterministic (r1v2=$run12DiffCer, r1v3=$run13DiffCer)", run12DiffCer <= 0.01 && run13DiffCer <= 0.01)
            }
        }
    }

    @Test
    fun benchmarkCourtAffidavitSampleFormattingAndScriptPurity() {
        val sample = resolveSample("court_photo.pdf")
        if (sample == null) {
            Log.w(TAG, "Skipping benchmarkCourtAffidavitSampleFormattingAndScriptPurity: court_photo.pdf not present")
            return
        }

        // Test 6 representative pages: index (0), affidavit body (1, 2, 3), annexure photo (4), circle-rate sheet (6)
        val (pages, outDocx) = renderAndProcessPdfPages(sample, listOf(0, 1, 2, 3, 4, 6))
        val docxFullText = extractAllDocxText(outDocx)

        FileInputStream(outDocx).use { fis ->
            XWPFDocument(fis).use { doc ->
                val pics = doc.allPictures.size
                val tblCount = doc.tables.size
                val paraCount = doc.paragraphs.size
                val bengaliDigitsCount = docxFullText.count { it.code in 0x09E6..0x09EF }
                val c0Layout = pages.firstOrNull()?.precomputedLayout
                Log.i(TAG, "COURT_SUMMARY: pages=${pages.size} paras=$paraCount tables=$tblCount pictures=$pics bengaliDigits=$bengaliDigitsCount p0Img=${c0Layout?.pageWidthPx}x${c0Layout?.pageHeightPx} p0Grids=${c0Layout?.ruledGrids?.size}")
                c0Layout?.ruledGrids?.forEachIndexed { gi, g ->
                    Log.i(TAG, "COURT_P0_GRID[$gi]: rect=(${g.left},${g.top},${g.right},${g.bottom}) ys=${g.horizontalYs} xs=${g.verticalXs} merges=${g.cellMerges.size}")
                }
                Log.i(TAG, "COURT_DOCX_HEAD:\n${docxFullText.take(3500)}")

                assertTrue("Bengali digits inside Hindi court text must be 0, found $bengaliDigitsCount", bengaliDigitsCount == 0)
                assertTrue("Body prose paragraphs should be emitted cleanly (expected >= 20, got $paraCount)", paraCount >= 20)

                // Run 2 determinism check on Court pages 0 & 1
                val (_, outCourtRun2) = renderAndProcessPdfPages(sample, listOf(0, 1))
                val (_, outCourtRun1Sub) = renderAndProcessPdfPages(sample, listOf(0, 1))
                val courtRunDiff = computeNormalizedCer(extractAllDocxText(outCourtRun1Sub), extractAllDocxText(outCourtRun2))
                Log.i(TAG, "COURT_MULTIRUN_DIFF_CER=${String.format(java.util.Locale.US, "%.4f", courtRunDiff * 100.0)}%")
                assertTrue("Court multi-run output must be deterministic (diff=$courtRunDiff)", courtRunDiff <= 0.01)
            }
        }
    }

    @Test
    fun benchmarkCleanFlatScanOcrAndTableAccuracy() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ImageProcessor()
        val coordinator = DocumentOcrCoordinator(context.applicationContext)

        // Render a crisp 300-DPI-equivalent clean document page with heading, key-value metadata, and ruled 3-col table
        val bmp = Bitmap.createBitmap(1654, 2339, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val titlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 46f
            isFakeBoldText = true
            typeface = android.graphics.Typeface.SANS_SERIF
        }
        val bodyPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 32f
            typeface = android.graphics.Typeface.SANS_SERIF
        }
        val linePaint = android.graphics.Paint().apply {
            color = Color.BLACK
            strokeWidth = 3f
            style = android.graphics.Paint.Style.STROKE
        }

        val linesToDraw = listOf(
            Pair("TAX INVOICE SUMMARY", 140f),
            Pair("Seller: Kanish Rajnish Gupta, Mumbai 400043", 230f),
            Pair("PAN No: AABPG2211L", 290f),
            Pair("GST Registration No: 27AABPG2211L1Z4", 350f),
            Pair("Order Number: 404-8063103-4588318", 410f),
            Pair("Order Date: 24.11.2026", 470f),
            Pair("Billing Address: Divyanshu Mishra, 9/29 Motilal Nehru Road, Allahabad 211002", 530f)
        )
        canvas.drawText(linesToDraw[0].first, 120f, linesToDraw[0].second, titlePaint)
        for (i in 1 until linesToDraw.size) {
            canvas.drawText(linesToDraw[i].first, 120f, linesToDraw[i].second, bodyPaint)
        }

        // Draw crisp physical ruled 3-column table
        val tLeft = 120f
        val tTop = 640f
        val tRight = 1520f
        val rowYs = floatArrayOf(tTop, 720f, 800f, 880f)
        val colXs = floatArrayOf(tLeft, 300f, 1180f, tRight)
        for (ry in rowYs) canvas.drawLine(tLeft, ry, tRight, ry, linePaint)
        for (cx in colXs) canvas.drawLine(cx, rowYs.first(), cx, rowYs.last(), linePaint)

        val tableRows = listOf(
            listOf("Sl No", "Description", "Total Amount"),
            listOf("1", "Golden Curry Sauce Mix Flake 1kg", "1522.86"),
            listOf("2", "Shipping Charges", "76.14")
        )
        for ((rIdx, rVals) in tableRows.withIndex()) {
            val baselineY = rowYs[rIdx] + 52f
            for ((cIdx, txt) in rVals.withIndex()) {
                canvas.drawText(txt, colXs[cIdx] + 20f, baselineY, bodyPaint)
            }
        }
        canvas.drawText("Amount in Words: One Thousand Five Hundred Ninety-nine only", 120f, 990f, bodyPaint)

        val res = coordinator.recognizePageAligned(bmp, pageWidthPt = 595f, pageNumber = 1)
        val pageData = ScannedPageData(
            bitmap = res.alignedBitmap,
            imagePath = null,
            pageNumber = 1,
            ocrText = res.ocrResult.fullText,
            ocrBlocks = res.ocrResult.blocks,
            detectedLanguage = res.detectedLanguage.displayName,
            pageWidthPt = 595f,
            pageHeightPt = 842f,
            precomputedLayout = res.layoutModel
        )
        val outDocx = File(context.cacheDir, "diag_clean_flat.docx")
        if (outDocx.exists()) outDocx.delete()
        assertTrue(PdfLayoutReconstructor(context.applicationContext).reconstructToDocx(listOf(pageData), outDocx))

        val gtClean = "TAX INVOICE SUMMARY " +
            "Seller: Kanish Rajnish Gupta, Mumbai 400043 " +
            "PAN No: AABPG2211L " +
            "GST Registration No: 27AABPG2211L1Z4 " +
            "Order Number: 404-8063103-4588318 " +
            "Order Date: 24.11.2026 " +
            "Billing Address: Divyanshu Mishra, 9/29 Motilal Nehru Road, Allahabad 211002 " +
            "Sl No Description Total Amount " +
            "1 Golden Curry Sauce Mix Flake 1kg 1522.86 " +
            "2 Shipping Charges 76.14 " +
            "Amount in Words: One Thousand Five Hundred Ninety-nine only"
        val extracted = extractAllDocxText(outDocx).replace("[TBL]", "").replace(" | ", " ").replace(" / ", " ")
        val cleanCer = computeNormalizedCer(gtClean, extracted)
        FileInputStream(outDocx).use { fis ->
            XWPFDocument(fis).use { doc ->
                Log.i(
                    TAG,
                    "CLEAN_FLAT_METRICS: CER=${String.format(java.util.Locale.US, "%.4f", cleanCer * 100.0)}%, " +
                        "tables=${doc.tables.size}, paras=${doc.paragraphs.size}, pics=${doc.allPictures.size}"
                )
                Log.i(TAG, "CLEAN_FLAT_DOCX:\n${extractAllDocxText(outDocx)}")
                assertTrue("Clean flat document must reconstruct the 3-column table cleanly", doc.tables.size == 1)
                assertTrue("Clean flat document CER must be < 1.0% (measured=${cleanCer * 100.0}%)", cleanCer < 0.01)
            }
        }
        if (res.alignedBitmap !== bmp && !res.alignedBitmap.isRecycled) res.alignedBitmap.recycle()

        // Also benchmark Option 1+2 (Pure Tesseract + Leptonica + DocLayout-YOLO) on the exact same crisp flat scan!
        val tessRes = coordinator.recognizePageAligned(bmp, pageWidthPt = 595f, pageNumber = 1, engineOverride = ProcessingEngine.TESSERACT)
        val tessPageData = ScannedPageData(
            bitmap = tessRes.alignedBitmap,
            imagePath = null,
            pageNumber = 1,
            ocrText = tessRes.ocrResult.fullText,
            ocrBlocks = tessRes.ocrResult.blocks,
            detectedLanguage = tessRes.detectedLanguage.displayName,
            pageWidthPt = 595f,
            pageHeightPt = 842f,
            precomputedLayout = tessRes.layoutModel
        )
        val outTessDocx = File(context.cacheDir, "tess_clean_flat.docx")
        if (outTessDocx.exists()) outTessDocx.delete()
        assertTrue(PdfLayoutReconstructor(context.applicationContext).reconstructToDocx(listOf(tessPageData), outTessDocx))
        val tessExtracted = extractAllDocxText(outTessDocx).replace("[TBL]", "").replace(" | ", " ").replace(" / ", " ")
        val tessCleanCer = computeNormalizedCer(gtClean, tessExtracted)
        FileInputStream(outTessDocx).use { fis ->
            XWPFDocument(fis).use { doc ->
                Log.i(
                    TAG,
                    "TESS_CLEAN_FLAT_METRICS: CER=${String.format(java.util.Locale.US, "%.4f", tessCleanCer * 100.0)}%, " +
                        "tables=${doc.tables.size}, paras=${doc.paragraphs.size}, pics=${doc.allPictures.size}"
                )
                Log.i(TAG, "TESS_CLEAN_FLAT_DOCX:\n${extractAllDocxText(outTessDocx)}")
                assertTrue("Pure Tesseract clean flat scan must reconstruct 3-col table cleanly", doc.tables.size == 1)
                assertTrue("Pure Tesseract clean flat scan CER must be < 2.0% (measured=${tessCleanCer * 100.0}%)", tessCleanCer < 0.02)
            }
        }
        if (tessRes.alignedBitmap !== bmp && !tessRes.alignedBitmap.isRecycled) tessRes.alignedBitmap.recycle()
        if (!bmp.isRecycled) bmp.recycle()
    }

    @Test
    fun benchmarkPureTesseractLeptonicaYoloModeOnRealSamples() {
        val invSample = resolveSample("invoice.pdf")
        if (invSample != null) {
            val (_, outInvTess) = renderAndProcessPdfPages(invSample, listOf(0), engine = ProcessingEngine.TESSERACT, outPrefix = "tess")
            val tessInvText = extractAllDocxText(outInvTess)
            val (_, outInvTess2) = renderAndProcessPdfPages(invSample, listOf(0), engine = ProcessingEngine.TESSERACT, outPrefix = "tess2")
            val runDiff = computeNormalizedCer(tessInvText, extractAllDocxText(outInvTess2))
            FileInputStream(outInvTess).use { fis ->
                XWPFDocument(fis).use { doc ->
                    val coreKeys = listOf("Tax Invoice", "KANISH RAJNISH GUPTA", "Billing Address", "Shipping Address", "AABPG2211L", "404-8063103-4588318", "TCNM-3639", "Golden Curry", "Authorized Signatory")
                    val hits = coreKeys.count { tessInvText.contains(it, ignoreCase = true) }
                    Log.i(
                        TAG,
                        "TESS_INVOICE_SUMMARY: paras=${doc.paragraphs.size} tables=${doc.tables.size} pics=${doc.allPictures.size} " +
                            "coreHits=$hits/${coreKeys.size} multirunDiff=${String.format(java.util.Locale.US, "%.4f", runDiff * 100.0)}%"
                    )
                    Log.i(TAG, "TESS_INVOICE_DOCX:\n$tessInvText")
                    assertTrue("Pure Tesseract invoice output must be non-empty", tessInvText.length > 200)
                    assertTrue("Pure Tesseract invoice multi-run must be deterministic (diff=$runDiff)", runDiff <= 0.01)
                }
            }
        }

        val courtSample = resolveSample("court_photo.pdf")
        if (courtSample != null) {
            val (_, outCourtTess) = renderAndProcessPdfPages(courtSample, listOf(0, 1), engine = ProcessingEngine.TESSERACT, outPrefix = "tess")
            val tessCourtText = extractAllDocxText(outCourtTess)
            val bengaliCount = tessCourtText.count { it.code in 0x09E6..0x09EF }
            val devaCount = tessCourtText.count { it.code in 0x0900..0x097F }
            FileInputStream(outCourtTess).use { fis ->
                XWPFDocument(fis).use { doc ->
                    Log.i(
                        TAG,
                        "TESS_COURT_SUMMARY: paras=${doc.paragraphs.size} tables=${doc.tables.size} pics=${doc.allPictures.size} " +
                            "devaChars=$devaCount bengaliDigits=$bengaliCount"
                    )
                    Log.i(TAG, "TESS_COURT_DOCX_HEAD:\n${tessCourtText.take(2500)}")
                    assertTrue("Pure Tesseract Hindi court extraction must produce substantial Devanagari text ($devaCount)", devaCount >= 200)
                    assertTrue("Bengali digits must be 0 in Pure Tesseract court DOCX, found $bengaliCount", bengaliCount == 0)
                }
            }
        }
    }
}
