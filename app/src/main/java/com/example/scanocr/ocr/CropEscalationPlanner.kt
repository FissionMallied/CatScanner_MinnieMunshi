package com.example.scanocr.ocr // Declare dedicated on-device OCR utilities package

import com.example.scanocr.conversion.PageLayoutModel // Single canonical figure-enclosure check
import com.example.scanocr.conversion.RuledTableGrid // Physical ruled table boundaries (prevent cross-cell merging!)
import kotlin.math.abs // Angle / gap checks
import kotlin.math.max // Max helper for padding & thresholds
import kotlin.math.min // Min helper for page clamping

/**
 * Contiguous multi-line crop region selected for compact (<2 GB) on-device Vision-Language Model
 * escalation (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B).
 * Grouping 1..5 consecutive low-confidence lines within the SAME column/paragraph gives the VLM
 * sentence context while strictly respecting table cell/column borders and skipping map interiors!
 */
data class EscalationStrip( // One padded image crop + its constituent line indices
    val lineIndices: List<Int>, // Indices into the line candidate list covered by this strip
    val cropBounds: BoxBounds, // Padded pixel rectangle to crop from the page bitmap
    val draftHint: String?, // Fast-OCR draft hint (omitted when noisy or malformed so it never biases the VLM)
    val meanConfidence: Float, // Mean fast-OCR confidence of lines in this strip
    val isLikelyHandwriting: Boolean, // True when very low OCR confidence suggests cursive handwriting
    val averageLineAngle: Float = 0f // Median/mean ML Kit slant angle for per-strip deskew before VLM inference
) // Close EscalationStrip

/**
 * Pure-JVM planner deciding which ML Kit lines need compact (<2 GB) Vision-Language Model
 * escalation, grouping them into safe column-respecting strips (NEVER merging across table columns
 * or wasting VLM calls on map/figure interiors), and validating VLM output against refusals or loops.
 */
object CropEscalationPlanner { // Stateless crop escalation & VLM output validator

    const val CONFIDENCE_ESCALATION_THRESHOLD = 0.78f // Escalate lines below 78% recognition confidence
    const val DEVANAGARI_QUALITY_THRESHOLD = 0.85f // Escalate lines with malformed aksharas or script mixing
    const val HANDWRITING_CONFIDENCE_HINT_CUTOFF = 0.56f // Omit noisy ML Kit draft below 0.56
    const val HINT_DEVANAGARI_QUALITY_CUTOFF = 0.78f // Also omit draft when akshara quality is corrupt (prevents VLM copying typos!)
    const val DEFAULT_MAX_LINES_PER_STRIP = 5 // Max consecutive lines merged into one Vision call
    const val DEFAULT_MAX_STRIP_HEIGHT_PX = 540 // Keep strip resolution sharp inside VLM vision budget
    const val DEFAULT_MAX_STRIPS_PER_PAGE = 10 // Bound total VLM calls per page for responsive mobile UX
    private const val STRIP_PAD_X_PX = 16 // Horizontal margin around crop
    private const val STRIP_PAD_Y_PX = 12 // Vertical margin preserving shirorekha & top/bottom matras

    private val REFUSAL_PATTERNS = listOf(
        "i cannot read", "i can't read", "unable to read", "cannot transcribe", "can't transcribe",
        "unable to transcribe", "image is too blurry", "image is illegible", "i'm sorry", "i am sorry",
        "as an ai", "no readable text", "cannot decipher", "illegible"
    )

    private val PREAMBLE_PREFIXES = listOf(
        "here is the transcription:", "here is the transcribed text:", "transcribed text:",
        "transcription:", "ocr output:", "text:", "output:", "ocr:"
    )

    /**
     * Returns true when a single ML Kit line should be escalated to the compact (<2 GB) Vision VLM.
     */
    fun needsEscalation(line: OcrLineCandidate): Boolean { // Per-line escalation gate
        if (line.bounds.width < 72 || line.bounds.height < 18) return false
        val trimmed = line.text.trim()
        if (line.bounds.width < 110 && line.bounds.height < 90 && trimmed.length <= 3) return false
        if (trimmed.isEmpty()) return line.bounds.width >= 96
        if (line.confidence < CONFIDENCE_ESCALATION_THRESHOLD) return true
        if (DevanagariTextQuality.hasDevanagari(trimmed) &&
            DevanagariTextQuality.score(trimmed) < DEVANAGARI_QUALITY_THRESHOLD
        ) {
            return true
        }
        return false
    } // Close needsEscalation

    /**
     * Groups weak lines into padded [EscalationStrip] crops while strictly honoring document layout:
     * 1. **Skips Figure/Map Interiors**: Lines enclosed `>= 55%` inside [figureBoxes] are never sent to VLM.
     * 2. **Never Merges Horizontally Adjacent Table Cells**: Horizontally side-by-side lines
     *    (`verticalOverlapRatio >= 0.45f`) or lines in different blocks/table cells are kept separate
     *    so AI Mode NEVER collapses two table columns into one cell!
     */
    fun planStrips( // Layout-aware multi-line strip planner for <2 GB Vision VLM
        lines: List<OcrLineCandidate>,
        pageWidth: Int,
        pageHeight: Int,
        maxLinesPerStrip: Int = DEFAULT_MAX_LINES_PER_STRIP,
        maxStripHeightPx: Int = DEFAULT_MAX_STRIP_HEIGHT_PX,
        maxStripsPerPage: Int = DEFAULT_MAX_STRIPS_PER_PAGE,
        figureBoxes: List<BoxBounds> = emptyList(),
        tableBoxes: List<BoxBounds> = emptyList(),
        ruledGrids: List<RuledTableGrid> = emptyList(),
        lineAngles: List<Float> = emptyList()
    ): List<EscalationStrip> {
        if (lines.isEmpty() || pageWidth <= 0 || pageHeight <= 0) return emptyList()

        val flagged = ArrayList<Int>()
        for (i in lines.indices) {
            val cand = lines[i]
            if (!needsEscalation(cand)) continue
            // Skip lines strictly inside a FIGURE / MAP / STAMP (never waste slow VLM calls on map labels!)
            if (figureBoxes.any { fig -> PageLayoutModel.isBoundsEnclosedIn(cand.bounds, fig) }) {
                continue
            }
            flagged.add(i)
        }
        if (flagged.isEmpty()) return emptyList()

        val heights = lines.map { it.bounds.height }.filter { it > 0 }.sorted()
        val medianH = if (heights.isNotEmpty()) heights[heights.size / 2].toFloat() else 36f
        val maxVerticalGap = max(28, (medianH * 2.2f).toInt())

        val rawGroups = ArrayList<MutableList<Int>>()
        var currentGroup = mutableListOf(flagged[0])
        var currentUnion = lines[flagged[0]].bounds

        for (k in 1 until flagged.size) {
            val idx = flagged[k]
            val prevIdx = currentGroup.last()
            val prevCand = lines[prevIdx]
            val nextCand = lines[idx]
            val prevBounds = prevCand.bounds
            val nextBounds = nextCand.bounds

            val gapY = nextBounds.top - prevBounds.bottom
            val candidateUnion = currentUnion.union(nextBounds)

            // CRITICAL FORMAT FIX: NEVER merge side-by-side lines (same visual row -> different table columns!)
            val isSideBySideRow = prevBounds.verticalOverlapRatio(nextBounds) >= 0.40f
            // Never merge across different parent blocks when block indices are valid
            val sameBlock = prevCand.blockIndex < 0 || nextCand.blockIndex < 0 || prevCand.blockIndex == nextCand.blockIndex
            // Never merge across a table grid divider or across separate cells inside a table box
            val crossesTableBoundary = crossesAnyTableBorder(prevBounds, nextBounds, tableBoxes, ruledGrids)
            // Require true vertical column stacking (strictly stacked below, horizontally overlapping >= 25%)
            val stackedInSameColumn = !isSideBySideRow &&
                gapY >= -medianH * 0.25f &&
                gapY <= maxVerticalGap &&
                currentUnion.horizontalOverlapRatio(nextBounds) >= 0.25f

            val canMerge = currentGroup.size < maxLinesPerStrip &&
                sameBlock &&
                !crossesTableBoundary &&
                stackedInSameColumn &&
                candidateUnion.height <= maxStripHeightPx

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
            val rawJoined = group.map { lines[it].text.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            val draftQualityOk = !DevanagariTextQuality.hasDevanagari(rawJoined) ||
                DevanagariTextQuality.score(rawJoined) >= HINT_DEVANAGARI_QUALITY_CUTOFF
            // Omit noisy handwriting OR corrupt Devanagari drafts so small 1B-2B VLMs trust pixels instead of copying typos!
            val hint = if (!isHandwriting && draftQualityOk) rawJoined.ifBlank { null } else null

            val avgAngle = group.mapNotNull { lineAngles.getOrNull(it) }
                .filter { it.isFinite() && abs(it) <= 18f }
                .let { if (it.isNotEmpty()) it.average().toFloat() else 0f }

            EscalationStrip(
                lineIndices = group,
                cropBounds = padded,
                draftHint = hint,
                meanConfidence = meanConf,
                isLikelyHandwriting = isHandwriting,
                averageLineAngle = avgAngle
            )
        }

        if (strips.size <= maxStripsPerPage) return strips

        val selectedIndices = strips.indices
            .sortedBy { idx -> strips[idx].meanConfidence - (strips[idx].lineIndices.size * 0.04f) }
            .take(maxStripsPerPage)
            .sorted()
        return selectedIndices.map { strips[it] }
    } // Close planStrips

    private fun crossesAnyTableBorder( // Prevent merging two lines separated by a table ruling cut
        a: BoxBounds,
        b: BoxBounds,
        tableBoxes: List<BoxBounds>,
        ruledGrids: List<RuledTableGrid>
    ): Boolean {
        for (grid in ruledGrids) {
            val gBounds = BoxBounds(grid.left, grid.top, grid.right, grid.bottom)
            val aIn = a.centerX in gBounds.left.toFloat()..gBounds.right.toFloat() && a.centerY in gBounds.top.toFloat()..gBounds.bottom.toFloat()
            val bIn = b.centerX in gBounds.left.toFloat()..gBounds.right.toFloat() && b.centerY in gBounds.top.toFloat()..gBounds.bottom.toFloat()
            if (aIn != bIn) return true // One inside table, one outside!
            if (aIn && bIn) {
                val minY = min(a.centerY, b.centerY)
                val maxY = max(a.centerY, b.centerY)
                if (grid.horizontalYs.any { y -> y > minY && y < maxY }) return true // Separated by horizontal row rule!
                val minX = min(a.centerX, b.centerX)
                val maxX = max(a.centerX, b.centerX)
                if (grid.verticalXs.any { x -> x > minX && x < maxX }) return true // Separated by vertical column rule!
            }
        }
        // Inside borderless tables, keep each row separate unless tightly wrapped inside same cell (< 0.6x line height)
        for (tb in tableBoxes) {
            val aIn = a.centerX in tb.left.toFloat()..tb.right.toFloat() && a.centerY in tb.top.toFloat()..tb.bottom.toFloat()
            val bIn = b.centerX in tb.left.toFloat()..tb.right.toFloat() && b.centerY in tb.top.toFloat()..tb.bottom.toFloat()
            if (aIn != bIn) return true
            if (aIn && bIn && (b.top - a.bottom) > a.height * 0.55f) return true
        }
        return false
    } // Close crossesAnyTableBorder

    /**
     * Cleans raw VLM output (strips `<thought>...</thought>`, `<think>...</think>`, ChatML markers,
     * markdown fences, and conversational prefixes) and validates against refusals or repetition loops.
     */
    fun sanitizeAndValidateVlmOutput( // Validate and clean <2 GB Vision VLM transcription
        rawOutput: String?,
        expectedLineCount: Int
    ): String? {
        if (rawOutput.isNullOrBlank()) return null
        var text = rawOutput.trim()

        text = text.replace(Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE), "").trim()
        text = text.replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "").trim()
        text = text.replace(Regex("<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>", RegexOption.IGNORE_CASE), "").trim()
        if (text.contains("<thought>", ignoreCase = true)) text = text.substringBefore("<thought>").trim()
        if (text.contains("<think>", ignoreCase = true)) text = text.substringBefore("<think>").trim()

        if (text.contains("<|im_start|>assistant")) text = text.substringAfter("<|im_start|>assistant").trim()
        if (text.contains("<|im_end|>")) text = text.substringBefore("<|im_end|>").trim()
        text = text.replace(Regex("<\\|box_start\\|>[\\s\\S]*?<\\|box_end\\|>"), "").trim()
        text = text.replace(Regex("<\\|object_ref_start\\|>[\\s\\S]*?<\\|object_ref_end\\|>"), "").trim()
        text = text.replace("<end_of_turn>", "").replace("<start_of_turn>", "").trim()

        if (text.startsWith("```")) text = text.substringAfter("\n", text.removePrefix("```")).trim()
        if (text.endsWith("```")) text = text.removeSuffix("```").trim()

        for (prefix in PREAMBLE_PREFIXES) {
            if (text.startsWith(prefix, ignoreCase = true)) {
                text = text.substring(prefix.length).trim()
            }
        }
        if (text.isBlank()) return null

        val lower = text.lowercase()
        if (REFUSAL_PATTERNS.any { lower.contains(it) }) return null
        if (lower.contains("transcribe all printed and handwritten") ||
            lower.contains("you are a precise optical character recognition")
        ) {
            return null
        }

        val maxExpectedChars = max(180, expectedLineCount * 160)
        if (text.length > maxExpectedChars) return null
        if (hasRepetitionLoop(text)) return null
        return text
    } // Close sanitizeAndValidateVlmOutput

    private fun hasRepetitionLoop(text: String): Boolean {
        val tokens = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size < 6) return false
        var run = 1
        for (i in 1 until tokens.size) {
            if (tokens[i] == tokens[i - 1]) {
                run++
                if (run >= 5) return true
            } else {
                run = 1
            }
        }
        if (tokens.size >= 12) {
            val ngrams = HashMap<String, Int>()
            for (i in 0..tokens.size - 3) {
                val gram = "${tokens[i]} ${tokens[i + 1]} ${tokens[i + 2]}"
                val count = (ngrams[gram] ?: 0) + 1
                if (count >= 3) return true
                ngrams[gram] = count
            }
        }
        return false
    } // Close hasRepetitionLoop
} // Close CropEscalationPlanner
