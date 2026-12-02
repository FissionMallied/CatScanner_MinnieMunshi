package com.example.scanocr

import android.graphics.Rect
import com.example.scanocr.ai.AiInferenceService
import com.example.scanocr.conversion.DocLayoutYoloPostProcessor
import com.example.scanocr.conversion.DocxLayoutGeometry
import com.example.scanocr.conversion.HindiLexicon
import com.example.scanocr.conversion.LayoutBoundingBox
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.LetterboxTransform
import com.example.scanocr.conversion.PageLayoutModel
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.PdfPageGraphicsMetadata
import com.example.scanocr.conversion.RuledTableGrid
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.OcrWordData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.BoxBounds
import com.example.scanocr.ocr.CropEscalationPlanner
import com.example.scanocr.ocr.MlKitMultiPassVoter
import com.example.scanocr.ocr.OcrEngineSource
import com.example.scanocr.ocr.OcrLineCandidate
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation
import java.io.File
import java.io.FileInputStream

/**
 * Comprehensive verification suite for Phase 3 (`DocLayout-YOLO` ONNX), code cleanup,
 * unified architecture (`PageLayoutModel`), ML Kit OCR & Word format accuracy upgrades,
 * and AI Mode layout-aware escalation & non-destructive VLM acceptance.
 */
class Phase3AndArchitectureUnitTest {

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    // -------------------------------------------------------------------------
    // 1. Phase 3: DocLayout-YOLO ONNX Post-Processing & Letterbox Geometry
    // -------------------------------------------------------------------------

    @Test
    fun testDocLayoutYoloLetterboxForwardAndInverseAccuracy() {
        // Portrait 1000 x 2000 image into 1024 x 1024 YOLO input -> scale = 0.512, padX = 256, padY = 0
        val tf = LetterboxTransform.compute(origW = 1000, origH = 2000, inputW = 1024, inputH = 1024)
        assertEquals(0.512f, tf.scale, 0.001f)
        assertEquals(256f, tf.padX, 0.5f)
        assertEquals(0f, tf.padY, 0.5f)

        // Box at original (100, 400, 900, 1200) -> input (256+51.2, 204.8, 256+460.8, 614.4)
        val unproj = tf.unprojectBox(307.2f, 204.8f, 716.8f, 614.4f, origW = 1000, origH = 2000)
        assertNotNull(unproj)
        assertEquals(100, unproj!!.left)
        assertEquals(400, unproj.top)
        assertEquals(900, unproj.right)
        assertEquals(1200, unproj.bottom)
    }

    @Test
    fun testDocLayoutYoloDecodesYoloV10SixColumnAndMapsAllDocStructClasses() {
        val tf = LetterboxTransform.compute(origW = 1024, origH = 1024, inputW = 1024, inputH = 1024)
        val rows = arrayOf(
            floatArrayOf(100f, 20f, 900f, 70f, 0.85f, 2f),   // class 2 (abandon) in top 11% -> HEADER
            floatArrayOf(100f, 120f, 900f, 200f, 0.92f, 0f), // class 0 -> TITLE
            floatArrayOf(100f, 240f, 900f, 480f, 0.88f, 5f), // class 5 -> TABLE
            floatArrayOf(100f, 520f, 700f, 820f, 0.81f, 3f), // class 3 -> FIGURE
            floatArrayOf(120f, 830f, 680f, 870f, 0.79f, 4f), // class 4 -> CAPTION
            floatArrayOf(40f, 500f, 80f, 560f, 0.70f, 2f),   // class 2 (abandon) mid-page -> DROPPED
            floatArrayOf(400f, 950f, 600f, 1000f, 0.80f, 2f) // class 2 (abandon) bottom 11% -> FOOTER
        )
        val boxes = DocLayoutYoloPostProcessor.decodeSixColumnDetections(rows, tf, 1024, 1024)
        assertEquals(6, boxes.size)
        val cats = boxes.map { it.category }.toSet()
        assertTrue(LayoutCategory.HEADER in cats)
        assertTrue(LayoutCategory.TITLE in cats)
        assertTrue(LayoutCategory.TABLE in cats)
        assertTrue(LayoutCategory.FIGURE in cats)
        assertTrue(LayoutCategory.CAPTION in cats)
        assertTrue(LayoutCategory.FOOTER in cats)
    }

    @Test
    fun testDocLayoutYoloDecodesTransposedAnchorsAndSuppressesDuplicatesViaNms() {
        val tf = LetterboxTransform.compute(origW = 1024, origH = 1024, inputW = 1024, inputH = 1024)
        // [14, 3]: 3 anchors where anchor 0 and anchor 1 heavily overlap as TABLE (class 5 -> ch 9)
        val channels = Array(14) { FloatArray(3) }
        // Anchor 0: TABLE (high conf 0.91) centered at (500, 400), size 600x300
        channels[0][0] = 500f; channels[1][0] = 400f; channels[2][0] = 600f; channels[3][0] = 300f; channels[4 + 5][0] = 0.91f
        // Anchor 1: Overlapping duplicate TABLE (lower conf 0.65)
        channels[0][1] = 510f; channels[1][1] = 405f; channels[2][1] = 590f; channels[3][1] = 295f; channels[4 + 5][1] = 0.65f
        // Anchor 2: Distinct FIGURE (class 3 -> ch 7, conf 0.84)
        channels[0][2] = 500f; channels[1][2] = 800f; channels[2][2] = 400f; channels[3][2] = 240f; channels[4 + 3][2] = 0.84f

        val decoded = DocLayoutYoloPostProcessor.decodeTransposedYoloAnchors(channels, tf, 1024, 1024)
        assertEquals("Class-aware NMS must collapse duplicate TABLE anchor", 2, decoded.size)
        assertEquals(1, decoded.count { it.category == LayoutCategory.TABLE })
        assertEquals(1, decoded.count { it.category == LayoutCategory.FIGURE })
        assertEquals(0.91f, decoded.first { it.category == LayoutCategory.TABLE }.confidence, 0.001f)
    }

    // -------------------------------------------------------------------------
    // 2. Cleanup & Lexicon: Zero Duplicates, SymSpell & Legal Bigram Context
    // -------------------------------------------------------------------------

    @Test
    fun testDevanagariLexiconAssetHasZeroDuplicatesAndNoDoubledMatraTypos() {
        val assetFile = File("src/main/assets/lexicon/devanagari_lexicon.txt")
        assertTrue("Expected devanagari_lexicon.txt at ${assetFile.absolutePath}", assetFile.exists())
        val words = assetFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        assertTrue("Lexicon should contain > 10,000 words", words.size >= 10_000)
        assertEquals("Lexicon must contain ZERO duplicate words", words.size, words.toSet().size)
        assertFalse("Doubled aa-matra typo must be fixed", words.any { it.contains("\u093E\u093E") })
        assertFalse("Doubled e-matra typo must be fixed", words.any { it.contains("\u0947\u0947") })
        assertTrue("Clean word रोजगार must be present", "रोजगार" in words)
        assertTrue("Clean word हमेशा must be present", "हमेशा" in words)
    }

    @Test
    fun testHindiLexiconBigramContextDisambiguationFixesConfusedLegalWords() {
        assertEquals(
            "न्यायालय",
            HindiLexicon.disambiguateWithBigramContext(
                prevWord = "उच्च",
                candidate = "ध्यायालय",
                nextWord = null,
                confidence = 0.72f
            )
        )
        assertEquals(
            "पत्र",
            HindiLexicon.disambiguateWithBigramContext(
                prevWord = "प्रतिशपथ",
                candidate = "यत्र",
                nextWord = null,
                confidence = 0.70f
            )
        )
    }

    // -------------------------------------------------------------------------
    // 3. ML Kit Mode OCR Upgrades: Per-Word Voting, Missed-Line Recovery & Mixed Bilingual Fusion
    // -------------------------------------------------------------------------

    @Test
    fun testMlKitMultiPassPerWordVotingCombinesCrispWordsAcrossPassesAndRecoversMissedLines() {
        // Primary Pass 1: crisp first word "आदेश", garbled second word "फदह"; MISSES faint line at y=300
        val primaryBlock = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "आदेश फदह",
                    boundingBox = rect(100, 100, 600, 150),
                    confidence = 0.74f,
                    words = listOf(
                        OcrWordData("आदेश", rect(100, 100, 300, 150), 0.96f),
                        OcrWordData("फदह", rect(320, 100, 600, 150), 0.45f)
                    )
                )
            ),
            boundingBox = rect(100, 100, 600, 150)
        )

        // Variant B Pass: slightly weaker first word "आदश", crisp second word "पत्र", PLUS recovers missed faint line!
        val variantBlocks = listOf(
            OcrBlockData(
                lines = listOf(
                    OcrLineData(
                        text = "आदश पत्र",
                        boundingBox = rect(100, 102, 600, 148),
                        confidence = 0.72f,
                        words = listOf(
                            OcrWordData("आदश", rect(100, 102, 300, 148), 0.55f),
                            OcrWordData("पत्र", rect(320, 102, 600, 148), 0.94f)
                        )
                    )
                ),
                boundingBox = rect(100, 102, 600, 148)
            ),
            OcrBlockData(
                lines = listOf(
                    OcrLineData(
                        text = "दिनांक 12/05/2024",
                        boundingBox = rect(100, 300, 520, 345),
                        confidence = 0.90f
                    )
                ),
                boundingBox = rect(100, 300, 520, 345)
            )
        )

        val fused = MlKitMultiPassVoter.fuseVariantIntoPrimary(listOf(primaryBlock), variantBlocks)
        assertEquals("Per-word vote should combine Pass 1 'आदेश' + Variant B 'पत्र'", "आदेश पत्र", fused.blocks[0].lines[0].text)
        assertEquals("Missed faint line at y=300 must be recovered", 1, fused.recoveredMissedLineCount)
        assertEquals(2, fused.blocks.size)
        assertEquals("दिनांक 12/05/2024", fused.blocks[1].lines[0].text)
    }

    @Test
    fun testWordLevelBilingualFusionUpgradesEnglishTokenInsideHindiLine() {
        val indicBlock = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "खसरा नं. WR1T",
                    boundingBox = rect(100, 200, 700, 250),
                    confidence = 0.80f,
                    words = listOf(
                        OcrWordData("खसरा", rect(100, 200, 260, 250), 0.95f),
                        OcrWordData("नं.", rect(270, 200, 350, 250), 0.92f),
                        OcrWordData("WR1T", rect(370, 200, 700, 250), 0.52f)
                    )
                )
            ),
            boundingBox = rect(100, 200, 700, 250)
        )
        val latinBlock = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "khasra no WRIT",
                    boundingBox = rect(100, 200, 700, 250),
                    confidence = 0.88f,
                    words = listOf(
                        OcrWordData("khasra", rect(100, 200, 260, 250), 0.60f),
                        OcrWordData("no", rect(270, 200, 350, 250), 0.60f),
                        OcrWordData("WRIT", rect(370, 200, 700, 250), 0.97f)
                    )
                )
            ),
            boundingBox = rect(100, 200, 700, 250)
        )

        val fused = MlKitMultiPassVoter.fuseBilingualLatinIntoIndic(listOf(indicBlock), listOf(latinBlock))
        assertEquals("Word-level bilingual fusion must keep Hindi words & fix English token", "खसरा नं. WRIT", fused.blocks[0].lines[0].text)
        assertEquals(1, fused.upgradedLineCount)
    }

    // -------------------------------------------------------------------------
    // 4. AI Mode Safety: Layout-Aware Escalation & Non-Destructive VLM Acceptance
    // -------------------------------------------------------------------------

    @Test
    fun testCropEscalationPlannerNeverMergesTableColumnsAndSkipsFigureInteriors() {
        val ruledGrid = RuledTableGrid(
            left = 100, top = 400, right = 1200, bottom = 700,
            horizontalYs = listOf(400, 550, 700),
            verticalXs = listOf(100, 650, 1200)
        )
        val figureBox = LayoutBoundingBox(left = 100, top = 900, right = 1100, bottom = 1500, category = LayoutCategory.FIGURE, confidence = 0.95f)

        val lines = listOf(
            // Two adjacent table cells on the same visual row (left col vs right col)
            OcrLineCandidate("फदह", 0.45f, BoxBounds(130, 440, 480, 490), OcrEngineSource.ML_KIT),
            OcrLineCandidate("करियाद", 0.48f, BoxBounds(690, 440, 1080, 490), OcrEngineSource.ML_KIT),
            // Noisy label strictly inside FIGURE interior -> must be SKIPPED by VLM escalation!
            OcrLineCandidate("नक्शा ???", 0.35f, BoxBounds(300, 1100, 550, 1150), OcrEngineSource.ML_KIT)
        )

        val strips = CropEscalationPlanner.planStrips(
            lines = lines,
            pageWidth = 1600,
            pageHeight = 2200,
            figureBoxes = listOf(figureBox.toBoxBounds()),
            ruledGrids = listOf(ruledGrid)
        )
        assertEquals("Left & right table columns must stay separate strips and figure interior must be skipped", 2, strips.size)
        assertEquals(listOf(0), strips[0].lineIndices)
        assertEquals(listOf(1), strips[1].lineIndices)
    }

    @Test
    fun testApplyValidatedVlmLinesNeverBlanksTrailingLinesAndRejectsHallucinations() {
        val candidates = mutableListOf(
            OcrLineCandidate("फदह करियाद", 0.44f, BoxBounds(100, 100, 600, 145), OcrEngineSource.ML_KIT),
            OcrLineCandidate("माननीय उच्च न्यायालय इलाहाबाद", 0.93f, BoxBounds(100, 160, 700, 205), OcrEngineSource.ML_KIT),
            OcrLineCandidate("दिनांक 12/05/2024", 0.88f, BoxBounds(100, 220, 500, 265), OcrEngineSource.ML_KIT)
        )

        // VLM returns only 2 lines for a 3-line strip: line 0 is crisp fix, line 1 is garbled hallucination, line 2 omitted!
        val accepted = AiInferenceService.applyValidatedVlmLinesToStrip(
            lines = candidates,
            slotIndices = listOf(0, 1, 2),
            vlmLines = listOf("सेवा में श्रीमान", "??? ### @@@")
        )

        assertEquals(1, accepted)
        assertEquals("Handwritten line 0 should be upgraded by VLM", "सेवा में श्रीमान", candidates[0].text)
        assertEquals(OcrEngineSource.VLM_VISION, candidates[0].engineSource)
        assertEquals("Clean printed line 1 must reject garbled VLM hallucination", "माननीय उच्च न्यायालय इलाहाबाद", candidates[1].text)
        assertEquals("Omitted trailing line 2 must NEVER be blanked out!", "दिनांक 12/05/2024", candidates[2].text)
    }

    // -------------------------------------------------------------------------
    // 5. Format Accuracy: Deskewed Native Figures, Bold Lead-In Labels & Mixed Orientation Sections
    // -------------------------------------------------------------------------

    @Test
    fun testPdfPageGraphicsMetadataRotatesFigureRectsAfterDeskew() {
        val meta = PdfPageGraphicsMetadata(
            pageWidthPt = 595f,
            pageHeightPt = 842f,
            normalizedFigureBounds = listOf(floatArrayOf(0.20f, 0.20f, 0.80f, 0.60f))
        )
        val unrotated = meta.toDeskewedPixelRects(1000, 1000, appliedDeskewDegrees = 0f)
        val rotated = meta.toDeskewedPixelRects(1000, 1000, appliedDeskewDegrees = 5.0f)

        assertEquals(1, unrotated.size)
        assertEquals(1, rotated.size)
        assertEquals(200, unrotated[0].left)
        assertEquals(800, unrotated[0].right)
        // Rotating a 600x400 box by -5 degrees expands its axis-aligned bounding box slightly around center
        assertTrue("Rotated bounding width should expand slightly", (rotated[0].right - rotated[0].left) > (unrotated[0].right - unrotated[0].left))
        assertTrue("Rotated bounding height should expand slightly", (rotated[0].bottom - rotated[0].top) > (unrotated[0].bottom - unrotated[0].top))
    }

    @Test
    fun testDocxLayoutGeometrySplitsInlineBoldLeadInLabelsAndRejectsTimesAndUrls() {
        val hiSplit = DocxLayoutGeometry.splitLeadingLabelPrefix("विषय: नजूल भूमि के फ्रीहोल्ड के सम्बन्ध में।")
        assertNotNull(hiSplit)
        assertEquals("विषय:", hiSplit!!.label)
        assertTrue(hiSplit.body.trim().startsWith("नजूल भूमि"))

        val enSplit = DocxLayoutGeometry.splitLeadingLabelPrefix("Subject: Counter Affidavit filed in High Court.")
        assertNotNull(enSplit)
        assertEquals("Subject:", enSplit!!.label)
        assertTrue(enSplit.body.trim().startsWith("Counter Affidavit"))

        assertNull("Timestamps must NOT trigger lead-in bold", DocxLayoutGeometry.splitLeadingLabelPrefix("10:30 AM Court Hearing"))
        assertNull("URLs must NOT trigger lead-in bold", DocxLayoutGeometry.splitLeadingLabelPrefix("https://example.org/docs"))
    }

    @Test
    fun testPdfLayoutReconstructorEmitsPerPageMixedOrientationSectionBreaksAndBoldLeadInRuns() {
        val page1Block = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "विषय: प्रतिशपथ पत्र दाखिल करने हेतु आदेश।",
                    boundingBox = rect(80, 120, 920, 170),
                    confidence = 0.95f,
                    isOrthographicallyPolished = true
                )
            ),
            boundingBox = rect(80, 120, 920, 170),
            alignment = TextAlignmentType.LEFT,
            fontSizePt = 12
        )
        val page2Block = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "Subject: Wide Landscape Revenue Table Annexure.",
                    boundingBox = rect(100, 140, 1300, 190),
                    confidence = 0.96f,
                    isOrthographicallyPolished = true
                )
            ),
            boundingBox = rect(100, 140, 1300, 190),
            alignment = TextAlignmentType.LEFT,
            fontSizePt = 11
        )

        val portraitPage = ScannedPageData(
            bitmap = null,
            imagePath = null,
            pageNumber = 1,
            ocrText = page1Block.lines[0].text,
            ocrBlocks = listOf(page1Block),
            detectedLanguage = "Hindi",
            pageWidthPt = 595f,
            pageHeightPt = 842f
        )
        val landscapePage = ScannedPageData(
            bitmap = null,
            imagePath = null,
            pageNumber = 2,
            ocrText = page2Block.lines[0].text,
            ocrBlocks = listOf(page2Block),
            detectedLanguage = "English",
            pageWidthPt = 842f,
            pageHeightPt = 595f
        )

        val tempDocx = File.createTempFile("mixed_orient_test_", ".docx")
        try {
            val ok = PdfLayoutReconstructor().reconstructToDocx(listOf(portraitPage, landscapePage), tempDocx)
            assertTrue("DOCX reconstruction must succeed", ok)

            FileInputStream(tempDocx).use { fis ->
                XWPFDocument(fis).use { doc ->
                    // 1. Verify paragraph-level <w:sectPr> section break exists for Portrait page 1
                    val pSectPrs = doc.paragraphs.mapNotNull { p ->
                        if (p.ctp.isSetPPr && p.ctp.pPr.isSetSectPr) p.ctp.pPr.sectPr else null
                    }
                    assertEquals("Mixed Portrait -> Landscape document must emit 1 paragraph section break", 1, pSectPrs.size)
                    assertEquals(STPageOrientation.PORTRAIT, pSectPrs[0].pgSz.orient)
                    assertTrue("Page 1 section width < height", pSectPrs[0].pgSz.w.toString().toInt() < pSectPrs[0].pgSz.h.toString().toInt())

                    // 2. Verify body-level <w:sectPr> configures Landscape page 2
                    val bodySectPr = doc.document.body.sectPr
                    assertEquals(STPageOrientation.LANDSCAPE, bodySectPr.pgSz.orient)
                    assertTrue("Page 2 section width > height", bodySectPr.pgSz.w.toString().toInt() > bodySectPr.pgSz.h.toString().toInt())

                    // 3. Verify inline bold lead-in label runs ("विषय:" bold + body regular)
                    val subjectPara = doc.paragraphs.firstOrNull { it.text.contains("विषय:") }
                    assertNotNull("Expected Hindi lead-in paragraph", subjectPara)
                    assertTrue("Lead-in paragraph should split into bold label + regular body runs", subjectPara!!.runs.size >= 2)
                    assertEquals("विषय:", subjectPara.runs[0].text())
                    assertTrue("Lead-in label run must be bold", subjectPara.runs[0].isBold)
                    assertFalse("Body run following lead-in label must be regular weight", subjectPara.runs[1].isBold)
                }
            }
        } finally {
            tempDocx.delete()
        }
    }

    @Test
    fun testPageLayoutModelCanonicalEnclosureAndRescaling() {
        val fig = LayoutBoundingBox(left = 200, top = 200, right = 800, bottom = 800, category = LayoutCategory.FIGURE, confidence = 0.9f)
        val innerLabel = BoxBounds(300, 300, 500, 360)
        val outerCaption = BoxBounds(250, 810, 750, 860)

        assertTrue(PageLayoutModel.isBoundsEnclosedIn(innerLabel, fig.toBoxBounds()))
        assertFalse(PageLayoutModel.isBoundsEnclosedIn(outerCaption, fig.toBoxBounds()))

        val model = PageLayoutModel(
            pageWidthPx = 2000,
            pageHeightPx = 3000,
            layoutBoxes = listOf(fig),
            ruledGrids = emptyList(),
            figureBoxes = listOf(fig),
            tableBoxes = emptyList()
        )
        val half = model.scaledTo(1000, 1500)
        assertEquals(100, half.figureBoxes[0].left)
        assertEquals(100, half.figureBoxes[0].top)
        assertEquals(400, half.figureBoxes[0].right)
        assertEquals(400, half.figureBoxes[0].bottom)
    }

    @Test
    fun testSideBySideSmallStampAndTextEmitsBorderlessTwoCellWordTable() {
        val textBlock = OcrBlockData(
            lines = listOf(
                OcrLineData(
                    text = "आदेश: यह प्रमाणित किया जाता है।",
                    boundingBox = rect(80, 600, 560, 650),
                    confidence = 0.94f,
                    isOrthographicallyPolished = true
                )
            ),
            boundingBox = rect(80, 600, 560, 650),
            alignment = TextAlignmentType.LEFT,
            fontSizePt = 11
        )
        val textBox = LayoutBoundingBox(left = 80, top = 600, right = 560, bottom = 650, category = LayoutCategory.PARAGRAPH, confidence = 0.9f, columnIndex = 0)
        val stampBox = LayoutBoundingBox(left = 680, top = 580, right = 920, bottom = 700, category = LayoutCategory.STAMP, confidence = 0.92f, columnIndex = 1)
        val precomputed = PageLayoutModel(
            pageWidthPx = 1000,
            pageHeightPx = 1400,
            layoutBoxes = listOf(textBox, stampBox),
            ruledGrids = emptyList(),
            figureBoxes = listOf(stampBox),
            tableBoxes = emptyList()
        )
        val page = ScannedPageData(
            bitmap = null,
            imagePath = null,
            pageNumber = 1,
            ocrText = textBlock.lines[0].text,
            ocrBlocks = listOf(textBlock),
            detectedLanguage = "Hindi",
            precomputedLayout = precomputed
        )

        val tempDocx = File.createTempFile("side_by_side_stamp_", ".docx")
        try {
            val ok = PdfLayoutReconstructor().reconstructToDocx(listOf(page), tempDocx)
            assertTrue("DOCX reconstruction with side-by-side stamp must succeed", ok)
            FileInputStream(tempDocx).use { fis ->
                XWPFDocument(fis).use { doc ->
                    assertEquals("Side-by-side small stamp + text should emit 1 borderless 2-cell layout table", 1, doc.tables.size)
                    val tbl = doc.tables[0]
                    assertEquals(1, tbl.rows.size)
                    assertEquals(2, tbl.getRow(0).tableCells.size)
                    // Text was on left (x=80..560), stamp on right (x=680..920) -> cell 0 carries text!
                    assertTrue(tbl.getRow(0).getCell(0).text.contains("आदेश:"))
                }
            }
        } finally {
            tempDocx.delete()
        }
    }
}
