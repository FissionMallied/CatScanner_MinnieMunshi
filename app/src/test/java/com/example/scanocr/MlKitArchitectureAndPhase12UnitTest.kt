package com.example.scanocr

import android.graphics.Rect
import com.example.scanocr.conversion.CellMergeSpan
import com.example.scanocr.conversion.DocxLayoutGeometry
import com.example.scanocr.conversion.HindiLexicon
import com.example.scanocr.conversion.IndicOrthographicCorrector
import com.example.scanocr.conversion.LayoutBoundingBox
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.OoxmlStyleHelper
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.RuledTableGrid
import com.example.scanocr.conversion.TextLineBox
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.OcrWordData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.MlKitGeometryMath
import com.example.scanocr.ocr.MlKitMultiPassVoter
import com.example.scanocr.ocr.OcrEngineSource
import com.example.scanocr.ocr.TranslationGlossaryAndMasker
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.usermodel.ParagraphAlignment
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Comprehensive unit test suite verifying the **New Google ML Kit OCR Architecture** and all
 * **Phase 1 & Phase 2** upgrades (Format Accuracy, Handwriting/Bad-Scan ML Kit Multi-Pass,
 * Maps/Figures, and Strictly Non-AI ML Kit Translation).
 */
class MlKitArchitectureAndPhase12UnitTest {

    // On host JVM unit tests with unitTests.isReturnDefaultValues=true, android.graphics.Rect(l,t,r,b)
    // constructor is a no-op stub while its public int fields are real — set fields directly for JVM fidelity.
    private fun jvmRect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    @Test
    fun testMlKitWeightedMedianSkewAngleIgnoresShortOutliersAndStamps() {
        val pageW = 2000
        val samples = listOf(
            Pair(3.2f, 1400),
            Pair(3.4f, 1500),
            Pair(3.1f, 1300),
            Pair(-16.5f, 120), // Narrow rubber stamp outlier (< 12% width) -> ignored
            Pair(3.3f, 1250)
        )
        val skew = MlKitGeometryMath.computeWeightedMedianSkewAngle(samples, pageW)
        assertTrue("Expected ~3.2..3.4 deg weighted median skew, got $skew", skew in 3.0f..3.5f)

        // Tiny negligible skew (< 0.8 deg) snaps cleanly to 0
        val straight = listOf(Pair(0.3f, 1500), Pair(-0.2f, 1400), Pair(0.4f, 1350))
        assertEquals(0f, MlKitGeometryMath.computeWeightedMedianSkewAngle(straight, pageW), 0.001f)
    }

    @Test
    fun testTiltImmuneOrientedFontHeightAndLegalLandscapeCalibration() {
        // Simulate a 1800px wide, 36px tall body line tilted by 4 degrees clockwise
        val theta = Math.toRadians(4.0)
        val w = 1800.0
        val h = 36.0
        val x0 = 100
        val y0 = 300
        val x1 = x0 + (w * cos(theta)).roundToInt()
        val y1 = y0 + (w * sin(theta)).roundToInt()
        val x3 = x0 - (h * sin(theta)).roundToInt()
        val y3 = y0 + (h * cos(theta)).roundToInt()
        val x2 = x1 - (h * sin(theta)).roundToInt()
        val y2 = y1 + (h * cos(theta)).roundToInt()

        val axisAlignedBloatH = maxOf(y0, y1, y2, y3) - minOf(y0, y1, y2, y3)
        val orientedH = TypographyEstimator.orientedHeightFromCorners(x0, y0, x1, y1, x2, y2, x3, y3)
        assertTrue("Axis-aligned box bloats massively to >140px ($axisAlignedBloatH)", axisAlignedBloatH > 140)
        assertEquals("Oriented cornerPoints height stays exact ~36px!", 36.0f, orientedH, 1.5f)

        // Landscape 842pt page scales wider than portrait 595pt at same pixel width
        val ptPortrait = TypographyEstimator.estimateBodyPt(36f, pageWidthPx = 2000, devanagariShare = 0f, pageWidthPt = 595f)
        val ptLandscape = TypographyEstimator.estimateBodyPt(36f, pageWidthPx = 2000, devanagariShare = 0f, pageWidthPt = 842f)
        assertTrue("Landscape pt ($ptLandscape) must exceed portrait pt ($ptPortrait)", ptLandscape > ptPortrait + 2.0f)
    }

    @Test
    fun testPrintableFrameCenteringFixesUnevenScanMargins() {
        // Scan shifted heavily to the right (content sits between x=400 and x=1900 on a 2000px image -> center=1150, NOT 1000!)
        val lefts = listOf(400, 405, 410, 402, 408, 900)
        val rights = listOf(1890, 1900, 1895, 1902, 1885, 1400)
        val frame = TypographyEstimator.computePrintableFrame(lefts, rights, pageWidthPx = 2000)
        assertEquals(1150f, frame.frameCenter, 30f)

        // Title spanning 900..1400 (midpoint 1150) is CENTER relative to PrintableFrame (even though 1150 is far from raw 1000!)
        val align = MlKitGeometryMath.classifyAlignmentRelativeToFrame(
            blockLeft = 900,
            blockRight = 1400,
            frame = frame,
            isJustified = false
        )
        assertEquals(TextAlignmentType.CENTER, align)
    }

    @Test
    fun testMlKitBilingualFusionAndInPlaceMultiPassVotingPreserveBlockStructure() {
        val indicPrimary = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData("WRIT PETIT10N NO 19418", jvmRect(200, 80, 900, 120), confidence = 0.61f),
                    OcrLineData("माननीय उच्च न्यायालय इलाहाबाद", jvmRect(200, 140, 900, 180), confidence = 0.94f)
                ),
                boundingBox = jvmRect(200, 80, 900, 180),
                alignment = TextAlignmentType.CENTER,
                isHeading = true,
                fontSizePt = 15
            ),
            OcrBlockData(
                lines = listOf(
                    OcrLineData("अपर Tजला TETकTरT", jvmRect(100, 300, 750, 340), confidence = 0.48f)
                ),
                boundingBox = jvmRect(100, 300, 750, 340),
                alignment = TextAlignmentType.LEFT,
                fontSizePt = 11
            )
        )

        // 1. Zero-cost bilingual ML Kit Latin fusion upgrades the English writ header while leaving Hindi intact
        val latinPass = listOf(
            OcrBlockData(
                lines = listOf(OcrLineData("WRIT PETITION NO. 19418", jvmRect(200, 80, 900, 120), confidence = 0.96f)),
                boundingBox = jvmRect(200, 80, 900, 120)
            )
        )
        val bilingual = MlKitMultiPassVoter.fuseBilingualLatinIntoIndic(indicPrimary, latinPass)
        assertEquals(1, bilingual.upgradedLineCount)
        assertEquals("WRIT PETITION NO. 19418", bilingual.blocks[0].lines[0].text)
        assertEquals(OcrEngineSource.ML_KIT_BILINGUAL, bilingual.blocks[0].lines[0].engineSource)
        assertEquals("माननीय उच्च न्यायालय इलाहाबाद", bilingual.blocks[0].lines[1].text)

        // 2. Multi-variant ML Kit voting upgrades weak line IN-PLACE with ZERO extra blocks (no text boxes!)
        val variantB = listOf(
            OcrBlockData(
                lines = listOf(OcrLineData("अपर जिलाधिकारी महोदय", jvmRect(102, 298, 748, 342), confidence = 0.91f)),
                boundingBox = jvmRect(102, 298, 748, 342)
            )
        )
        val voted = MlKitMultiPassVoter.fuseVariantIntoPrimary(bilingual.blocks, variantB)
        assertEquals("Block count must remain unchanged (no fragmented text boxes)", 2, voted.blocks.size)
        assertEquals(1, voted.upgradedLineCount)
        assertEquals("अपर जिलाधिकारी महोदय", voted.blocks[1].lines[0].text)
        assertEquals(OcrEngineSource.ML_KIT_MULTI_PASS, voted.blocks[1].lines[0].engineSource)
    }

    @Test
    fun testExpandedOfflineLexiconWordConfidenceGatingAndDehyphenation() {
        // Offline frequency dictionary + regular inflections should load thousands of valid Devanagari forms
        assertTrue("Expected > 5000 valid Devanagari forms, got ${HindiLexicon.size()}", HindiLexicon.size() > 5000)
        assertTrue(HindiLexicon.contains("अधिशासी"))
        assertTrue(HindiLexicon.contains("सातबारा"))
        assertTrue(HindiLexicon.lexiconHitRate("माननीय उच्च न्यायालय इलाहाबाद आदेश") >= 0.8f)

        // Per-word confidence gating: low-confidence blurry word gets fixed while high-confidence word in SAME line stays untouched!
        val words = listOf(
            OcrWordData("बिकास", confidence = 0.96f), // High confidence (e.g., proper name "Bikas") -> MUST NOT rewrite!
            OcrWordData("बिभाग", confidence = 0.58f), // Low confidence OCR twin -> rewritten to "विभाग"!
            OcrWordData("द्वारा", confidence = 0.95f)
        )
        val (repairedLine, _) = IndicOrthographicCorrector.correctWords(words, fallbackLineConfidence = 0.70f)
        assertEquals("बिकास विभाग द्वारा", repairedLine)

        // De-hyphenation across wrapped lines
        assertEquals("प्रशासन द्वारा", IndicOrthographicCorrector.rejoinLineWrapHyphens("प्रशा-\nसन द्वारा"))
    }

    @Test
    fun testMergedCellResolverAndRichOoxmlTableGeneration() {
        // 3x3 ruled grid where:
        // - Row 0 merges Col 0 + Col 1 horizontally (colSpan = 2)
        // - Col 2 merges Row 1 + Row 2 vertically (rowSpan = 2)
        val hasV = arrayOf(
            booleanArrayOf(false, true), // Row 0: no divider between col 0 & 1
            booleanArrayOf(true, true),
            booleanArrayOf(true, true)
        )
        val hasH = arrayOf(
            booleanArrayOf(true, true, true),  // Between row 0 & 1
            booleanArrayOf(true, true, false)  // Between row 1 & 2: col 2 open vertically!
        )
        val spans = DocxLayoutGeometry.computeMergedCellSpans(3, 3, hasV, hasH)
        assertTrue("Should detect horizontal span (0,0,colSpan=2)", spans.contains(CellMergeSpan(0, 0, colSpan = 2, rowSpan = 1)))
        assertTrue("Should detect vertical span (1,2,rowSpan=2)", spans.contains(CellMergeSpan(1, 2, colSpan = 1, rowSpan = 2)))

        // Verify full OOXML cell properties & table cell padding XML
        val doc = XWPFDocument()
        val tbl = doc.createTable(3, 3)
        OoxmlStyleHelper.applyTableCellMargins(tbl, 60, 60, 100, 100)
        OoxmlStyleHelper.applyTableRowProperties(tbl.getRow(0), cantSplit = true, repeatHeader = true)
        OoxmlStyleHelper.applyCellProperties(tbl.getRow(0).getCell(0), colSpan = 2)
        OoxmlStyleHelper.applyCellProperties(tbl.getRow(1).getCell(2), vMerge = STMerge.RESTART)
        OoxmlStyleHelper.applyCellProperties(tbl.getRow(2).getCell(2), vMerge = STMerge.CONTINUE)

        assertTrue("Table cell margins must be set", tbl.ctTbl.tblPr.isSetTblCellMar)
        assertTrue("Header row must repeat", tbl.getRow(0).isRepeatHeader)
        assertTrue("Row must not split across pages", tbl.getRow(0).isCantSplitRow)
        assertEquals(BigInteger.valueOf(2L), tbl.getRow(0).getCell(0).ctTc.tcPr.gridSpan.`val`)
        assertEquals(STMerge.RESTART, tbl.getRow(1).getCell(2).ctTc.tcPr.vMerge.`val`)
        assertEquals(STMerge.CONTINUE, tbl.getRow(2).getCell(2).ctTc.tcPr.vMerge.`val`)
        doc.close()
    }

    @Test
    fun testFigureInteriorOcrBlocksAreSuppressedWhileMapCaptionStaysEditable() {
        // Page with a Site Map figure at y=250..850, an interior street label inside the map at y=500..540,
        // and an editable caption directly beneath the map at y=870..910
        val page = ScannedPageData(
            bitmap = null,
            imagePath = null,
            ocrText = "नजरी नक्शा\nमुख्य सड़क\nनजरी नक्शा स्थल मानचित्र",
            ocrBlocks = listOf(
                OcrBlockData(
                    lines = listOf(OcrLineData("आदेश विवरण", jvmRect(120, 100, 600, 140), isTitleOrHeading = true)),
                    boundingBox = jvmRect(120, 100, 600, 140),
                    alignment = TextAlignmentType.CENTER,
                    isHeading = true,
                    fontSizePt = 16,
                    inkColorHex = null // Black ink scan -> must NOT turn synthetic blue!
                ),
                OcrBlockData(
                    lines = listOf(OcrLineData("मुख्य सड़क उत्तर दिशा", jvmRect(300, 500, 650, 540))),
                    boundingBox = jvmRect(300, 500, 650, 540),
                    alignment = TextAlignmentType.LEFT,
                    fontSizePt = 10
                ),
                OcrBlockData(
                    lines = listOf(OcrLineData("नजरी नक्शा - स्थल मानचित्र", jvmRect(250, 870, 750, 910))),
                    boundingBox = jvmRect(250, 870, 750, 910),
                    alignment = TextAlignmentType.CENTER,
                    fontSizePt = 11
                )
            ),
            embeddedFigureRects = listOf(jvmRect(150, 250, 850, 850)),
            detectedLanguage = "Hindi"
        )

        val tempFile = File.createTempFile("test_map_dedup_", ".docx")
        try {
            assertTrue(PdfLayoutReconstructor().reconstructToDocx(listOf(page), tempFile))
            XWPFDocument(FileInputStream(tempFile)).use { doc ->
                val fullText = doc.paragraphs.joinToString("\n") { it.text }
                assertTrue("Title must be preserved", fullText.contains("आदेश विवरण"))
                assertTrue("Map caption must remain editable", fullText.contains("नजरी नक्शा"))
                assertFalse("Interior map label must NOT leak as duplicate orphan prose!", fullText.contains("मुख्य सड़क उत्तर दिशा"))

                // Heading must keep authentic black color (null/auto), not synthetic blue 0D47A1!
                val titleRun = doc.paragraphs.first { it.text.contains("आदेश विवरण") }.runs.first()
                assertNull("Black-ink legal heading must not be forced blue", titleRun.color)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testNonAiGlossaryProtectedTokenMaskingAndIndicPivotChunking() {
        // 1. Hindi -> English: masks case number, date, currency & legal phrases deterministically (ZERO AI!)
        val src = "याची द्वारा रिट सं. 19418/2024 दिनांक 12.05.2024 को प्रतिशपथ पत्र एवं रु. 50,000/- जमा किया गया।"
        val masked = TranslationGlossaryAndMasker.prepareForMlKitTranslation(src, "hi", "en")
        assertTrue("Date must be masked", !masked.maskedText.contains("12.05.2024"))
        assertTrue("Case number must be masked", !masked.maskedText.contains("19418/2024"))
        assertTrue("Currency must be masked", !masked.maskedText.contains("50,000"))
        assertTrue("Glossary term must be masked", !masked.maskedText.contains("प्रतिशपथ पत्र"))

        // Simulate ML Kit Translate even slightly lowercasing & adding spaces around placeholders!
        val simulatedMlKit = masked.maskedText
            .replace("ZXN0XZ", "zx n 0 xz")
            .replace("याची", "Petitioner")
            .replace("द्वारा", "by")
            .replace("को", "on")
            .replace("एवं", "and")
            .replace("जमा किया गया।", "was deposited.")

        val restored = TranslationGlossaryAndMasker.restoreAfterMlKitTranslation(simulatedMlKit, masked, "en")
        assertTrue("Case number restored verbatim: $restored", restored.contains("19418/2024"))
        assertTrue("Date restored verbatim: $restored", restored.contains("12.05.2024"))
        assertTrue("Currency normalized & preserved: $restored", restored.contains("Rs. 50,000/-"))
        assertTrue("Legal glossary restored: $restored", restored.contains("Counter Affidavit"))

        // 2. Indic <-> Indic pivot uses shorter chunk limit (200 chars) & protects shared Tatsama terms
        assertEquals(200, TranslationGlossaryAndMasker.recommendedChunkChars("hi", "mr"))
        assertEquals(360, TranslationGlossaryAndMasker.recommendedChunkChars("hi", "en"))
        val pivotMasked = TranslationGlossaryAndMasker.prepareForMlKitTranslation("माननीय उच्च न्यायालय आदेश", "hi", "mr")
        assertTrue(pivotMasked.slotRestorations.values.contains("उच्च न्यायालय"))
    }

    @Test
    fun testLayoutFirstPdfTranslationPreservesVerticalColumnTablesAndMapLegends() = runBlocking {
        // CRITICAL BUG #4 REGRESSION TEST:
        // ML Kit often groups each column of a table into one vertical OcrBlockData (Row 0, Row 1, Row 2 stacked).
        // Layout-first translation MUST translate cell-by-cell and preserve ALL 3 rows x 2 columns!
        val col0Block = OcrBlockData(
            lines = listOf(
                OcrLineData("क्र.सं.", jvmRect(60, 120, 180, 155)),
                OcrLineData("1", jvmRect(65, 200, 120, 235)),
                OcrLineData("2", jvmRect(65, 280, 120, 315))
            ),
            boundingBox = jvmRect(60, 120, 180, 315)
        )
        val col1Block = OcrBlockData(
            lines = listOf(
                OcrLineData("विवरण", jvmRect(320, 120, 750, 155)),
                OcrLineData("प्रतिशपथ पत्र", jvmRect(320, 200, 750, 235)),
                OcrLineData("नजरी नक्शा", jvmRect(320, 280, 750, 315))
            ),
            boundingBox = jvmRect(320, 120, 750, 315)
        )
        val mapInteriorBlock = OcrBlockData(
            lines = listOf(OcrLineData("मुख्य मार्ग", jvmRect(350, 620, 580, 660))),
            boundingBox = jvmRect(350, 620, 580, 660)
        )

        val ruledGrid = RuledTableGrid(
            left = 40, top = 100, right = 800, bottom = 340,
            horizontalYs = listOf(100, 180, 260, 340),
            verticalXs = listOf(40, 250, 800),
            hasVisibleBorders = true
        )
        val layoutBoxes = listOf(
            LayoutBoundingBox(40, 100, 800, 340, LayoutCategory.TABLE),
            LayoutBoundingBox(150, 500, 850, 900, LayoutCategory.FIGURE)
        )

        val mockDict = mapOf(
            "क्र.सं." to "Sr. No.",
            "विवरण" to "Description",
            "प्रतिशपथ पत्र" to "Counter Affidavit",
            "नजरी नक्शा" to "Site Map",
            "मुख्य मार्ग" to "Main Road"
        )

        val translated = TranslationGlossaryAndMasker.translatePagePreservingLayout(
            ocrBlocks = listOf(col0Block, col1Block, mapInteriorBlock),
            layoutBoxes = layoutBoxes,
            ruledGrids = listOf(ruledGrid),
            pageWidth = 1000,
            pageSourceLangCode = "hi",
            targetLangCode = "en"
        ) { chunk, _ -> mockDict[chunk.trim()] ?: chunk }

        // Table must keep all 6 distinct translated cell lines (NOT collapsed into 2 single-line vertical blocks!)
        val tableBlock = translated.translatedBlocks.single()
        assertEquals("All 3x2 table cells must remain distinct lines", 6, tableBlock.lines.size)
        val texts = tableBlock.lines.map { it.text }
        assertTrue(texts.contains("Sr. No."))
        assertTrue(texts.contains("Counter Affidavit"))
        assertTrue(texts.contains("Site Map"))

        // Map interior label must NOT appear as body block, AND must produce a translated map legend!
        assertFalse(texts.contains("Main Road"))
        assertEquals("Map Labels (Translated): Main Road", translated.figureTranslatedLegends[0])
    }

    @Test
    fun testListClausePrefixNumericCellAndLinePitchHelpers() {
        val clause = DocxLayoutGeometry.detectListOrClausePrefix("(क) वादी का कथन")
        assertNotNull(clause)
        assertEquals("(क)", clause!!.marker)
        assertEquals("वादी का कथन", clause.body)

        val num = DocxLayoutGeometry.detectListOrClausePrefix("12. आदेश का अनुपालन")
        assertNotNull(num)
        assertEquals("12.", num!!.marker)

        assertTrue(DocxLayoutGeometry.isNumericOrCurrencyCell("₹1,250.00"))
        assertTrue(DocxLayoutGeometry.isNumericOrCurrencyCell("5000/-"))
        assertTrue(DocxLayoutGeometry.isNumericOrCurrencyCell("12/05/2024"))
        assertFalse(DocxLayoutGeometry.isNumericOrCurrencyCell("अधिशासी अधिकारी"))

        assertTrue(DocxLayoutGeometry.isMapOrFigureCaptionLine("नजरी नक्शा - ग्राम फतेहगढ़"))
        assertTrue(DocxLayoutGeometry.isMapOrFigureCaptionLine("Figure 2: Site Plan"))
        assertFalse(DocxLayoutGeometry.isMapOrFigureCaptionLine("अपील स्वीकार की जाती है"))
    }
}
