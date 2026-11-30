package com.example.scanocr.conversion // Declare conversion package for OOXML Word typography and table helpers

import org.apache.poi.xwpf.usermodel.XWPFParagraph // Apache POI paragraph handle for tab stops
import org.apache.poi.xwpf.usermodel.XWPFRun // Apache POI run handle for OOXML rPr manipulation
import org.apache.poi.xwpf.usermodel.XWPFTable // Apache POI table handle for fixed tblGrid and column widths
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc // OOXML tab stop alignment enum (LEFT, CENTER, RIGHT)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblLayoutType // OOXML table layout type (FIXED vs AUTOFIT)
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTblWidth // OOXML table/cell width unit enum (DXA = twips)
import java.math.BigInteger // BigInteger for OOXML twips and half-point sizes

/**
 * Low-level OOXML styling utilities for Apache POI 5.x ensuring Microsoft Word, LibreOffice,
 * and Google Docs render Devanagari and other Indic complex scripts with accurate fonts,
 * exact half-point `w:szCs` scaling, `w:lang w:bidi`, native right-aligned tab stops, and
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
     * or maps an explicit BCP-47 language code override (e.g., `"hi"`, `"mr"`, `"gu"`, `"bn"`, `"kn"`, `"ta"`, `"te"`).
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
     * - Sets valid single font names on `<w:rFonts w:ascii="..." w:hAnsi="..." w:cs="..." w:eastAsia="..."/>`
     * - Sets BOTH `<w:sz>` and `<w:szCs>` in half-points so Devanagari renders at the exact calibrated point size
     * - Sets BOTH `<w:b>` and `<w:bCs>` when bold
     * - Sets `<w:lang w:val="en-US" w:bidi="hi-IN"/>` (or matching Indic locale) for accurate Indic shaping
     */
    fun applyRunTypography( // Configure full OOXML Latin + Complex-Script run properties
        run: XWPFRun,
        text: String,
        fontSizePt: Double,
        isBold: Boolean = false,
        colorHex: String? = null,
        overrideFontSpec: String? = null,
        overrideLangCode: String? = null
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

        // Standard POI setters for basic compatibility
        run.setFontSize(clampedPt)
        run.isBold = isBold
        if (!colorHex.isNullOrBlank()) {
            run.color = colorHex
        }

        try {
            val ctr = run.ctr
            val rPr = if (ctr.isSetRPr) ctr.rPr else ctr.addNewRPr()

            // 1. Explicit w:rFonts (single valid font names for ascii, hAnsi, cs, eastAsia)
            val rFonts = rPr.rFontsList.firstOrNull() ?: rPr.addNewRFonts()
            rFonts.ascii = latinFont
            rFonts.hAnsi = latinFont
            rFonts.cs = csFont
            rFonts.eastAsia = csFont

            // 2. Explicit w:sz and w:szCs in half-points (fixes tiny Devanagari fallback in Word/LibreOffice)
            val halfPoints = BigInteger.valueOf((clampedPt * 2.0).toLong().coerceAtLeast(14L))
            val sz = rPr.szList.firstOrNull() ?: rPr.addNewSz()
            sz.`val` = halfPoints
            val szCs = rPr.szCsList.firstOrNull() ?: rPr.addNewSzCs()
            szCs.`val` = halfPoints

            // 3. Explicit w:bCs for bold complex-script Devanagari headings/labels
            if (isBold) {
                if (rPr.bCsList.isEmpty()) {
                    rPr.addNewBCs()
                }
            }

            // 4. Explicit w:lang w:bidi for Indic OpenType shaper
            if (bidiLang != null) {
                val lang = rPr.langList.firstOrNull() ?: rPr.addNewLang()
                lang.`val` = "en-US"
                lang.bidi = bidiLang
            }
        } catch (_: Exception) {
            // Safe fallback if XMLBeans implementation differs
            run.fontFamily = if (hasIndic) csFont else latinFont
        }
    } // Close applyRunTypography

    /**
     * Adds a native OOXML tab stop (`<w:tabs><w:tab w:val="..." w:pos="..."/></w:tabs>`) on [paragraph].
     */
    fun applyTabStop( // Add right-aligned or center-aligned OOXML tab stop at exact twips position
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
            tabStop.pos = BigInteger.valueOf(positionTwips.coerceAtLeast(360).toLong())
        } catch (_: Exception) {
            // Ignore if schema does not expose tabs
        }
    } // Close applyTabStop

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

            // Set explicit total table width in DXA (twips)
            val tblW = if (tblPr.isSetTblW) tblPr.tblW else tblPr.addNewTblW()
            tblW.type = STTblWidth.DXA
            tblW.w = BigInteger.valueOf(totalWidthTwips.coerceAtLeast(1440).toLong())

            // Enforce fixed table layout so column proportions match the physical document
            val tblLayout = if (tblPr.isSetTblLayout) tblPr.tblLayout else tblPr.addNewTblLayout()
            tblLayout.type = STTblLayoutType.FIXED

            // Rebuild tblGrid with exact gridCol entries matching colWidthsTwips
            val tblGrid = ctTbl.tblGrid ?: ctTbl.addNewTblGrid()
            while (tblGrid.sizeOfGridColArray() > 0) {
                tblGrid.removeGridCol(0)
            }
            for (widthTwip in colWidthsTwips) {
                val col = tblGrid.addNewGridCol()
                col.w = BigInteger.valueOf(widthTwip.coerceAtLeast(480).toLong())
            }

            // Set explicit tcW (DXA) on every cell in every row
            for (row in table.rows) {
                val cells = row.tableCells
                for (cIdx in 0 until minOf(cells.size, colWidthsTwips.size)) {
                    val ctTc = cells[cIdx].ctTc
                    val tcPr = if (ctTc.isSetTcPr) ctTc.tcPr else ctTc.addNewTcPr()
                    val tcW = if (tcPr.isSetTcW) tcPr.tcW else tcPr.addNewTcW()
                    tcW.type = STTblWidth.DXA
                    tcW.w = BigInteger.valueOf(colWidthsTwips[cIdx].coerceAtLeast(480).toLong())
                }
            }
        } catch (_: Exception) {
            // Fall back cleanly if POI XMLBeans schema differs
        }
    } // Close applyFixedTableColumnWidths
} // Close OoxmlStyleHelper
