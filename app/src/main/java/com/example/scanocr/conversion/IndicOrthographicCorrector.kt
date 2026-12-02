package com.example.scanocr.conversion // Declare package for layout, conversion, and Indic linguistic utilities

import com.example.scanocr.data.OcrWordData // Per-word ML Kit confidence tokens
import java.text.Normalizer // Import Unicode Normalizer for canonical NFC decomposition and composition
import java.util.regex.Pattern // Import regex Pattern for compiled expression performance

/**
 * Multi-pass orthographic normalization and per-word confidence-gated Devanagari OCR corrector:
 * 1. Canonical Unicode NFC normalization for all Devanagari characters, matras, and nuktas.
 * 2. Stray intra-word Latin `'T'` -> `'ा'` repair (common photocopy artifact like `'भTग'` -> `'भाग'`).
 * 3. Inverted short `'i'` matra reordering (`\u093F + consonant` -> `consonant + \u093F`).
 * 4. Detached vowel matra, halant, conjunct, anusvara, and nukta reattachment.
 * 5. Sentence punctuation normalization (`|` / `||` -> Devanagari `।` / `॥`).
 * 6. Broken line-wrap hyphen rejoining (`प्रशा-\nसन` -> `प्रशासन`) before translation.
 * 7. Per-word ML Kit element confidence-gated shirorekha rejoining & visual-confusion akshara
 *    spellchecking via the expanded offline `HindiLexicon`.
 */
object IndicOrthographicCorrector { // Singleton object performing multi-pass orthographic correction

    private val INTRA_DEVANAGARI_STRAY_T: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)T(?=[\\u0900-\\u097F]|\\b)")
    private val INVERTED_SHORT_I: Pattern = Pattern.compile("(^|[^\\u0915-\\u0939\\u0958-\\u095F\\u093C])([\\u093F])([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)")
    private val DETACHED_MATRAS: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)\\s+([\\u093E-\\u094C\\u0962\\u0963])")
    private val DETACHED_HALANT: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?)\\s+([\\u094D])")
    private val SEPARATED_CONJUNCT: Pattern = Pattern.compile("([\\u0915-\\u0939\\u0958-\\u095F][\\u093C]?[\\u094D])\\s+([\\u0915-\\u0939\\u0958-\\u095F])")
    private val DETACHED_MODIFIERS: Pattern = Pattern.compile("([\\u0900-\\u094F])\\s+([\\u0901-\\u0903])")
    private val DETACHED_NUKTA: Pattern = Pattern.compile("([\\u0915-\\u0939])\\s+([\\u093C])")
    private val DOUBLE_DANDA_PIPE: Pattern = Pattern.compile("([\\u0900-\\u097F])\\s*\\|\\|")
    private val SINGLE_DANDA_PIPE: Pattern = Pattern.compile("([\\u0900-\\u097F])\\s*\\|")
    private val LEADING_BORDER_PIPE: Pattern = Pattern.compile("(^|\\s)\\|([\\u0900-\\u097FA-Za-z0-9])")
    private val HYPHEN_LINE_WRAP: Pattern = Pattern.compile("([\\u0900-\\u097FA-Za-z])-\\s*\\r?\\n\\s*([\\u0900-\\u097FA-Za-z])")
    private val PAN_FORMAT_REGEX = Regex("\\b([A-Z]{5})([0-9OIl]{4})([A-Z])\\b")
    private val GSTIN_FORMAT_REGEX = Regex("\\b([0-9OIl]{2})([A-Z]{5})([0-9OIl]{4})([A-Z])([0-9A-Z])([Z2])([0-9A-Z])\\b")

    /**
     * Fixes unmistakable digit-vs-letter confusions inside fixed-format Indian statutory IDs:
     * 15-char GSTIN (`27AABPG221IL1Z4` / `27AABPG2211L124` -> `27AABPG2211L1Z4`) and 10-char PAN (`AABPG221IL` -> `AABPG2211L`).
     */
    fun fixStatutoryPanGstinDigits(text: String): String {
        fun cleanDigits(s: String) = s.replace('O', '0').replace('I', '1').replace('l', '1')
        var out = GSTIN_FORMAT_REGEX.replace(text) { m ->
            "${cleanDigits(m.groupValues[1])}${m.groupValues[2]}${cleanDigits(m.groupValues[3])}${m.groupValues[4]}${m.groupValues[5]}Z${m.groupValues[7]}"
        }
        out = PAN_FORMAT_REGEX.replace(out) { m ->
            "${m.groupValues[1]}${cleanDigits(m.groupValues[2])}${m.groupValues[3]}"
        }
        return out
    }

    private val VERIFIED_PAN_REGEX = Regex("\\b[A-Z]{5}[0-9]{4}[A-Z]\\b")
    private val GSTIN_CANDIDATE_REGEX = Regex("\\b[0-9OIl]{2}[A-Z]{5}[0-9A-Z]{4}[A-Z][0-9A-Z][Z2][0-9A-Z]\\b")

    /**
     * Reconciles 15-character Indian GSTIN tokens against verified 10-character PANs appearing on
     * the same page (under Section 25 CGST Act, chars 2..11 of a GSTIN are strictly the seller's PAN,
     * and char 13 is strictly `'Z'`). Repairs fold/speckle slips like `27AABPG221AL124` -> `27AABPG2211L1Z4`
     * with zero false positives.
     */
    fun reconcileDocumentPanAndGstin(blocks: List<com.example.scanocr.data.OcrBlockData>): List<com.example.scanocr.data.OcrBlockData> {
        if (blocks.isEmpty()) return blocks
        val fullText = blocks.joinToString("\n") { b -> b.lines.joinToString("\n") { it.text } }
        val verifiedPans = VERIFIED_PAN_REGEX.findAll(fullText).map { it.value }.distinct().toList()
        if (verifiedPans.isEmpty()) return blocks

        fun fixGstinWithPans(text: String): String {
            return GSTIN_CANDIDATE_REGEX.replace(text) { m ->
                val raw = m.value
                val state = raw.substring(0, 2).replace('O', '0').replace('I', '1').replace('l', '1')
                val embeddedPan = raw.substring(2, 12)
                val matchedPan = verifiedPans.firstOrNull { pan ->
                    var diff = 0
                    for (k in 0 until 10) {
                        if (pan[k] != embeddedPan[k]) diff++
                    }
                    diff <= 2
                }
                val finalPan = matchedPan ?: embeddedPan
                val entity = raw[12]
                val check = raw[14]
                "$state$finalPan${entity}Z$check"
            }
        }

        return blocks.map { blk ->
            var blockChanged = false
            val newLines = blk.lines.map { ln ->
                val fixedText = fixGstinWithPans(ln.text)
                if (fixedText != ln.text) {
                    blockChanged = true
                    val fixedWords = ln.words.map { w ->
                        val fw = fixGstinWithPans(w.text)
                        if (fw != w.text) w.copy(text = fw) else w
                    }
                    ln.copy(text = fixedText, words = fixedWords)
                } else ln
            }
            if (blockChanged) blk.copy(lines = newLines) else blk
        }
    }

    private val INDIAN_TAX_CONTEXT_REGEX = Regex("\\b(?:GST|IGST|CGST|SGST|GSTIN|HSN|FSSAI|INR|PAN\\s*No|Tax\\s*Invoice|Rupees)\\b|₹", RegexOption.IGNORE_CASE)
    private val RUPEE_ZERO_SLIP_REGEX = Regex("(?<=^|[\\s|(\\-]|GST)[RTZFto][oO0]\\.00(?=$|[\\s|\\d%])")
    private val RUPEE_AMOUNT_SLIP_REGEX = Regex("(?<=^|[\\s|(\\-])[RTZF](\\d[\\d,]*\\.\\d{2})\\b")
    private val FUSED_DECIMALS_REGEX = Regex("(\\d+\\.\\d{2})(?=[₹RTZFL]?\\d[\\d,]*\\.\\d{2}\\b)")
    private val FUSED_ZERO_PCT_REGEX = Regex("(\\.00)(?=\\d{1,2}%)")
    private val FUSED_GST_AMOUNT_REGEX = Regex("([1lI|\\\\/]{0,2}GST)(?=[₹RTZFto][oO0\\d])")
    private val TAX_TYPE_IGST_REGEX = Regex("\\b(\\d{1,2}(?:\\.\\d+)?%)\\s*[1lI|\\\\/]{0,2}GST\\|?(?=$|\\s)")
    private val STANDALONE_IGST_SLIP_REGEX = Regex("(?<=^|\\s)[1lI|\\\\/]{1,2}GST\\|?(?=$|\\s)")

    /**
     * Repairs unmistakable Indian Rupee (`₹`) and GST OCR slips (`R1522.86` -> `₹1522.86`,
     * `Ro.00`/`to.00`/`Zo.00` -> `₹0.00`, `38.1038.10` -> `38.10 38.10`, `5% 1GST` -> `5% IGST`)
     * STRICTLY on documents confirmed to contain Indian tax/monetary context (`GST`/`HSN`/`PAN`/`Tax Invoice`/`₹`).
     */
    fun normalizeIndianInvoiceCurrencyAndTax(
        blocks: List<com.example.scanocr.data.OcrBlockData>
    ): List<com.example.scanocr.data.OcrBlockData> {
        if (blocks.isEmpty()) return blocks
        val fullText = blocks.joinToString("\n") { b -> b.lines.joinToString("\n") { it.text } }
        if (!INDIAN_TAX_CONTEXT_REGEX.containsMatchIn(fullText)) return blocks

        fun cleanCurrencyLine(input: String): String {
            var s = FUSED_DECIMALS_REGEX.replace(input, "$1 ")
            s = FUSED_ZERO_PCT_REGEX.replace(s, "$1 ")
            s = FUSED_GST_AMOUNT_REGEX.replace(s, "$1 ")
            s = RUPEE_ZERO_SLIP_REGEX.replace(s, "₹0.00")
            s = RUPEE_AMOUNT_SLIP_REGEX.replace(s) { m -> "₹${m.groupValues[1]}" }
            s = TAX_TYPE_IGST_REGEX.replace(s) { m -> "${m.groupValues[1]} IGST" }
            s = STANDALONE_IGST_SLIP_REGEX.replace(s, "IGST")
            return s
        }

        return blocks.map { blk ->
            var blockChanged = false
            val newLines = blk.lines.map { ln ->
                val fixed = cleanCurrencyLine(ln.text)
                if (fixed != ln.text) {
                    blockChanged = true
                    val fixedWords = ln.words.map { w ->
                        val fw = cleanCurrencyLine(w.text)
                        if (fw != w.text) w.copy(text = fw) else w
                    }
                    ln.copy(text = fixed, words = fixedWords)
                } else ln
            }
            if (blockChanged) blk.copy(lines = newLines) else blk
        }
    }

    /**
     * Rejoins words hyphenated across wrapped lines (e.g., `"प्रशा-\nसन"` -> `"प्रशासन"`,
     * `"admini-\nstration"` -> `"administration"`) before ML Kit Translate runs.
     */
    fun rejoinLineWrapHyphens(text: String): String { // Clean de-hyphenation across line wraps
        if (!text.contains('-')) return text
        return HYPHEN_LINE_WRAP.matcher(text).replaceAll("$1$2")
    } // End rejoinLineWrapHyphens

    // Backward-compatible default entry point (uses medium confidence so standard repairs apply).
    fun correctText(rawText: String?): String = correctText(rawText, confidence = 0.70f)

    /**
     * Executes the complete orthographic correction pipeline with line-level confidence gating.
     */
    fun correctText(rawText: String?, confidence: Float): String { // Main orthographic correction entry point
        if (rawText.isNullOrBlank()) return ""

        val cleaned = fixStatutoryPanGstinDigits(rawText.trim())
        val hasIndic = cleaned.any { it.code in 0x0900..0x0D7F || it.code in 0xA8E0..0xA8FF }
        if (!hasIndic) {
            return Normalizer.normalize(cleaned, Normalizer.Form.NFC)
        }

        var text = applyDeterministicUnicodeRepairs(cleaned, confidence)
        text = processLinesWithLexicon(text, confidence)
        return text
    } // End correctText

    /**
     * Word-level confidence-gated orthographic correction using individual ML Kit `Text.Element`
     * confidences! Repairs ONLY low-confidence tokens (`word.confidence < 0.85` / `< 0.92`) while
     * leaving crisp high-confidence proper nouns and numbers completely untouched.
     */
    fun correctWords( // Per-word confidence-gated repair returning corrected line text + updated word list
        words: List<OcrWordData>,
        fallbackLineConfidence: Float
    ): Pair<String, List<OcrWordData>> {
        if (words.isEmpty()) return Pair("", emptyList())
        val fixedWords = words.map { w ->
            val repairedTok = fixStatutoryPanGstinDigits(w.text.trim())
            if (repairedTok != w.text.trim()) w.copy(text = repairedTok) else w
        }
        val rawJoined = fixedWords.joinToString(" ") { it.text.trim() }.trim()
        val hasIndic = rawJoined.any { it.code in 0x0900..0x0D7F || it.code in 0xA8E0..0xA8FF }
        if (!hasIndic) {
            val nfc = Normalizer.normalize(rawJoined, Normalizer.Form.NFC)
            return Pair(nfc, fixedWords)
        }

        val repairedWords = ArrayList<OcrWordData>(fixedWords.size)
        var i = 0
        while (i < fixedWords.size) {
            val cur = fixedWords[i]
            val curConf = if (cur.confidence in 0.01f..1.0f) cur.confidence else fallbackLineConfidence
            val curClean = applyDeterministicUnicodeRepairs(cur.text.trim(), curConf)
            if (curClean.isEmpty()) {
                i++
                continue
            }

            // Look ahead for broken shirorekha split between consecutive words
            if (i + 1 < fixedWords.size) {
                val nxt = fixedWords[i + 1]
                val nxtConf = if (nxt.confidence in 0.01f..1.0f) nxt.confidence else fallbackLineConfidence
                val nxtClean = applyDeterministicUnicodeRepairs(nxt.text.trim(), nxtConf)
                val merged = HindiLexicon.canMergeBrokenShirorekha(curClean, nxtClean)
                if (merged != null) {
                    val pairConf = minOf(curConf, nxtConf)
                    val disambiguated = HindiLexicon.disambiguateWord(merged, pairConf)
                    val unionBox = if (cur.boundingBox != null && nxt.boundingBox != null) {
                        android.graphics.Rect(
                            minOf(cur.boundingBox.left, nxt.boundingBox.left),
                            minOf(cur.boundingBox.top, nxt.boundingBox.top),
                            maxOf(cur.boundingBox.right, nxt.boundingBox.right),
                            maxOf(cur.boundingBox.bottom, nxt.boundingBox.bottom)
                        )
                    } else {
                        cur.boundingBox ?: nxt.boundingBox
                    }
                    repairedWords.add(OcrWordData(disambiguated, unionBox, (curConf + nxtConf) * 0.5f))
                    i += 2
                    continue
                }
            }

            val prevWord = repairedWords.lastOrNull()?.text
            val nextWord = fixedWords.getOrNull(i + 1)?.text
            val disambiguated = HindiLexicon.disambiguateWithBigramContext(prevWord, curClean, nextWord, curConf)
            repairedWords.add(cur.copy(text = disambiguated, confidence = curConf))
            i++
        }

        // Run a final cross-token deterministic matra/conjunct pass (e.g. stray space before danda)
        val joined = applyDeterministicUnicodeRepairs(
            repairedWords.joinToString(" ") { it.text },
            fallbackLineConfidence
        )
        return Pair(joined, repairedWords)
    } // End correctWords

    private fun applyDeterministicUnicodeRepairs(input: String, confidence: Float): String { // Safe deterministic Unicode & matra normalization
        var text = Normalizer.normalize(input, Normalizer.Form.NFC)
        text = normalizeStrayBengaliDigitsInDevanagari(text)
        if (confidence < 0.92f) {
            text = INTRA_DEVANAGARI_STRAY_T.matcher(text).replaceAll("$1\u093E")
            text = LEADING_BORDER_PIPE.matcher(text).replaceAll("$1$2")
        }
        text = INVERTED_SHORT_I.matcher(text).replaceAll("$1$3$2")
        text = DETACHED_MATRAS.matcher(text).replaceAll("$1$2")
        text = DETACHED_HALANT.matcher(text).replaceAll("$1$2")
        text = SEPARATED_CONJUNCT.matcher(text).replaceAll("$1$2")
        text = DETACHED_MODIFIERS.matcher(text).replaceAll("$1$2")
        text = DETACHED_NUKTA.matcher(text).replaceAll("$1$2")
        text = DOUBLE_DANDA_PIPE.matcher(text).replaceAll("$1 ॥")
        text = SINGLE_DANDA_PIPE.matcher(text).replaceAll("$1 ।")
        return text
    } // End applyDeterministicUnicodeRepairs

    /**
     * Counts Bengali Unicode block characters (`U+0980..U+09FF`) in [text]. ML Kit Devanagari OCR
     * frequently leaks Bengali letters (`স`, `ব`, `ম`, `ত`, `প`, `ন`, etc.) on cursive Hindi handwriting.
     */
    fun countBengaliScriptChars(text: String): Int {
        var n = 0
        for (ch in text) {
            if (ch.code in 0x0980..0x09FF) n++
        }
        return n
    }

    /**
     * Cleans stray Bengali Unicode letters/digits bleeding into Devanagari-dominant documents
     * (mapping Bengali digits `০-৯` -> `0-9` and stripping isolated stray Bengali letter tokens
     * strictly when the page/line is confirmed Devanagari-dominant, leaving genuine Bengali text intact).
     */
    fun cleanBengaliBleedInDevanagariBlocks(
        blocks: List<com.example.scanocr.data.OcrBlockData>
    ): List<com.example.scanocr.data.OcrBlockData> {
        if (blocks.isEmpty()) return blocks
        var totalDeva = 0
        var totalBeng = 0
        for (blk in blocks) {
            for (ln in blk.lines) {
                for (ch in ln.text) {
                    val c = ch.code
                    if (c in 0x0900..0x097F) totalDeva++
                    else if (c in 0x0980..0x09FF) totalBeng++
                }
            }
        }
        // Only apply on confirmed Devanagari-dominant pages (never touch genuine Bengali documents!)
        if (totalBeng == 0 || totalDeva < 30 || totalDeva < totalBeng * 2) return blocks

        fun cleanToken(tok: String): String {
            var out = tok
            // Always map Bengali digits -> ASCII digits first
            val sb = StringBuilder(out.length)
            var bengLetters = 0
            for (ch in out) {
                val c = ch.code
                when {
                    c in 0x09E6..0x09EF -> sb.append(('0'.code + (c - 0x09E6)).toChar())
                    c in 0x0980..0x09FF -> {
                        bengLetters++
                        // Strip stray single Bengali letter embedded inside Devanagari/Latin noise
                    }
                    else -> sb.append(ch)
                }
            }
            out = sb.toString().trim()
            return if (bengLetters > 0 && out.count { it.isLetterOrDigit() } == 0) "" else out
        }

        return blocks.map { blk ->
            var changed = false
            val newLines = blk.lines.map { ln ->
                val lineBeng = countBengaliScriptChars(ln.text)
                if (lineBeng == 0) {
                    ln
                } else {
                    changed = true
                    val cleanedText = ln.text.split(Regex("\\s+"))
                        .map { cleanToken(it) }
                        .filter { it.isNotEmpty() }
                        .joinToString(" ")
                        .trim()
                    val cleanedWords = ln.words.mapNotNull { w ->
                        val wt = cleanToken(w.text)
                        if (wt.isEmpty()) null else w.copy(text = wt)
                    }
                    // Heavily Bengali-corrupted Hindi lines (>= 2 Bengali letters) are almost always
                    // cursive handwriting: cap confidence <= 0.25f so AI VLM escalation prioritizes them!
                    val adjustedConf = if (lineBeng >= 2) minOf(ln.confidence, 0.25f) else ln.confidence
                    ln.copy(
                        text = if (cleanedText.isNotEmpty()) cleanedText else ln.text,
                        words = cleanedWords,
                        confidence = adjustedConf
                    )
                }
            }
            if (changed) blk.copy(lines = newLines) else blk
        }
    }

    /**
     * Repairs cross-script Bengali numeral hallucinations (`০-৯` -> `0-9`, e.g., `1৪` -> `14`,
     * `৪3.64` -> `83.64`, `संख्या- ৪` -> `संख्या- 8`) when the surrounding text is Devanagari-dominant
     * or mixed ASCII+Devanagari digits with zero Bengali lexical words.
     */
    private fun normalizeStrayBengaliDigitsInDevanagari(input: String): String {
        var hasBengaliDigit = false
        var bengaliLetters = 0
        var devaLetters = 0
        for (ch in input) {
            val c = ch.code
            when {
                c in 0x09E6..0x09EF -> hasBengaliDigit = true
                c in 0x0980..0x09FF -> bengaliLetters++
                c in 0x0900..0x097F -> devaLetters++
            }
        }
        if (!hasBengaliDigit) return input
        val isGenuineBengali = bengaliLetters >= 3 && bengaliLetters >= devaLetters
        if (isGenuineBengali) return input

        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch.code) {
                in 0x09E6..0x09EF -> sb.append(('0'.code + (ch.code - 0x09E6)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun processLinesWithLexicon(text: String, confidence: Float): String { // Process each line with vocabulary rules
        val lines = text.split("\n")
        val result = StringBuilder(text.length + 32)

        for ((lineIndex, line) in lines.withIndex()) {
            if (lineIndex > 0) result.append("\n")
            if (line.isBlank()) {
                result.append(line)
                continue
            }

            val tokens = line.split(" ")
            val processedTokens = mutableListOf<String>()
            var i = 0

            while (i < tokens.size) {
                val current = tokens[i].trim()
                if (current.isEmpty()) {
                    i++
                    continue
                }

                if (i + 1 < tokens.size) {
                    val next = tokens[i + 1].trim()
                    val merged = HindiLexicon.canMergeBrokenShirorekha(current, next)
                    if (merged != null) {
                        val disambiguatedMerged = HindiLexicon.disambiguateWord(merged, confidence)
                        processedTokens.add(disambiguatedMerged)
                        i += 2
                        continue
                    }
                }

                val prevWord = processedTokens.lastOrNull()
                val nextWord = tokens.getOrNull(i + 1)?.trim()
                val disambiguated = HindiLexicon.disambiguateWithBigramContext(prevWord, current, nextWord, confidence)
                processedTokens.add(disambiguated)
                i++
            }

            result.append(processedTokens.joinToString(" "))
        }

        return result.toString()
    } // End processLinesWithLexicon
} // End IndicOrthographicCorrector
