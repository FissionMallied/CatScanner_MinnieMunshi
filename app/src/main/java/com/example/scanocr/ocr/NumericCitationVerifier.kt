package com.example.scanocr.ocr // Dedicated OCR utilities package

import com.example.scanocr.data.OcrBlockData // Spatial OCR blocks
import com.example.scanocr.data.OcrLineData // Spatial OCR lines
import kotlin.math.max // Padding bounds
import kotlin.math.min // Clamping bounds

/**
 * Low-confidence numeric, date, currency, Khasra/plot, or case-citation word selected for
 * zoomed crop self-verification (both ML Kit Mode 3x zoomed re-OCR and AI Mode VLM check).
 */
data class SuspectNumericWord( // Suspect numeric/date/citation token descriptor
    val blockIdx: Int,
    val lineIdx: Int,
    val wordIdx: Int,
    val text: String,
    val confidence: Float,
    val bounds: BoxBounds
) // Close SuspectNumericWord

/**
 * Pure-JVM **Zoomed Numeric, Date & Citation Self-Verification** planner and in-place patcher
 * ported from `PdfOcrWordStudio` (`PerformNumericSelfVerification` + `crop_boxes`):
 *
 * - Scans every word (`OcrWordData`) across BOTH body paragraphs and table cells for dates
 *   (`12.05.2024`), writ/case/Khasra numbers (`19418/2024`, `418/2`), currency amounts (`50,000`),
 *   and multi-digit ASCII or Devanagari (`०-९`) numbers whose word confidence falls below threshold
 *   — even when the enclosing line's average confidence exceeded the strip escalation gate!
 * - Pads tightly around the suspect word for cubic upscaling to `minH = 96 px`.
 * - Strictly validates verified tokens (single-line, concise, numeric-bearing, zero prose hallucination)
 *   and patches both `OcrWordData` and its enclosing `OcrLineData.text` cleanly in-place.
 */
object NumericCitationVerifier { // Pure-JVM suspect numeric finder, validator & in-place patcher

    // Matches ASCII (0-9) and Devanagari (०-९) multi-digit numbers, dates, case numbers, rupee amounts, and PAN/GSTIN alphanumeric IDs
    val NUMERIC_ENTITY_REGEX = Regex("(?:[0-9OIl]{2}[A-Z]{4,5}[0-9OIlA]{4}[A-Z0-9]{2,4}|[A-Z]{2,5}[0-9OIl]{4,}[A-Z0-9]*|[0-9\u0966-\u096F]{2,}(?:[.,/:-][0-9\u0966-\u096F]+)*)")

    const val ML_KIT_WORD_CONF_THRESHOLD = 0.82f // Re-verify suspect numeric/GST/date words strictly below 82% in ML Kit Mode
    const val VLM_WORD_CONF_THRESHOLD = 0.78f // Re-verify suspect numeric words below 78% in AI Mode
    const val DEFAULT_MAX_SUSPECTS_PER_PAGE = 8 // Bound latency while catching critical legal/invoice numbers & GST/dates

    /**
     * Scans all blocks, lines, and words (including table cells) for low-confidence numeric/date/
     * citation tokens, returning the [maxSuspects] lowest-confidence candidates sorted ascending.
     */
    fun findSuspectNumericWords( // Discover lowest-confidence numeric/date/citation words across page
        blocks: List<OcrBlockData>,
        confThreshold: Float = ML_KIT_WORD_CONF_THRESHOLD,
        maxSuspects: Int = DEFAULT_MAX_SUSPECTS_PER_PAGE
    ): List<SuspectNumericWord> {
        if (blocks.isEmpty() || maxSuspects <= 0) return emptyList()
        val suspects = mutableListOf<SuspectNumericWord>()

        for ((bIdx, block) in blocks.withIndex()) {
            for ((lIdx, line) in block.lines.withIndex()) {
                for ((wIdx, word) in line.words.withIndex()) {
                    val txt = word.text.trim()
                    if (txt.length < 2 || txt.length > 36) continue
                    if (word.confidence >= confThreshold) continue
                    val bounds = word.boxBounds ?: continue
                    if (bounds.width < 12 || bounds.height < 8) continue
                    if (!NUMERIC_ENTITY_REGEX.containsMatchIn(txt)) continue
                    suspects.add(
                        SuspectNumericWord(
                            blockIdx = bIdx,
                            lineIdx = lIdx,
                            wordIdx = wIdx,
                            text = txt,
                            confidence = word.confidence,
                            bounds = bounds
                        )
                    )
                }
            }
        }

        return suspects.sortedBy { it.confidence }.take(maxSuspects)
    } // Close findSuspectNumericWords

    /**
     * Computes a padded crop box around [wordBounds] giving multi-digit dates and slash-separated
     * case numbers breathing room (`~2.5%` horizontal, `~1.0%` vertical, minimum `14×8 px`).
     */
    fun computePaddedZoomCropBounds( // Compute safe padded crop bounds around suspect numeric token
        wordBounds: BoxBounds,
        pageWidth: Int,
        pageHeight: Int
    ): BoxBounds {
        val padX = max(14, (pageWidth * 0.022f).toInt().coerceAtMost(48))
        val padY = max(8, (pageHeight * 0.009f).toInt().coerceAtMost(24))
        val l = (wordBounds.left - padX).coerceIn(0, max(0, pageWidth - 2))
        val t = (wordBounds.top - padY).coerceIn(0, max(0, pageHeight - 2))
        val r = (wordBounds.right + padX).coerceIn(l + 1, max(l + 1, pageWidth))
        val b = (wordBounds.bottom + padY).coerceIn(t + 1, max(t + 1, pageHeight))
        return BoxBounds(l, t, r, b)
    } // Close computePaddedZoomCropBounds

    /**
     * Validates a candidate verified token returned by zoomed ML Kit re-OCR or a `<2 GB` VLM:
     * rejects empty strings, multi-line commentary, excessive length expansion, or non-numeric hallucinations.
     */
    fun isValidVerifiedNumericToken(original: String, candidate: String): Boolean { // Guard against non-numeric hallucinations
        val clean = candidate.trim().trim('"', '\'', '`')
        if (clean.isEmpty() || clean.length > 40 || clean.contains('\n') || clean.contains('\r')) return false
        if (!NUMERIC_ENTITY_REGEX.containsMatchIn(clean)) return false
        // Reject verbose explanations (> 2.4x original length and > 14 chars)
        if (clean.length > max(14, (original.length * 2.4f).toInt())) return false
        val origDigits = countDigits(original)
        val candDigits = countDigits(clean)
        if (origDigits >= 2 && candDigits == 0) return false
        if (original.contains('/') && !clean.contains('/')) return false
        if (origDigits >= 3 && candDigits <= origDigits / 2) return false
        return true
    } // Close isValidVerifiedNumericToken

    /**
     * Extracts the cleanest numeric token from a zoomed crop output when padding accidentally
     * picked up an adjacent punctuation/word fragment.
     */
    fun extractBestNumericToken(original: String, rawZoomText: String): String? { // Isolate exact verified numeric token
        val clean = rawZoomText.trim().trim('"', '\'', '`')
        if (clean.isEmpty()) return null
        if (isValidVerifiedNumericToken(original, clean) && !clean.contains(' ')) {
            return clean
        }
        val matches = NUMERIC_ENTITY_REGEX.findAll(clean).map { it.value }.toList()
        if (matches.isEmpty()) return null
        val origLen = NUMERIC_ENTITY_REGEX.find(original)?.value?.length ?: original.length
        val best = matches.minByOrNull { kotlin.math.abs(it.length - origLen) } ?: return null
        return if (isValidVerifiedNumericToken(original, best)) best else null
    } // Close extractBestNumericToken

    /**
     * Patches verified numeric/date/citation tokens cleanly in-place inside [blocks], updating BOTH
     * `OcrWordData.text/confidence` and the enclosing `OcrLineData.text` without altering layout geometry.
     */
    fun patchVerifiedNumericWordsInBlocks( // Apply confirmed numeric corrections in-place
        blocks: List<OcrBlockData>,
        verifiedReplacements: Map<SuspectNumericWord, Pair<String, Float>>
    ): Pair<List<OcrBlockData>, Int> {
        if (verifiedReplacements.isEmpty()) return Pair(blocks, 0)

        val byBlockLine = verifiedReplacements.entries.groupBy { Pair(it.key.blockIdx, it.key.lineIdx) }
        var patchedCount = 0

        val updatedBlocks = blocks.mapIndexed { bIdx, block ->
            val newLines = block.lines.mapIndexed { lIdx, line ->
                val lineEntries = byBlockLine[Pair(bIdx, lIdx)] ?: return@mapIndexed line
                val mutableWords = line.words.toMutableList()
                var lineText = line.text
                var linePatched = false

                for ((suspect, replacement) in lineEntries) {
                    val (newToken, newConf) = replacement
                    if (newToken == suspect.text) continue
                    if (!isValidVerifiedNumericToken(suspect.text, newToken)) continue

                    if (suspect.wordIdx in mutableWords.indices) {
                        val oldW = mutableWords[suspect.wordIdx]
                        mutableWords[suspect.wordIdx] = oldW.copy(
                            text = newToken,
                            confidence = max(oldW.confidence, newConf)
                        )
                    }
                    // Replace exact token occurrence in line text (falling back to reconstructing from words)
                    val idx = lineText.indexOf(suspect.text)
                    if (idx >= 0) {
                        lineText = lineText.substring(0, idx) + newToken + lineText.substring(idx + suspect.text.length)
                        linePatched = true
                        patchedCount++
                    } else if (mutableWords.isNotEmpty()) {
                        lineText = mutableWords.joinToString(" ") { it.text }
                        linePatched = true
                        patchedCount++
                    }
                }

                if (linePatched) {
                    line.copy(
                        text = lineText,
                        words = mutableWords,
                        confidence = max(line.confidence, mutableWords.map { it.confidence }.average().toFloat()),
                        isOrthographicallyPolished = true
                    )
                } else {
                    line
                }
            }
            block.copy(lines = newLines)
        }

        return Pair(updatedBlocks, patchedCount)
    } // Close patchVerifiedNumericWordsInBlocks

    private fun countDigits(s: String): Int {
        var c = 0
        for (ch in s) {
            if (ch in '0'..'9' || ch.code in 0x0966..0x096F) c++
        }
        return c
    }
} // Close NumericCitationVerifier
