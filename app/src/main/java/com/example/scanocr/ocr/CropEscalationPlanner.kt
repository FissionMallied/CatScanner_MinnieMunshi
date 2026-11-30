package com.example.scanocr.ocr // Declare dedicated on-device OCR utilities package

import kotlin.math.max // Max helper for padding & thresholds
import kotlin.math.min // Min helper for page clamping

/**
 * Contiguous multi-line crop region selected for compact (<2 GB) on-device Vision-Language Model
 * escalation (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B).
 * Grouping 1..5 consecutive low-confidence lines into one strip gives the VLM full Devanagari
 * sentence context while cutting latency by ~4-5x on full-page handwriting or degraded scans.
 */
data class EscalationStrip( // One padded image crop + its constituent line indices
    val lineIndices: List<Int>, // Indices into the line candidate list covered by this strip
    val cropBounds: BoxBounds, // Padded pixel rectangle to crop from the page bitmap
    val draftHint: String?, // Fast-OCR draft hint (omitted when fast-OCR confidence is too noisy)
    val meanConfidence: Float, // Mean fast-OCR confidence of lines in this strip
    val isLikelyHandwriting: Boolean // True when very low OCR confidence suggests cursive handwriting
) // Close EscalationStrip

/**
 * Pure-JVM planner deciding which lines need on-device multimodal vision escalation,
 * grouping them into compact multi-line strips, and validating VLM output against hallucinations
 * or conversational refusals before patching lines in-place inside spatial layout blocks.
 */
object CropEscalationPlanner { // Stateless crop escalation & VLM output validator

    const val CONFIDENCE_ESCALATION_THRESHOLD = 0.78f // Escalate lines below 78% recognition confidence
    const val DEVANAGARI_QUALITY_THRESHOLD = 0.85f // Escalate lines with malformed aksharas or script mixing
    const val HANDWRITING_CONFIDENCE_HINT_CUTOFF = 0.56f // Omit noisy ML Kit draft below 0.56 so it doesn't bias the VLM
    const val DEFAULT_MAX_LINES_PER_STRIP = 5 // Max consecutive lines merged into one Vision call
    const val DEFAULT_MAX_STRIP_HEIGHT_PX = 540 // Keep strip resolution sharp inside VLM vision budget
    const val DEFAULT_MAX_STRIPS_PER_PAGE = 10 // Bound total VLM calls per page for responsive mobile UX
    private const val STRIP_PAD_X_PX = 16 // Horizontal margin around crop
    private const val STRIP_PAD_Y_PX = 12 // Vertical margin preserving shirorekha & top/bottom matras

    private val REFUSAL_PATTERNS = listOf( // Common LLM refusal / meta-commentary strings to reject
        "i cannot read",
        "i can't read",
        "unable to read",
        "cannot transcribe",
        "can't transcribe",
        "unable to transcribe",
        "image is too blurry",
        "image is illegible",
        "i'm sorry",
        "i am sorry",
        "as an ai",
        "no readable text",
        "cannot decipher",
        "illegible"
    )

    private val PREAMBLE_PREFIXES = listOf( // Conversational prefixes to strip before accepting VLM text
        "here is the transcription:",
        "here is the transcribed text:",
        "transcribed text:",
        "transcription:",
        "ocr output:",
        "text:",
        "output:",
        "ocr:"
    )

    /**
     * Returns true when a single ML Kit line should be escalated to the on-device Vision VLM.
     */
    fun needsEscalation(line: OcrLineCandidate): Boolean { // Per-line escalation gate
        if (line.bounds.width < 72 || line.bounds.height < 18) return false // Skip tiny noise dots, stamps, & speck artifacts
        val trimmed = line.text.trim()
        if (line.bounds.width < 110 && line.bounds.height < 90 && trimmed.length <= 3) return false // Skip tiny isolated glyphs prone to VLM hallucination
        if (trimmed.isEmpty()) return line.bounds.width >= 96 // Empty line box wide enough to be real text
        if (line.confidence < CONFIDENCE_ESCALATION_THRESHOLD) return true // Low confidence (handwriting or degraded scan)
        if (DevanagariTextQuality.hasDevanagari(trimmed) &&
            DevanagariTextQuality.score(trimmed) < DEVANAGARI_QUALITY_THRESHOLD
        ) {
            return true // High-confidence gibberish like "अपर Tजला TETकTरT" or "पर्शखाा बाद"
        }
        return false
    } // Close needsEscalation

    /**
     * Groups all lines needing escalation into padded multi-line [EscalationStrip] crops.
     */
    fun planStrips( // Build ordered list of multi-line crops for on-device Vision VLM
        lines: List<OcrLineCandidate>, // Full page lines in reading order
        pageWidth: Int, // Source page bitmap width in pixels
        pageHeight: Int, // Source page bitmap height in pixels
        maxLinesPerStrip: Int = DEFAULT_MAX_LINES_PER_STRIP, // Max lines grouped per crop
        maxStripHeightPx: Int = DEFAULT_MAX_STRIP_HEIGHT_PX, // Max unpadded crop height
        maxStripsPerPage: Int = DEFAULT_MAX_STRIPS_PER_PAGE // Page-level budget cap
    ): List<EscalationStrip> { // Return strips ordered top-to-bottom
        if (lines.isEmpty() || pageWidth <= 0 || pageHeight <= 0) return emptyList()

        val flagged = ArrayList<Int>()
        for (i in lines.indices) {
            if (needsEscalation(lines[i])) flagged.add(i)
        }
        if (flagged.isEmpty()) return emptyList()

        val heights = lines.map { it.bounds.height }.filter { it > 0 }.sorted()
        val medianH = if (heights.isNotEmpty()) heights[heights.size / 2].toFloat() else 36f
        val maxVerticalGap = max(28, (medianH * 2.2f).toInt())

        // Group consecutive flagged lines that are vertically close and horizontally compatible
        val rawGroups = ArrayList<MutableList<Int>>()
        var currentGroup = mutableListOf(flagged[0])
        var currentUnion = lines[flagged[0]].bounds

        for (k in 1 until flagged.size) {
            val idx = flagged[k]
            val prevIdx = currentGroup.last()
            val prevBounds = lines[prevIdx].bounds
            val nextBounds = lines[idx].bounds

            val gapY = nextBounds.top - prevBounds.bottom
            val candidateUnion = currentUnion.union(nextBounds)
            val sharesColumn = currentUnion.horizontalOverlapRatio(nextBounds) >= 0.20f ||
                prevBounds.verticalOverlapRatio(nextBounds) >= 0.45f
            val canMerge = currentGroup.size < maxLinesPerStrip &&
                gapY <= maxVerticalGap &&
                candidateUnion.height <= maxStripHeightPx &&
                sharesColumn

            if (canMerge) {
                currentGroup.add(idx)
                currentUnion = candidateUnion
            } else {
                rawGroups.add(currentGroup)
                currentGroup = mutableListOf(idx)
                currentUnion = nextBounds
            }
        }
        rawGroups.add(currentGroup)

        // Build EscalationStrip descriptors with safe page-clamped padding
        val strips = rawGroups.map { group ->
            var union = lines[group[0]].bounds
            for (i in 1 until group.size) union = union.union(lines[group[i]].bounds)
            val padded = BoxBounds(
                left = max(0, union.left - STRIP_PAD_X_PX),
                top = max(0, union.top - STRIP_PAD_Y_PX),
                right = min(pageWidth, union.right + STRIP_PAD_X_PX),
                bottom = min(pageHeight, union.bottom + STRIP_PAD_Y_PX)
            )
            val meanConf = group.map { lines[it].confidence }.average().toFloat()
            val isHandwriting = meanConf < HANDWRITING_CONFIDENCE_HINT_CUTOFF
            // Only provide the fast-OCR draft as a hint when it is moderately legible; omit noisy garbage on handwriting
            val hint = if (!isHandwriting) {
                group.map { lines[it].text.trim() }.filter { it.isNotEmpty() }.joinToString("\n").ifBlank { null }
            } else {
                null
            }
            EscalationStrip(
                lineIndices = group,
                cropBounds = padded,
                draftHint = hint,
                meanConfidence = meanConf,
                isLikelyHandwriting = isHandwriting
            )
        }

        if (strips.size <= maxStripsPerPage) return strips

        // If page exceeds strip budget, prioritize the lowest-confidence / multi-line strips while keeping reading order
        val selectedIndices = strips.indices
            .sortedBy { idx -> strips[idx].meanConfidence - (strips[idx].lineIndices.size * 0.04f) }
            .take(maxStripsPerPage)
            .sorted()
        return selectedIndices.map { strips[it] }
    } // Close planStrips

    /**
     * Cleans raw VLM output (strips `<thought>...</thought>` blocks, ChatML tokens, markdown fences,
     * and conversational prefixes) and validates that it is genuine OCR text rather than an AI refusal
     * or runaway repetition loop. Returns `null` if output must be rejected.
     */
    fun sanitizeAndValidateVlmOutput( // Validate and clean Gemma Vision transcription
        rawOutput: String?, // Raw string generated by Gemma 4 / Gemma 3n
        expectedLineCount: Int // Number of source lines in the escalated strip
    ): String? { // Cleaned text or null if rejected
        if (rawOutput.isNullOrBlank()) return null

        var text = rawOutput.trim()

        // 1. Strip any <thought>...</thought> or Qwen3/InternVL <think>...</think> blocks
        text = text.replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "").trim()
        text = text.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
        text = text.replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>", RegexOption.IGNORE_CASE), "").trim()
        if (text.contains("<thought>", ignoreCase = true)) {
            text = text.substringBefore("<thought>").trim()
        }
        if (text.contains("<think>", ignoreCase = true)) {
            text = text.substringBefore("<think>").trim()
        }

        // 2. Strip ChatML / turn tokens
        if (text.contains("<|im_start|>assistant")) {
            text = text.substringAfter("<|im_start|>assistant").trim()
        }
        if (text.contains("<|im_end|>")) {
            text = text.substringBefore("<|im_end|>").trim()
        }
        text = text.replace("<end_of_turn>", "").replace("<start_of_turn>", "").trim()

        // 3. Strip markdown code fences
        if (text.startsWith("```")) {
            text = text.substringAfter("\n", text.removePrefix("```")).trim()
        }
        if (text.endsWith("```")) {
            text = text.removeSuffix("```").trim()
        }

        // 4. Strip conversational preambles
        for (prefix in PREAMBLE_PREFIXES) {
            if (text.startsWith(prefix, ignoreCase = true)) {
                text = text.substring(prefix.length).trim()
            }
        }

        if (text.isBlank()) return null

        // 5. Reject English AI refusal / commentary chatter
        val lower = text.lowercase()
        if (REFUSAL_PATTERNS.any { lower.contains(it) }) {
            return null
        }

        // 6. Reject runaway repetition loops or absurd output explosion
        val maxReasonableChars = max(220, expectedLineCount * 140)
        if (text.length > maxReasonableChars) {
            return null
        }
        if (hasRunawayRepetition(text)) {
            return null
        }

        return text
    } // Close sanitizeAndValidateVlmOutput

    /**
     * Detects degenerate token-repetition loops (e.g., same word or 4-char chunk repeated >= 6 times).
     */
    fun hasRunawayRepetition(text: String): Boolean { // Guard against VLM repetition collapse
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size >= 8) {
            var streak = 1
            for (i in 1 until words.size) {
                if (words[i] == words[i - 1]) {
                    streak++
                    if (streak >= 5) return true
                } else {
                    streak = 1
                }
            }
        }
        // Multi-word phrase repetition check (catches VLM N-gram loops like 2..8-word phrase repeated >=3 times)
        if (words.size >= 6) {
            for (n in 2..min(8, words.size / 3)) {
                var i = 0
                while (i + n * 3 <= words.size) {
                    var repeats = 1
                    while (i + (repeats + 1) * n <= words.size) {
                        var match = true
                        for (k in 0 until n) {
                            if (words[i + k] != words[i + repeats * n + k]) {
                                match = false
                                break
                            }
                        }
                        if (match) repeats++ else break
                    }
                    if (repeats >= 3) return true
                    i++
                }
            }
        }
        // Identical line repetition check (catches VLM repeating the exact same line 3+ times)
        val nonEmptyLines = text.lines().map { it.trim() }.filter { it.length >= 6 }
        if (nonEmptyLines.size >= 3) {
            val maxLineFreq = nonEmptyLines.groupingBy { it }.eachCount().values.maxOrNull() ?: 0
            if (maxLineFreq >= 3) return true
        }
        // Character n-gram repetition check (catches repeated character sequences without spaces)
        if (text.length >= 30) {
            var charStreak = 1
            for (i in 1 until text.length) {
                if (text[i] == text[i - 1] && !text[i].isWhitespace() && text[i] != '.' && text[i] != '-') {
                    charStreak++
                    if (charStreak >= 10) return true
                } else {
                    charStreak = 1
                }
            }
        }
        return false
    } // Close hasRunawayRepetition
} // Close CropEscalationPlanner object
