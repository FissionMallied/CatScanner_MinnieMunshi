package com.example.scanocr

import android.graphics.Rect
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.conversion.BodhanIndicLayoutPostProcessor
import com.example.scanocr.conversion.IndicOrthographicCorrector
import com.example.scanocr.conversion.LayoutBoundingBox
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.PageLayoutModel
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.TextLineBox
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.BoxBounds
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * Host-JVM unit tests covering:
 * - Phase 1 format-accuracy & crash fixes from the 24-page Photo.pdf benchmark
 *   (narrow 288x432 pt DOCX crash fix, A4 phone-scan normalization, giant form false-figure rejection,
 *    Devanagari Bengali-bleed scrubbing, and document-level language smoothing).
 * - Qwen3.5 0.8B VL (LiteRT-LM) & Bodhan AI IndicOCR (IndicDocLayout 37-class INT8 ONNX) integration.
 */
class Phase1AndBodhanQwenUnitTest {

    @Test
    fun testQwen35AndBodhanIndicOcrModelMetadataAndUnder2GbContract() {
        val qwen35 = AiModelType.QWEN3_5_0_8B_VL
        assertEquals("qwen3_5_0_8b_vl", qwen35.id)
        assertEquals("Qwen3.5-0.8B-VL_int8.litertlm", qwen35.defaultFilename)
        assertTrue("Qwen3.5 0.8B VL must be < 2 GB", qwen35.approxSizeMb in 900..1999)
        assertTrue(qwen35.downloadUrl.startsWith("https://huggingface.co/litert-community/Qwen3.5-0.8B/"))
        assertTrue(qwen35.preferCpuVisionBackend)
        assertEquals(1024, qwen35.recommendedMaxTokens)
        assertEquals(AiModelType.QWEN3_5_0_8B_VL, AiModelType.fromId("qwen3_5_0_8b_vl"))

        val bodhan = LayoutModelType.BODHAN_INDIC_OCR
        assertEquals("bodhan_indic_ocr", bodhan.id)
        assertEquals("indic_doclayout_int8.onnx", bodhan.defaultFilename)
        assertTrue("Bodhan IndicDocLayout ONNX must be compact", bodhan.approxSizeMb in 50..250)
        assertTrue(bodhan.downloadUrl.startsWith("https://huggingface.co/adidsh/indic-ocr-int8-onnx/"))
        assertEquals(LayoutModelType.BODHAN_INDIC_OCR, LayoutModelType.fromId("bodhan_indic_ocr"))
        assertEquals(LayoutModelType.DOCLAYOUT_YOLO, LayoutModelType.fromId("unknown_fallback"))
        assertEquals(37, BodhanIndicLayoutPostProcessor.CLASSES_37.size)
    }

    @Test
    fun testBodhanIndicLayoutPostProcessorDecodes37ClassesAndPairwiseReadingOrder() {
        // 3 queries: [0] Table (class 7) at bottom, [1] Title (class 4) at top, [2] Paragraph (class 1) in middle
        val logits = Array(3) { FloatArray(37) { -6.0f } }
        logits[0][7] = 2.5f  // Table (~0.924)
        logits[1][4] = 3.0f  // Title (~0.953)
        logits[2][1] = 2.0f  // Paragraph (~0.881)

        val predBoxes = arrayOf(
            floatArrayOf(0.50f, 0.72f, 0.80f, 0.30f), // Table: x=100..900, y=855..1305
            floatArrayOf(0.50f, 0.10f, 0.60f, 0.08f), // Title: x=200..800, y=90..210
            floatArrayOf(0.50f, 0.35f, 0.80f, 0.20f)  // Paragraph: x=100..900, y=375..675
        )

        // Pairwise order_logits: query 1 (Title) precedes 2 & 0; query 2 (Paragraph) precedes 0 (Table)
        val orderLogits = Array(3) { FloatArray(3) { 0.0f } }
        orderLogits[0][1] = -3.0f // 1 precedes 0
        orderLogits[0][2] = -2.0f // 2 precedes 0
        orderLogits[1][2] = 4.0f  // 1 precedes 2

        val decoded = BodhanIndicLayoutPostProcessor.decodeBodhanDetections(
            logits = logits,
            predBoxes = predBoxes,
            orderLogits = orderLogits,
            origW = 1000,
            origH = 1500
        )

        assertEquals(3, decoded.size)
        assertEquals(LayoutCategory.TITLE, decoded[0].category)
        assertEquals(1, decoded[0].readingOrder)
        assertEquals(200, decoded[0].left)
        assertEquals(800, decoded[0].right)

        assertEquals(LayoutCategory.PARAGRAPH, decoded[1].category)
        assertEquals(2, decoded[1].readingOrder)

        assertEquals(LayoutCategory.TABLE, decoded[2].category)
        assertEquals(3, decoded[2].readingOrder)
        assertEquals(100, decoded[2].left)
        assertEquals(900, decoded[2].right)
    }

    @Test
    fun testCleanBengaliBleedInDevanagariBlocksStripsStrayBleedAndPreservesGenuineBengali() {
        val hindiWithBleed = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("माननीय उच्च न्यायालय इलाहाबाद के समक्ष प्रतिशपथ पत्र दाखिल किया गया है", confidence = 0.94f),
                    OcrLineData("रजिस्ट्री संख्या ১২৩ স ব कार्यालय", confidence = 0.72f)
                ),
                alignment = TextAlignmentType.LEFT
            )
        )

        val cleaned = IndicOrthographicCorrector.cleanBengaliBleedInDevanagariBlocks(hindiWithBleed)
        val line2 = cleaned[0].lines[1]
        assertEquals(
            "Bengali digits should convert to ASCII and stray Bengali letters be stripped",
            "रजिस्ट्री संख्या 123 कार्यालय",
            line2.text
        )
        assertEquals(0, IndicOrthographicCorrector.countBengaliScriptChars(line2.text))
        assertTrue("Heavily bleed-corrupted line should cap confidence <= 0.25 for VLM rescue", line2.confidence <= 0.25f)

        // Genuine Bengali document MUST remain completely untouched
        val genuineBengali = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("পশ্চিমবঙ্গ সরকার ভূমি ও ভূমি সংস্কার দপ্তর কলিকাতা", confidence = 0.91f)
                ),
                alignment = TextAlignmentType.LEFT
            )
        )
        val untouched = IndicOrthographicCorrector.cleanBengaliBleedInDevanagariBlocks(genuineBengali)
        assertEquals(genuineBengali[0].lines[0].text, untouched[0].lines[0].text)
        assertEquals(0.91f, untouched[0].lines[0].confidence, 0.001f)
    }

    @Test
    fun testSmoothDocumentLanguagesFixesIsolatedMinorityMarathiFlip() {
        val pages = listOf(
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "पृष्ठ 1", detectedLanguage = "Hindi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "पृष्ठ 2", detectedLanguage = "Hindi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "पृष्ठ 3", detectedLanguage = "Hindi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "पृष्ठ 4", detectedLanguage = "Marathi"), // Isolated flip like Photo.pdf p20
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "Page 5", detectedLanguage = "English")   // Non-Devanagari must stay English
        )
        val smoothed = DocumentImportService.smoothDocumentLanguages(pages)
        assertEquals("Hindi", smoothed[0].detectedLanguage)
        assertEquals("Hindi", smoothed[3].detectedLanguage)
        assertEquals("English", smoothed[4].detectedLanguage)

        // 50/50 split must NOT overwrite minority language
        val mixed = listOf(
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "1", detectedLanguage = "Hindi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "2", detectedLanguage = "Hindi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "3", detectedLanguage = "Marathi"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "4", detectedLanguage = "Marathi")
        )
        val unchanged = DocumentImportService.smoothDocumentLanguages(mixed)
        assertEquals("Marathi", unchanged[2].detectedLanguage)

        // Regression guard: passing a MutableList for English or <3-page PDFs must NEVER alias and wipe pages!
        val englishMutable = mutableListOf(
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "Invoice 1", detectedLanguage = "English"),
            ScannedPageData(bitmap = null, imagePath = null, ocrText = "Invoice 2", detectedLanguage = "English")
        )
        val englishSmoothed = DocumentImportService.smoothDocumentLanguages(englishMutable)
        englishMutable.clear()
        assertEquals("Returned list must be an independent copy, never aliased to caller MutableList", 2, englishSmoothed.size)
        assertEquals("Invoice 1", englishSmoothed[0].ocrText)
    }

    @Test
    fun testIsTextDenseFalseFigureRejectsGiantPageSwallowingForm() {
        val pageAreaPx = 1200L * 1800L
        // Giant uncaptioned candidate FIGURE covering ~48% of page (like Photo.pdf Page 24 Treasury Challan)
        val giantFormFig = BoxBounds(100, 200, 1100, 1250)
        val lowConfHandwrittenLines = listOf(
            TextLineBox("CHALLAN FORM", 150, 240, 600, 280, confidence = 0.42f),
            TextLineBox("Treasury Code", 150, 320, 520, 360, confidence = 0.35f),
            TextLineBox("0030 Stamps", 620, 320, 980, 360, confidence = 0.38f),
            TextLineBox("Depositor Name", 150, 420, 540, 460, confidence = 0.40f),
            TextLineBox("Ram Kumar", 620, 420, 950, 460, confidence = 0.33f),
            TextLineBox("Amount Rs.", 150, 540, 500, 580, confidence = 0.39f),
            TextLineBox("5000/-", 620, 540, 820, 580, confidence = 0.41f),
            TextLineBox("Date 12/04/2024", 150, 660, 520, 700, confidence = 0.37f),
            TextLineBox("Signature", 650, 780, 960, 820, confidence = 0.32f)
        )

        assertTrue(
            "Giant uncaptioned form covering >=30% of page with >=8 lines across >=4 rows must be rejected as false FIGURE",
            PageLayoutModel.isTextDenseFalseFigure(
                figBounds = giantFormFig,
                ocrLines = lowConfHandwrittenLines,
                tableBoxes = emptyList(),
                nearCaptionAnchor = false,
                pageAreaPx = pageAreaPx
            )
        )

        // Small genuine figure (10% of page) with only 2 lines should remain a valid FIGURE
        val genuineLogo = BoxBounds(100, 100, 450, 400)
        val logoLines = listOf(
            TextLineBox("SEAL", 180, 180, 320, 210, confidence = 0.40f),
            TextLineBox("COURT", 180, 250, 340, 280, confidence = 0.45f)
        )
        assertFalse(
            PageLayoutModel.isTextDenseFalseFigure(
                figBounds = genuineLogo,
                ocrLines = logoLines,
                tableBoxes = emptyList(),
                nearCaptionAnchor = false,
                pageAreaPx = pageAreaPx
            )
        )
    }

    @Test
    fun testNarrowPhoneScanned288x432PtPageWithSideBySideFigureDoesNotCrashAndNormalizesToA4() {
        val stampBox = LayoutBoundingBox(
            left = 60, top = 120, right = 340, bottom = 380,
            category = LayoutCategory.STAMP, confidence = 0.90f, readingOrder = 1
        )
        val adjacentBlock = OcrBlockData(
            lines = listOf(
                OcrLineData("माननीय उच्च न्यायालय इलाहाबाद", boundingBox = Rect(400, 150, 1120, 210), confidence = 0.95f),
                OcrLineData("रिट याचिका संख्या 19418", boundingBox = Rect(400, 240, 1050, 300), confidence = 0.93f)
            ),
            boundingBox = Rect(400, 150, 1120, 300),
            alignment = TextAlignmentType.LEFT,
            isHeading = true,
            fontSizePt = 13
        )
        val bodyBlock = OcrBlockData(
            lines = listOf(
                OcrLineData("प्रतिशपथ पत्र की प्रमाणित प्रति संलग्न है।", boundingBox = Rect(80, 500, 1100, 560), confidence = 0.94f)
            ),
            boundingBox = Rect(80, 500, 1100, 560),
            alignment = TextAlignmentType.LEFT,
            isHeading = false,
            fontSizePt = 11
        )

        val precomputed = PageLayoutModel(
            pageWidthPx = 1200,
            pageHeightPx = 1800,
            layoutBoxes = listOf(
                stampBox,
                LayoutBoundingBox(400, 150, 1120, 300, LayoutCategory.TITLE, 0.95f, readingOrder = 2),
                LayoutBoundingBox(80, 500, 1100, 560, LayoutCategory.PARAGRAPH, 0.94f, readingOrder = 3)
            ),
            ruledGrids = emptyList(),
            figureBoxes = listOf(stampBox),
            tableBoxes = emptyList()
        )

        val narrowPhonePage = ScannedPageData(
            bitmap = null,
            imagePath = null,
            ocrText = "माननीय उच्च न्यायालय इलाहाबाद\nरिट याचिका संख्या 19418\nप्रतिशपथ पत्र की प्रमाणित प्रति संलग्न है।",
            ocrBlocks = listOf(adjacentBlock, bodyBlock),
            detectedLanguage = "Hindi",
            precomputedLayout = precomputed,
            pageWidthPt = 288f,  // Exact Photo.pdf phone-scanned 4x6 in MediaBox!
            pageHeightPt = 432f
        )

        val tempFile = File.createTempFile("test_narrow_phone_photo_", ".docx")
        try {
            val ok = PdfLayoutReconstructor().reconstructToDocx(listOf(narrowPhonePage), tempFile)
            assertTrue("Narrow 288x432 pt page with side-by-side figure must reconstruct without throwing", ok)

            XWPFDocument(FileInputStream(tempFile)).use { doc ->
                val pgSz = doc.document.body.sectPr.pgSz
                assertEquals(
                    "Phone-scanned 288x432 pt page must normalize short edge to A4 width (11906 twips)",
                    11906L,
                    (pgSz.w as java.math.BigInteger).toLong()
                )
                val allText = buildString {
                    doc.paragraphs.forEach { appendLine(it.text) }
                    doc.tables.forEach { t -> t.rows.forEach { r -> r.tableCells.forEach { appendLine(it.text) } } }
                }
                assertTrue("Editable Hindi header text must be preserved: $allText", allText.contains("माननीय उच्च न्यायालय"))
                assertTrue("Editable Hindi body text must be preserved: $allText", allText.contains("प्रतिशपथ पत्र"))
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testVlmSanitizerStripsQwen2VlGroundingBoxTokens() {
        val boxOnly = com.example.scanocr.ocr.CropEscalationPlanner.sanitizeAndValidateVlmOutput(
            "<|box_start|>(183,222),(827,827)<|box_end|>",
            expectedLineCount = 2
        )
        assertEquals(null, boxOnly)

        val mixed = com.example.scanocr.ocr.CropEscalationPlanner.sanitizeAndValidateVlmOutput(
            "<|box_start|>(10,20),(90,80)<|box_end|> माननीय उच्च न्यायालय",
            expectedLineCount = 1
        )
        assertEquals("माननीय उच्च न्यायालय", mixed)
    }
}
