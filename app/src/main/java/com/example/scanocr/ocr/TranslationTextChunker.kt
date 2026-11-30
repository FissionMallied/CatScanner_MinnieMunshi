package com.example.scanocr.ocr // Declare OCR & text utility package

import com.example.scanocr.DetectedLanguage // Language enum for multi-page aggregation
import com.example.scanocr.LanguageDetector // Script + lexical language detector

/**
 * Pure-JVM sentence/paragraph chunking and multi-page language aggregation helpers for
 * **Google ML Kit Translate** (100% offline ML Kit neural MT — ZERO AI models used for translation).
 *
 * Solves two major ML Kit translation quality failures on Hindi/Marathi legal documents:
 * 1. Prevents ML Kit NMT truncation/degradation on long paragraphs (>400 chars) by splitting
 *    at Devanagari dandas (`।`, `॥`) and sentence punctuation while preserving abbreviations,
 *    dates, section numbers, and explicit line breaks.
 * 2. Prevents Page-0 language misclassification (e.g., an English court stamp or cover page
 *    causing a 24-page Hindi legal document to be misidentified as English).
 */
object TranslationTextChunker { // Stateless pure-JVM ML Kit text chunker & multi-page language voter

    const val DEFAULT_MAX_CHUNK_CHARS = 360 // Optimal ML Kit NMT context window avoiding long-sequence truncation

    private val NON_BREAK_ABBREVIATIONS = setOf( // Common Hindi/Marathi/English abbreviations ending with '.'
        "mr.", "mrs.", "ms.", "dr.", "prof.", "no.", "sr.", "jr.", "vs.", "etc.", "st.", "dt.",
        "sec.", "art.", "para.", "vol.", "ch.", "fig.", "rs.", "shri.", "smt.", "adv.",
        "सं.", "डॉ.", "प्रो.", "श्री.", "श्रीमती.", "दि.", "क्र.", "नं.", "पृ.", "अनु.", "ई."
    )

    /**
     * Returns `true` when [text] contains translatable linguistic letters (Latin or Indic) rather than
     * purely digits, dates, case numbers, or punctuation symbols that ML Kit should leave verbatim.
     */
    fun isTranslatableText(text: String): Boolean { // Skip pure-numeric / punctuation chunks so ML Kit doesn't garble numbers
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        for (ch in trimmed) {
            val c = ch.code
            val isAsciiLetter = c in 0x0041..0x005A || c in 0x0061..0x007A
            val isIndicLetter = (c in 0x0904..0x0939) || (c in 0x0958..0x0961) || // Devanagari vowels/consonants (excluding digits 0966..096F & danda 0964..0965)
                (c in 0x0985..0x09B9) || // Bengali
                (c in 0x0A85..0x0AB9) || // Gujarati
                (c in 0x0B85..0x0BB9) || // Tamil
                (c in 0x0C05..0x0C39) || // Telugu
                (c in 0x0C85..0x0CB9)    // Kannada
            if (isAsciiLetter || isIndicLetter) return true
        }
        return false
    } // Close isTranslatableText

    /**
     * Splits a single paragraph (without newlines) into sentence-aligned chunks each <= [maxChunkChars],
     * respecting Devanagari dandas (`।`, `॥`), ASCII sentence terminators (`.`, `?`, `!`, `;`),
     * and never splitting inside decimal numbers, dates (`12.05.2024`), or common abbreviations.
     */
    fun splitParagraphIntoChunks( // Pack sentences into optimal ML Kit chunks
        paragraph: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS
    ): List<String> {
        val trimmed = paragraph.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length <= maxChunkChars) return listOf(trimmed)

        val sentences = splitIntoSentences(trimmed)
        if (sentences.isEmpty()) return listOf(trimmed)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        for (sentence in sentences) {
            val s = sentence.trim()
            if (s.isEmpty()) continue
            if (s.length > maxChunkChars) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                chunks.addAll(hardSplitOnWordBoundary(s, maxChunkChars))
                continue
            }
            if (current.isNotEmpty() && current.length + 1 + s.length > maxChunkChars) {
                chunks.add(current.toString().trim())
                current.clear()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(s)
        }
        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }
        return chunks
    } // Close splitParagraphIntoChunks

    /**
     * Translates multi-line text through [translateSingleChunk] (Google ML Kit Translate) while strictly
     * preserving `\n` line structure, splitting long lines at sentence boundaries, and leaving
     * pure-numeric/punctuation lines untouched.
     */
    suspend fun translatePreservingLineBreaks( // Line- and sentence-aware ML Kit translation driver
        text: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
        translateSingleChunk: suspend (String) -> String
    ): String {
        if (text.isBlank()) return text
        val rawLines = text.split('\n')
        val outLines = ArrayList<String>(rawLines.size)

        for (rawLine in rawLines) {
            if (!isTranslatableText(rawLine)) {
                outLines.add(rawLine)
                continue
            }
            val leadingWs = rawLine.takeWhile { it == ' ' || it == '\t' }
            val trailingWs = rawLine.takeLastWhile { it == ' ' || it == '\t' }
            val core = rawLine.trim()
            val chunks = splitParagraphIntoChunks(core, maxChunkChars)
            if (chunks.isEmpty()) {
                outLines.add(rawLine)
                continue
            }
            val translatedParts = ArrayList<String>(chunks.size)
            for (chunk in chunks) {
                if (!isTranslatableText(chunk)) {
                    translatedParts.add(chunk)
                } else {
                    translatedParts.add(translateSingleChunk(chunk).trim())
                }
            }
            outLines.add(leadingWs + translatedParts.joinToString(" ") + trailingWs)
        }
        return outLines.joinToString("\n")
    } // Close translatePreservingLineBreaks

    /**
     * Splits a paragraph into individual sentences on `।`, `॥`, `.`, `?`, `!`, `;` while guarding
     * decimal numbers, dates, and abbreviations.
     */
    fun splitIntoSentences(text: String): List<String> { // Safe multi-script sentence splitter
        val result = mutableListOf<String>()
        val buf = StringBuilder()
        var i = 0
        val len = text.length

        while (i < len) {
            val ch = text[i]
            buf.append(ch)

            val isHardIndicEnd = ch == '।' || ch == '॥'
            val isAsciiSentenceEnd = ch == '?' || ch == '!' || ch == ';'
            val isDot = ch == '.'

            if (isHardIndicEnd || isAsciiSentenceEnd || isDot) {
                // Consume consecutive closing punctuation (e.g., '॥', '...', '?"', '।)')
                while (i + 1 < len && text[i + 1] in charArrayOf('।', '॥', '.', '?', '!', '"', '\'', ')', ']')) {
                    i++
                    buf.append(text[i])
                }

                val nextIsBoundary = (i + 1 >= len) || text[i + 1].isWhitespace()
                var shouldSplit = isHardIndicEnd || (isAsciiSentenceEnd && nextIsBoundary)

                if (isDot && nextIsBoundary) {
                    val currentText = buf.toString().trim()
                    val lastToken = currentText.substringAfterLast(' ').lowercase()
                    val prevChar = if (i > 0) text[i - 1] else ' '
                    val nextNonWs = run {
                        var k = i + 1
                        while (k < len && text[k].isWhitespace()) k++
                        if (k < len) text[k] else '\u0000'
                    }
                    // Do not split on numbered list prefix like "1." or "2." or known abbreviations
                    val isListNumber = lastToken.length <= 4 && lastToken.dropLast(1).all { it.isDigit() }
                    val isAbbrev = NON_BREAK_ABBREVIATIONS.contains(lastToken)
                    val isSingleInitial = lastToken.length == 2 && lastToken[0].isLetter()
                    val isNumericInside = prevChar.isDigit() && nextNonWs.isDigit()
                    shouldSplit = !isListNumber && !isAbbrev && !isSingleInitial && !isNumericInside
                }

                if (shouldSplit) {
                    val sentence = buf.toString().trim()
                    if (sentence.isNotEmpty()) result.add(sentence)
                    buf.clear()
                }
            }
            i++
        }

        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) result.add(tail)
        return result
    } // Close splitIntoSentences

    private fun hardSplitOnWordBoundary(text: String, maxChars: Int): List<String> { // Fallback split for unpunctuated walls of text
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        for (w in words) {
            if (cur.isNotEmpty() && cur.length + 1 + w.length > maxChars) {
                parts.add(cur.toString())
                cur.clear()
            }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(w)
        }
        if (cur.isNotEmpty()) parts.add(cur.toString())
        return parts
    } // Close hardSplitOnWordBoundary

    /**
     * Selects up to 3 representative page indices (`0`, middle, last) for multi-page PDF language
     * inspection so an English cover page or rubber stamp on page 0 never misclassifies a multi-page
     * Hindi/Marathi document.
     */
    fun pickInspectionPageIndices(pageCount: Int): List<Int> { // Sample start, middle, and end pages
        if (pageCount <= 0) return emptyList()
        if (pageCount == 1) return listOf(0)
        if (pageCount == 2) return listOf(0, 1)
        return listOf(0, pageCount / 2, pageCount - 1).distinct()
    } // Close pickInspectionPageIndices

    /**
     * Aggregates language detection across multiple page/section text samples using total script
     * character evidence so incidental English headers/stamps on page 0 cannot override a dominant
     * Devanagari or regional Indic document body.
     */
    fun detectDocumentLanguageFromSamples(samples: List<String>): DetectedLanguage { // Whole-document script + lexical vote
        val combined = samples.filter { it.isNotBlank() }.joinToString("\n")
        if (combined.isBlank()) return DetectedLanguage.UNKNOWN
        return LanguageDetector.detectFromScriptAndText(combined)
    } // Close detectDocumentLanguageFromSamples
} // Close TranslationTextChunker
