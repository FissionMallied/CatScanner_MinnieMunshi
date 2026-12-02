package com.example.scanocr

import com.example.scanocr.conversion.DocxLayoutGeometry
import com.example.scanocr.conversion.DocxRunTranslator
import com.example.scanocr.conversion.IndicDocLayoutEngine
import com.example.scanocr.conversion.LayoutBoundingBox
import com.example.scanocr.conversion.LayoutCategory
import com.example.scanocr.conversion.OoxmlStyleHelper
import com.example.scanocr.conversion.PdfLayoutReconstructor
import com.example.scanocr.conversion.RuledTableGrid
import com.example.scanocr.conversion.TextLineBox
import com.example.scanocr.data.OcrBlockData
import com.example.scanocr.data.OcrLineData
import com.example.scanocr.data.ScannedPageData
import com.example.scanocr.data.TextAlignmentType
import com.example.scanocr.ocr.TranslationTextChunker
import kotlinx.coroutines.runBlocking
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy
import org.apache.poi.xwpf.usermodel.BreakType
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.math.BigInteger

/**
 * Unit tests verifying Format-Accurate Word (.docx) Reconstruction and Non-AI ML Kit Translation upgrades:
 * 1. Genuine OOXML complex-script Devanagari typography (w:rFonts w:cs, w:szCs, w:bCs, w:lang w:bidi).
 * 2. X-coordinate column alignment & OpenCV ruled-grid cell binning with fixed tblGrid widths.
 * 3. Native OOXML right-aligned tab stops for split left/right rows.
 * 4. Band-based multi-column XY-cut reading order (left column top-to-bottom before right column).
 * 5. Editable-first DOCX reconstruction without CSS font stacks or glued continuation lines.
 * 6. Sentence-aware ML Kit text chunking & multi-page language voting (eliminating page-0 misclassification).
 * 7. Non-destructive run-aware DOCX translation preserving drawings, page breaks, line breaks, tabs,
 *    bold formatting, nested tables, headers, and footers.
 */
class DocxFormattingAndTranslationUnitTest {

    @Test
    fun testOoxmlComplexScriptDevanagariTypographyAndSingleFontName() {
        val doc = XWPFDocument()
        val p = doc.createParagraph()
        val run = p.createRun()
        val text = "माननीय उच्च न्यायालय इलाहाबाद"
        run.setText(text)
        OoxmlStyleHelper.applyRunTypography(
            run = run,
            text = text,
            fontSizePt = 14.0,
            isBold = true,
            colorHex = "0D47A1",
            overrideFontSpec = "Nirmala UI, Mangal, Arial Unicode MS"
        )

        val rPr = run.ctr.rPr
        assertNotNull(rPr)
        val rFonts = rPr.rFontsList.first()
        assertEquals("Single valid OOXML cs font (no CSS commas)", "Nirmala UI", rFonts.cs)
        assertFalse("Must never contain CSS comma list", rFonts.cs.contains(","))
        assertEquals("Calibri", rFonts.ascii)
        assertEquals(BigInteger.valueOf(28L), rPr.szList.first().`val`) // 14pt = 28 half-points
        assertEquals(BigInteger.valueOf(28L), rPr.szCsList.first().`val`) // Complex-script szCs matches sz
        assertTrue("Bold complex script bCs set", rPr.bCsList.isNotEmpty())
        assertEquals("hi-IN", rPr.langList.first().bidi)

        // Marathi retroflex ळ sets mr-IN bidi language
        assertEquals("mr-IN", OoxmlStyleHelper.resolveComplexScriptLangTag("जिल्हाधिकारी ळ"))
        doc.close()
    }

    @Test
    fun testXCoordinateColumnAlignmentPreservesEmptyMiddleCell() {
        // 3-column table where Row 1 is missing Column 1 (middle cell empty)
        val lines = listOf(
            // Row 0 (header): Col 0, Col 1, Col 2
            TextLineBox("क्र.सं.", 50, 100, 150, 130),
            TextLineBox("विवरण", 300, 100, 580, 130),
            TextLineBox("राशि", 760, 100, 920, 130),
            // Row 1 (sparse): Col 0 and Col 2 ONLY — middle cell blank!
            TextLineBox("1", 60, 160, 120, 190),
            TextLineBox("5000/-", 770, 160, 910, 190),
            // Row 2 (full): Col 0, Col 1, Col 2
            TextLineBox("2", 60, 220, 120, 250),
            TextLineBox("शुल्क जमा", 310, 220, 560, 250),
            TextLineBox("1200/-", 770, 220, 910, 250)
        )

        val aligned = DocxLayoutGeometry.alignLinesToColumnGrid(lines, pageWidth = 1000, hasVisibleBorders = false)
        assertEquals("Should discover 3 columns", 3, aligned.columns.size)
        assertEquals("Should discover 3 rows", 3, aligned.rows.size)

        // Verify Row 1 has "1" in Col 0, EMPTY in Col 1, and "5000/-" in Col 2 (NOT shifted to Col 1!)
        assertEquals("1", aligned.rows[1][0].single().text)
        assertTrue("Sparse middle cell must remain empty", aligned.rows[1][1].isEmpty())
        assertEquals("5000/-", aligned.rows[1][2].single().text)

        // Proportional column widths sum strictly to usableWidthTwips
        val widths = DocxLayoutGeometry.computeProportionalColumnWidths(aligned.columns, usableWidthTwips = 10466)
        assertEquals(3, widths.size)
        assertEquals(10466, widths.sum())
    }

    @Test
    fun testOpenCvRuledGridCellBinningAndFixedOoxmlTableGrid() {
        val grid = RuledTableGrid(
            left = 40,
            top = 100,
            right = 940,
            bottom = 340,
            horizontalYs = listOf(100, 180, 260, 340),
            verticalXs = listOf(40, 240, 640, 940),
            hasVisibleBorders = true
        )
        val lines = listOf(
            TextLineBox("खाता", 60, 120, 180, 155),
            TextLineBox("नाम खातेदार", 270, 120, 550, 155),
            TextLineBox("क्षेत्रफल", 670, 120, 880, 155),
            TextLineBox("104", 65, 200, 150, 235),
            TextLineBox("राम कुमार", 270, 195, 500, 222),
            TextLineBox("पुत्र श्याम लाल", 270, 226, 540, 250), // Multi-line inside same cell (row 1, col 1)!
            TextLineBox("0.450 हे.", 680, 200, 860, 235)
        )

        val aligned = DocxLayoutGeometry.assignLinesToRuledGrid(lines, grid)
        assertEquals(3, aligned.columns.size)
        assertEquals(2, aligned.rows.size) // Empty 3rd border row trimmed
        assertEquals(2, aligned.rows[1][1].size) // Multi-line cell grouped cleanly inside (row 1, col 1)
        assertEquals("राम कुमार", aligned.rows[1][1][0].text)
        assertEquals("पुत्र श्याम लाल", aligned.rows[1][1][1].text)

        // Verify OOXML fixed tblGrid & cell width XML generation
        val doc = XWPFDocument()
        val table = doc.createTable(2, 3)
        val widths = DocxLayoutGeometry.computeProportionalColumnWidths(aligned.columns, 10466)
        OoxmlStyleHelper.applyFixedTableColumnWidths(table, widths, 10466)
        assertEquals(STTblLayoutType.FIXED, table.ctTbl.tblPr.tblLayout.type)
        assertEquals(3, table.ctTbl.tblGrid.sizeOfGridColArray())
        doc.close()
    }

    @Test
    fun testRightAlignedTabStopRowDetectionAndOoxmlEmission() {
        val rowLines = listOf(
            TextLineBox("पत्रांक संख्या: 45/2024", 60, 200, 360, 235),
            TextLineBox("दिनांक: 12/05/2024", 710, 202, 940, 236)
        )
        val split = DocxLayoutGeometry.detectSplitTabRow(rowLines, pageWidth = 1000, usableWidthTwips = 10466)
        assertNotNull("Wide left/right gap on same row should trigger right tab stop", split)
        assertEquals("पत्रांक संख्या: 45/2024", split!!.leftLines.single().text)
        assertEquals("दिनांक: 12/05/2024", split.rightLines.single().text)
        assertTrue("Tab stop should sit near right edge", split.tabPosTwips > 8000)

        val doc = XWPFDocument()
        val p = doc.createParagraph()
        OoxmlStyleHelper.applyTabStop(p, split.tabPosTwips, STTabJc.RIGHT)
        assertTrue(p.ctp.pPr.isSetTabs)
        assertEquals(STTabJc.RIGHT, p.ctp.pPr.tabs.getTabArray(0).`val`)
        doc.close()
    }

    @Test
    fun testMultiColumnBandReadingOrderDoesNotInterleaveColumns() {
        val title = LayoutBoundingBox(100, 40, 900, 100, LayoutCategory.TITLE)
        val left1 = LayoutBoundingBox(60, 140, 460, 260, LayoutCategory.PARAGRAPH)
        val right1 = LayoutBoundingBox(540, 145, 940, 265, LayoutCategory.PARAGRAPH)
        val left2 = LayoutBoundingBox(60, 290, 460, 410, LayoutCategory.PARAGRAPH)
        val right2 = LayoutBoundingBox(540, 295, 940, 415, LayoutCategory.PARAGRAPH)
        val footer = LayoutBoundingBox(400, 1320, 600, 1360, LayoutCategory.PAGE_NUMBER)

        val engine = IndicDocLayoutEngine(null)
        val ordered = engine.assignReadingOrder(
            listOf(right2, left2, footer, right1, title, left1),
            pageWidth = 1000,
            pageHeight = 1400
        )
        engine.close()

        // Must strictly read: Title -> Left1 -> Left2 -> Right1 -> Right2 -> Footer
        assertEquals(listOf(title, left1, left2, right1, right2, footer), ordered)
    }

    @Test
    fun testSentenceChunkerAndMultiPageLanguageVotingPreventMisclassification() {
        // 1. Long Hindi legal paragraph splits cleanly on dandas without splitting abbreviations/dates
        val longHindi = "डॉ. राम प्रसाद बनाम उत्तर प्रदेश राज्य, वाद सं. 19418 दिनांक 12.05.2024 को प्रस्तुत किया गया। " +
            "याची द्वारा माननीय उच्च न्यायालय इलाहाबाद के समक्ष प्रतिशपथ पत्र दाखिल किया गया है। " +
            "उक्त प्रकरण में खसरा संख्या 142 एवं 145 के संबंध में राजस्व अभिलेखों की प्रमाणित प्रति संलग्न की गई है। " +
            "प्रतिवादी संख्या 2 को नोटिस जारी कर निर्धारित तिथि पर उपस्थित होने का आदेश पारित किया गया है। " +
            "न्यायालय ने दोनों पक्षों के अधिवक्ताओं की बहस सुनने के उपरांत आदेश सुरक्षित रख लिया है।"

        val chunks = TranslationTextChunker.splitParagraphIntoChunks(longHindi, maxChunkChars = 220)
        assertTrue("Long paragraph should split into multiple safe ML Kit chunks", chunks.size >= 2)
        assertTrue("Every chunk must respect max size", chunks.all { it.length <= 220 })
        assertTrue("Abbreviation 'डॉ.' must not be split off", chunks.first().startsWith("डॉ. राम प्रसाद"))
        assertTrue("Date '12.05.2024' must stay intact", chunks.any { it.contains("12.05.2024") })

        // 2. Pure numbers/dates are skipped from ML Kit translation
        assertFalse(TranslationTextChunker.isTranslatableText("19418"))
        assertFalse(TranslationTextChunker.isTranslatableText("12/05/2024"))
        assertTrue(TranslationTextChunker.isTranslatableText("प्रतिशपथ पत्र"))

        // 3. Page-0 English court stamp does NOT override Hindi body on middle/end pages
        assertEquals(listOf(0, 12, 23), TranslationTextChunker.pickInspectionPageIndices(24))
        val samples = listOf(
            "HIGH COURT STAMP PAGE 1", // English rubber stamp on page 0
            "माननीय उच्च न्यायालय इलाहाबाद के समक्ष प्रतिशपथ पत्र दाखिल किया गया है।",
            "सेवा में श्रीमान अपर जिला अधिकारी महोदय फर्रुखाबाद उत्तर प्रदेश।"
        )
        assertEquals(DetectedLanguage.HINDI, TranslationTextChunker.detectDocumentLanguageFromSamples(samples))
    }

    @Test
    fun testNonDestructiveDocxTranslationPreservesBreaksTabsDrawingsStylesAndNestedTables() = runBlocking {
        val doc = XWPFDocument()

        // 1. Header & Footer (using standard POI createHeader / createFooter API)
        val header = doc.createHeader(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT)
        header.createParagraph().createRun().setText("शीर्षक")
        val footer = doc.createFooter(org.apache.poi.wp.usermodel.HeaderFooterType.DEFAULT)
        footer.createParagraph().createRun().setText("पृष्ठ विवरण")

        // 2. Body paragraph with bold label + regular text + tab + line break
        val p1 = doc.createParagraph()
        OoxmlStyleHelper.applyTabStop(p1, 9500, STTabJc.RIGHT)
        val rBold = p1.createRun().apply {
            isBold = true
            fontSize = 13
            color = "0D47A1"
            setText("न्यायालय: ")
        }
        val rReg = p1.createRun().apply {
            isBold = false
            fontSize = 11
            setText("इलाहाबाद")
            addTab()
        }
        val rRight = p1.createRun().apply {
            fontSize = 11
            setText("दिनांक")
            addBreak()
        }
        val rNextLine = p1.createRun().apply {
            fontSize = 11
            setText("दूसरी पंक्ति")
        }

        // 3. Paragraph with an explicit drawing node + page break
        val pBreak = doc.createParagraph()
        val rDraw = pBreak.createRun()
        rDraw.ctr.addNewDrawing() // Synthetic <w:drawing> representing an embedded figure
        val rPageBreak = pBreak.createRun()
        rPageBreak.addBreak(BreakType.PAGE)

        // 4. Table with a nested table inside cell (0, 1)
        val tbl = doc.createTable(1, 2)
        tbl.getRow(0).getCell(0).paragraphs.first().createRun().setText("खाता संख्या")
        val cell1 = tbl.getRow(0).getCell(1)
        cell1.paragraphs.first().createRun().setText("नाम")
        val nested = cell1.insertNewTbl(cell1.addParagraph().ctp.newCursor())
        val nestedRow = nested.getRow(0) ?: nested.createRow()
        val nestedCell = nestedRow.getCell(0) ?: nestedRow.addNewTableCell()
        nestedCell.paragraphs.first().createRun().setText("उप-तालिका")

        // Translate non-destructively with deterministic mock ML Kit lambda (ZERO AI!)
        val dict = mapOf(
            "शीर्षक" to "HeaderTitle",
            "पृष्ठ विवरण" to "FooterDetails",
            "न्यायालय:" to "Court:",
            "इलाहाबाद" to "Allahabad",
            "दिनांक" to "Date",
            "दूसरी पंक्ति" to "Second Line",
            "खाता संख्या" to "Account Number",
            "नाम" to "Name",
            "उप-तालिका" to "Nested Table"
        )
        DocxRunTranslator.translateDocumentInPlace(doc, SupportedTranslationLanguage.ENGLISH) { chunk ->
            dict[chunk.trim()] ?: "TR[$chunk]"
        }

        // Round-trip serialize & reload to prove OOXML validity
        val bos = ByteArrayOutputStream()
        doc.write(bos)
        doc.close()

        val reloaded = XWPFDocument(ByteArrayInputStream(bos.toByteArray()))
        val rp1 = reloaded.paragraphs[0]
        assertEquals("Court:", rp1.runs[0].text().trim())
        assertTrue("Bold style on first run preserved", rp1.runs[0].isBold)
        assertEquals("0D47A1", rp1.runs[0].color)
        assertEquals("Allahabad", rp1.runs[1].text().trim())
        assertEquals("Tab stop inside run preserved", 1, rp1.runs[1].ctr.sizeOfTabArray())
        assertEquals("Date", rp1.runs[2].text().trim())
        assertEquals("Line break inside run preserved", 1, rp1.runs[2].ctr.sizeOfBrArray())
        assertEquals("Second Line", rp1.runs[3].text().trim())

        val rpBreak = reloaded.paragraphs[1]
        assertEquals("Embedded drawing preserved untouched", 1, rpBreak.runs[0].ctr.sizeOfDrawingArray())
        assertEquals("Page break preserved untouched", 1, rpBreak.runs[1].ctr.sizeOfBrArray())

        // Table + nested table + header + footer all translated
        assertEquals("Account Number", reloaded.tables[0].getRow(0).getCell(0).text.trim())
        assertTrue(reloaded.tables[0].getRow(0).getCell(1).text.contains("Name"))
        assertEquals("Nested Table", reloaded.tables[0].getRow(0).getCell(1).tables[0].getRow(0).getCell(0).text.trim())
        assertEquals("HeaderTitle", reloaded.headerList.first().text.trim())
        assertEquals("FooterDetails", reloaded.footerList.first().text.trim())
        reloaded.close()
    }

    @Test
    fun testEditableFirstReconstructorSpacesContinuationLinesAndAvoidsCssFontStacks() {
        val page = ScannedPageData(
            bitmap = null,
            imagePath = null,
            ocrText = "माननीय उच्च न्यायालय\nइलाहाबाद के समक्ष",
            ocrBlocks = listOf(
                OcrBlockData(
                    lines = listOf(
                        OcrLineData("माननीय उच्च न्यायालय", boundingBox = android.graphics.Rect(100, 200, 800, 232)),
                        OcrLineData("इलाहाबाद के समक्ष", boundingBox = android.graphics.Rect(102, 240, 750, 272))
                    ),
                    boundingBox = android.graphics.Rect(100, 200, 800, 272),
                    alignment = TextAlignmentType.LEFT,
                    isHeading = false,
                    fontSizePt = 12
                )
            ),
            detectedLanguage = "Hindi"
        )

        val tempFile = File.createTempFile("test_editable_deva_", ".docx")
        try {
            val ok = PdfLayoutReconstructor().reconstructToDocx(listOf(page), tempFile)
            assertTrue(ok)
            XWPFDocument(FileInputStream(tempFile)).use { doc ->
                val fullText = doc.paragraphs.joinToString("\n") { it.text }
                assertTrue("Lines must be separated by a space, not glued: '$fullText'", fullText.contains("न्यायालय इलाहाबाद"))
                val firstRun = doc.paragraphs.first { it.runs.isNotEmpty() }.runs.first()
                assertEquals("Nirmala UI", firstRun.ctr.rPr.rFontsList.first().cs)
                assertFalse("No CSS comma stack allowed in OOXML", firstRun.ctr.rPr.rFontsList.first().cs.contains(","))
                assertEquals(BigInteger.valueOf(24L), firstRun.ctr.rPr.szCsList.first().`val`)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun testTrimsEmptyOuterSliverColumnsAndEmitsDistinctCellParagraphs() {
        val grid = RuledTableGrid(
            left = 0,
            top = 100,
            right = 1000,
            bottom = 320,
            horizontalYs = listOf(100, 210, 320),
            verticalXs = listOf(0, 45, 520, 960, 1000),
            hasVisibleBorders = true
        )
        val lines = listOf(
            TextLineBox("Sl. No", 60, 130, 180, 165),
            TextLineBox("Item", 540, 130, 720, 165),
            TextLineBox("1", 60, 230, 90, 260),
            TextLineBox("KANISH RAJNISH GUPTA", 540, 225, 880, 252),
            TextLineBox("PAN: AABPG2211L", 540, 265, 820, 292)
        )

        val aligned = DocxLayoutGeometry.assignLinesToRuledGrid(lines, grid)
        assertEquals("Empty <6% outer margin slivers must be trimmed", 2, aligned.columns.size)
        assertEquals(2, aligned.rows[1][1].size)

        // End-to-end table rendering must emit separate <w:p> paragraphs (not <w:br/>) per visual line in cell
        val page = ScannedPageData(
            bitmap = null,
            imagePath = null,
            ocrText = "Sl. No",
            ocrBlocks = listOf(
                OcrBlockData(
                    lines = lines.map {
                        OcrLineData(
                            it.text,
                            android.graphics.Rect().apply { left = it.left; top = it.top; right = it.right; bottom = it.bottom },
                            isOrthographicallyPolished = true
                        )
                    },
                    boundingBox = android.graphics.Rect().apply { left = 50; top = 110; right = 950; bottom = 310 },
                    fontSizePt = 11
                )
            ),
            precomputedLayout = com.example.scanocr.conversion.PageLayoutModel(
                pageWidthPx = 1000,
                pageHeightPx = 1000,
                layoutBoxes = listOf(
                    com.example.scanocr.conversion.LayoutBoundingBox(40, 100, 960, 320, com.example.scanocr.conversion.LayoutCategory.TABLE, 0.95f)
                ),
                ruledGrids = listOf(grid),
                figureBoxes = emptyList(),
                tableBoxes = listOf(
                    com.example.scanocr.conversion.LayoutBoundingBox(40, 100, 960, 320, com.example.scanocr.conversion.LayoutCategory.TABLE, 0.95f)
                )
            ),
            detectedLanguage = "English"
        )
        val outFile = File.createTempFile("test_cell_paras_", ".docx")
        try {
            assertTrue(PdfLayoutReconstructor().reconstructToDocx(listOf(page), outFile))
            XWPFDocument(FileInputStream(outFile)).use { doc ->
                val tbl = doc.tables.firstOrNull()
                assertNotNull(tbl)
                val multiLineCell = tbl!!.getRow(1).getCell(1)
                assertEquals("Multi-line cell must use 2 distinct <w:p> paragraphs", 2, multiLineCell.paragraphs.size)
                assertEquals("KANISH RAJNISH GUPTA", multiLineCell.paragraphs[0].text.trim())
                assertEquals("PAN: AABPG2211L", multiLineCell.paragraphs[1].text.trim())
            }
        } finally {
            outFile.delete()
        }
    }
}
