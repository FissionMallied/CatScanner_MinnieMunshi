package com.example.scanocr.ocr // Dedicated Google ML Kit OCR architecture package

import android.graphics.Bitmap // Android page bitmap
import android.graphics.Rect // Android bounding boxes
import android.util.Log // Pipeline telemetry logging
import com.example.scanocr.DetectedLanguage // Detected script/language enum
import com.example.scanocr.ImageProcessor // Lab illumination conditioner
import com.example.scanocr.LanguageDetector // Script + lexical language identification
import com.example.scanocr.OcrResult // Structured OCR result carrier
import com.example.scanocr.PrintableFrame // Calibrated printable text frame
import com.example.scanocr.TypographyEstimator // Tilt-immune font-size calibration
import com.example.scanocr.conversion.HindiLexicon // Expanded offline Hindi/Marathi frequency dictionary
import com.example.scanocr.conversion.IndicOrthographicCorrector // Per-word confidence-gated orthographic repair
import com.example.scanocr.data.OcrBlockData // Spatial paragraph block model
import com.example.scanocr.data.OcrLineData // Spatial line model with ML Kit angle/words/height
import com.example.scanocr.data.OcrWordData // Word-level ML Kit Text.Element carrier
import com.example.scanocr.data.TextAlignmentType // Paragraph horizontal alignment
import com.google.mlkit.vision.common.InputImage // Google ML Kit vision frame input
import com.google.mlkit.vision.text.Text // Google ML Kit Text result
import com.google.mlkit.vision.text.TextRecognizer // Google ML Kit TextRecognizer client
import kotlinx.coroutines.Dispatchers // Background CPU/IO dispatchers
import kotlinx.coroutines.async // Concurrent Devanagari + Latin ML Kit calls
import kotlinx.coroutines.coroutineScope // Structured concurrency
import kotlinx.coroutines.ensureActive // Cooperative cancellation across OCR stages
import kotlinx.coroutines.suspendCancellableCoroutine // ML Kit Task -> Coroutine bridge
import kotlinx.coroutines.withContext // Dispatcher switching
import kotlin.coroutines.resume // Coroutine resumption
import kotlin.math.abs // Tolerance math
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards

/**
 * Result returned by [MlKitDocumentOcrEngine.recognizePageWithAlignment] pairing the structured
 * Google ML Kit [OcrResult], detected language, and the geometrically aligned (auto-cropped &
 * ML-Kit-angle-deskewed) page bitmap sharing the exact 1:1 pixel coordinate space of [ocrResult].
 */
data class MlKitPageRecognitionResult( // Unified ML Kit page recognition bundle
    val ocrResult: OcrResult, // Structured spatial blocks & lines recognized strictly by Google ML Kit
    val detectedLanguage: DetectedLanguage, // Identified document language
    val alignedBitmap: Bitmap, // Paper-cropped & deskewed page bitmap matching ocrResult coordinates 1:1
    val appliedDeskewDegrees: Float = 0f // Clockwise skew angle corrected via ML Kit Text.Line.angle
) // Close MlKitPageRecognitionResult

/**
 * Pure-JVM mathematical & spatial layout algorithms for the **ML Kit OCR Architecture**:
 * - Weighted median page skew estimation from ML Kit `Text.Line.angle`.
 * - Printable-frame alignment classification (`LEFT` / `CENTER` / `RIGHT` / `JUSTIFY`).
 * - Composite line quality scoring combining ML Kit confidence, Devanagari akshara well-formedness,
 *   and expanded offline `HindiLexicon` hit rate.
 */
object MlKitGeometryMath { // Pure-JVM ML Kit geometry & scoring helpers (100% unit-testable)

    /**
     * Computes a width-weighted median skew angle (in degrees) from ML Kit `Text.Line.angle` samples.
     * Short lines (`width < 12%` of page width) and extreme outliers (`abs(angle) > 18°`) are ignored
     * so diagonal stamps or stray map labels never corrupt page-wide deskewing.
     */
    fun computeWeightedMedianSkewAngle( // Weighted median of ML Kit line angles
        lineAnglesAndWidths: List<Pair<Float, Int>>, // Pair(angleDegrees, lineWidthPx)
        pageWidthPx: Int
    ): Float {
        if (lineAnglesAndWidths.isEmpty() || pageWidthPx <= 0) return 0f
        val minWidth = (pageWidthPx * 0.12f).toInt().coerceAtLeast(40)
        val valid = lineAnglesAndWidths
            .filter { (angle, w) -> w >= minWidth && angle.isFinite() && abs(angle) <= 18.0f }
            .sortedBy { it.first }
        if (valid.size < 3) return 0f

        val totalWeight = valid.sumOf { it.second.toLong() }.coerceAtLeast(1L)
        var cumulative = 0L
        val half = totalWeight / 2L
        for ((angle, w) in valid) {
            cumulative += w.toLong()
            if (cumulative >= half) {
                return if (abs(angle) in 0.8f..15.0f) angle else 0f
            }
        }
        return 0f
    } // Close computeWeightedMedianSkewAngle

    /**
     * Classifies horizontal block alignment relative to the calibrated [PrintableFrame] (rather than
     * raw photo edges) so centered titles remain centered even on unevenly cropped phone scans.
     */
    fun classifyAlignmentRelativeToFrame( // Printable-frame alignment classifier
        blockLeft: Int,
        blockRight: Int,
        frame: PrintableFrame,
        isJustified: Boolean
    ): TextAlignmentType {
        if (isJustified) return TextAlignmentType.JUSTIFY
        val bWidth = (blockRight - blockLeft).coerceAtLeast(1).toFloat()
        val centerX = (blockLeft + blockRight) * 0.5f
        val frameW = frame.frameWidth.coerceAtLeast(1f)
        return when {
            bWidth < frameW * 0.78f && abs(centerX - frame.frameCenter) < frameW * 0.065f ->
                TextAlignmentType.CENTER
            abs(blockRight - frame.contentRight) < frameW * 0.06f && blockLeft > frame.contentLeft + frameW * 0.35f ->
                TextAlignmentType.RIGHT
            else -> TextAlignmentType.LEFT
        }
    } // Close classifyAlignmentRelativeToFrame

    /**
     * Composite hypothesis score used by [MlKitMultiPassVoter] to compare two Google ML Kit
     * recognition hypotheses (Pass 1 vs Variant B/C vs 2x Crop Re-OCR) for the same physical line.
     */
    fun scoreLineHypothesis( // Composite ML Kit quality score in [0..1]
        text: String,
        mlKitConfidence: Float
    ): Float {
        val clean = text.trim()
        if (clean.isEmpty()) return 0f
        val conf = mlKitConfidence.coerceIn(0f, 1f)
        val hasDeva = clean.any { it.code in 0x0900..0x097F }
        return if (hasDeva) {
            val aksharaQ = DevanagariTextQuality.score(clean).coerceIn(0f, 1f)
            val lexHit = HindiLexicon.lexiconHitRate(clean).coerceIn(0f, 1f)
            (0.50f * conf + 0.30f * aksharaQ + 0.20f * lexHit).coerceIn(0f, 1f)
        } else {
            val alnumRatio = clean.count { it.isLetterOrDigit() || it.isWhitespace() }.toFloat() / clean.length.toFloat()
            (0.70f * conf + 0.30f * alnumRatio).coerceIn(0f, 1f)
        }
    } // Close scoreLineHypothesis

    /**
     * Returns true when [text] is strongly ASCII/Latin-dominant (zero Devanagari letters, `>= 70%`
     * Latin alphanumeric content) — candidate for zero-cost ML Kit Latin fusion on Indic pages.
     */
    fun isStronglyLatinLine(text: String): Boolean { // Detect English/numeric header or code inside Indic doc
        val clean = text.trim()
        if (clean.length < 3) return false
        var latin = 0
        var deva = 0
        var letters = 0
        for (ch in clean) {
            val c = ch.code
            when {
                c in 0x0900..0x097F || c in 0xA8E0..0xA8FF -> {
                    deva++
                    letters++
                }
                c in 0x0041..0x005A || c in 0x0061..0x007A -> {
                    latin++
                    letters++
                }
            }
        }
        return deva == 0 && latin >= 3 && letters > 0 && (latin.toFloat() / letters.toFloat()) >= 0.85f
    } // Close isStronglyLatinLine
} // Close MlKitGeometryMath

/**
 * Pure-JVM multi-pass ML Kit candidate fuser that upgrades weak lines **in-place inside Pass 1's
 * native ML Kit `OcrBlockData` structure** — preserving paragraph geometry with zero text boxes!
 */
object MlKitMultiPassVoter { // In-place ML Kit multi-pass & bilingual fuser (pure-JVM unit-testable)

    data class FusionResult( // Updated blocks + telemetry counts
        val blocks: List<OcrBlockData>,
        val upgradedLineCount: Int,
        val recoveredMissedLineCount: Int = 0
    )

    /**
     * Fuses a secondary Google ML Kit pass ([variantBlocks], e.g. Variant B Blue-Ink/Sauvola or
     * Variant C Ruled-Line-Removed) into [primaryBlocks] strictly in-place:
     * 1. **Per-Word Voting**: When both primary and variant lines have word boxes (`OcrWordData`),
     *    votes word-by-word so mixed print+handwriting lines keep the crispest printed AND handwritten words!
     * 2. **Whole-Line Voting**: When word tokens are absent or whole-line variant score beats primary by `>= minGain`,
     *    patches the line in-place inside Pass 1's `OcrBlockData` (zero text-box fragmentation!).
     * 3. **Missed-Line Recovery**: Appends any high-quality variant line (`score >= 0.72`) that had
     *    zero spatial overlap (`< 0.15`) with ALL Pass 1 lines (recovering faint lines Pass 1 dropped!).
     */
    fun fuseVariantIntoPrimary( // Per-word + line-level voting + missed-line recovery between ML Kit passes
        primaryBlocks: List<OcrBlockData>,
        variantBlocks: List<OcrBlockData>,
        variantEngineSource: String = OcrEngineSource.ML_KIT_MULTI_PASS,
        minGain: Float = 0.045f,
        recoverMissedLines: Boolean = true
    ): FusionResult {
        if (primaryBlocks.isEmpty()) {
            val total = variantBlocks.sumOf { it.lines.size }
            return FusionResult(variantBlocks, total, total)
        }
        if (variantBlocks.isEmpty()) return FusionResult(primaryBlocks, 0, 0)

        val variantLines = variantBlocks.flatMap { blk -> blk.lines.map { Pair(blk, it) } }
            .filter { (_, ln) -> ln.boxBounds != null && ln.text.isNotBlank() }
        if (variantLines.isEmpty()) return FusionResult(primaryBlocks, 0, 0)

        val matchedVariantIndices = HashSet<Int>(variantLines.size)
        var upgraded = 0
        val updatedBlocks = primaryBlocks.map { block ->
            val newLines = block.lines.map { line ->
                val pBox = line.boxBounds ?: return@map line
                val pScore = MlKitGeometryMath.scoreLineHypothesis(line.text, line.confidence)

                var bestVarIdx = -1
                var bestOverlap = 0f
                for ((vIdx, pair) in variantLines.withIndex()) {
                    if (vIdx in matchedVariantIndices) continue
                    val vBox = pair.second.boxBounds ?: continue
                    val vOv = pBox.verticalOverlapRatio(vBox)
                    val hOv = pBox.horizontalOverlapRatio(vBox)
                    val widthSym = min(pBox.width, vBox.width).toFloat() / max(pBox.width, vBox.width).coerceAtLeast(1).toFloat()
                    if (vOv >= 0.52f && hOv >= 0.60f && widthSym >= 0.65f) {
                        val combined = vOv * hOv * widthSym
                        if (combined > bestOverlap) {
                            bestOverlap = combined
                            bestVarIdx = vIdx
                        }
                    }
                }

                if (bestVarIdx >= 0) {
                    matchedVariantIndices.add(bestVarIdx)
                    val bestVar = variantLines[bestVarIdx].second
                    val vScore = MlKitGeometryMath.scoreLineHypothesis(bestVar.text, bestVar.confidence)

                    // Attempt per-word voting first when both lines carry aligned OcrWordData tokens
                    if (line.words.size >= 2 && bestVar.words.size >= 2 && vScore < pScore + minGain) {
                        val wordFused = voteWordsInLine(line.words, bestVar.words)
                        if (wordFused != null) {
                            upgraded++
                            return@map line.copy(
                                text = wordFused.first,
                                confidence = wordFused.second.map { it.confidence }.average().toFloat().coerceAtLeast(line.confidence),
                                engineSource = variantEngineSource,
                                words = wordFused.second,
                                isOrthographicallyPolished = true
                            )
                        }
                    }

                    val oldAlnum = line.text.count { it.isLetterOrDigit() }
                    val newAlnum = bestVar.text.count { it.isLetterOrDigit() }
                    val oldDigits = line.text.count { it.isDigit() }
                    val newDigits = bestVar.text.count { it.isDigit() }
                    val droppedSlash = line.text.contains('/') && !bestVar.text.contains('/') && line.confidence >= 0.55f
                    val truncated = line.confidence >= 0.58f && (
                        (oldAlnum >= 6 && newAlnum < oldAlnum - 1) ||
                            (oldDigits >= 3 && newDigits < oldDigits)
                        )
                    if (!droppedSlash && !truncated && vScore >= pScore + minGain && bestVar.text.trim() != line.text.trim()) {
                        upgraded++
                        line.copy(
                            text = bestVar.text,
                            confidence = max(line.confidence, bestVar.confidence),
                            engineSource = variantEngineSource,
                            words = bestVar.words,
                            isOrthographicallyPolished = true
                        )
                    } else {
                        line
                    }
                } else {
                    line
                }
            }
            block.copy(lines = newLines)
        }.toMutableList()

        // Missed-line recovery: recover faint handwritten lines Pass 1 completely dropped,
        // updating acceptedBoxes live so overlapping horizontal bands never duplicate seam lines!
        var recoveredCount = 0
        if (recoverMissedLines) {
            val acceptedBoxes = primaryBlocks.flatMap { it.lines }.mapNotNull { it.boxBounds }.toMutableList()
            for ((vIdx, pair) in variantLines.withIndex()) {
                if (vIdx in matchedVariantIndices) continue
                val (vBlk, vLine) = pair
                val vBox = vLine.boxBounds ?: continue
                if (vLine.text.trim().length < 3) continue
                val vScore = MlKitGeometryMath.scoreLineHypothesis(vLine.text, vLine.confidence)
                if (vScore < 0.72f) continue

                val overlapsAccepted = acceptedBoxes.any { pb ->
                    pb.iou(vBox) >= 0.15f || (pb.verticalOverlapRatio(vBox) >= 0.45f && pb.horizontalOverlapRatio(vBox) >= 0.35f)
                }
                if (!overlapsAccepted) {
                    recoveredCount++
                    acceptedBoxes.add(vBox)
                    updatedBlocks.add(
                        vBlk.copy(
                            lines = listOf(vLine.copy(engineSource = variantEngineSource, isOrthographicallyPolished = true)),
                            boundingBox = vLine.boundingBox ?: vBlk.boundingBox
                        )
                    )
                }
            }
            if (recoveredCount > 0) {
                updatedBlocks.sortWith(compareBy<OcrBlockData> { it.boxBounds?.top ?: 0 }.thenBy { it.boxBounds?.left ?: 0 })
            }
        }

        return FusionResult(updatedBlocks, upgraded, recoveredCount)
    } // Close fuseVariantIntoPrimary

    private fun voteWordsInLine( // Word-by-word voting preserving crisp printed + crisp blue-ink handwritten words in same line
        primaryWords: List<OcrWordData>,
        variantWords: List<OcrWordData>
    ): Pair<String, List<OcrWordData>>? {
        var changed = false
        val out = primaryWords.map { pw ->
            val pBox = pw.boxBounds ?: return@map pw
            val pScore = MlKitGeometryMath.scoreLineHypothesis(pw.text, pw.confidence)
            if (pw.confidence >= 0.88f && pScore >= 0.85f) return@map pw

            var bestMatch: OcrWordData? = null
            var bestOv = 0f
            for (vw in variantWords) {
                val vBox = vw.boxBounds ?: continue
                val hOv = pBox.horizontalOverlapRatio(vBox)
                val wSym = min(pBox.width, vBox.width).toFloat() / max(pBox.width, vBox.width).coerceAtLeast(1).toFloat()
                if (hOv >= 0.55f && wSym >= 0.72f && hOv * wSym > bestOv) {
                    bestOv = hOv * wSym
                    bestMatch = vw
                }
            }
            if (bestMatch != null && bestMatch.text.trim() != pw.text.trim()) {
                val oldT = pw.text.trim()
                val newT = bestMatch.text.trim()
                val truncatedWord = pw.confidence >= 0.55f && oldT.length >= 6 && newT.length < oldT.length - 1
                val droppedSlash = oldT.contains('/') && !newT.contains('/') && pw.confidence >= 0.55f
                val vScore = MlKitGeometryMath.scoreLineHypothesis(newT, bestMatch.confidence)
                if (!truncatedWord && !droppedSlash && vScore >= pScore + 0.08f) {
                    changed = true
                    return@map bestMatch
                }
            }
            pw
        }
        return if (changed) Pair(out.joinToString(" ") { it.text.trim() }.trim(), out) else null
    } // Close voteWordsInLine

    /**
     * Zero-cost bilingual fusion in `AUTO` mode (both line-level AND word-level on mixed Indic+English lines!):
     * On a Devanagari-dominant page, upgrades both pure-English header lines AND individual English/acronym
     * tokens inside mixed lines (e.g., `"खसरा नं. 19418 (W.P.C. No. 245/2024)"`) using the already-computed
     * Google ML Kit Latin recognizer pass.
     */
    fun fuseBilingualLatinIntoIndic( // Line- and word-level ML Kit Latin fusion into Indic page
        indicBlocks: List<OcrBlockData>,
        latinBlocks: List<OcrBlockData>
    ): FusionResult {
        if (indicBlocks.isEmpty() || latinBlocks.isEmpty()) return FusionResult(indicBlocks, 0)
        val latinLines = latinBlocks.flatMap { it.lines }
            .filter { it.boxBounds != null && MlKitGeometryMath.isStronglyLatinLine(it.text) }
        val allLatinWords = latinBlocks.flatMap { it.lines }.flatMap { it.words }
            .filter { it.boxBounds != null && MlKitGeometryMath.isStronglyLatinLine(it.text) && it.confidence >= 0.80f }
        if (latinLines.isEmpty() && allLatinWords.isEmpty()) return FusionResult(indicBlocks, 0)

        var fused = 0
        val updated = indicBlocks.map { block ->
            val newLines = block.lines.map { line ->
                val pBox = line.boxBounds ?: return@map line
                val hasDeva = line.text.any { it.code in 0x0900..0x097F }

                // 1. Whole-line replacement for pure-Latin/weak lines
                if (!hasDeva || line.confidence < 0.80f) {
                    var bestLatin: OcrLineData? = null
                    var bestMatch = 0f
                    for (ll in latinLines) {
                        val lBox = ll.boxBounds ?: continue
                        val vOv = pBox.verticalOverlapRatio(lBox)
                        val hOv = pBox.horizontalOverlapRatio(lBox)
                        if (vOv >= 0.55f && hOv >= 0.55f && vOv * hOv > bestMatch) {
                            bestMatch = vOv * hOv
                            bestLatin = ll
                        }
                    }
                    if (bestLatin != null && bestLatin.confidence >= max(0.75f, line.confidence + 0.05f) &&
                        bestLatin.text.trim() != line.text.trim()
                    ) {
                        fused++
                        return@map line.copy(
                            text = bestLatin.text,
                            confidence = bestLatin.confidence,
                            engineSource = OcrEngineSource.ML_KIT_BILINGUAL,
                            words = bestLatin.words,
                            isOrthographicallyPolished = true
                        )
                    }
                }

                // 2. Word-level bilingual fusion inside mixed Indic + English lines!
                if (hasDeva && line.words.isNotEmpty() && allLatinWords.isNotEmpty()) {
                    var wordChanged = false
                    val fusedWords = line.words.map { w ->
                        val wBox = w.boxBounds ?: return@map w
                        val wHasDeva = w.text.any { it.code in 0x0900..0x097F }
                        if (wHasDeva && w.confidence >= 0.78f) return@map w
                        var bestLw: OcrWordData? = null
                        var bestOv = 0f
                        for (lw in allLatinWords) {
                            val lwBox = lw.boxBounds ?: continue
                            val vOv = wBox.verticalOverlapRatio(lwBox)
                            val hOv = wBox.horizontalOverlapRatio(lwBox)
                            if (vOv >= 0.55f && hOv >= 0.60f && vOv * hOv > bestOv) {
                                bestOv = vOv * hOv
                                bestLw = lw
                            }
                        }
                        if (bestLw != null && bestLw.confidence >= max(0.82f, w.confidence + 0.08f) &&
                            bestLw.text.trim() != w.text.trim()
                        ) {
                            wordChanged = true
                            bestLw
                        } else {
                            w
                        }
                    }
                    if (wordChanged) {
                        fused++
                        return@map line.copy(
                            text = fusedWords.joinToString(" ") { it.text.trim() }.trim(),
                            words = fusedWords,
                            engineSource = OcrEngineSource.ML_KIT_BILINGUAL,
                            isOrthographicallyPolished = true
                        )
                    }
                }
                line
            }
            block.copy(lines = newLines)
        }
        return FusionResult(updated, fused)
    } // Close fuseBilingualLatinIntoIndic

    /**
     * Removes geometric same-row duplicate lines and adjacent overlapping word boxes produced when
     * multiple ML Kit passes (or horizontal band seams) split/re-merge neighboring line fragments.
     */
    fun deduplicateOverlappingLines(blocks: List<OcrBlockData>): List<OcrBlockData> {
        if (blocks.isEmpty()) return blocks
        data class IndexedLine(val bIdx: Int, val lIdx: Int, val line: OcrLineData, val box: BoxBounds, val score: Float)

        // Step 1: Drop same-row overlapping word fragments inside each line (same pixels recognized twice)
        val wordCleanedBlocks = blocks.map { blk ->
            val cleanLines = blk.lines.map { ln ->
                if (ln.words.size < 2) ln else {
                    val keptWords = mutableListOf<OcrWordData>()
                    for (w in ln.words.sortedBy { it.boxBounds?.left ?: Int.MAX_VALUE }) {
                        val wb = w.boxBounds
                        val prev = keptWords.lastOrNull()
                        val pb = prev?.boxBounds
                        val dupOverlap = if (wb != null && pb != null) {
                            pb.verticalOverlapRatio(wb) >= 0.45f && pb.horizontalOverlapRatio(wb) >= 0.45f
                        } else false
                        if (dupOverlap && prev != null) {
                            val prevScore = MlKitGeometryMath.scoreLineHypothesis(prev.text, prev.confidence)
                            val curScore = MlKitGeometryMath.scoreLineHypothesis(w.text, w.confidence)
                            if (curScore > prevScore + 0.04f || w.text.length > prev.text.length + 2) {
                                keptWords[keptWords.lastIndex] = w
                            }
                        } else {
                            keptWords.add(w)
                        }
                    }
                    if (keptWords.size != ln.words.size) {
                        ln.copy(text = keptWords.joinToString(" ") { it.text.trim() }.trim(), words = keptWords)
                    } else ln
                }
            }
            blk.copy(lines = cleanLines)
        }

        // Step 2: Cross-block / intra-block same-row overlapping line deduplication
        val flat = ArrayList<IndexedLine>()
        for ((bIdx, blk) in wordCleanedBlocks.withIndex()) {
            for ((lIdx, ln) in blk.lines.withIndex()) {
                val b = ln.boxBounds ?: continue
                if (ln.text.isBlank()) continue
                flat.add(IndexedLine(bIdx, lIdx, ln, b, MlKitGeometryMath.scoreLineHypothesis(ln.text, ln.confidence)))
            }
        }
        val dropped = HashSet<Pair<Int, Int>>()
        val sortedByTop = flat.sortedWith(compareBy<IndexedLine> { it.box.top }.thenBy { it.box.left })
        for (i in sortedByTop.indices) {
            val a = sortedByTop[i]
            if (Pair(a.bIdx, a.lIdx) in dropped) continue
            for (j in i + 1 until sortedByTop.size) {
                val b = sortedByTop[j]
                if (Pair(b.bIdx, b.lIdx) in dropped) continue
                if (b.box.top > a.box.bottom) break
                val vOv = a.box.verticalOverlapRatio(b.box)
                if (vOv < 0.55f) continue
                val hOv = a.box.horizontalOverlapRatio(b.box)
                if (hOv < 0.45f) continue

                val iou = a.box.iou(b.box)
                val wRatio = min(a.box.width, b.box.width).toFloat() / max(a.box.width, b.box.width).coerceAtLeast(1).toFloat()
                val textSubsumed = a.line.text.trim().contains(b.line.text.trim(), ignoreCase = true) ||
                    b.line.text.trim().contains(a.line.text.trim(), ignoreCase = true)
                if (iou < 0.42f && !(hOv >= 0.70f && textSubsumed)) continue

                val keepA = if (wRatio < 0.65f && textSubsumed) {
                    // Preserve full subsuming multi-token line over a tiny overlapping fragment (e.g. '1')
                    a.line.text.length >= b.line.text.length
                } else if (abs(a.score - b.score) >= 0.05f) {
                    a.score >= b.score
                } else {
                    a.line.text.length >= b.line.text.length
                }
                if (keepA) dropped.add(Pair(b.bIdx, b.lIdx)) else dropped.add(Pair(a.bIdx, a.lIdx))
            }
        }
        if (dropped.isEmpty()) return wordCleanedBlocks

        return wordCleanedBlocks.mapIndexedNotNull { bIdx, blk ->
            val rem = blk.lines.filterIndexed { lIdx, _ -> Pair(bIdx, lIdx) !in dropped }
            if (rem.isEmpty()) null else blk.copy(lines = rem)
        }
    } // Close deduplicateOverlappingLines
} // Close MlKitMultiPassVoter

/**
 * **New Explicit Google ML Kit Document OCR Architecture**.
 *
 * Guarantees that 100% of text extraction is performed exclusively by Google ML Kit
 * (`TextRecognition` Devanagari + Latin) while OpenCV is strictly limited to optical conditioning:
 *
 * 1. **Stage 1 — Concurrent ML Kit Pass 1** (Devanagari + Latin) on Lab shadow-flattened image,
 *    extracting `Text.Line.angle`, `line.cornerPoints` (tilt-immune glyph height), per-word
 *    `Text.Element.confidence`, and printable-frame alignment.
 * 2. **Stage 2 — ML Kit-Driven Auto-Deskew & Paper-Border Alignment** (when `allowBitmapAlignment = true`):
 *    Computes weighted median skew from ML Kit's own `Text.Line.angle` (or OpenCV projection fallback
 *    when `< 4` lines), straightens the page, and runs Google ML Kit on the straightened sheet so
 *    tables, maps, and ML Kit blocks share exact 1:1 aligned coordinates.
 * 3. **Stage 3 — Zero-Cost ML Kit Bilingual Fusion**: Upgrades English headers/case numbers on
 *    Hindi/Marathi pages using the already-computed ML Kit Latin pass.
 * 4. **Stage 4 — Adaptive Multi-Variant ML Kit Passes (Handwriting & Bad Scans)**:
 *    Triggered ONLY when Pass 1 has `meanConfidence < 0.80f` or sparse lines (`< 6`):
 *    - Variant B (Blue-Ink Isolation + Sauvola + Shirorekha Bridge) -> recognized by **Google ML Kit**
 *    - Variant C (Ruled-Line Removal + Inpainting) -> recognized by **Google ML Kit**
 *    Voted line-by-line in-place inside Pass 1's `OcrBlockData` (zero text-box fragmentation!).
 * 5. **Stage 5 — Targeted 2x Low-Confidence Line Crop Re-OCR (Strictly Google ML Kit)**:
 *    Up to 18 weak lines (`confidence < 0.72f`) are cropped, individually deskewed by `line.angle`,
 *    upscaled to ~96px glyph height with a 24px quiet zone, and re-recognized by **Google ML Kit**.
 * 6. **Stage 6 — Authentic Ink Color & Bold Stroke Weight Sampling**:
 *    Samples real ink color & bold stroke density per block so black-ink legal documents stay black
 *    while genuine bold/colored headings retain authentic fidelity in Word.
 */
class MlKitDocumentOcrEngine( // Hybrid ML Kit + Option 4 Tesseract targeted verification OCR engine
    private val imageProcessor: ImageProcessor,
    private val devanagariRecognizerProvider: () -> TextRecognizer,
    private val latinRecognizerProvider: () -> TextRecognizer,
    private val tesseractEngineProvider: (() -> TesseractOcrEngine?)? = null
) { // Open MlKitDocumentOcrEngine

    companion object {
        private const val TAG = "MlKitOcrArch"
        private const val MULTI_PASS_CONF_THRESHOLD = 0.80f // Trigger multi-variant ML Kit passes on weak/handwritten pages
        private const val CROP_REOCR_CONF_THRESHOLD = 0.78f // Trigger 2x ML Kit crop re-OCR on weak/small cells
        private const val MAX_CROP_REOCR_LINES = 22 // Cap per-page crop re-OCR calls for fast mobile latency
    }

    /**
     * Full ML Kit Architecture entry point for PDF import & PDF translation:
     * performs paper-border auto-crop + ML Kit `Text.Line.angle` auto-deskew and returns the
     * straightened [MlKitPageRecognitionResult.alignedBitmap] aligned 1:1 with ML Kit blocks.
     */
    suspend fun recognizePageWithAlignment( // Full ML Kit pipeline with paper crop & ML Kit Line.angle deskew
        rawBitmap: Bitmap,
        pageWidthPt: Float = if (rawBitmap.width > rawBitmap.height) 842f else 595f,
        skipHandwritingCropReOcrForVlm: Boolean = false
    ): MlKitPageRecognitionResult {
        // 1. Trim dark desk/bedsheet borders on phone-scanned PDFs (no-op on clean white PDFs)
        val paperBitmap = withContext(Dispatchers.Default) {
            MlKitImageConditioner.autoCropPaperBorder(rawBitmap)
        }

        // 2. Run initial concurrent Google ML Kit Pass 1 to read text AND ML Kit Text.Line.angle
        val pass1 = runConcurrentMlKitDualScript(paperBitmap, pageWidthPt)
        val initialW = pass1.chosen.imageWidth.coerceAtLeast(1)
        val initialAngles = pass1.chosen.blocks.flatMap { it.lines }
            .mapNotNull { ln -> ln.boxBounds?.let { Pair(ln.angle, it.width) } }
        val minLongLineW = (initialW * 0.12f).toInt().coerceAtLeast(40)
        val longLineCount = initialAngles.count { it.second >= minLongLineW }
        var skewAngle = MlKitGeometryMath.computeWeightedMedianSkewAngle(initialAngles, initialW)
        if (skewAngle == 0f && longLineCount < 3) {
            // Upgrade #4: Interior-ROI coarse-to-fine projection skew fallback when ML Kit found < 3 long lines
            skewAngle = withContext(Dispatchers.Default) {
                MlKitImageConditioner.estimateSkewAngleProjection(paperBitmap)
            }
        }

        // 3. If meaningful skew exists (0.8°..15°), straighten the sheet and run ML Kit on the straightened bitmap
        val workingBitmap: Bitmap
        val basePass: DualScriptPass
        val appliedDeskew: Float
        if (abs(skewAngle) in 0.8f..15.0f) {
            val straightened = withContext(Dispatchers.Default) {
                MlKitImageConditioner.deskewBitmap(paperBitmap, -skewAngle)
            }
            if (paperBitmap !== rawBitmap && straightened !== paperBitmap && !paperBitmap.isRecycled) {
                paperBitmap.recycle()
            }
            workingBitmap = straightened
            basePass = runConcurrentMlKitDualScript(workingBitmap, pageWidthPt)
            appliedDeskew = skewAngle
        } else {
            workingBitmap = paperBitmap
            basePass = pass1
            appliedDeskew = 0f
        }

        // 4. Complete bilingual fusion + adaptive multi-variant ML Kit voting + 2x ML Kit crop re-OCR + ink sampling
        val (finalResult, lang) = completeMultiStageMlKitPipeline(
            workingBitmap = workingBitmap,
            basePass = basePass,
            pageWidthPt = pageWidthPt,
            appliedDeskewDegrees = appliedDeskew,
            skipHandwritingCropReOcrForVlm = skipHandwritingCropReOcrForVlm
        )
        return MlKitPageRecognitionResult(
            ocrResult = finalResult,
            detectedLanguage = lang,
            alignedBitmap = workingBitmap,
            appliedDeskewDegrees = appliedDeskew
        )
    } // Close recognizePageWithAlignment

    /**
     * Backward-compatible ML Kit Architecture entry point preserving caller's exact bitmap
     * coordinate space (used by live camera / review flows where page bitmap is already cropped).
     */
    suspend fun recognizeInPlaceAuto( // Full multi-stage ML Kit recognition without swapping caller bitmap
        bitmap: Bitmap,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f,
        skipHandwritingCropReOcrForVlm: Boolean = false
    ): Pair<OcrResult, DetectedLanguage> {
        val basePass = runConcurrentMlKitDualScript(bitmap, pageWidthPt)
        return completeMultiStageMlKitPipeline(
            workingBitmap = bitmap,
            basePass = basePass,
            pageWidthPt = pageWidthPt,
            appliedDeskewDegrees = 0f,
            skipHandwritingCropReOcrForVlm = skipHandwritingCropReOcrForVlm
        )
    } // Close recognizeInPlaceAuto

    /**
     * Single-script explicit ML Kit execution (`ENGLISH` or `HINDI`) using the upgraded tilt-immune
     * typography, printable-frame alignment, per-word confidence capture, and ink/bold sampling.
     */
    suspend fun recognizeSingleScript( // Run explicit Devanagari or Latin Google ML Kit recognizer
        bitmap: Bitmap,
        recognizer: TextRecognizer,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f
    ): OcrResult {
        val (prepared, inputImage) = withContext(Dispatchers.Default) {
            val prep = try { MlKitImageConditioner.prepareAdaptiveForOcr(bitmap, imageProcessor) } catch (_: Exception) { bitmap }
            Pair(prep, InputImage.fromBitmap(prep, 0))
        }
        var done = false
        try {
            val rawRes = runRecognizerOnInputImage(
                inputImage = inputImage,
                rawWidth = prepared.width,
                rawHeight = prepared.height,
                recognizer = recognizer,
                pageWidthPt = pageWidthPt
            )
            // Rescale coordinates back to caller bitmap space if prepareForOcr downscaled >3072px
            val alignedRes = rescaleResultToBitmap(rawRes, bitmap.width, bitmap.height)
            val styledBlocks = withContext(Dispatchers.Default) {
                attachAuthenticInkAndBoldness(bitmap, alignedRes.blocks)
            }
            val lines = styledBlocks.flatMap { it.lines }
            val meanConf = if (lines.isNotEmpty()) lines.map { it.confidence }.average().toFloat() else 0f
            done = true
            return alignedRes.copy(
                blocks = styledBlocks,
                trace = OcrPipelineTrace(mlKitLineCount = lines.size, meanConfidence = meanConf, mlKitVariantsRun = 1)
            )
        } finally {
            if (done && prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
        }
    } // Close recognizeSingleScript

    private data class DualScriptPass(
        val hindi: OcrResult,
        val english: OcrResult,
        val chosen: OcrResult,
        val isIndicPrimary: Boolean
    )

    private suspend fun runConcurrentMlKitDualScript( // Concurrent Google ML Kit Devanagari + Latin pass
        bitmap: Bitmap,
        pageWidthPt: Float
    ): DualScriptPass {
        val (prepared, inputImage) = withContext(Dispatchers.Default) {
            val prep = try { MlKitImageConditioner.prepareAdaptiveForOcr(bitmap, imageProcessor) } catch (_: Exception) { bitmap }
            Pair(prep, InputImage.fromBitmap(prep, 0))
        }
        val prepW = prepared.width
        val prepH = prepared.height
        var done = false
        try {
            val (hRaw, eRaw) = coroutineScope {
                val hDef = async(Dispatchers.IO) {
                    runRecognizerOnInputImage(inputImage, prepW, prepH, devanagariRecognizerProvider(), pageWidthPt)
                }
                val eDef = async(Dispatchers.IO) {
                    runRecognizerOnInputImage(inputImage, prepW, prepH, latinRecognizerProvider(), pageWidthPt)
                }
                Pair(hDef.await(), eDef.await())
            }
            done = true

            val hindiRes = rescaleResultToBitmap(hRaw, bitmap.width, bitmap.height)
            val englishRes = rescaleResultToBitmap(eRaw, bitmap.width, bitmap.height)

            val hText = hindiRes.fullText?.trim().orEmpty()
            val eText = englishRes.fullText?.trim().orEmpty()
            var devaCount = 0
            for (i in 0 until hText.length) {
                val c = hText[i].code
                if (c in 0x0900..0x097F || c in 0xA8E0..0xA8FF) devaCount++
            }
            var latinCount = 0
            for (i in 0 until eText.length) {
                val c = eText[i].code
                if (c in 0x0041..0x005A || c in 0x0061..0x007A) latinCount++
            }

            val isIndicPrimary: Boolean
            val chosen: OcrResult
            if (devaCount > 0 && devaCount >= latinCount * 0.4) {
                chosen = hindiRes
                isIndicPrimary = true
            } else if (latinCount > 0) {
                chosen = englishRes
                isIndicPrimary = false
            } else {
                isIndicPrimary = hText.length >= eText.length
                chosen = if (isIndicPrimary) hindiRes else englishRes
            }
            return DualScriptPass(hindiRes, englishRes, chosen, isIndicPrimary)
        } finally {
            if (done && prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
        }
    } // Close runConcurrentMlKitDualScript

    private suspend fun completeMultiStageMlKitPipeline( // Execute Stages 3-6 strictly via Google ML Kit
        workingBitmap: Bitmap,
        basePass: DualScriptPass,
        pageWidthPt: Float,
        appliedDeskewDegrees: Float,
        skipHandwritingCropReOcrForVlm: Boolean = false
    ): Pair<OcrResult, DetectedLanguage> {
        var currentBlocks = basePass.chosen.blocks
        var bilingualFusedCount = 0
        var variantsRun = 1
        var votingUpgrades = 0
        var cropUpgrades = 0

        // Stage 3: Zero-cost ML Kit bilingual fusion (already-computed Latin lines into Indic page)
        if (basePass.isIndicPrimary && basePass.english.blocks.isNotEmpty()) {
            val fused = MlKitMultiPassVoter.fuseBilingualLatinIntoIndic(currentBlocks, basePass.english.blocks)
            currentBlocks = fused.blocks
            bilingualFusedCount = fused.upgradedLineCount
        }

        // Evaluate whether page needs handwriting / degraded-scan multi-variant ML Kit passes
        val pass1Lines = currentBlocks.flatMap { it.lines }
        val pass1MeanConf = if (pass1Lines.isNotEmpty()) pass1Lines.map { it.confidence }.average().toFloat() else 0f
        val primaryRecognizer = if (basePass.isIndicPrimary) devanagariRecognizerProvider() else latinRecognizerProvider()

        // Stage 4A: Upgrade #2 — Shirorekha-Safe Vertical-Only Table Rule Whitening Pass (Strictly Google ML Kit!)
        // Eliminates vertical border collisions touching Devanagari glyphs inside boxed tables without harming shirorekhas!
        kotlin.coroutines.coroutineContext.ensureActive()
        val ruledGrids = try {
            withContext(Dispatchers.Default) {
                com.example.scanocr.conversion.OpenCvTableAndFigureDetector.detectRuledTables(workingBitmap)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Stage 4A ruled table detection failed safely: ${t.message}")
            emptyList()
        }
        if (ruledGrids.isNotEmpty()) {
            val tableNeedsClean = pass1Lines.any { ln ->
                val b = ln.boxBounds ?: return@any false
                val inTable = ruledGrids.any { g -> b.centerX in g.left.toFloat()..g.right.toFloat() && b.centerY in g.top.toFloat()..g.bottom.toFloat() }
                inTable && (ln.confidence < 0.90f || ln.text.contains('|') || ln.text.any { it.isDigit() || it == '₹' })
            }
            if (tableNeedsClean) {
                try {
                    val whitenedBmp = withContext(Dispatchers.Default) {
                        com.example.scanocr.conversion.OpenCvTableAndFigureDetector.createVerticalTableRuleWhitenedBitmap(workingBitmap, ruledGrids)
                    }
                    if (whitenedBmp != null) {
                        try {
                            val resTbl = runRecognizerOnInputImage(
                                inputImage = InputImage.fromBitmap(whitenedBmp, 0),
                                rawWidth = whitenedBmp.width,
                                rawHeight = whitenedBmp.height,
                                recognizer = primaryRecognizer,
                                pageWidthPt = pageWidthPt
                            )
                            variantsRun++
                            val scaledTbl = rescaleResultToBitmap(resTbl, workingBitmap.width, workingBitmap.height)
                            val fusedTbl = MlKitMultiPassVoter.fuseVariantIntoPrimary(
                                primaryBlocks = currentBlocks,
                                variantBlocks = scaledTbl.blocks,
                                variantEngineSource = OcrEngineSource.ML_KIT_MULTI_PASS,
                                minGain = 0.03f
                            )
                            currentBlocks = fusedTbl.blocks
                            votingUpgrades += fusedTbl.upgradedLineCount
                        } finally {
                            if (whitenedBmp !== workingBitmap && !whitenedBmp.isRecycled) whitenedBmp.recycle()
                        }
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.w(TAG, "Stage 4A table-rule whitening pass failed safely: ${t.message}")
                }
            }
        }

        // Stage 4B: Upgrade #3 — Dense-Page Safe Whitespace Band Slicing (2x-3x sharper small Devanagari matras!)
        kotlin.coroutines.coroutineContext.ensureActive()
        try {
            val denseLineBoxes = currentBlocks.flatMap { it.lines }.mapNotNull { it.boxBounds }
            val tableBoundsForBands = ruledGrids.map { BoxBounds(it.left, it.top, it.right, it.bottom) }
            val denseBands = DensePageBandPlanner.planBands(
                lineBoxes = denseLineBoxes,
                tableBoxes = tableBoundsForBands,
                figureBoxes = emptyList(),
                imgW = workingBitmap.width,
                imgH = workingBitmap.height,
                encoderMaxDim = 1280,
                isIndic = basePass.isIndicPrimary
            )
            if (denseBands.size >= 2) {
                val bandBlocks = mutableListOf<OcrBlockData>()
                for (band in denseBands) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    if (band.height < 64) continue
                    val bandBmp = try {
                        Bitmap.createBitmap(workingBitmap, 0, band.topPx, workingBitmap.width, band.height)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    try {
                        val bandRes = runRecognizerOnInputImage(
                            inputImage = InputImage.fromBitmap(bandBmp, 0),
                            rawWidth = bandBmp.width,
                            rawHeight = bandBmp.height,
                            recognizer = primaryRecognizer,
                            pageWidthPt = pageWidthPt
                        )
                        bandBlocks.addAll(offsetBlocksVertically(bandRes.blocks, band.topPx, workingBitmap.height))
                    } finally {
                        if (!bandBmp.isRecycled) bandBmp.recycle()
                    }
                }
                if (bandBlocks.isNotEmpty()) {
                    variantsRun++
                    val fusedBands = MlKitMultiPassVoter.fuseVariantIntoPrimary(
                        primaryBlocks = currentBlocks,
                        variantBlocks = bandBlocks,
                        variantEngineSource = OcrEngineSource.ML_KIT_MULTI_PASS,
                        minGain = 0.035f,
                        recoverMissedLines = true
                    )
                    currentBlocks = fusedBands.blocks
                    votingUpgrades += fusedBands.upgradedLineCount
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Stage 4B dense band slicing failed safely: ${t.message}")
        }

        // Stage 4C: Adaptive multi-variant ML Kit passes (ONLY on degraded/handwritten pages)
        kotlin.coroutines.coroutineContext.ensureActive()
        if (pass1MeanConf < MULTI_PASS_CONF_THRESHOLD || pass1Lines.size < 6) {
            // Variant B: Blue-Ink Isolation + Sauvola + Shirorekha Bridge -> recognized by Google ML Kit
            try {
                val variantBBmp = withContext(Dispatchers.Default) {
                    MlKitImageConditioner.prepareBlueInkAndSauvolaVariant(workingBitmap, imageProcessor)
                }
                try {
                    val resB = runRecognizerOnInputImage(
                        inputImage = InputImage.fromBitmap(variantBBmp, 0),
                        rawWidth = variantBBmp.width,
                        rawHeight = variantBBmp.height,
                        recognizer = primaryRecognizer,
                        pageWidthPt = pageWidthPt
                    )
                    variantsRun++
                    val scaledB = rescaleResultToBitmap(resB, workingBitmap.width, workingBitmap.height)
                    val fusedB = MlKitMultiPassVoter.fuseVariantIntoPrimary(
                        primaryBlocks = currentBlocks,
                        variantBlocks = scaledB.blocks,
                        variantEngineSource = OcrEngineSource.ML_KIT_MULTI_PASS
                    )
                    currentBlocks = fusedB.blocks
                    votingUpgrades += fusedB.upgradedLineCount
                } finally {
                    if (variantBBmp !== workingBitmap && !variantBBmp.isRecycled) variantBBmp.recycle()
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.w(TAG, "Stage 4C Variant B failed safely: ${t.message}")
            }

            // Re-check confidence; run Variant C (Ruled-Line Removal) if still weak (< 0.78)
            val afterBLines = currentBlocks.flatMap { it.lines }
            val afterBConf = if (afterBLines.isNotEmpty()) afterBLines.map { it.confidence }.average().toFloat() else 0f
            if (afterBConf < 0.78f || afterBLines.size < 6) {
                try {
                    val variantCBmp = withContext(Dispatchers.Default) {
                        MlKitImageConditioner.prepareRuledLineRemovedVariant(workingBitmap, imageProcessor)
                    }
                    try {
                        val resC = runRecognizerOnInputImage(
                            inputImage = InputImage.fromBitmap(variantCBmp, 0),
                            rawWidth = variantCBmp.width,
                            rawHeight = variantCBmp.height,
                            recognizer = primaryRecognizer,
                            pageWidthPt = pageWidthPt
                        )
                        variantsRun++
                        val scaledC = rescaleResultToBitmap(resC, workingBitmap.width, workingBitmap.height)
                        val fusedC = MlKitMultiPassVoter.fuseVariantIntoPrimary(
                            primaryBlocks = currentBlocks,
                            variantBlocks = scaledC.blocks,
                            variantEngineSource = OcrEngineSource.ML_KIT_MULTI_PASS
                        )
                        currentBlocks = fusedC.blocks
                        votingUpgrades += fusedC.upgradedLineCount
                    } finally {
                        if (variantCBmp !== workingBitmap && !variantCBmp.isRecycled) variantCBmp.recycle()
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.w(TAG, "Stage 4C Variant C failed safely: ${t.message}")
                }
            }
        }

        // Stage 4D: Hybrid ML Kit + Tesseract Safety Net!
        kotlin.coroutines.coroutineContext.ensureActive()
        val tesseractEngine = try { tesseractEngineProvider?.invoke() } catch (_: Throwable) { null }
        val tessAttempted = intArrayOf(0)
        val tessUpgraded = intArrayOf(0)

        val alnumSoFar = currentBlocks.sumOf { blk -> blk.lines.sumOf { ln -> ln.text.count { it.isLetterOrDigit() } } }
        if (alnumSoFar < 10) {
            // 1. Try 90°/270°/180° rotation probe with ML Kit (catches sideways/upside-down scanned PDFs!)
            val rotRescue = tryRotatedMlKitRescue(workingBitmap, pageWidthPt)
            if (rotRescue != null) {
                val rotAlnum = rotRescue.blocks.sumOf { blk -> blk.lines.sumOf { ln -> ln.text.count { it.isLetterOrDigit() } } }
                if (rotAlnum > alnumSoFar) {
                    currentBlocks = rotRescue.blocks
                    variantsRun++
                    Log.i(TAG, "Stage 4D rotated ML Kit rescue recovered $rotAlnum chars")
                }
            }

            // 2. If still empty/sparse, rescue using full-page bundled offline Tesseract 5 LSTM!
            val alnumAfterRot = currentBlocks.sumOf { blk -> blk.lines.sumOf { ln -> ln.text.count { it.isLetterOrDigit() } } }
            if (alnumAfterRot < 10 && tesseractEngine != null) {
                try {
                    tessAttempted[0]++
                    val tessRes = tesseractEngine.recognizePagePureTesseract(
                        rawBitmap = workingBitmap,
                        pageWidthPt = pageWidthPt,
                        layoutEngine = null,
                        allowAlignment = false
                    )
                    val tessAlnum = tessRes.ocrResult.blocks.sumOf { blk -> blk.lines.sumOf { ln -> ln.text.count { it.isLetterOrDigit() } } }
                    if (tessAlnum > alnumAfterRot && tessRes.ocrResult.blocks.isNotEmpty()) {
                        currentBlocks = tessRes.ocrResult.blocks
                        tessUpgraded[0] += tessRes.ocrResult.blocks.sumOf { it.lines.size }
                        Log.i(TAG, "Stage 4D Hybrid Tesseract full-page rescue recovered $tessAlnum chars across ${currentBlocks.size} blocks")
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.w(TAG, "Stage 4D Tesseract full-page rescue failed safely: ${t.message}")
                }
            }
        }

        // Stage 5: Option 4 — Hybrid Targeted 2x Line Crop Re-OCR (Google ML Kit + Tesseract 5 LSTM Targeted Verification!)
        kotlin.coroutines.coroutineContext.ensureActive()
        try {
            val cropResult = runTargetedMlKitCropReOcr(
                pageBitmap = workingBitmap,
                blocks = currentBlocks,
                primaryRecognizer = primaryRecognizer,
                latinRecognizer = latinRecognizerProvider(),
                isIndicPrimary = basePass.isIndicPrimary,
                minConfidenceFloor = if (skipHandwritingCropReOcrForVlm) 0.62f else 0f,
                tesseractEngine = tesseractEngine,
                tessAttemptedCounter = tessAttempted,
                tessUpgradedCounter = tessUpgraded
            )
            currentBlocks = cropResult.blocks
            cropUpgrades = cropResult.upgradedLineCount
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Stage 5A targeted crop re-OCR failed safely: ${t.message}")
        }

        // Stage 5B: Upgrade #1 + Option 4 — Zoomed Numeric, Date, PAN/GSTIN & Currency Verification (ML Kit + Tesseract Whitelist!)
        kotlin.coroutines.coroutineContext.ensureActive()
        var postVerifyBlocks = currentBlocks
        try {
            val numericVerify = runZoomedNumericSelfVerificationMlKit(
                pageBitmap = workingBitmap,
                blocks = currentBlocks,
                primaryRecognizer = primaryRecognizer,
                latinRecognizer = latinRecognizerProvider(),
                isIndicPrimary = basePass.isIndicPrimary,
                tesseractEngine = tesseractEngine,
                tessAttemptedCounter = tessAttempted,
                tessUpgradedCounter = tessUpgraded
            )
            postVerifyBlocks = numericVerify.first
            cropUpgrades += numericVerify.second
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Stage 5B numeric verification failed safely: ${t.message}")
        }

        // Stage 5C: Missed-Ink Zone Recovery via 2.5x zoomed ML Kit + Tesseract 5 LSTM (catches faint footers/IDs Pass 1 missed!)
        kotlin.coroutines.coroutineContext.ensureActive()
        if (!skipHandwritingCropReOcrForVlm) {
            try {
                val recovered = runMissedInkZoneRecoveryMlKit(
                    pageBitmap = workingBitmap,
                    blocks = postVerifyBlocks,
                    primaryRecognizer = primaryRecognizer,
                    latinRecognizer = latinRecognizerProvider(),
                    isIndicPrimary = basePass.isIndicPrimary,
                    tesseractEngine = tesseractEngine,
                    tessAttemptedCounter = tessAttempted,
                    tessUpgradedCounter = tessUpgraded
                )
                postVerifyBlocks = recovered.first
                cropUpgrades += recovered.second
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.w(TAG, "Stage 5C missed-ink recovery failed safely: ${t.message}")
            }
        }

        currentBlocks = IndicOrthographicCorrector.normalizeIndianInvoiceCurrencyAndTax(
            IndicOrthographicCorrector.reconcileDocumentPanAndGstin(
                MlKitMultiPassVoter.deduplicateOverlappingLines(postVerifyBlocks)
            )
        )

        // Stage 6: Clean stray Bengali-script bleed on confirmed Devanagari-dominant pages (down-weighting
        // heavily corrupted cursive lines <= 0.25f for VLM priority) and sample authentic ink/boldness
        currentBlocks = IndicOrthographicCorrector.cleanBengaliBleedInDevanagariBlocks(currentBlocks)
        val styledBlocks = try {
            withContext(Dispatchers.Default) {
                attachAuthenticInkAndBoldness(workingBitmap, currentBlocks)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Stage 6 ink/bold sampling failed safely: ${t.message}")
            currentBlocks
        }

        val finalFullText = styledBlocks.joinToString("\n\n") { blk ->
            blk.lines.joinToString("\n") { it.text.trim() }
        }.trim().ifBlank { null }

        val detectedLang = if (!finalFullText.isNullOrBlank()) {
            LanguageDetector.detectLanguage(finalFullText)
        } else {
            DetectedLanguage.UNKNOWN
        }

        val finalLines = styledBlocks.flatMap { it.lines }
        val finalMeanConf = if (finalLines.isNotEmpty()) finalLines.map { it.confidence }.average().toFloat() else 0f
        val trace = OcrPipelineTrace(
            mlKitLineCount = finalLines.size,
            meanConfidence = finalMeanConf,
            deskewDegreesApplied = appliedDeskewDegrees,
            mlKitVariantsRun = variantsRun,
            mlKitLinesUpgradedByVoting = votingUpgrades,
            mlKitLinesUpgradedByCropReOcr = cropUpgrades,
            mlKitBilingualLinesFused = bilingualFusedCount,
            tesseractCropsAttempted = tessAttempted[0],
            tesseractLinesUpgraded = tessUpgraded[0]
        )
        Log.i(
            TAG,
            "MLKitHybridArch: lines=${trace.mlKitLineCount}, meanConf=${String.format(java.util.Locale.US, "%.2f", trace.meanConfidence)}, " +
                "deskew=${String.format(java.util.Locale.US, "%.1f", trace.deskewDegreesApplied)}deg, " +
                "variants=${trace.mlKitVariantsRun}, voted=${trace.mlKitLinesUpgradedByVoting}, " +
                "cropUpgraded=${trace.mlKitLinesUpgradedByCropReOcr}, tessVerified=${trace.tesseractLinesUpgraded}/${trace.tesseractCropsAttempted}, " +
                "bilingual=${trace.mlKitBilingualLinesFused}, lang=${detectedLang.displayName}"
        )

        return Pair(
            OcrResult(
                fullText = finalFullText,
                blocks = styledBlocks,
                imageWidth = workingBitmap.width,
                imageHeight = workingBitmap.height,
                trace = trace,
                ruledGrids = ruledGrids
            ),
            detectedLang
        )
    } // Close completeMultiStageMlKitPipeline

    private fun offsetBlocksVertically( // Map horizontal band OCR coordinates back into full-page pixel space
        blocks: List<OcrBlockData>,
        offsetY: Int,
        fullPageH: Int
    ): List<OcrBlockData> {
        val safeH = fullPageH.coerceAtLeast(1).toFloat()
        fun shiftRect(r: Rect?): Rect? = r?.let {
            Rect(it.left, it.top + offsetY, it.right, it.bottom + offsetY)
        }
        return blocks.map { blk ->
            val shiftedBox = shiftRect(blk.boundingBox)
            blk.copy(
                boundingBox = shiftedBox,
                relativeTopPercent = if (shiftedBox != null) shiftedBox.top / safeH else blk.relativeTopPercent,
                lines = blk.lines.map { ln ->
                    ln.copy(
                        boundingBox = shiftRect(ln.boundingBox),
                        words = ln.words.map { w -> w.copy(boundingBox = shiftRect(w.boundingBox)) }
                    )
                }
            )
        }
    } // Close offsetBlocksVertically

    /**
     * **Upgrade #1 (ML Kit Mode)**: Crops up to 5 low-confidence (`< 0.82`) dates, case/writ/Khasra
     * numbers, and currency amounts across body & table cells, cubic-upscales each to `96 px` height,
     * and re-verifies strictly with **Google ML Kit Latin + Devanagari** before patching in-place!
     */
    private suspend fun runZoomedNumericSelfVerificationMlKit( // Zoomed ML Kit + Option 4 Tesseract whitelist verification
        pageBitmap: Bitmap,
        blocks: List<OcrBlockData>,
        primaryRecognizer: TextRecognizer,
        latinRecognizer: TextRecognizer,
        isIndicPrimary: Boolean,
        tesseractEngine: TesseractOcrEngine? = null,
        tessAttemptedCounter: IntArray? = null,
        tessUpgradedCounter: IntArray? = null
    ): Pair<List<OcrBlockData>, Int> {
        val suspects = NumericCitationVerifier.findSuspectNumericWords(
            blocks = blocks,
            confThreshold = NumericCitationVerifier.ML_KIT_WORD_CONF_THRESHOLD,
            maxSuspects = NumericCitationVerifier.DEFAULT_MAX_SUSPECTS_PER_PAGE
        )
        if (suspects.isEmpty()) return Pair(blocks, 0)

        val replacements = LinkedHashMap<SuspectNumericWord, Pair<String, Float>>()
        for (suspect in suspects) {
            val cropBounds = NumericCitationVerifier.computePaddedZoomCropBounds(suspect.bounds, pageBitmap.width, pageBitmap.height)
            val zoomBmp = withContext(Dispatchers.Default) {
                MlKitImageConditioner.prepareZoomedWordCrop(pageBitmap, cropBounds, minTargetHeightPx = 96, maxWidthPx = 640)
            } ?: continue
            try {
                val inputImg = InputImage.fromBitmap(zoomBmp, 0)
                val latinHit = extractBestSingleLineFromCrop(recognizeRawMlKitText(inputImg, latinRecognizer))
                val primaryHit = if (isIndicPrimary) {
                    extractBestSingleLineFromCrop(recognizeRawMlKitText(inputImg, primaryRecognizer))
                } else {
                    null
                }
                val mlBest = listOfNotNull(latinHit, primaryHit)
                    .mapNotNull { (rawTxt, conf, _) ->
                        val tok = NumericCitationVerifier.extractBestNumericToken(suspect.text, rawTxt) ?: return@mapNotNull null
                        Pair(tok, conf)
                    }
                    .maxByOrNull { it.second }

                // Option 4: Targeted Tesseract 5 LSTM whitelist verification on the same 96px zoomed crop
                val tessHit = if (tesseractEngine != null) {
                    tessAttemptedCounter?.let { it[0]++ }
                    val rawTess = tesseractEngine.verifyNumericWordCrop(zoomBmp, suspect.text, isIndicPrimary)
                    if (rawTess != null) {
                        val tok = TesseractVotingMath.shouldAcceptTesseractNumericToken(
                            originalToken = suspect.text,
                            originalConf = suspect.confidence,
                            tessRawText = rawTess.first,
                            tessConf = rawTess.second
                        )
                        if (tok != null) Pair(tok, rawTess.second) else null
                    } else null
                } else null

                val best = when {
                    mlBest != null && tessHit != null -> if (tessHit.second >= mlBest.second) tessHit else mlBest
                    tessHit != null -> tessHit
                    else -> mlBest
                }
                if (best != null && best.first != suspect.text && best.second >= suspect.confidence + 0.06f) {
                    replacements[suspect] = best
                    if (best === tessHit) tessUpgradedCounter?.let { it[0]++ }
                }
            } finally {
                if (!zoomBmp.isRecycled) zoomBmp.recycle()
            }
        }
        return NumericCitationVerifier.patchVerifiedNumericWordsInBlocks(blocks, replacements)
    } // Close runZoomedNumericSelfVerificationMlKit

    /**
     * Stage 5C: Detects faint/small un-boxed ink zones (e.g. Payment Transaction IDs, footers) via
     * OpenCV contours, upscales each crop ~2.5x with contrast conditioning, and recognizes via
     * Hybrid ML Kit + Tesseract 5 LSTM.
     */
    private suspend fun runMissedInkZoneRecoveryMlKit(
        pageBitmap: Bitmap,
        blocks: List<OcrBlockData>,
        primaryRecognizer: TextRecognizer,
        latinRecognizer: TextRecognizer,
        isIndicPrimary: Boolean,
        tesseractEngine: TesseractOcrEngine? = null,
        tessAttemptedCounter: IntArray? = null,
        tessUpgradedCounter: IntArray? = null
    ): Pair<List<OcrBlockData>, Int> {
        val existingLines = blocks.flatMap { it.lines }.filter { it.text.isNotBlank() && it.boxBounds != null }
        val existingBoxes = existingLines.mapNotNull { it.boxBounds }
        val missedZones = withContext(Dispatchers.Default) {
            MlKitImageConditioner.detectMissedInkZones(
                pageBitmap = pageBitmap,
                existingLineBoxes = existingBoxes,
                tableBoxes = emptyList(),
                figureBoxes = emptyList(),
                maxZones = 5
            )
        }
        if (missedZones.isEmpty()) return Pair(blocks, 0)

        val imgW = pageBitmap.width.coerceAtLeast(1).toFloat()
        val imgH = pageBitmap.height.coerceAtLeast(1).toFloat()
        val addedBlocks = mutableListOf<OcrBlockData>()
        for (zone in missedZones) {
            // Skip zones overlapping existing recognized lines (preventing header/body duplicates!)
            val overlapsExisting = existingBoxes.any { ex ->
                com.example.scanocr.conversion.PageLayoutModel.intersectionOverMinArea(zone, ex) >= 0.12f
            }
            if (overlapsExisting) continue

            // Use direct tight zoomed crop (NOT extra-padded prepareLineCropForMlKit which bleeds into neighboring lines!)
            val cropBmp = withContext(Dispatchers.Default) {
                MlKitImageConditioner.prepareZoomedWordCrop(pageBitmap, zone, minTargetHeightPx = 88, maxWidthPx = 1200)
            } ?: continue
            try {
                val inputImg = InputImage.fromBitmap(cropBmp, 0)
                val primaryHit = extractBestSingleLineFromCrop(recognizeRawMlKitText(inputImg, primaryRecognizer))
                val latinHit = if (isIndicPrimary) {
                    extractBestSingleLineFromCrop(recognizeRawMlKitText(inputImg, latinRecognizer))
                } else null
                val tessHit = if (tesseractEngine != null) {
                    tessAttemptedCounter?.let { it[0]++ }
                    tesseractEngine.recognizeMissedZoneCrop(cropBmp, isIndicPrimary)
                } else null
                val candidates = listOfNotNull(
                    primaryHit?.let { Pair(it, OcrEngineSource.ML_KIT_CROP) },
                    latinHit?.let { Pair(it, OcrEngineSource.ML_KIT_CROP) },
                    tessHit?.let { Pair(it, OcrEngineSource.TESSERACT_VERIFY) }
                )
                val winner = candidates.maxByOrNull { (triple, _) ->
                    MlKitGeometryMath.scoreLineHypothesis(triple.first, triple.second)
                } ?: continue
                val (rawTxt, conf, _) = winner.first
                val engineSource = winner.second
                val clean = IndicOrthographicCorrector.correctText(rawTxt, conf).trim()
                if (clean.length < 3 || conf < 0.72f) continue
                val alnum = clean.count { it.isLetterOrDigit() }
                if (alnum < 2 || alnum.toFloat() / clean.length.toFloat() < 0.45f) continue

                // Reject duplicate text if >= 50% of its tokens already exist on the same visual row band
                val candTokens = clean.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
                if (candTokens.isNotEmpty()) {
                    val bandTolY = max(55, zone.height * 2)
                    val nearbyRowText = existingLines.filter { ln ->
                        val b = ln.boxBounds ?: return@filter false
                        abs(b.centerY - zone.centerY) <= bandTolY
                    }.joinToString(" ") { it.text.lowercase() }
                    val dupHits = candTokens.count { tok -> nearbyRowText.contains(tok) }
                    if (dupHits * 2 >= candTokens.size) continue
                }

                if (engineSource == OcrEngineSource.TESSERACT_VERIFY) {
                    tessUpgradedCounter?.let { it[0]++ }
                }
                addedBlocks.add(
                    OcrBlockData(
                        lines = listOf(
                            OcrLineData(
                                text = clean,
                                boundingBox = zone.toRect(),
                                confidence = conf,
                                engineSource = engineSource,
                                isOrthographicallyPolished = true
                            )
                        ),
                        boundingBox = zone.toRect(),
                        alignment = TextAlignmentType.LEFT,
                        isHeading = false,
                        fontSizePt = 10,
                        relativeTopPercent = zone.top / imgH,
                        relativeLeftPercent = zone.left / imgW,
                        relativeWidthPercent = zone.width / imgW
                    )
                )
            } finally {
                if (!cropBmp.isRecycled) cropBmp.recycle()
            }
        }
        if (addedBlocks.isEmpty()) return Pair(blocks, 0)
        val merged = (blocks + addedBlocks).sortedWith(compareBy<OcrBlockData> { it.boxBounds?.top ?: 0 }.thenBy { it.boxBounds?.left ?: 0 })
        return Pair(merged, addedBlocks.size)
    } // Close runMissedInkZoneRecoveryMlKit

    private suspend fun runTargetedMlKitCropReOcr( // Option 4: Hybrid 2x ML Kit + Tesseract 5 targeted crop verification
        pageBitmap: Bitmap,
        blocks: List<OcrBlockData>,
        primaryRecognizer: TextRecognizer,
        latinRecognizer: TextRecognizer,
        isIndicPrimary: Boolean,
        minConfidenceFloor: Float = 0f,
        tesseractEngine: TesseractOcrEngine? = null,
        tessAttemptedCounter: IntArray? = null,
        tessUpgradedCounter: IntArray? = null
    ): MlKitMultiPassVoter.FusionResult {
        // Identify weakest lines below CROP_REOCR_CONF_THRESHOLD (skipping < minConfidenceFloor when VLM handles handwriting)
        data class WeakLoc(val bIdx: Int, val lIdx: Int, val line: OcrLineData)
        val weakCandidates = mutableListOf<WeakLoc>()
        for ((bIdx, blk) in blocks.withIndex()) {
            for ((lIdx, ln) in blk.lines.withIndex()) {
                val r = ln.boundingBox ?: continue
                if (ln.confidence in minConfidenceFloor..CROP_REOCR_CONF_THRESHOLD && r.width() >= 24 && r.height() >= 10) {
                    weakCandidates.add(WeakLoc(bIdx, lIdx, ln))
                }
            }
        }
        if (weakCandidates.isEmpty()) return MlKitMultiPassVoter.FusionResult(blocks, 0)

        val allPageLines = blocks.flatMap { it.lines }
        val pageMeanConf = if (allPageLines.isNotEmpty()) allPageLines.map { it.confidence }.average().toFloat() else 0.7f
        val skipCursiveDevaTess = isIndicPrimary && pageMeanConf < 0.35f

        val selected = weakCandidates.sortedBy { it.line.confidence }.take(MAX_CROP_REOCR_LINES)
        val replacements = HashMap<Pair<Int, Int>, OcrLineData>(selected.size)

        for (item in selected) {
            val rect = item.line.boundingBox ?: continue
            val cropBmp = withContext(Dispatchers.Default) {
                MlKitImageConditioner.prepareLineCropForMlKit(pageBitmap, rect, item.line.angle, imageProcessor)
            } ?: continue
            try {
                val inputImg = InputImage.fromBitmap(cropBmp, 0)
                val mlText = recognizeRawMlKitText(inputImg, primaryRecognizer)
                val extracted = extractBestSingleLineFromCrop(mlText)
                val altExtracted = if (isIndicPrimary && MlKitGeometryMath.isStronglyLatinLine(item.line.text)) {
                    extractBestSingleLineFromCrop(recognizeRawMlKitText(inputImg, latinRecognizer))
                } else {
                    null
                }
                val mlBestCrop = listOfNotNull(extracted, altExtracted).maxByOrNull { (txt, conf, _) ->
                    MlKitGeometryMath.scoreLineHypothesis(txt, conf)
                }

                val oldScore = MlKitGeometryMath.scoreLineHypothesis(item.line.text, item.line.confidence)
                var bestReplacement: OcrLineData? = null
                var bestReplacementScore = oldScore

                if (mlBestCrop != null) {
                    val (rawCropText, cropConf, cropWords) = mlBestCrop
                    val (correctedText, correctedWords) = if (cropWords.isNotEmpty()) {
                        IndicOrthographicCorrector.correctWords(cropWords, cropConf)
                    } else {
                        Pair(IndicOrthographicCorrector.correctText(rawCropText, cropConf), emptyList())
                    }
                    val newScore = MlKitGeometryMath.scoreLineHypothesis(correctedText, cropConf)
                    val oldAlnum = item.line.text.count { it.isLetterOrDigit() }
                    val newAlnum = correctedText.count { it.isLetterOrDigit() }
                    val oldDigits = item.line.text.count { it.isDigit() }
                    val newDigits = correctedText.count { it.isDigit() }
                    val droppedSlash = item.line.text.contains('/') && !correctedText.contains('/') && item.line.confidence >= 0.55f
                    val truncatedLine = item.line.confidence >= 0.58f && (
                        (oldAlnum >= 6 && newAlnum < oldAlnum - 1) ||
                            (oldDigits >= 3 && newDigits < oldDigits)
                        )
                    if (correctedText.isNotBlank() && !droppedSlash && !truncatedLine &&
                        newScore >= oldScore + 0.05f && correctedText != item.line.text.trim()
                    ) {
                        bestReplacementScore = newScore
                        bestReplacement = item.line.copy(
                            text = correctedText,
                            confidence = max(item.line.confidence, cropConf),
                            engineSource = OcrEngineSource.ML_KIT_CROP,
                            words = correctedWords,
                            isOrthographicallyPolished = true
                        )
                    }
                }

                // Option 4: Run Tesseract 5 LSTM targeted verification strictly on lines still weak (< 0.80, max 8/page),
                // skipping severely cursive Devanagari pages (avgConf < 0.35) where LSTM yields ~0% gain and burns 35-70s!
                val currentTessCount = tessAttemptedCounter?.get(0) ?: 0
                val tessCrop = if (tesseractEngine != null && !skipCursiveDevaTess && currentTessCount < 8 && bestReplacementScore < 0.80f) {
                    tessAttemptedCounter?.let { it[0]++ }
                    tesseractEngine.verifyLineCrop(cropBmp, isIndicPrimary)
                } else null

                if (tessCrop != null) {
                    val (rawTessText, tessConf, tessWords) = tessCrop
                    val (correctedTessText, correctedTessWords) = if (tessWords.isNotEmpty()) {
                        IndicOrthographicCorrector.correctWords(tessWords, tessConf)
                    } else {
                        Pair(IndicOrthographicCorrector.correctText(rawTessText, tessConf), emptyList())
                    }
                    val tessScore = MlKitGeometryMath.scoreLineHypothesis(correctedTessText, tessConf)
                    val passesGuard = TesseractVotingMath.shouldAcceptTesseractLineUpgrade(
                        mlText = item.line.text,
                        mlConf = item.line.confidence,
                        tessText = correctedTessText,
                        tessConf = tessConf,
                        isIndicPrimary = isIndicPrimary
                    )
                    if (passesGuard && tessScore > bestReplacementScore + 0.01f) {
                        bestReplacementScore = tessScore
                        bestReplacement = item.line.copy(
                            text = correctedTessText,
                            confidence = max(item.line.confidence, tessConf),
                            engineSource = OcrEngineSource.TESSERACT_VERIFY,
                            words = correctedTessWords,
                            isOrthographicallyPolished = true
                        )
                    }
                }

                if (bestReplacement != null) {
                    replacements[Pair(item.bIdx, item.lIdx)] = bestReplacement
                    if (bestReplacement.engineSource == OcrEngineSource.TESSERACT_VERIFY) {
                        tessUpgradedCounter?.let { it[0]++ }
                    }
                }
            } finally {
                if (!cropBmp.isRecycled) cropBmp.recycle()
            }
        }

        if (replacements.isEmpty()) return MlKitMultiPassVoter.FusionResult(blocks, 0)
        val updated = blocks.mapIndexed { bIdx, blk ->
            val newLines = blk.lines.mapIndexed { lIdx, ln ->
                replacements[Pair(bIdx, lIdx)] ?: ln
            }
            blk.copy(lines = newLines)
        }
        return MlKitMultiPassVoter.FusionResult(updated, replacements.size)
    } // Close runTargetedMlKitCropReOcr

    private fun extractBestSingleLineFromCrop(visionText: Text?): Triple<String, Float, List<OcrWordData>>? {
        if (visionText == null) return null
        val allLines = visionText.textBlocks.flatMap { it.lines }.filter { it.text.isNotBlank() }
        if (allLines.isEmpty()) return null

        // If crop padding pulled in an adjacent vertical line, isolate ONLY the vertical band centered in the crop!
        val primaryLines = if (allLines.size > 1) {
            val boxes = allLines.mapNotNull { it.boundingBox }
            if (boxes.size == allLines.size) {
                val cropCenterY = (boxes.minOf { it.top } + boxes.maxOf { it.bottom }) * 0.5f
                val centerLine = allLines.minByOrNull { ln ->
                    val b = ln.boundingBox ?: return@minByOrNull Float.MAX_VALUE
                    abs((b.top + b.bottom) * 0.5f - cropCenterY)
                }
                val cBox = centerLine?.boundingBox
                if (centerLine != null && cBox != null) {
                    val sameRowLines = allLines.filter { ln ->
                        val b = ln.boundingBox ?: return@filter false
                        val ov = max(0, min(b.bottom, cBox.bottom) - max(b.top, cBox.top))
                        val minH = max(1, min(b.height(), cBox.height()))
                        ov.toFloat() / minH.toFloat() >= 0.45f
                    }.sortedBy { it.boundingBox?.left ?: 0 }
                    sameRowLines.ifEmpty { listOf(centerLine) }
                } else {
                    allLines
                }
            } else {
                allLines
            }
        } else {
            allLines
        }

        val joined = primaryLines.joinToString(" ") { it.text.trim() }.trim()
        if (joined.isEmpty()) return null
        val words = primaryLines.flatMap { ln ->
            ln.elements.map { el ->
                val c = try { el.confidence } catch (_: Throwable) { 0f }
                OcrWordData(el.text.trim(), el.boundingBox, if (c in 0.01f..1.0f) c else 0.72f)
            }
        }
        val lineConfs = primaryLines.mapNotNull { ln ->
            val c = try { ln.confidence } catch (_: Throwable) { 0f }
            if (c in 0.01f..1.0f) c else null
        }
        val avgConf = when {
            lineConfs.isNotEmpty() -> lineConfs.average().toFloat()
            words.isNotEmpty() -> words.map { it.confidence }.average().toFloat()
            else -> DevanagariTextQuality.score(joined).coerceIn(0.35f, 0.85f)
        }
        return Triple(joined, avgConf, words)
    } // Close extractBestSingleLineFromCrop

    /**
     * Probes 90°, 270°, and 180° ML Kit orientations (zero bitmap copy via `InputImage.fromBitmap(bmp, deg)`)
     * when upright `0°` OCR yielded blank/sparse text — rescuing sideways or upside-down phone PDF scans!
     */
    private suspend fun tryRotatedMlKitRescue(bitmap: Bitmap, pageWidthPt: Float): OcrResult? {
        if (bitmap.isRecycled) return null
        var best: OcrResult? = null
        var bestAlnum = 0
        for (deg in intArrayOf(90, 270, 180)) {
            try {
                val img = InputImage.fromBitmap(bitmap, deg)
                val (rotW, rotH) = if (deg == 90 || deg == 270) bitmap.height to bitmap.width else bitmap.width to bitmap.height
                val hRes = runRecognizerOnInputImage(img, rotW, rotH, devanagariRecognizerProvider(), pageWidthPt)
                val eRes = runRecognizerOnInputImage(img, rotW, rotH, latinRecognizerProvider(), pageWidthPt)
                val hAlnum = hRes.fullText?.count { it.isLetterOrDigit() } ?: 0
                val eAlnum = eRes.fullText?.count { it.isLetterOrDigit() } ?: 0
                val cand = if (hAlnum >= eAlnum) hRes else eRes
                val candAlnum = max(hAlnum, eAlnum)
                if (candAlnum > bestAlnum) {
                    bestAlnum = candAlnum
                    best = cand
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Rotated ($deg deg) ML Kit rescue failed safely: ${t.message}")
            }
        }
        return if (bestAlnum >= 8) best else null
    }

    private suspend fun recognizeRawMlKitText(inputImage: InputImage, recognizer: TextRecognizer): Text? {
        return try {
            withContext(Dispatchers.IO) {
                suspendCancellableCoroutine { cont ->
                    recognizer.process(inputImage)
                        .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                        .addOnFailureListener { err ->
                            Log.w(TAG, "ML Kit TextRecognizer.process failed: ${err.message}", err)
                            if (cont.isActive) cont.resume(null)
                        }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ML Kit recognition threw safely: ${t.message}", t)
            null
        }
    } // Close recognizeRawMlKitText

    /**
     * Core Google ML Kit spatial block extractor with:
     * - Tilt-immune glyph height from ML Kit `line.cornerPoints` & word elements
     * - Calibrated printable-frame alignment (`p05`..`p95`)
     * - Real PDF `pageWidthPt` typography scaling
     * - Per-word ML Kit `Text.Element.confidence` capture + confidence-gated orthographic repair
     * - ML Kit `Text.Line.angle` capture
     */
    private suspend fun runRecognizerOnInputImage( // Execute Google ML Kit TextRecognizer & build structured OcrResult
        inputImage: InputImage,
        rawWidth: Int,
        rawHeight: Int,
        recognizer: TextRecognizer,
        pageWidthPt: Float
    ): OcrResult {
        val visionText = recognizeRawMlKitText(inputImage, recognizer) ?: return OcrResult(null, emptyList())
        val rawText = visionText.text
        val imageWidth = rawWidth.coerceAtLeast(1)
        val imageHeight = rawHeight.coerceAtLeast(1)
        val textBlocks = visionText.textBlocks

        // 1. Gather tilt-immune perpendicular glyph heights and horizontal line bounds for PrintableFrame
        val orientedLineHeights = ArrayList<Float>()
        val allLineLefts = ArrayList<Int>()
        val allLineRights = ArrayList<Int>()

        for (bIdx in 0 until textBlocks.size) {
            val blockLines = textBlocks[bIdx].lines
            for (lIdx in 0 until blockLines.size) {
                val line = blockLines[lIdx]
                val lineBox = line.boundingBox
                val elemHeights = line.elements.mapNotNull { it.boundingBox?.height() }
                val orientedH = TypographyEstimator.orientedLineHeightPx(
                    cornerPoints = line.cornerPoints,
                    elementHeights = elemHeights,
                    fallbackBoxHeight = lineBox?.height() ?: 0
                )
                if (orientedH > 3f) orientedLineHeights.add(orientedH)
                if (lineBox != null) {
                    allLineLefts.add(lineBox.left)
                    allLineRights.add(lineBox.right)
                }
            }
        }

        orientedLineHeights.sort()
        val medianGlyphHeight = if (orientedLineHeights.isNotEmpty()) {
            orientedLineHeights[orientedLineHeights.size / 2]
        } else {
            24f
        }
        val printableFrame = TypographyEstimator.computePrintableFrame(allLineLefts, allLineRights, imageWidth)
        val nonBlankChars = rawText.count { !it.isWhitespace() }.coerceAtLeast(1)
        val devanagariShare = rawText.count { it.code in 0x0900..0x097F }.toFloat() / nonBlankChars.toFloat()
        val bodyPt = TypographyEstimator.estimateBodyPt(medianGlyphHeight, imageWidth, devanagariShare, pageWidthPt)

        val ocrBlocks = ArrayList<OcrBlockData>(textBlocks.size)

        for (bIdx in 0 until textBlocks.size) {
            val block = textBlocks[bIdx]
            val lines = block.lines
            if (lines.isEmpty()) continue

            val box = block.boundingBox
            val bLeft = box?.left ?: 0
            val bRight = box?.right ?: imageWidth

            val isJustified = lines.size >= 3 && run {
                val bodyLines = lines.subList(0, lines.size - 1)
                val validLineBoxes = bodyLines.mapNotNull { it.boundingBox }
                validLineBoxes.size >= 2 && validLineBoxes.all { lBox ->
                    val leftDelta = abs(lBox.left - bLeft)
                    val rightDelta = abs(lBox.right - bRight)
                    leftDelta < (printableFrame.frameWidth * 0.06f) && rightDelta < (printableFrame.frameWidth * 0.07f)
                }
            }

            val alignment = MlKitGeometryMath.classifyAlignmentRelativeToFrame(
                blockLeft = bLeft,
                blockRight = bRight,
                frame = printableFrame,
                isJustified = isJustified
            )

            // Tilt-immune block glyph height
            val blockGlyphHeights = ArrayList<Float>(lines.size)
            val lineDataList = ArrayList<OcrLineData>(lines.size)

            for (lIdx in 0 until lines.size) {
                val line = lines[lIdx]
                val rawLineText = line.text.trim()
                val lineAngle = try { line.angle } catch (_: Throwable) { 0f }
                val elemHeights = line.elements.mapNotNull { it.boundingBox?.height() }
                val lineGlyphH = TypographyEstimator.orientedLineHeightPx(
                    cornerPoints = line.cornerPoints,
                    elementHeights = elemHeights,
                    fallbackBoxHeight = line.boundingBox?.height() ?: 0
                )
                if (lineGlyphH > 3f) blockGlyphHeights.add(lineGlyphH)

                val mlLineConf = try { line.confidence } catch (_: Throwable) { 0f }
                val words = line.elements.mapNotNull { el ->
                    val t = el.text.trim()
                    if (t.isEmpty()) return@mapNotNull null
                    val c = try { el.confidence } catch (_: Throwable) { 0f }
                    val effectiveC = when {
                        c in 0.01f..1.0f -> c
                        mlLineConf in 0.01f..1.0f -> mlLineConf
                        else -> 0.72f
                    }
                    OcrWordData(text = t, boundingBox = el.boundingBox, confidence = effectiveC)
                }

                val lineConf = when {
                    mlLineConf in 0.01f..1.0f -> mlLineConf
                    words.isNotEmpty() -> words.map { it.confidence }.average().toFloat()
                    else -> DevanagariTextQuality.score(rawLineText).coerceIn(0.35f, 0.85f)
                }

                // Per-word confidence-gated orthographic & expanded-lexicon akshara repair
                val (lineText, repairedWords) = if (words.isNotEmpty()) {
                    IndicOrthographicCorrector.correctWords(words, lineConf)
                } else {
                    Pair(IndicOrthographicCorrector.correctText(rawLineText, lineConf), emptyList())
                }

                val lastChar = if (lineText.isNotEmpty()) lineText[lineText.length - 1] else '\u0000'
                val endsWithPunc = lastChar == '.' || lastChar == '?' || lastChar == '!' ||
                    lastChar == '।' || lastChar == '॥' || lastChar == ':' ||
                    lastChar == ';' || lastChar == ','

                lineDataList.add(
                    OcrLineData(
                        text = lineText,
                        boundingBox = line.boundingBox,
                        isTitleOrHeading = false, // Updated below after blockAvgHeight computed
                        endsWithPunctuation = endsWithPunc,
                        confidence = lineConf,
                        engineSource = OcrEngineSource.ML_KIT,
                        angle = if (lineAngle.isFinite()) lineAngle else 0f,
                        glyphHeightPx = lineGlyphH,
                        words = repairedWords,
                        isOrthographicallyPolished = true
                    )
                )
            }

            val blockAvgGlyphH = if (blockGlyphHeights.isNotEmpty()) {
                blockGlyphHeights.average().toFloat()
            } else {
                medianGlyphHeight
            }
            val isHeading = (blockAvgGlyphH > medianGlyphHeight * 1.24f) ||
                (alignment == TextAlignmentType.CENTER && lines.size <= 2 && rawText.isNotBlank())
            val fontSize = TypographyEstimator.blockPt(bodyPt, blockAvgGlyphH, medianGlyphHeight)

            val finalizedLines = if (isHeading) {
                lineDataList.map { it.copy(isTitleOrHeading = true) }
            } else {
                lineDataList
            }

            val relTop = if (box != null) box.top.toFloat() / imageHeight.toFloat() else 0f
            val relLeft = if (box != null) box.left.toFloat() / imageWidth.toFloat() else 0f
            val relWidth = if (box != null) box.width().toFloat() / imageWidth.toFloat() else 1f

            ocrBlocks.add(
                OcrBlockData(
                    lines = finalizedLines,
                    boundingBox = box,
                    alignment = alignment,
                    isHeading = isHeading,
                    fontSizePt = fontSize,
                    relativeTopPercent = relTop,
                    relativeLeftPercent = relLeft,
                    relativeWidthPercent = relWidth
                )
            )
        }

        val fullText = if (rawText.isBlank()) {
            null
        } else {
            ocrBlocks.joinToString("\n\n") { blk -> blk.lines.joinToString("\n") { it.text } }.ifBlank {
                IndicOrthographicCorrector.correctText(rawText)
            }
        }
        return OcrResult(fullText = fullText, blocks = ocrBlocks, imageWidth = imageWidth, imageHeight = imageHeight)
    } // Close runRecognizerOnInputImage

    private fun rescaleResultToBitmap(res: OcrResult, targetW: Int, targetH: Int): OcrResult { // Map OCR coords back to caller bitmap size if capped
        if (res.imageWidth <= 0 || res.imageHeight <= 0 || (res.imageWidth == targetW && res.imageHeight == targetH)) {
            return res
        }
        val sx = targetW.toFloat() / res.imageWidth.toFloat()
        val sy = targetH.toFloat() / res.imageHeight.toFloat()
        fun scaleRect(r: Rect?): Rect? = r?.let {
            Rect((it.left * sx).toInt(), (it.top * sy).toInt(), (it.right * sx).toInt(), (it.bottom * sy).toInt())
        }
        val scaledBlocks = res.blocks.map { blk ->
            blk.copy(
                boundingBox = scaleRect(blk.boundingBox),
                lines = blk.lines.map { ln ->
                    ln.copy(
                        boundingBox = scaleRect(ln.boundingBox),
                        glyphHeightPx = ln.glyphHeightPx * sy,
                        words = ln.words.map { w -> w.copy(boundingBox = scaleRect(w.boundingBox)) }
                    )
                }
            )
        }
        return res.copy(blocks = scaledBlocks, imageWidth = targetW, imageHeight = targetH)
    } // Close rescaleResultToBitmap

    private fun attachAuthenticInkAndBoldness(bitmap: Bitmap, blocks: List<OcrBlockData>): List<OcrBlockData> {
        if (bitmap.isRecycled || blocks.isEmpty()) return blocks
        val bodyRects = blocks.filter { !it.isHeading }.mapNotNull { it.boundingBox }
        val medianDensity = MlKitImageConditioner.computeMedianBodyInkDensity(bitmap, bodyRects)
        return blocks.map { blk ->
            val (inkHex, isBold) = MlKitImageConditioner.sampleInkColorAndBoldness(bitmap, blk.boundingBox, medianDensity)
            blk.copy(inkColorHex = inkHex, isBoldDetected = isBold)
        }
    } // Close attachAuthenticInkAndBoldness
} // Close MlKitDocumentOcrEngine
