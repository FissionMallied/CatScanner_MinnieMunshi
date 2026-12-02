package com.example.scanocr.ocr // OCR & non-AI ML Kit translation helper package

import android.graphics.Rect // Pixel bounding boxes for layout-first PDF translation
import com.example.scanocr.DetectedLanguage // Per-block script check
import com.example.scanocr.LanguageDetector // Script detection guard
import com.example.scanocr.conversion.DocxLayoutGeometry // Table cell binning & map caption checks
import com.example.scanocr.conversion.IndicOrthographicCorrector // Pre-translation OCR & hyphen cleanup
import com.example.scanocr.conversion.LayoutBoundingBox // Layout regions
import com.example.scanocr.conversion.LayoutCategory // Layout categories (TABLE, FIGURE, CAPTION, etc.)
import com.example.scanocr.conversion.PageLayoutModel // Shared canonical figure enclosure & category predicates
import com.example.scanocr.conversion.RuledTableGrid // Physical OpenCV table grid
import com.example.scanocr.conversion.TextLineBox // Pure-JVM line box
import com.example.scanocr.data.OcrBlockData // Spatial OCR blocks
import com.example.scanocr.data.OcrLineData // Spatial OCR lines
import kotlin.math.max // Overlap math
import kotlin.math.min // Overlap math

/**
 * Deterministic pre/post processing carrier for **Google ML Kit Translate** (ZERO AI models!).
 */
data class MaskedTranslationInput( // Masked text + exact restoration slot table
    val maskedText: String, // Text with opaque placeholders ready for ML Kit Translate
    val slotRestorations: Map<String, String> // Placeholder key -> exact target-language restoration string
) // Close MaskedTranslationInput

/**
 * Result of layout-first PDF page translation preserving table cells & embedded maps cleanly.
 */
data class LayoutPreservingTranslatedPage( // Translated spatial blocks + optional map legends
    val translatedBlocks: List<OcrBlockData>, // Translated blocks with exact cell/paragraph bounding boxes
    val figureTranslatedLegends: Map<Int, String> // Optional translated map-label note per 0-based figure index
) // Close LayoutPreservingTranslatedPage

/**
 * **100% Deterministic, Strictly Non-AI** accuracy booster for **Google ML Kit Translate**:
 *
 * 1. **Pre-Translation OCR & Hyphen Repair**: Rejoins wrapped hyphens (`प्रशा-\nसन` -> `प्रशासन`)
 *    and repairs detached Devanagari matras before ML Kit Translate sees the text.
 * 2. **Protected-Token Placeholder Masking**: Shields dates (`12.05.2024`), writ/case numbers
 *    (`19418/2024`), currency (`रु. 50,000/-`, `Rs. 5000/-`), section citations, and codes inside
 *    opaque neutral tokens (`ZXN0XZ`...) so ML Kit never garbles numbers or citations.
 * 3. **Deterministic Indian Legal / Revenue / Official Glossary**: Longest-match slot substitution
 *    for unambiguous multi-word judicial & land-record terminology (`प्रतिशपथ पत्र` <-> `Counter Affidavit`,
 *    `अधिशासी अधिकारी` <-> `Executive Officer`, `नजरी नक्शा` <-> `Site Map`, `खसरा संख्या` <-> `Khasra No.`,
 *    `सातबारा उतारा` <-> `7/12 Land Extract`, etc.) without using any LLM/AI!
 * 4. **Indic <-> Indic English-Pivot Protection**: Protects shared Sanskrit/Tatsama judicial vocabulary
 *    and uses shorter clause chunks (`<= 200` chars) on pairs like `hi -> mr` where ML Kit pivots
 *    internally through English (`hi -> en -> mr`).
 * 5. **Layout-First PDF Table & Figure Preservation**: Translates detected tables **cell-by-cell**
 *    (permanently fixing the vertical-column table collapse bug!) while keeping map-interior labels
 *    out of body prose and optionally producing a compact italicized translated map legend!
 */
object TranslationGlossaryAndMasker { // Deterministic zero-AI enhancer for Google ML Kit Translate

    private val PROTECTED_TOKEN_REGEX = Regex(
        "(?:" +
            "(?:Rs\\.?|INR|₹|रु\\.?)\\s*[0-9०-९][0-9०-९,\\.]*(?:/-)?" + // Currency amounts
            "|(?:[0-9०-९]{1,2}[./-][0-9०-९]{1,2}[./-][0-9०-९]{2,4})" + // Dates dd.mm.yyyy / dd/mm/yyyy
            "|(?:[0-9०-९]{1,6}/[0-9०-९]{1,6}(?:/[0-9०-९]{1,4})?)" + // Case/Writ/Khasra slash numbers (e.g. 19418/2024)
            "|(?:[A-Z]{2,5}\\([A-Z]\\)\\s*No\\.?\\s*[0-9]+/[0-9]{2,4})" + // English Writ Petition numbers W.P.(C) No. 123/2024
            "|(?:[0-9०-९]+(?:\\.[0-9०-९]+)?\\s*%)" + // Percentages
            ")"
    )

    // Curated unambiguous Hindi/Marathi -> English legal, revenue, municipal & map terms (longest-first sorted)
    private val INDIC_TO_EN_GLOSSARY: List<Pair<String, String>> = listOf(
        "व्यवहार प्रकीर्ण याचिका" to "Civil Miscellaneous Writ Petition",
        "माननीय उच्च न्यायालय" to "Hon'ble High Court",
        "उच्चतम न्यायालय" to "Supreme Court",
        "उच्च न्यायालय" to "High Court",
        "अपर जिलाधिकारी" to "Additional District Magistrate",
        "उपजिलाधिकारी" to "Sub-Divisional Magistrate",
        "अधिशासी अधिकारी" to "Executive Officer",
        "जिलाधिकारी" to "District Magistrate",
        "अनापत्ति प्रमाणपत्र" to "No Objection Certificate",
        "अनापत्ति प्रमाण पत्र" to "No Objection Certificate",
        "प्रतिशपथ पत्र" to "Counter Affidavit",
        "प्रतिशपथपत्र" to "Counter Affidavit",
        "शपथ पत्र" to "Affidavit",
        "शपथपत्र" to "Affidavit",
        "प्रतिज्ञापत्र" to "Affidavit",
        "नजरी नक्शा" to "Site Map",
        "नजरी नक़्शा" to "Site Map",
        "स्थल मानचित्र" to "Site Plan",
        "स्थल निरीक्षण" to "Site Inspection",
        "स्थगन आदेश" to "Stay Order",
        "स्थगनादेश" to "Stay Order",
        "अंतरिम आदेश" to "Interim Order",
        "अंतिम आदेश" to "Final Order",
        "शासनादेश" to "Government Order",
        "खसरा संख्या" to "Khasra No.",
        "खसरा सं." to "Khasra No.",
        "गाटा संख्या" to "Plot No.",
        "गाटा सं." to "Plot No.",
        "वाद संख्या" to "Case No.",
        "वाद सं." to "Case No.",
        "रिट संख्या" to "Writ No.",
        "रिट सं." to "Writ No.",
        "पत्रांक संख्या" to "Letter No.",
        "पत्रांक" to "Letter No.",
        "सातबारा उतारा" to "7/12 Land Extract",
        "सातबारा" to "7/12 Land Extract",
        "खतौनी" to "Khatauni (Land Record)",
        "खसरा" to "Khasra",
        "दाखिल खारिज" to "Mutation",
        "नामांतरण" to "Mutation",
        "फेरफार" to "Mutation Entry",
        "बैनामा" to "Sale Deed",
        "विक्रयपत्र" to "Sale Deed",
        "खरेदीखत" to "Sale Deed",
        "इकरारनामा" to "Agreement",
        "वकालतनामा" to "Vakalatnama",
        "मुख्तारनामा" to "Power of Attorney",
        "पट्टाधारक" to "Leaseholder",
        "पट्टेदार" to "Lessee",
        "खातेदार" to "Tenure Holder",
        "अतिक्रमण" to "Encroachment",
        "चौहद्दी" to "Boundaries",
        "चतुःसीमा" to "Boundaries",
        "अनुक्रमणिका" to "Index",
        "संलग्नक" to "Annexure",
        "सर्किल रेट" to "Circle Rate",
        "फ्रीहोल्ड" to "Freehold",
        "नजूल" to "Nazul Land",
        "स्थायी अधिवक्ता" to "Standing Counsel",
        "शासकीय अधिवक्ता" to "Government Counsel",
        "प्रतिपक्षीगण" to "Respondents",
        "प्रतिपक्षी" to "Opposite Party",
        "प्रत्यर्थी" to "Respondent",
        "प्रतिवादी" to "Defendant",
        "वादी" to "Plaintiff",
        "याची" to "Petitioner",
        "याचिकाकर्ता" to "Petitioner",
        "आवेदक" to "Applicant",
        "अर्जदार" to "Applicant",
        "तहसीलदार" to "Tehsildar",
        "लेखपाल" to "Lekhpal",
        "पटवारी" to "Patwari",
        "तलाठी" to "Talathi",
        "नगरपालिका" to "Municipality",
        "महानगरपालिका" to "Municipal Corporation",
        "ग्रामपंचायत" to "Gram Panchayat",
        "निस्तारण" to "Disposal",
        "पृष्ठांकन" to "Endorsement",
        "मूलप्रति" to "Original Copy",
        "प्रमाणित प्रति" to "Certified Copy",
        "छायाप्रति" to "Photocopy",
        "अधोहस्ताक्षरी" to "Undersigned",
        "अनुमोदनोपरान्त" to "Post-Approval"
    ).sortedByDescending { it.first.length }

    // Curated English -> Hindi legal & official glossary (longest-first sorted)
    private val EN_TO_HI_GLOSSARY: List<Pair<String, String>> = listOf(
        "Civil Miscellaneous Writ Petition" to "व्यवहार प्रकीर्ण याचिका",
        "Additional District Magistrate" to "अपर जिलाधिकारी",
        "Sub-Divisional Magistrate" to "उपजिलाधिकारी",
        "No Objection Certificate" to "अनापत्ति प्रमाणपत्र",
        "Hon'ble High Court" to "माननीय उच्च न्यायालय",
        "Counter Affidavit" to "प्रतिशपथ पत्र",
        "Executive Officer" to "अधिशासी अधिकारी",
        "District Magistrate" to "जिलाधिकारी",
        "Government Order" to "शासनादेश",
        "Standing Counsel" to "स्थायी अधिवक्ता",
        "Site Inspection" to "स्थल निरीक्षण",
        "Certified Copy" to "प्रमाणित प्रति",
        "Supreme Court" to "उच्चतम न्यायालय",
        "Interim Order" to "अंतरिम आदेश",
        "Final Order" to "अंतिम आदेश",
        "High Court" to "उच्च न्यायालय",
        "Stay Order" to "स्थगन आदेश",
        "Circle Rate" to "सर्किल रेट",
        "Sale Deed" to "बैनामा",
        "Site Plan" to "स्थल मानचित्र",
        "Site Map" to "नजरी नक्शा",
        "Leaseholder" to "पट्टाधारक",
        "Encroachment" to "अतिक्रमण",
        "Affidavit" to "शपथपत्र",
        "Annexure" to "संलग्नक",
        "Khasra No." to "खसरा संख्या"
    ).sortedByDescending { it.first.length }

    // Shared Sanskrit/Tatsama Devanagari legal vocabulary protected across Indic <-> Indic English pivots (e.g. hi <-> mr)
    private val SHARED_DEVANAGARI_TATSAMA: List<String> = listOf(
        "उच्चतम न्यायालय", "उच्च न्यायालय", "जिलाधिकारी", "अपर जिलाधिकारी", "तहसीलदार",
        "महानगरपालिका", "नगरपालिका", "ग्रामपंचायत", "अधिसूचना", "प्राधिकरण", "प्रतिवादी",
        "शपथपत्र", "अतिक्रमण", "अधिनियम", "प्रमाणपत्र", "हस्ताक्षर", "कार्यालय", "न्यायालय"
    ).sortedByDescending { it.length }

    /**
     * Returns optimal ML Kit chunk size: shorter (`200` chars) for Indic<->Indic pairs that route
     * internally through an English pivot (`hi -> en -> mr`), and `360` chars for direct pairs.
     */
    fun recommendedChunkChars(sourceLangCode: String, targetLangCode: String): Int { // Pivot-aware chunk size
        val srcEn = sourceLangCode.equals("en", ignoreCase = true)
        val tgtEn = targetLangCode.equals("en", ignoreCase = true)
        return if (!srcEn && !tgtEn) 200 else TranslationTextChunker.DEFAULT_MAX_CHUNK_CHARS
    } // Close recommendedChunkChars

    /**
     * Prepares [rawText] deterministically before invoking Google ML Kit Translate:
     * 1. De-hyphenates wrapped words and repairs detached Devanagari matras.
     * 2. Masks dates, case/khasra numbers, currency, and percentages into neutral tokens.
     * 3. Protects high-precision Indian legal/revenue glossary terms (or shared Tatsama compounds
     *    for Devanagari<->Devanagari pivot pairs).
     */
    fun prepareForMlKitTranslation( // Deterministic zero-AI pre-masking for ML Kit Translate
        rawText: String,
        sourceLangCode: String,
        targetLangCode: String
    ): MaskedTranslationInput {
        if (rawText.isBlank()) return MaskedTranslationInput(rawText, emptyMap())

        val src = sourceLangCode.lowercase()
        val tgt = targetLangCode.lowercase()

        // 1. Pre-translation wrap-hyphen repair & deterministic Devanagari orthographic cleanup
        var working = IndicOrthographicCorrector.rejoinLineWrapHyphens(rawText)
        if (src == "hi" || src == "mr") {
            working = IndicOrthographicCorrector.correctText(working, confidence = 0.80f)
        }

        val slots = LinkedHashMap<String, String>()
        var slotCounter = 0

        fun allocSlot(prefix: String, restoredValue: String): String {
            val token = "ZX${prefix}${slotCounter++}XZ"
            slots[token] = restoredValue
            return token
        }

        // 2. Mask protected structured numeric tokens (dates, case numbers, currency, percentages)
        working = PROTECTED_TOKEN_REGEX.replace(working) { match ->
            val rawTok = match.value
            val normalizedVal = if (tgt == "en") {
                convertDevanagariDigitsToAscii(rawTok)
                    .replace("रु.", "Rs.")
                    .replace("रु", "Rs.")
            } else {
                rawTok
            }
            allocSlot("N", normalizedVal)
        }

        // 3. Deterministic legal/revenue glossary masking (longest-match first)
        when {
            (src == "hi" || src == "mr") && tgt == "en" -> {
                for ((srcTerm, enTerm) in INDIC_TO_EN_GLOSSARY) {
                    if (working.contains(srcTerm)) {
                        val tok = allocSlot("G", enTerm)
                        working = working.replace(srcTerm, " $tok ")
                    }
                }
            }
            src == "en" && tgt == "hi" -> {
                for ((enTerm, hiTerm) in EN_TO_HI_GLOSSARY) {
                    val regex = Regex("\\b${Regex.escape(enTerm)}\\b", RegexOption.IGNORE_CASE)
                    if (regex.containsMatchIn(working)) {
                        val tok = allocSlot("G", hiTerm)
                        working = regex.replace(working, " $tok ")
                    }
                }
            }
            (src == "hi" && tgt == "mr") || (src == "mr" && tgt == "hi") -> {
                // Protect shared Devanagari Tatsama legal compounds across ML Kit's English pivot!
                for (tatsama in SHARED_DEVANAGARI_TATSAMA) {
                    if (working.contains(tatsama)) {
                        val tok = allocSlot("T", tatsama)
                        working = working.replace(tatsama, " $tok ")
                    }
                }
            }
        }

        // Collapse redundant spaces introduced around tokens while preserving explicit newlines
        val cleaned = working.replace(Regex("[ \\t]{2,}"), " ").trim()
        return MaskedTranslationInput(cleaned, slots)
    } // Close prepareForMlKitTranslation

    /**
     * Restores all protected numeric tokens and legal glossary slots after Google ML Kit Translate
     * returns, resilient to minor case or whitespace changes ML Kit NMT may introduce around tokens.
     */
    fun restoreAfterMlKitTranslation( // Resilient deterministic post-restoration
        translatedText: String,
        input: MaskedTranslationInput,
        targetLangCode: String
    ): String {
        var out = translatedText
        for ((token, restored) in input.slotRestorations) {
            // Exact match first, then case-insensitive / space-tolerant match (e.g., "zx g 0 xz")
            if (out.contains(token)) {
                out = out.replace(token, restored)
            } else {
                val prefix = token.substring(2, 3)
                val num = token.substring(3, token.length - 2)
                val tolerant = Regex("z\\s*x\\s*$prefix\\s*$num\\s*x\\s*z", RegexOption.IGNORE_CASE)
                out = tolerant.replace(out, Regex.escapeReplacement(restored))
            }
        }

        val tgt = targetLangCode.lowercase()
        if (tgt == "en") {
            out = convertDevanagariDigitsToAscii(out)
        } else if (tgt == "hi" || tgt == "mr") {
            // Normalize stray trailing ASCII pipes to Devanagari danda
            out = out.replace(Regex("([\\u0900-\\u097F])\\s*\\|"), "$1।")
        }

        return out
            .replace(Regex(" +([,.;:?!।॥])"), "$1")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()
    } // Close restoreAfterMlKitTranslation

    /**
     * Converts Devanagari digits `०..९` (`U+0966..U+096F`) to ASCII `0..9`.
     */
    fun convertDevanagariDigitsToAscii(text: String): String { // Clean numeral conversion for English output
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val c = ch.code
            if (c in 0x0966..0x096F) {
                sb.append(('0'.code + (c - 0x0966)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    } // Close convertDevanagariDigitsToAscii

    /**
     * **Layout-First PDF Page Translation** (PERMANENTLY FIXES the vertical-column table destruction bug!):
     *
     * Runs on the detected [layoutBoxes] and [ruledGrids] BEFORE translation:
     * 1. **TABLE regions**: Bins original OCR lines into exact `(row, col)` cells via `DocxLayoutGeometry`
     *    and translates **each cell individually** (preserving exact cell bounding boxes & multi-line
     *    rows so `PdfLayoutReconstructor` builds a rock-solid translated Word table!).
     * 2. **FIGURE / CHART / STAMP / SEAL regions**: Suppresses interior map-label OCR blocks from
     *    polluting body prose, and optionally builds a compact italicized `"Map Labels (Translated): ..."`
     *    legend entry for readable labels inside the map!
     * 3. **PARAGRAPH / HEADING / CAPTION / HEADER / FOOTER regions**: Translates cleanly preserving
     *    alignment, font size, ink color, boldness, and skips already-target-language text!
     */
    suspend fun translatePagePreservingLayout( // Layout-first cell-by-cell & figure-aware PDF translator
        ocrBlocks: List<OcrBlockData>,
        layoutBoxes: List<LayoutBoundingBox>,
        ruledGrids: List<RuledTableGrid>,
        pageWidth: Int,
        pageSourceLangCode: String,
        targetLangCode: String,
        translateChunkFn: suspend (text: String, effectiveSourceCode: String) -> String
    ): LayoutPreservingTranslatedPage {
        if (ocrBlocks.isEmpty()) return LayoutPreservingTranslatedPage(emptyList(), emptyMap())

        val figureBoxes = layoutBoxes.filter { PageLayoutModel.isVisualFigureCategory(it.category) }
        val tableBoxes = layoutBoxes.filter { it.category == LayoutCategory.TABLE }

        val handledBlocks = mutableSetOf<OcrBlockData>()
        val resultBlocks = mutableListOf<OcrBlockData>()
        val figureLegends = LinkedHashMap<Int, String>()

        // 1. Handle FIGURE regions: consume interior map labels via single canonical PageLayoutModel predicate
        for ((figIdx, fig) in figureBoxes.withIndex()) {
            val figBounds = fig.toBoxBounds()
            val interiorBlocks = ocrBlocks.filter { blk ->
                val bBounds = blk.boxBounds ?: return@filter false
                val txt = blk.lines.joinToString(" ") { it.text }.trim()
                if (DocxLayoutGeometry.isMapOrFigureCaptionLine(txt)) return@filter false // Keep caption as editable caption!
                PageLayoutModel.isBoundsEnclosedIn(bBounds, figBounds)
            }
            handledBlocks.addAll(interiorBlocks)

            // Build compact translated legend from readable interior map labels (up to 10 unique labels)
            val readableLabels = interiorBlocks
                .flatMap { it.lines }
                .map { it.text.trim() }
                .filter { it.length >= 2 && TranslationTextChunker.isTranslatableText(it) }
                .distinct()
                .take(10)
            if (readableLabels.isNotEmpty()) {
                val translatedLabels = readableLabels.mapNotNull { lbl ->
                    val effSrc = resolveEffectiveSourceLang(lbl, pageSourceLangCode, targetLangCode)
                    val tr = if (effSrc.equals(targetLangCode, ignoreCase = true)) {
                        lbl
                    } else {
                        translateChunkFn(lbl, effSrc).trim()
                    }
                    tr.ifBlank { null }
                }.distinct()
                if (translatedLabels.isNotEmpty()) {
                    val prefix = if (targetLangCode.equals("en", ignoreCase = true)) {
                        "Map Labels (Translated): "
                    } else {
                        "मानचित्र लेबल: "
                    }
                    figureLegends[figIdx] = prefix + translatedLabels.joinToString(" • ")
                }
            }
        }

        // 2. Handle TABLE regions CELL-BY-CELL (never collapsing vertical columns!)
        for (tableBox in tableBoxes) {
            val enclosed = ocrBlocks.filter { blk ->
                if (blk in handledBlocks) return@filter false
                val r = blk.boundingBox ?: return@filter false
                val cx = (r.left + r.right) / 2
                val cy = (r.top + r.bottom) / 2
                tableBox.contains(cx, cy) || tableBox.intersects(r.left, r.top, r.right, r.bottom)
            }
            if (enclosed.isEmpty()) continue
            handledBlocks.addAll(enclosed)

            val matchingGrid = ruledGrids.firstOrNull { g ->
                PageLayoutModel.intersectionOverMinArea(tableBox.toBoxBounds(), BoxBounds(g.left, g.top, g.right, g.bottom)) >= 0.35f
            }

            val lineBoxes = enclosed.flatMap { blk ->
                val withBoxes = blk.lines.flatMap { ln ->
                    DocxLayoutGeometry.splitLineByRuledColumns(ln, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, matchingGrid)
                }
                if (withBoxes.isNotEmpty()) {
                    withBoxes
                } else {
                    val r = blk.boundingBox
                    if (r != null) listOf(TextLineBox(blk.lines.joinToString(" ") { it.text.trim() }, r.left, r.top, r.right, r.bottom, blk.isHeading, blk.fontSizePt))
                    else emptyList()
                }
            }
            if (lineBoxes.isEmpty()) continue

            val alignedGrid = if (matchingGrid != null) {
                DocxLayoutGeometry.assignLinesToRuledGrid(lineBoxes, matchingGrid)
            } else {
                DocxLayoutGeometry.alignLinesToColumnGrid(lineBoxes, pageWidth, hasVisibleBorders = false)
            }

            val translatedCellLines = mutableListOf<OcrLineData>()
            for (row in alignedGrid.rows) {
                for (cellLines in row) {
                    if (cellLines.isEmpty()) continue
                    val cellRows = DocxLayoutGeometry.groupLinesIntoVisualRows(cellLines)
                    for (vRow in cellRows) {
                        val rawCellText = vRow.joinToString(" ") { it.text }.trim()
                        if (rawCellText.isEmpty()) continue
                        val cellLeft = vRow.minOf { it.left }
                        val cellTop = vRow.minOf { it.top }
                        val cellRight = vRow.maxOf { it.right }
                        val cellBottom = vRow.maxOf { it.bottom }
                        val effSrc = resolveEffectiveSourceLang(rawCellText, pageSourceLangCode, targetLangCode)
                        val translatedText = if (!TranslationTextChunker.isTranslatableText(rawCellText) ||
                            effSrc.equals(targetLangCode, ignoreCase = true)
                        ) {
                            if (targetLangCode.equals("en", ignoreCase = true)) convertDevanagariDigitsToAscii(rawCellText) else rawCellText
                        } else {
                            translateChunkFn(rawCellText, effSrc).trim().ifBlank { rawCellText }
                        }
                        translatedCellLines.add(
                            OcrLineData(
                                text = translatedText,
                                boundingBox = Rect().apply {
                                    left = cellLeft
                                    top = cellTop
                                    right = cellRight
                                    bottom = cellBottom
                                },
                                isTitleOrHeading = vRow.any { it.isHeading },
                                endsWithPunctuation = true,
                                confidence = vRow.map { it.confidence }.average().toFloat(),
                                isOrthographicallyPolished = true
                            )
                        )
                    }
                }
            }

            if (translatedCellLines.isNotEmpty()) {
                val firstEnclosed = enclosed.first()
                resultBlocks.add(
                    OcrBlockData(
                        lines = translatedCellLines,
                        boundingBox = tableBox.rect,
                        alignment = firstEnclosed.alignment,
                        isHeading = false,
                        fontSizePt = firstEnclosed.fontSizePt,
                        relativeTopPercent = firstEnclosed.relativeTopPercent,
                        relativeLeftPercent = firstEnclosed.relativeLeftPercent,
                        relativeWidthPercent = firstEnclosed.relativeWidthPercent,
                        inkColorHex = firstEnclosed.inkColorHex,
                        isBoldDetected = false
                    )
                )
            }
        }

        // 3. Handle all remaining non-table, non-figure blocks (headings, captions, prose, split rows)
        for (block in ocrBlocks) {
            if (block in handledBlocks) continue
            val blockLines = block.lines.filter { it.text.isNotBlank() }
            if (blockLines.isEmpty()) continue

            val hasSplitOrListRows = blockLines.size >= 2 && (
                blockLines.zipWithNext().any { (a, b) ->
                    val ba = a.boundingBox
                    val bb = b.boundingBox
                    ba != null && bb != null &&
                        DocxLayoutGeometry.verticalOverlapRatio(ba.top, ba.bottom, bb.top, bb.bottom) >= 0.42f
                } || blockLines.any { DocxLayoutGeometry.detectListOrClausePrefix(it.text) != null }
            )

            val translatedLines = if (hasSplitOrListRows) {
                blockLines.mapNotNull { ln ->
                    val raw = ln.text.trim()
                    if (raw.isEmpty()) return@mapNotNull null
                    val effSrc = resolveEffectiveSourceLang(raw, pageSourceLangCode, targetLangCode)
                    val tr = if (!TranslationTextChunker.isTranslatableText(raw) || effSrc.equals(targetLangCode, ignoreCase = true)) {
                        if (targetLangCode.equals("en", ignoreCase = true)) convertDevanagariDigitsToAscii(raw) else raw
                    } else {
                        translateChunkFn(raw, effSrc).trim().ifBlank { raw }
                    }
                    ln.copy(text = tr, isOrthographicallyPolished = true)
                }
            } else {
                val joinedRaw = IndicOrthographicCorrector.rejoinLineWrapHyphens(
                    blockLines.joinToString("\n") { it.text.trim() }
                ).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
                val effSrc = resolveEffectiveSourceLang(joinedRaw, pageSourceLangCode, targetLangCode)
                val tr = if (!TranslationTextChunker.isTranslatableText(joinedRaw) || effSrc.equals(targetLangCode, ignoreCase = true)) {
                    if (targetLangCode.equals("en", ignoreCase = true)) convertDevanagariDigitsToAscii(joinedRaw) else joinedRaw
                } else {
                    translateChunkFn(joinedRaw, effSrc).trim().ifBlank { joinedRaw }
                }
                if (tr.isNotBlank()) {
                    listOf(
                        OcrLineData(
                            text = tr,
                            boundingBox = block.boundingBox,
                            isTitleOrHeading = block.isHeading,
                            endsWithPunctuation = true,
                            confidence = blockLines.map { it.confidence }.average().toFloat(),
                            isOrthographicallyPolished = true
                        )
                    )
                } else {
                    emptyList()
                }
            }

            if (translatedLines.isNotEmpty()) {
                resultBlocks.add(block.copy(lines = translatedLines))
            }
        }

        // Preserve top-to-bottom spatial order
        val ordered = resultBlocks.sortedWith(compareBy<OcrBlockData> { it.boundingBox?.top ?: 0 }.thenBy { it.boundingBox?.left ?: 0 })
        return LayoutPreservingTranslatedPage(ordered, figureLegends)
    } // Close translatePagePreservingLayout

    private fun resolveEffectiveSourceLang( // Skip translating sentences/cells already in target language
        text: String,
        pageSourceLangCode: String,
        targetLangCode: String
    ): String {
        val detected = LanguageDetector.detectFromScriptAndText(text)
        return if (detected != DetectedLanguage.UNKNOWN && detected.code.equals(targetLangCode, ignoreCase = true)) {
            targetLangCode
        } else {
            pageSourceLangCode
        }
    } // Close resolveEffectiveSourceLang
} // Close TranslationGlossaryAndMasker
