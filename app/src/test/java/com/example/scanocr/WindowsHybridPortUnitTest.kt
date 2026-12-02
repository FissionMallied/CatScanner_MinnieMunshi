package com.example.scanocr

import android.graphics.Rect
import com.example.scanocr.conversion.DocxLayoutGeometry
import com.example.scanocr.conversion.LayoutBoundingBox
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.OpenCvTableAndFigureDetector
import com.example.scanocr.conversion.PageLayoutModel
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.OcrWordData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.BoxBounds
import com.example.scanocr.ocr.DensePageBandPlanner
import com.example.scanocr.ocr.DocumentOcrCoordinator
import com.example.scanocr.ocr.NumericCitationVerifier
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * Comprehensive verification suite for all 8 upgrades ported from `PdfOcrWordStudio` across
 * Phase A (Numeric Zoom Verifier, Vertical-Only Table Whitening, Hough/Smoothed Table Profiles),
 * Phase B (Dense-Page Band Slicing, Adaptive Illumination & Projection Deskew), and
 * Phase C (Cross-Page Context & Continuation Tables, Indian Legal Semantic Fallback, Disk Streaming).
 */
class WindowsHybridPortUnitTest {

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    // -------------------------------------------------------------------------
    // Phase A: Upgrade #1 — Zoomed Numeric, Date & Citation Self-Verification
    // -------------------------------------------------------------------------

    @Test
    fun testNumericCitationVerifierFindsSuspectDatesCaseNumbersAndPatchesInPlace() {
        val block = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "रिट संख्या 19413/2024 दिनांक 12.06.2024 आदेश",
                    boundingBox = rect(80, 100, 900, 145),
                    confidence = 0.85f, // Line confidence > 0.78 strip threshold, yet individual digits are suspect!
                    words = listOf(
                        OcrWordData("रिट", rect(80, 100, 140, 145), 0.96f),
                        OcrWordData("संख्या", rect(150, 100, 240, 145), 0.95f),
                        OcrWordData("19413/2024", rect(250, 100, 440, 145), 0.62f), // Low-conf case no!
                        OcrWordData("दिनांक", rect(450, 100, 560, 145), 0.94f),
                        OcrWordData("12.06.2024", rect(570, 100, 760, 145), 0.71f), // Low-conf date!
                        OcrWordData("आदेश", rect(770, 100, 900, 145), 0.95f)
                    )
                )
            ),
            boundingBox = rect(80, 100, 900, 145)
        )

        val suspects = NumericCitationVerifier.findSuspectNumericWords(listOf(block), confThreshold = 0.82f)
        assertEquals("Must flag both low-confidence numeric tokens even on 0.85-conf line", 2, suspects.size)
        assertEquals("Lowest confidence suspect first", "19413/2024", suspects[0].text)
        assertEquals("12.06.2024", suspects[1].text)

        // Verify extraction rejects hallucinations and isolates clean digits
        assertNull(NumericCitationVerifier.extractBestNumericToken("19413/2024", "I cannot read this blurry number."))
        assertEquals("19418/2024", NumericCitationVerifier.extractBestNumericToken("19413/2024", "\"19418/2024\""))

        // Verify in-place patching updates BOTH word token and line text cleanly
        val replacements = mapOf(
            suspects[0] to Pair("19418/2024", 0.94f),
            suspects[1] to Pair("12.05.2024", 0.93f)
        )
        val (patched, count) = NumericCitationVerifier.patchVerifiedNumericWordsInBlocks(listOf(block), replacements)
        assertEquals(2, count)
        assertEquals("रिट संख्या 19418/2024 दिनांक 12.05.2024 आदेश", patched[0].lines[0].text)
        assertEquals("19418/2024", patched[0].lines[0].words[2].text)
        assertEquals("12.05.2024", patched[0].lines[0].words[4].text)
        assertTrue(patched[0].lines[0].isOrthographicallyPolished)
    }

    // -------------------------------------------------------------------------
    // Phase A: Upgrade #5 — 1-D Smoothed-Profile Peak Detection for Tilted Rules
    // -------------------------------------------------------------------------

    @Test
    fun testSmoothedAxisProfileRecoversSlightlyTiltedPhotocopiedTableDivider() {
        // Simulate a 1.5-deg tilted horizontal rule across 100 rows whose ink spreads across rows 48..52 (each row 22% < 35% threshold!)
        val rawProfile = FloatArray(100)
        val colWidth = 1000f
        val threshold = colWidth * 255f * 0.35f // 89,250
        for (r in 48..52) {
            rawProfile[r] = colWidth * 255f * 0.22f // 56,100 per single scanline -> missed without smoothing!
        }

        val unsmoothedPeaks = OpenCvTableAndFigureDetector.clusterAxisPeaks(rawProfile, threshold, mergeGap = 6)
        assertTrue("Raw single-scanline projection misses slightly tilted rule", unsmoothedPeaks.isEmpty())

        val smoothed = OpenCvTableAndFigureDetector.smoothAxisProfile(rawProfile, windowSize = 7)
        val smoothedPeaks = OpenCvTableAndFigureDetector.clusterAxisPeaks(smoothed, threshold, mergeGap = 6)
        assertEquals("1-D smoothed profile cleanly recovers single tilted rule center", 1, smoothedPeaks.size)
        assertTrue("Peak center should lie near row 50", smoothedPeaks[0] in 49..51)
    }

    // -------------------------------------------------------------------------
    // Phase B: Upgrade #3 — Dense-Page Safe Whitespace Band Slicing
    // -------------------------------------------------------------------------

    @Test
    fun testDensePageBandPlannerSlicesDenseIndicPageStrictlyOutsideProtectedTables() {
        // 72 dense lines (height 26px, pitch 40px) across a 3000px tall page -> scaled line height = 26*(1280/3000) = 11.1px < 22px!
        val lines = (0 until 72).map { i ->
            val y = 60 + i * 40
            BoxBounds(80, y, 1900, y + 26)
        }
        // Place a protected table spanning y = 1100..1600 right over the middle of the page!
        val protectedTable = BoxBounds(80, 1100, 1900, 1600)

        val bands = DensePageBandPlanner.planBands(
            lineBoxes = lines,
            tableBoxes = listOf(protectedTable),
            figureBoxes = emptyList(),
            imgW = 2100,
            imgH = 3000,
            encoderMaxDim = 1280,
            isIndic = true
        )

        assertTrue("Dense 72-line Indic page should plan 2-3 horizontal bands", bands.size in 2..3)
        assertEquals("First band starts at top of page", 0, bands.first().topPx)
        assertEquals("Last band reaches bottom of page", 3000, bands.last().bottomPx)
        // Verify consecutive bands overlap by ~2*BAND_OVERLAP_PX and NEVER cut inside protectedTable (1100..1600)
        for (i in 0 until bands.size - 1) {
            assertTrue("Adjacent bands must overlap to prevent clipped matras", bands[i].bottomPx > bands[i + 1].topPx)
            val cutMid = (bands[i].bottomPx + bands[i + 1].topPx) / 2
            assertFalse("Band cut ($cutMid) must NEVER slice through protected table (1100..1600)", cutMid in 1100..1600)
        }

        // Verify moderate sparse page returns zero bands
        val sparseLines = (0 until 15).map { i -> BoxBounds(80, 100 + i * 80, 1500, 155 + i * 80) }
        val noBands = DensePageBandPlanner.planBands(sparseLines, emptyList(), emptyList(), 1800, 2200, 1280, isIndic = true)
        assertTrue("Normal sparse page with large glyphs should NOT slice", noBands.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Phase C: Upgrade #6 — Forward Sliding Context & Multi-Page Continuation Tables
    // -------------------------------------------------------------------------

    @Test
    fun testTrailingContextPreservesForwardReadingOrderAndActiveTableColumns() {
        val tableBox = LayoutBoundingBox(left = 50, top = 600, right = 950, bottom = 950, category = LayoutCategory.TABLE, confidence = 0.95f)
        val layout = PageLayoutModel(
            pageWidthPx = 1000,
            pageHeightPx = 1000,
            layoutBoxes = listOf(tableBox),
            ruledGrids = emptyList(),
            figureBoxes = emptyList(),
            tableBoxes = listOf(tableBox)
        )
        val ocrResult = OcrResult(
            fullText = "line1",
            blocks = listOf(
                OcrBlockData(
                    lines = listOf(
                        OcrLineData("Sl. No.", rect(60, 610, 200, 645), confidence = 0.95f),
                        OcrLineData("Particulars", rect(260, 610, 600, 645), confidence = 0.95f),
                        OcrLineData("Date", rect(660, 610, 900, 645), confidence = 0.95f),
                        OcrLineData("4. Counter Affidavit", rect(60, 820, 800, 860), confidence = 0.92f),
                        OcrLineData("5. Site Inspection Report", rect(60, 890, 800, 930), confidence = 0.92f)
                    ),
                    boundingBox = rect(50, 600, 950, 950)
                )
            )
        )

        val ctx = DocumentOcrCoordinator.computeTrailingContext(ocrResult, layout)
        assertTrue("Must carry active table column header", ctx.contains("[Active Table Columns]: Sl. No. | Particulars | Date"))
        val idx4 = ctx.indexOf("4. Counter Affidavit")
        val idx5 = ctx.indexOf("5. Site Inspection Report")
        assertTrue("Trailing context must maintain forward chronological order", idx4 in 0 until idx5)
    }

    @Test
    fun testMultiPageContinuationTableOmitsDuplicateHeaderShadingAndRepeatHeader() {
        assertTrue(
            DocxLayoutGeometry.isLikelyContinuationTableFirstRow(
                firstRowCellTexts = listOf("6.", "Sale Deed", "12.05.2024"),
                prevPageTrailingTableCols = 3,
                currentColCount = 3
            )
        )
        assertFalse(
            DocxLayoutGeometry.isLikelyContinuationTableFirstRow(
                firstRowCellTexts = listOf("Sl. No.", "Particulars", "Date"),
                prevPageTrailingTableCols = 3,
                currentColCount = 3
            )
        )

        fun makeTablePage(pageNum: Int, row0: List<String>, row1: List<String>): ScannedPageData {
            val tblBox = LayoutBoundingBox(50, 100, 950, 400, LayoutCategory.TABLE, 0.95f)
            val lines = listOf(
                OcrLineData(row0[0], rect(60, 120, 220, 160), confidence = 0.95f, isOrthographicallyPolished = true),
                OcrLineData(row0[1], rect(280, 120, 640, 160), confidence = 0.95f, isOrthographicallyPolished = true),
                OcrLineData(row0[2], rect(700, 120, 920, 160), confidence = 0.95f, isOrthographicallyPolished = true),
                OcrLineData(row1[0], rect(60, 220, 220, 260), confidence = 0.95f, isOrthographicallyPolished = true),
                OcrLineData(row1[1], rect(280, 220, 640, 260), confidence = 0.95f, isOrthographicallyPolished = true),
                OcrLineData(row1[2], rect(700, 220, 920, 260), confidence = 0.95f, isOrthographicallyPolished = true)
            )
            val blk = OcrBlockData(lines = lines, boundingBox = rect(50, 100, 950, 400))
            val layout = PageLayoutModel(1000, 1400, listOf(tblBox), emptyList(), emptyList(), listOf(tblBox))
            return ScannedPageData(
                bitmap = null,
                imagePath = null,
                pageNumber = pageNum,
                ocrText = lines.joinToString(" ") { it.text },
                ocrBlocks = listOf(blk),
                detectedLanguage = "English",
                precomputedLayout = layout
            )
        }

        val page1 = makeTablePage(1, listOf("Sl. No.", "Particulars", "Date"), listOf("1.", "Petition", "01.01.2024"))
        val page2 = makeTablePage(2, listOf("2.", "Sale Deed", "12.05.2024"), listOf("3.", "Site Plan", "15.05.2024"))

        val tempDocx = File.createTempFile("continuation_tbl_", ".docx")
        try {
            assertTrue(PdfLayoutReconstructor().reconstructToDocx(listOf(page1, page2), tempDocx))
            FileInputStream(tempDocx).use { fis ->
                XWPFDocument(fis).use { doc ->
                    assertEquals(2, doc.tables.size)
                    assertTrue("Page 1 table Row 0 must be marked repeat header", doc.tables[0].getRow(0).isRepeatHeader)
                    assertFalse("Page 2 continuation table Row 0 must NOT be marked repeat header", doc.tables[1].getRow(0).isRepeatHeader)
                }
            }
        } finally {
            tempDocx.delete()
        }
    }

    // -------------------------------------------------------------------------
    // Phase C: Upgrade #7 & #8 — Indian Legal Semantic Fallback & Disk Streaming
    // -------------------------------------------------------------------------

    @Test
    fun testIndianLegalSemanticStyleClassifierSnapsCourtBannersSignaturesAndClauses() {
        val court = DocxLayoutGeometry.classifyIndianLegalSemanticStyle("माननीय उच्च न्यायालय इलाहाबाद")
        assertNotNull(court)
        assertEquals(TextAlignmentType.CENTER, court!!.alignment)
        assertTrue(court.isBold)
        assertTrue(court.minFontSizePt >= 13)

        val sig = DocxLayoutGeometry.classifyIndianLegalSemanticStyle("ह०/- शपथकर्ता")
        assertNotNull(sig)
        assertEquals(TextAlignmentType.RIGHT, sig!!.alignment)
        assertTrue(sig.isBold)

        val longProse = "The learned Advocate appearing for the petitioner submitted a detailed written counter affidavit before the court today."
        assertNull("Long prose mentioning Advocate must NOT be falsely right-aligned", DocxLayoutGeometry.classifyIndianLegalSemanticStyle(longProse))

        val clause = DocxLayoutGeometry.classifyIndianLegalSemanticStyle("1- यह कि प्रार्थी माननीय उच्च न्यायालय के समक्ष विनम्र निवेदन करता है।")
        assertNotNull(clause)
        // Verify court banner takes precedence if present or numbered clause justifies clean body prose
        val pureClause = DocxLayoutGeometry.classifyIndianLegalSemanticStyle("1- यह कि प्रार्थी उपरोक्त वाद में विनम्र निवेदन करता है।")
        assertNotNull(pureClause)
        assertEquals(TextAlignmentType.JUSTIFY, pureClause!!.alignment)

        // End-to-end DOCX test on a disk-streamed (bitmap = null) legal page!
        val blocks = listOf(
            OcrBlockData(
                lines = listOf(OcrLineData("माननीय उच्च न्यायालय इलाहाबाद", rect(80, 100, 880, 148), confidence = 0.95f, isOrthographicallyPolished = true)),
                boundingBox = rect(80, 100, 880, 148),
                alignment = TextAlignmentType.LEFT // Drifted left due to scan curvature
            ),
            OcrBlockData(
                lines = listOf(OcrLineData("Sd/- DEPONENT", rect(120, 900, 420, 940), confidence = 0.95f, isOrthographicallyPolished = true)),
                boundingBox = rect(120, 900, 420, 940),
                alignment = TextAlignmentType.LEFT
            )
        )
        val streamedPage = ScannedPageData(
            bitmap = null, // Simulates Upgrade #8 disk-streamed page (>12 page PDF)
            imagePath = null,
            pageNumber = 1,
            ocrText = blocks.joinToString("\n") { it.lines[0].text },
            ocrBlocks = blocks,
            detectedLanguage = "Hindi"
        )

        val tempDocx = File.createTempFile("legal_style_streamed_", ".docx")
        try {
            assertTrue(PdfLayoutReconstructor().reconstructToDocx(listOf(streamedPage), tempDocx))
            FileInputStream(tempDocx).use { fis ->
                XWPFDocument(fis).use { doc ->
                    val courtPara = doc.paragraphs.firstOrNull { it.text.contains("माननीय उच्च न्यायालय") }
                    assertNotNull(courtPara)
                    assertEquals(ParagraphAlignment.CENTER, courtPara!!.alignment)
                    assertTrue(courtPara.runs[0].isBold)

                    val sigPara = doc.paragraphs.firstOrNull { it.text.contains("DEPONENT") }
                    assertNotNull(sigPara)
                    assertEquals(ParagraphAlignment.RIGHT, sigPara!!.alignment)
                    assertTrue(sigPara.runs[0].isBold)
                }
            }
        } finally {
            tempDocx.delete()
        }
        assertEquals(12, DocumentImportService.STREAMING_PAGE_THRESHOLD)
    }

    @Test
    fun testTextDenseFalseFigureGuardAndCrossScriptBengaliNormalization() {
        val figCandidate = com.example.scanocr.ocr.BoxBounds(60, 500, 940, 940)
        val denseInvoiceLines = listOf(
            com.example.scanocr.conversion.TextLineBox("Sl. No Description Qty Total", 80, 520, 900, 550, confidence = 0.91f),
            com.example.scanocr.conversion.TextLineBox("1 Bagasse Bowls 250 ml 1 ₹147.62", 80, 565, 900, 595, confidence = 0.90f),
            com.example.scanocr.conversion.TextLineBox("2 Amazon Brand Coffee 1 ₹1,522.86", 80, 610, 900, 640, confidence = 0.89f),
            com.example.scanocr.conversion.TextLineBox("TOTAL: ₹1,670.48", 550, 700, 900, 730, confidence = 0.92f),
            com.example.scanocr.conversion.TextLineBox("Authorized Signatory", 620, 790, 900, 820, confidence = 0.91f)
        )
        assertTrue(
            "Uncaptioned text-dense invoice region must NOT be classified as a FIGURE",
            com.example.scanocr.conversion.PageLayoutModel.isTextDenseFalseFigure(
                figBounds = figCandidate,
                ocrLines = denseInvoiceLines,
                tableBoxes = emptyList(),
                nearCaptionAnchor = false
            )
        )
        assertFalse(
            "Captioned map/chart with labels remains allowed as FIGURE",
            com.example.scanocr.conversion.PageLayoutModel.isTextDenseFalseFigure(
                figBounds = figCandidate,
                ocrLines = denseInvoiceLines,
                tableBoxes = emptyList(),
                nearCaptionAnchor = true
            )
        )

        // 1px overlap must NOT match RuledTableGrid (must exceed 35% of smaller box area)
        val headerMetadata = com.example.scanocr.ocr.BoxBounds(60, 200, 940, 501)
        val ruledTableBelow = com.example.scanocr.ocr.BoxBounds(60, 500, 940, 900)
        assertTrue(
            com.example.scanocr.conversion.PageLayoutModel.intersectionOverMinArea(headerMetadata, ruledTableBelow) < 0.05f
        )

        // Bengali digit hallucinations inside Devanagari Hindi prose must normalize to ASCII digits
        val repaired = com.example.scanocr.conversion.IndicOrthographicCorrector.correctText(
            "यह कि याचिका के प्रस्तर संख्या- ৪ में 50 1৪ 006 वर्ग फुट अथवा ৪3.64",
            confidence = 0.80f
        )
        assertFalse("Stray Bengali digits must be repaired in Hindi text: $repaired", repaired.contains('৪'))
        assertTrue(repaired.contains("43.64"))
        assertTrue(repaired.contains("14"))

        // Band-overlap missed-line recovery must deduplicate identical seam lines
        val bandDup1 = OcrBlockData(
            lines = listOf(OcrLineData("विभागीय कर्मचारी द्वारा स्थल निरीक्षण", rect(100, 500, 800, 540), confidence = 0.90f)),
            boundingBox = rect(100, 500, 800, 540)
        )
        val bandDup2 = OcrBlockData(
            lines = listOf(OcrLineData("विभागीय कर्मचारी द्वारा स्थल निरीक्षण", rect(102, 502, 802, 542), confidence = 0.88f)),
            boundingBox = rect(102, 502, 802, 542)
        )
        val seamFused = com.example.scanocr.ocr.MlKitMultiPassVoter.fuseVariantIntoPrimary(
            primaryBlocks = listOf(
                OcrBlockData(lines = listOf(OcrLineData("शीर्षक", rect(100, 100, 400, 140), confidence = 0.95f)), boundingBox = rect(100, 100, 400, 140))
            ),
            variantBlocks = listOf(bandDup1, bandDup2),
            recoverMissedLines = true
        )
        assertEquals("Overlapping band seam line must only be recovered once", 1, seamFused.recoveredMissedLineCount)

        // Statutory PAN -> GSTIN reconciliation must repair fold-damaged GSTIN without false positives
        val panGstinBlocks = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("PAN No: AABPG2211L", rect(80, 300, 420, 330), confidence = 0.96f),
                    OcrLineData("GST Registration No: 27AABPG221AL124", rect(80, 340, 520, 370), confidence = 0.85f)
                ),
                boundingBox = rect(80, 300, 520, 370)
            )
        )
        val reconciled = com.example.scanocr.conversion.IndicOrthographicCorrector.reconcileDocumentPanAndGstin(panGstinBlocks)
        assertEquals("GST Registration No: 27AABPG2211L1Z4", reconciled[0].lines[1].text)

        // Deduplicator must preserve wide subsuming row over tiny overlapping '1' fragment
        val wideRow = OcrBlockData(
            lines = listOf(
                OcrLineData("1", rect(560, 548, 575, 572), confidence = 0.97f),
                OcrLineData("Base Ready to Cook 1,522.86 1 1,522.86 5% IGST 76.14 1,599.00", rect(100, 545, 920, 575), confidence = 0.78f)
            ),
            boundingBox = rect(100, 545, 920, 575)
        )
        val deduped = com.example.scanocr.ocr.MlKitMultiPassVoter.deduplicateOverlappingLines(listOf(wideRow))
        assertEquals(1, deduped[0].lines.size)
        assertTrue(deduped[0].lines[0].text.contains("1,522.86"))

        // Ruled-column word splitter must split cleanly across unmerged dividers while respecting cellMerges
        val ruled = com.example.scanocr.conversion.RuledTableGrid(
            left = 0, top = 0, right = 900, bottom = 200,
            horizontalYs = listOf(0, 100, 200),
            verticalXs = listOf(0, 100, 500, 700, 900),
            cellMerges = listOf(com.example.scanocr.conversion.CellMergeSpan(row = 0, col = 1, colSpan = 2, rowSpan = 1))
        )
        val row1Line = OcrLineData(
            text = "1 Curry 1522.86 1599.00",
            boundingBox = rect(20, 120, 880, 160),
            words = listOf(
                OcrWordData("1", rect(20, 120, 60, 160), 0.95f),
                OcrWordData("Curry", rect(120, 120, 260, 160), 0.95f),
                OcrWordData("1522.86", rect(520, 120, 660, 160), 0.95f),
                OcrWordData("1599.00", rect(720, 120, 880, 160), 0.95f)
            )
        )
        val splitCells = com.example.scanocr.conversion.DocxLayoutGeometry.splitLineByRuledColumns(row1Line, false, 11, ruled)
        assertEquals(4, splitCells.size)
        assertEquals("1522.86", splitCells[2].text)
        assertEquals("1599.00", splitCells[3].text)
    }

    @Test
    fun testCurrencyTaxNormalizationPhantomCutPruningXyCutAndAntiTruncation() {
        // 1. Indian invoice currency & GST normalization (positive + negative non-tax guard)
        val invoiceBlocks = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("Tax Invoice HSN:21039090", rect(50, 100, 600, 130), confidence = 0.94f),
                    OcrLineData("R1522.86 5% 1GST| R76.141,599.00", rect(50, 200, 900, 230), confidence = 0.85f),
                    OcrLineData("38.1038.10 To.005% |IGSTRo.00 Zo.00", rect(50, 250, 900, 280), confidence = 0.82f)
                ),
                boundingBox = rect(50, 100, 900, 280)
            )
        )
        val normInvoice = com.example.scanocr.conversion.IndicOrthographicCorrector.normalizeIndianInvoiceCurrencyAndTax(invoiceBlocks)
        assertEquals("₹1522.86 5% IGST ₹76.14 1,599.00", normInvoice[0].lines[1].text)
        assertEquals("38.10 38.10 ₹0.00 5% IGST ₹0.00 ₹0.00", normInvoice[0].lines[2].text)

        val plainProseBlocks = listOf(
            OcrBlockData(
                lines = listOf(OcrLineData("Room R10.00 and code T12.34 in plain notes", rect(50, 100, 700, 130), confidence = 0.95f)),
                boundingBox = rect(50, 100, 700, 130)
            )
        )
        val untouched = com.example.scanocr.conversion.IndicOrthographicCorrector.normalizeIndianInvoiceCurrencyAndTax(plainProseBlocks)
        assertEquals("Non-tax document must remain untouched", plainProseBlocks[0].lines[0].text, untouched[0].lines[0].text)

        // 2. Phantom word-slicing table cut pruning + curled right-edge column absorption
        val rawGrid = com.example.scanocr.conversion.RuledTableGrid(
            left = 60, top = 500, right = 800, bottom = 750,
            horizontalYs = listOf(500, 560, 620, 750), // y=620 slices right through two lines!
            verticalXs = listOf(60, 280, 600, 800)      // x=280 slices right through two words!
        )
        val tableOcrBlocks = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData(
                        "Golden Curry Flakes",
                        rect(100, 600, 520, 640),
                        words = listOf(
                            OcrWordData("Golden", rect(100, 600, 210, 640), 0.92f),
                            OcrWordData("CurryFlakes", rect(220, 600, 360, 640), 0.92f)
                        )
                    ),
                    OcrLineData(
                        "Authentic Japanese Mix",
                        rect(100, 602, 520, 642),
                        words = listOf(
                            OcrWordData("Authentic", rect(100, 602, 230, 642), 0.92f),
                            OcrWordData("JapaneseMix", rect(240, 602, 380, 642), 0.92f)
                        )
                    )
                ),
                boundingBox = rect(100, 600, 520, 642)
            ),
            OcrBlockData(
                lines = listOf(OcrLineData("1,599.00", rect(810, 580, 940, 620), confidence = 0.93f)),
                boundingBox = rect(810, 580, 940, 620)
            )
        )
        val refined = com.example.scanocr.conversion.PageLayoutModel.expandCurledTableRightEdges(listOf(rawGrid), tableOcrBlocks, 1000)
        assertEquals(1, refined.size)
        assertFalse("Phantom y=620 slicing through lines must be pruned", refined[0].horizontalYs.contains(620))
        assertFalse("Phantom x=280 slicing through words must be pruned", refined[0].verticalXs.contains(280))
        assertTrue("Curled right-edge column at x=940 must be absorbed", refined[0].right >= 940)

        // 3. Multi-column XY-cut reading order must pair narrow left/right TITLE boxes & separate stacked bands
        val topLeftTitle = LayoutBoundingBox(60, 100, 420, 180, LayoutCategory.TITLE, 0.95f)
        val topRightTitle = LayoutBoundingBox(560, 95, 940, 175, LayoutCategory.PARAGRAPH, 0.95f)
        val tableBarrier = LayoutBoundingBox(60, 400, 940, 700, LayoutCategory.TABLE, 0.95f)
        val amountLeft = LayoutBoundingBox(60, 740, 460, 800, LayoutCategory.PARAGRAPH, 0.95f)
        val signRight = LayoutBoundingBox(580, 870, 940, 940, LayoutCategory.PARAGRAPH, 0.95f)
        val ordered = DocxLayoutGeometry.orderMultiColumnBands(
            listOf(topLeftTitle, topRightTitle, tableBarrier, amountLeft, signRight),
            pageWidth = 1000,
            pageHeight = 1400
        )
        assertEquals(listOf(topLeftTitle, topRightTitle, tableBarrier, amountLeft, signRight), ordered)
        assertEquals("Narrow left title must stay column 0", 0, topLeftTitle.columnIndex)
        assertEquals("Narrow right letterhead beside title must stay column 1 (not tailBand!)", 1, topRightTitle.columnIndex)

        // 4. Multi-pass voter must NOT replace a 15-char GSTIN with a shorter truncated high-conf prefix
        val primaryGstin = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    "GST Registration No: 27AABPG2211L1Z4",
                    rect(60, 300, 620, 335),
                    confidence = 0.72f,
                    words = listOf(
                        OcrWordData("GST", rect(60, 300, 120, 335), 0.92f),
                        OcrWordData("Registration", rect(130, 300, 310, 335), 0.90f),
                        OcrWordData("No:", rect(320, 300, 370, 335), 0.90f),
                        OcrWordData("27AABPG2211L1Z4", rect(380, 300, 620, 335), 0.68f)
                    )
                )
            ),
            boundingBox = rect(60, 300, 620, 335)
        )
        val truncatedVariant = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    "GST Registration No: 27AABPG221",
                    rect(60, 300, 540, 335),
                    confidence = 0.95f,
                    words = listOf(
                        OcrWordData("GST", rect(60, 300, 120, 335), 0.96f),
                        OcrWordData("Registration", rect(130, 300, 310, 335), 0.96f),
                        OcrWordData("No:", rect(320, 300, 370, 335), 0.96f),
                        OcrWordData("27AABPG221", rect(380, 300, 540, 335), 0.96f)
                    )
                )
            ),
            boundingBox = rect(60, 300, 540, 335)
        )
        val voted = com.example.scanocr.ocr.MlKitMultiPassVoter.fuseVariantIntoPrimary(listOf(primaryGstin), listOf(truncatedVariant))
        assertEquals("Truncated GSTIN prefix must NEVER overwrite full 15-char GSTIN", "GST Registration No: 27AABPG2211L1Z4", voted.blocks[0].lines[0].text)
    }

    @Test
    fun testTesseractVotingMathGuardsWhitelistsAndTableCellBoxes() {
        // 1. Option 4 voting: accept cleaner high-confidence Tesseract upgrade over weak ML Kit line
        assertTrue(
            "Clean high-conf Tesseract reading must upgrade weak ML Kit line",
            com.example.scanocr.ocr.TesseractVotingMath.shouldAcceptTesseractLineUpgrade(
                mlText = "Paymont Transactian iD:",
                mlConf = 0.62f,
                tessText = "Payment Transaction ID:",
                tessConf = 0.94f,
                isIndicPrimary = false
            )
        )
        // Must reject truncation dropping '/' or digits
        assertFalse(
            "Tesseract reading dropping '/' must be rejected",
            com.example.scanocr.ocr.TesseractVotingMath.shouldAcceptTesseractLineUpgrade(
                mlText = "9/29 Motilal Nehru Road",
                mlConf = 0.72f,
                tessText = "29 Motilal Nehru Road",
                tessConf = 0.96f,
                isIndicPrimary = false
            )
        )
        assertFalse(
            "Tesseract reading truncating GSTIN must be rejected",
            com.example.scanocr.ocr.TesseractVotingMath.shouldAcceptTesseractLineUpgrade(
                mlText = "GST Registration No: 27AABPG2211L1Z4",
                mlConf = 0.70f,
                tessText = "GST Registration No: 27AABPG221",
                tessConf = 0.95f,
                isIndicPrimary = false
            )
        )
        // Must reject Latin-only garbage replacing genuine Devanagari prose
        assertFalse(
            "Cross-script Latin hallucination must NOT replace Hindi line",
            com.example.scanocr.ocr.TesseractVotingMath.shouldAcceptTesseractLineUpgrade(
                mlText = "माननीय उच्च न्यायालय इलाहाबाद",
                mlConf = 0.64f,
                tessText = "HHH IIIII LLLL",
                tessConf = 0.90f,
                isIndicPrimary = true
            )
        )

        // 2. Stage 5B numeric/alphanumeric whitelist builder
        val numWl = com.example.scanocr.ocr.TesseractVotingMath.buildNumericWhitelistForToken("1,522.86")
        assertNotNull(numWl)
        assertTrue(numWl!!.contains("0123456789") && !numWl.contains("A"))
        val gstWl = com.example.scanocr.ocr.TesseractVotingMath.buildNumericWhitelistForToken("27AABPG2211L1Z4")
        assertNotNull(gstWl)
        assertTrue(gstWl!!.contains("ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
        assertNull(
            "Devanagari token should not use ASCII-only whitelist",
            com.example.scanocr.ocr.TesseractVotingMath.buildNumericWhitelistForToken("दिनांक")
        )

        // 3. Option 2 per-table-cell crop generator must respect horizontal & vertical cellMerges
        val grid = com.example.scanocr.conversion.RuledTableGrid(
            left = 0, top = 0, right = 600, bottom = 300,
            horizontalYs = listOf(0, 100, 200, 300),
            verticalXs = listOf(0, 200, 400, 600),
            cellMerges = listOf(
                com.example.scanocr.conversion.CellMergeSpan(row = 2, col = 0, colSpan = 2, rowSpan = 1)
            )
        )
        val cells = com.example.scanocr.ocr.TesseractVotingMath.computeTableCellBoxes(grid, insetPx = 4)
        // 3x3 grid = 9 sub-cells minus 1 covered by colSpan=2 merge on row 2 -> 8 intact cells!
        assertEquals(8, cells.size)
        val mergedCell = cells.first { it.top >= 200 && it.left < 50 }
        assertEquals(396, mergedCell.right)

        // 4. ProcessingEngine must expose all 3 distinct modes (ML_KIT Hybrid, TESSERACT Pure, AI VLM)
        val modes = com.example.scanocr.ai.ProcessingEngine.entries
        assertEquals(3, modes.size)
        assertTrue(modes.contains(com.example.scanocr.ai.ProcessingEngine.TESSERACT))
    }
}
