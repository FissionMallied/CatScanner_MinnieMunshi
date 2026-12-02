package com.example.scanocr.conversion // Declare conversion package for OOXML Word typography and table helpers

import org.apache.poi.xwpf.usermodel.XWPFDocument // Apache POI document handle for page geometry
import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph handle for tab stops & spacing
import org.apache.poi.xwpf.usermodel.XWPFRun // Apache POI run handle for OOXML rPr manipulation
import org.apache.poi.xwpf.usermodel.XWPFTable // Apache POI table handle for fixed tblGrid, margins & widths
import org.apache.poi.xwpf.usermodel.XWPFTableCell // Apache POI table cell handle for gridSpan/vMerge/vAlign
import org.apache.poi.xwpf.usermodel.XWPFTableRow // Apache POI table row handle for cantSplit/repeatHeader
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STLineSpacingRule // OOXML line spacing rule (AUTO / EXACT)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge // OOXML vertical cell merge (RESTART / CONTINUE)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STPageOrientation // OOXML landscape/portrait orientation
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STSectionMark // OOXML section break mark (NEXT_PAGE)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STShd // OOXML cell shading type
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc // OOXML tab stop alignment enum (LEFT, CENTER, RIGHT)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType // OOXML table layout type (FIXED vs AUTOFIT)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth // OOXML table/cell width unit enum (DXA = twips)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STVerticalJc // OOXML vertical cell alignment (TOP / CENTER / BOTTOM)
import java.math.BigInteger // BigInteger for OOXML twips and half-point sizes

/**
 * Low-level OOXML styling utilities for Apache POI 5.x ensuring Microsoft Word, LibreOffice,
 * and Google Docs render Devanagari and other Indic complex scripts with accurate fonts,
 * exact half-point `w:szCs` scaling, `w:lang w:bidi`, native right-aligned tab stops, calibrated
 * line spacing, dynamic page sizes/margins, table cell padding (`CTTblCellMar`), row integrity
 * (`cantSplit` / `tblHeader`), horizontal/vertical cell merges (`gridSpan` / `vMerge`), and
 * fixed `w:tblGrid` column widths.
 */
object OoxmlStyleHelper { // Stateless OOXML helper for WordprocessingML fidelity

    const val DEFAULT_LATIN_FONT = "Calibri" // Clean single Latin font name (never CSS comma stacks)
    const val DEFAULT_INDIC_FONT = "Nirmala UI" // Universal Windows/Office Indic UI font covering Devanagari + 6 Indic scripts

    /**
     * Extracts the single primary Word font name from a font preference string (stripping any CSS comma fallbacks).
     */
    fun primarySingleFontName(fontSpec: String?): String { // Ensure OOXML rFonts receives a real single font name
        if (fontSpec.isNullOrBlank()) return DEFAULT_LATIN_FONT
        val first = fontSpec.substringBefore(',').trim()
        return first.ifBlank { DEFAULT_LATIN_FONT }
    } // Close primarySingleFontName

    /**
     * Checks whether a string contains any Indic Unicode codepoints (Devanagari, Bengali, Gujarati,
     * Gurmukhi, Oriya, Tamil, Telugu, Kannada, Malayalam).
     */
    fun containsIndicScript(text: String): Boolean { // Fast O(n) check for Indic complex-script ranges
        for (ch in text) {
            val c = ch.code
            if (c in 0x0900..0x0D7F || c in 0xA8E0..0xA8FF) return true
        }
        return false
    } // Close containsIndicScript

    /**
     * Infers the OOXML `w:bidi` BCP-47 language tag matching the dominant Indic script in [text],
     * or maps an explicit BCP-47 language code override.
     */
    fun resolveComplexScriptLangTag(text: String, overrideLangCode: String? = null): String? { // Resolve OOXML w:bidi locale tag
        when (overrideLangCode?.lowercase()) {
            "hi" -> return "hi-IN"
            "mr" -> return "mr-IN"
            "gu" -> return "gu-IN"
            "bn" -> return "bn-IN"
            "kn" -> return "kn-IN"
            "ta" -> return "ta-IN"
            "te" -> return "te-IN"
            "en" -> if (!containsIndicScript(text)) return null
        }
        var deva = 0
        var hasMarathiL = false
        var gu = 0
        var bn = 0
        var kn = 0
        var ta = 0
        var te = 0
        for (ch in text) {
            val c = ch.code
            when {
                c in 0x0900..0x097F || c in 0xA8E0..0xA8FF -> {
                    deva++
                    if (c == 0x0933) hasMarathiL = true
                }
                c in 0x0980..0x09FF -> bn++
                c in 0x0A80..0x0AFF -> gu++
                c in 0x0B80..0x0BFF -> ta++
                c in 0x0C00..0x0C7F -> te++
                c in 0x0C80..0x0CFF -> kn++
            }
        }
        val maxCount = maxOf(deva, gu, bn, kn, ta, te)
        if (maxCount == 0) return null
        return when (maxCount) {
            deva -> if (hasMarathiL) "mr-IN" else "hi-IN"
            gu -> "gu-IN"
            bn -> "bn-IN"
            kn -> "kn-IN"
            ta -> "ta-IN"
            te -> "te-IN"
            else -> "hi-IN"
        }
    } // Close resolveComplexScriptLangTag

    /**
     * Applies genuine OOXML complex-script run typography to [run]:
     * - Valid single font names on `<w:rFonts w:ascii="..." w:hAnsi="..." w:cs="..." w:eastAsia="..."/>`
     * - BOTH `<w:sz>` and `<w:szCs>` in half-points so Devanagari renders at the exact calibrated point size
     * - BOTH `<w:b>` and `<w:bCs>` when bold, and `<w:i>` / `<w:iCs>` when italic
     * - `<w:lang w:val="en-US" w:bidi="hi-IN"/>` for accurate Indic OpenType shaping
     */
    fun applyRunTypography( // Configure full OOXML Latin + Complex-Script run properties
        run: XWPFRun,
        text: String,
        fontSizePt: Double,
        isBold: Boolean = false,
        colorHex: String? = null,
        overrideFontSpec: String? = null,
        overrideLangCode: String? = null,
        isItalic: Boolean = false
    ) {
        val clampedPt = fontSizePt.coerceIn(7.0, 36.0)
        val hasIndic = containsIndicScript(text)
        val bidiLang = resolveComplexScriptLangTag(text, overrideLangCode)
        val overridePrimary = overrideFontSpec?.let { primarySingleFontName(it) }
        val csFont = when {
            overridePrimary != null && (hasIndic || bidiLang != null) -> overridePrimary
            else -> DEFAULT_INDIC_FONT
        }
        val latinFont = when {
            !hasIndic && overridePrimary != null -> overridePrimary
            else -> DEFAULT_LATIN_FONT
        }

        run.setFontSize(clampedPt)
        run.isBold = isBold
        if (isItalic) run.isItalic = true
        if (!colorHex.isNullOrBlank()) {
            run.color = colorHex
        }

        try {
            val ctr = run.ctr
            val rPr = if (ctr.isSetRPr) ctr.rPr else ctr.addNewRPr()

            val rFonts = rPr.rFontsList.firstOrNull() ?: rPr.addNewRFonts()
            rFonts.ascii = latinFont
            rFonts.hAnsi = latinFont
            rFonts.cs = csFont
            rFonts.eastAsia = csFont

            val halfPoints = BigInteger.valueOf((clampedPt * 2.0).toLong().coerceAtLeast(14L))
            val sz = rPr.szList.firstOrNull() ?: rPr.addNewSz()
            sz.`val` = halfPoints
            val szCs = rPr.szCsList.firstOrNull() ?: rPr.addNewSzCs()
            szCs.`val` = halfPoints

            if (isBold && rPr.bCsList.isEmpty()) {
                rPr.addNewBCs()
            }
            if (isItalic && rPr.iCsList.isEmpty()) {
                rPr.addNewICs()
            }

            if (bidiLang != null) {
                val lang = rPr.langList.firstOrNull() ?: rPr.addNewLang()
                lang.`val` = "en-US"
                lang.bidi = bidiLang
            }
        } catch (_: Exception) {
            run.fontFamily = if (hasIndic) csFont else latinFont
        }
    } // Close applyRunTypography

    /**
     * Configures dynamic physical page dimensions and calibrated margins on the document section.
     */
    fun applyDynamicPageGeometry( // Write exact page dimensions, orientation, and calibrated margins in twips
        document: XWPFDocument,
        widthTwips: Int,
        heightTwips: Int,
        marginTopTwips: Int,
        marginBottomTwips: Int,
        marginLeftTwips: Int,
        marginRightTwips: Int,
        isLandscape: Boolean = widthTwips > heightTwips
    ) {
        try {
            val body = document.document.body
            val sectPr = if (body.isSetSectPr) body.sectPr else body.addNewSectPr()
            populateSectionProperties(
                sectPr = sectPr,
                widthTwips = widthTwips,
                heightTwips = heightTwips,
                marginTopTwips = marginTopTwips,
                marginBottomTwips = marginBottomTwips,
                marginLeftTwips = marginLeftTwips,
                marginRightTwips = marginRightTwips,
                isLandscape = isLandscape,
                isSectionBreak = false
            )
        } catch (_: Exception) {
        }
    } // Close applyDynamicPageGeometry

    /**
     * Emits a native OOXML paragraph-level section break (`<w:p><w:pPr><w:sectPr>...</w:sectPr></w:pPr></w:p>`)
     * so mixed Portrait/Landscape or mixed A4/Legal multi-page PDFs preserve each page's exact
     * physical orientation and dimensions in Microsoft Word and LibreOffice.
     *
     * Note per OOXML specification: a paragraph-level `sectPr` defines the geometry of the section
     * ENDING at that paragraph, and starts the following section on a new page (`NEXT_PAGE`).
     */
    fun applyParagraphSectionBreak( // Emit per-page mixed-orientation / mixed-size OOXML section break
        document: XWPFDocument,
        widthTwips: Int,
        heightTwips: Int,
        marginTopTwips: Int,
        marginBottomTwips: Int,
        marginLeftTwips: Int,
        marginRightTwips: Int,
        isLandscape: Boolean = widthTwips > heightTwips
    ) {
        try {
            val p = document.createParagraph()
            applyParagraphSpacing(p, beforeTwips = 0, afterTwips = 0, lineSpacing240ths = 240)
            val ctp = p.ctp
            val pPr = if (ctp.isSetPPr) ctp.pPr else ctp.addNewPPr()
            val sectPr = if (pPr.isSetSectPr) pPr.sectPr else pPr.addNewSectPr()
            populateSectionProperties(
                sectPr = sectPr,
                widthTwips = widthTwips,
                heightTwips = heightTwips,
                marginTopTwips = marginTopTwips,
                marginBottomTwips = marginBottomTwips,
                marginLeftTwips = marginLeftTwips,
                marginRightTwips = marginRightTwips,
                isLandscape = isLandscape,
                isSectionBreak = true
            )
        } catch (_: Exception) {
        }
    } // Close applyParagraphSectionBreak

    private fun populateSectionProperties( // Populate <w:pgSz> and <w:pgMar> on body or paragraph CTSectPr
        sectPr: org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr,
        widthTwips: Int,
        heightTwips: Int,
        marginTopTwips: Int,
        marginBottomTwips: Int,
        marginLeftTwips: Int,
        marginRightTwips: Int,
        isLandscape: Boolean,
        isSectionBreak: Boolean
    ) {
        if (isSectionBreak) {
            val secType = if (sectPr.isSetType) sectPr.type else sectPr.addNewType()
            secType.`val` = STSectionMark.NEXT_PAGE
        }
        val pgSz = if (sectPr.isSetPgSz) sectPr.pgSz else sectPr.addNewPgSz()
        pgSz.w = BigInteger.valueOf(widthTwips.coerceIn(5760, 28800).toLong())
        pgSz.h = BigInteger.valueOf(heightTwips.coerceIn(5760, 28800).toLong())
        pgSz.orient = if (isLandscape) STPageOrientation.LANDSCAPE else STPageOrientation.PORTRAIT
        val pgMar = if (sectPr.isSetPgMar) sectPr.pgMar else sectPr.addNewPgMar()
        pgMar.top = BigInteger.valueOf(marginTopTwips.coerceIn(420, 1800).toLong())
        pgMar.bottom = BigInteger.valueOf(marginBottomTwips.coerceIn(420, 1800).toLong())
        pgMar.left = BigInteger.valueOf(marginLeftTwips.coerceIn(420, 1800).toLong())
        pgMar.right = BigInteger.valueOf(marginRightTwips.coerceIn(420, 1800).toLong())
        pgMar.header = BigInteger.valueOf(360L)
        pgMar.footer = BigInteger.valueOf(360L)
    } // Close populateSectionProperties

    /**
     * Sets calibrated paragraph before/after spacing (twips) and proportional line spacing
     * (`lineSpacing240ths`: 240 = 1.0x single, 276 = 1.15x, 360 = 1.5x).
     */
    fun applyParagraphSpacing( // Apply calibrated OOXML w:spacing before/after/line
        paragraph: XWPFParagraph,
        beforeTwips: Int,
        afterTwips: Int,
        lineSpacing240ths: Int = 264
    ) {
        paragraph.spacingBefore = beforeTwips.coerceIn(0, 1200)
        paragraph.spacingAfter = afterTwips.coerceIn(0, 600)
        try {
            val ctp = paragraph.ctp
            val pPr = if (ctp.isSetPPr) ctp.pPr else ctp.addNewPPr()
            val spacing = if (pPr.isSetSpacing) pPr.spacing else pPr.addNewSpacing()
            spacing.before = BigInteger.valueOf(beforeTwips.coerceIn(0, 1200).toLong())
            spacing.after = BigInteger.valueOf(afterTwips.coerceIn(0, 600).toLong())
            spacing.line = BigInteger.valueOf(lineSpacing240ths.coerceIn(220, 420).toLong())
            spacing.lineRule = STLineSpacingRule.AUTO
        } catch (_: Exception) {
        }
    } // Close applyParagraphSpacing

    /**
     * Emits `<w:keepNext/>` on [paragraph] so Word keeps headings and maps/figures glued to their
     * immediately following paragraph or caption across page breaks.
     */
    fun applyKeepWithNext(paragraph: XWPFParagraph) { // Emit native OOXML <w:keepNext/>
        try {
            val ctp = paragraph.ctp
            val pPr = if (ctp.isSetPPr) ctp.pPr else ctp.addNewPPr()
            if (!pPr.isSetKeepNext) {
                pPr.addNewKeepNext()
            }
        } catch (_: Exception) {
        }
    } // Close applyKeepWithNext

    /**
     * Adds a native OOXML tab stop (`<w:tabs><w:tab w:val="..." w:pos="..."/></w:tabs>`) on [paragraph].
     */
    fun applyTabStop( // Add right-aligned, center-aligned, or left-aligned OOXML tab stop
        paragraph: XWPFParagraph,
        positionTwips: Int,
        alignment: STTabJc.Enum = STTabJc.RIGHT
    ) {
        try {
            val ctp = paragraph.ctp
            val pPr = if (ctp.isSetPPr) ctp.pPr else ctp.addNewPPr()
            val tabs = if (pPr.isSetTabs) pPr.tabs else pPr.addNewTabs()
            val tabStop = tabs.addNewTab()
            tabStop.`val` = alignment
            tabStop.pos = BigInteger.valueOf(positionTwips.coerceAtLeast(240).toLong())
        } catch (_: Exception) {
        }
    } // Close applyTabStop

    /**
     * Applies table-wide cell padding (`<w:tblCellMar>`) so Devanagari upper/lower matras never clip
     * against Word table borders.
     */
    fun applyTableCellMargins( // Set explicit OOXML table cell padding in twips
        table: XWPFTable,
        topTwips: Int = 60,
        bottomTwips: Int = 60,
        leftTwips: Int = 100,
        rightTwips: Int = 100
    ) {
        try {
            val tblPr = table.ctTbl.tblPr ?: table.ctTbl.addNewTblPr()
            val cellMar = if (tblPr.isSetTblCellMar) tblPr.tblCellMar else tblPr.addNewTblCellMar()
            val t = if (cellMar.isSetTop) cellMar.top else cellMar.addNewTop()
            t.type = STTblWidth.DXA
            t.w = BigInteger.valueOf(topTwips.toLong())
            val b = if (cellMar.isSetBottom) cellMar.bottom else cellMar.addNewBottom()
            b.type = STTblWidth.DXA
            b.w = BigInteger.valueOf(bottomTwips.toLong())
            val l = if (cellMar.isSetLeft) cellMar.left else cellMar.addNewLeft()
            l.type = STTblWidth.DXA
            l.w = BigInteger.valueOf(leftTwips.toLong())
            val r = if (cellMar.isSetRight) cellMar.right else cellMar.addNewRight()
            r.type = STTblWidth.DXA
            r.w = BigInteger.valueOf(rightTwips.toLong())
        } catch (_: Exception) {
        }
    } // Close applyTableCellMargins

    /**
     * Configures row-level OOXML properties: `w:cantSplit` prevents Word from slicing a row across
     * two pages, and `w:tblHeader` repeats the table header row automatically across page breaks.
     */
    fun applyTableRowProperties( // Apply cantSplit & optional repeatHeader on XWPFTableRow
        row: XWPFTableRow,
        cantSplit: Boolean = true,
        repeatHeader: Boolean = false
    ) {
        try {
            row.isCantSplitRow = cantSplit
            if (repeatHeader) {
                row.isRepeatHeader = true
            }
        } catch (_: Exception) {
        }
    } // Close applyTableRowProperties

    /**
     * Applies cell-level OOXML layout: horizontal merge (`w:gridSpan`), vertical merge (`w:vMerge`),
     * vertical centering (`w:vAlign`), explicit DXA cell width (`w:tcW`), and optional light shading.
     */
    fun applyCellProperties( // Configure gridSpan, vMerge, vAlign, width & optional shading on XWPFTableCell
        cell: XWPFTableCell,
        colSpan: Int = 1,
        vMerge: STMerge.Enum? = null,
        verticalAlign: STVerticalJc.Enum = STVerticalJc.CENTER,
        widthTwips: Int? = null,
        shadingFillHex: String? = null
    ) {
        try {
            val ctTc = cell.ctTc
            val tcPr = if (ctTc.isSetTcPr) ctTc.tcPr else ctTc.addNewTcPr()
            if (colSpan > 1) {
                val gs = if (tcPr.isSetGridSpan) tcPr.gridSpan else tcPr.addNewGridSpan()
                gs.`val` = BigInteger.valueOf(colSpan.toLong())
            }
            if (vMerge != null) {
                val vm = if (tcPr.isSetVMerge) tcPr.vMerge else tcPr.addNewVMerge()
                if (vMerge == STMerge.RESTART) {
                    vm.`val` = STMerge.RESTART
                }
                // For STMerge.CONTINUE, OOXML omits or sets continue; setting CONTINUE is valid in Word & LibreOffice
                else {
                    vm.`val` = STMerge.CONTINUE
                }
            }
            val va = if (tcPr.isSetVAlign) tcPr.vAlign else tcPr.addNewVAlign()
            va.`val` = verticalAlign

            if (widthTwips != null && widthTwips > 0) {
                val tcW = if (tcPr.isSetTcW) tcPr.tcW else tcPr.addNewTcW()
                tcW.type = STTblWidth.DXA
                tcW.w = BigInteger.valueOf(widthTwips.coerceAtLeast(360).toLong())
            }
            if (!shadingFillHex.isNullOrBlank()) {
                val shd = if (tcPr.isSetShd) tcPr.shd else tcPr.addNewShd()
                shd.`val` = STShd.CLEAR
                shd.color = "auto"
                shd.fill = shadingFillHex
            }
        } catch (_: Exception) {
        }
    } // Close applyCellProperties

    /**
     * Configures fixed table layout (`w:tblLayout w:type="fixed"`), explicit `<w:tblW>` in DXA,
     * `<w:tblGrid><w:gridCol w:w="..."/></w:tblGrid>`, and `<w:tcW>` on every cell so Word and
     * LibreOffice preserve exact proportional column widths.
     */
    fun applyFixedTableColumnWidths( // Write exact OOXML tblGrid and cell widths in twips (DXA)
        table: XWPFTable,
        colWidthsTwips: IntArray,
        totalWidthTwips: Int
    ) {
        if (colWidthsTwips.isEmpty()) return
        try {
            val ctTbl = table.ctTbl
            val tblPr = ctTbl.tblPr ?: ctTbl.addNewTblPr()

            val tblW = if (tblPr.isSetTblW) tblPr.tblW else tblPr.addNewTblW()
            tblW.type = STTblWidth.DXA
            tblW.w = BigInteger.valueOf(totalWidthTwips.coerceAtLeast(1440).toLong())

            val tblLayout = if (tblPr.isSetTblLayout) tblPr.tblLayout else tblPr.addNewTblLayout()
            tblLayout.type = STTblLayoutType.FIXED

            val tblGrid = ctTbl.tblGrid ?: ctTbl.addNewTblGrid()
            while (tblGrid.sizeOfGridColArray() > 0) {
                tblGrid.removeGridCol(0)
            }
            for (widthTwip in colWidthsTwips) {
                val col = tblGrid.addNewGridCol()
                col.w = BigInteger.valueOf(widthTwip.coerceAtLeast(360).toLong())
            }

            for (row in table.rows) {
                val cells = row.tableCells
                for (cIdx in 0 until minOf(cells.size, colWidthsTwips.size)) {
                    val ctTc = cells[cIdx].ctTc
                    val tcPr = if (ctTc.isSetTcPr) ctTc.tcPr else ctTc.addNewTcPr()
                    val tcW = if (tcPr.isSetTcW) tcPr.tcW else tcPr.addNewTcW()
                    tcW.type = STTblWidth.DXA
                    tcW.w = BigInteger.valueOf(colWidthsTwips[cIdx].coerceAtLeast(360).toLong())
                }
            }
        } catch (_: Exception) {
        }
    } // Close applyFixedTableColumnWidths
} // Close OoxmlStyleHelper
