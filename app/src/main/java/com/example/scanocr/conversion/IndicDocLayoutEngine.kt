package com.example.scanocr.conversion // Declare package for layout analysis and DOCX reconstruction

import ai.onnxruntime.OnnxTensor // ONNX Runtime multi-dimensional input/output tensor representation
import ai.onnxruntime.OrtEnvironment // ONNX Runtime global execution environment
import ai.onnxruntime.OrtSession // ONNX Runtime inference session executing compiled computation graphs
import ai.onnxruntime.TensorInfo // ONNX input tensor shape introspection
import android.graphics.Bitmap // Android Bitmap representing scanned document page imagery
import android.graphics.Canvas // Letterbox canvas composer
import android.graphics.Color // RGB extraction and (114,114,114) YOLO letterbox fill
import android.graphics.Paint // Smooth bilinear scaling paint
import android.graphics.Rect // Android Rect for bounding box pixel geometry
import android.util.Log // Diagnostic logging
import com.example.scanocr.data.OcrBlockData // OCR block data holding recognized text and spatial line boxes
import com.example.scanocr.ocr.BoxBounds // Pure-JVM bounding box geometry
import java.io.File // Java File representing on-device ONNX model weights
import java.nio.FloatBuffer // Direct NIO buffer for fast tensor feeding
import kotlin.math.abs // Coordinate tolerances
import kotlin.math.max // Dimension guards
import kotlin.math.min // Clamping guards
import kotlin.math.roundToInt // Pixel coordinate rounding

/**
 * Aspect-preserving letterbox geometry mapping `(origW, origH)` into `(inputW, inputH)` with
 * symmetric `(padX, padY)` padding so `DocLayout-YOLO` ONNX never distorts aspect ratios of
 * tall legal documents, narrow tables, or landscape maps.
 */
data class LetterboxTransform( // Pure-JVM YOLO letterbox forward & inverse mapping
    val scale: Float, // Uniform scale factor min(inputW / origW, inputH / origH)
    val padX: Float, // Horizontal padding in input pixels on left/right
    val padY: Float, // Vertical padding in input pixels on top/bottom
    val inputW: Int, // Model input width (typically 1024)
    val inputH: Int // Model input height (typically 1024)
) {
    fun unprojectBox(xmin: Float, ymin: Float, xmax: Float, ymax: Float, origW: Int, origH: Int): BoxBounds? {
        val safeScale = scale.coerceAtLeast(1e-5f)
        val l = ((xmin - padX) / safeScale).roundToInt().coerceIn(0, origW - 1)
        val t = ((ymin - padY) / safeScale).roundToInt().coerceIn(0, origH - 1)
        val r = ((xmax - padX) / safeScale).roundToInt().coerceIn(l + 1, origW)
        val b = ((ymax - padY) / safeScale).roundToInt().coerceIn(t + 1, origH)
        return if (r > l + 4 && b > t + 4) BoxBounds(l, t, r, b) else null
    }

    companion object {
        fun compute(origW: Int, origH: Int, inputW: Int, inputH: Int): LetterboxTransform {
            val safeW = max(1, origW).toFloat()
            val safeH = max(1, origH).toFloat()
            val scale = min(inputW.toFloat() / safeW, inputH.toFloat() / safeH)
            val newW = safeW * scale
            val newH = safeH * scale
            val padX = (inputW.toFloat() - newW) * 0.5f
            val padY = (inputH.toFloat() - newH) * 0.5f
            return LetterboxTransform(scale, padX, padY, inputW, inputH)
        }
    }
} // Close LetterboxTransform

/**
 * Pure-JVM post-processor for **DocLayout-YOLO (DocStructBench)** ONNX models (`1024x1024` RGB `[0..1]`):
 * - Supports BOTH **YOLOv10 end-to-end `[1, N, 6]`** (`[xmin, ymin, xmax, ymax, conf, class_id]`)
 *   AND **Ultralytics transposed `[1, 4+C, N]`** (e.g., `[1, 14, 21504]` `[cx, cy, w, h, p0..p9]`).
 * - Applies class-aware Non-Maximum Suppression (NMS, IoU 0.45) to eliminate overlapping boxes.
 * - Maps all 10 `DocStructBench` classes accurately (`0=title`, `1=plain_text`, `2=abandon` ->
 *   header/footer when in page margin else dropped, `3=figure`, `4/6/9=caption`, `5=table`,
 *   `7=footnote`, `8=equation`).
 */
object DocLayoutYoloPostProcessor { // Pure-JVM DocLayout-YOLO tensor decoder & NMS (100% unit-testable)

    const val DEFAULT_CONF_THRESHOLD = 0.30f // Balanced confidence gate for titles, paragraphs, figures & captions
    const val TABLE_CONF_THRESHOLD = 0.25f // Slightly lower threshold for full table recall
    const val FIGURE_CONF_THRESHOLD = 0.26f // Capture subtle line-art maps & sketches reliably
    const val NMS_IOU_THRESHOLD = 0.45f // Standard YOLO class-aware NMS overlap ceiling

    /**
     * Maps DocStructBench 10-class integer ID (`0..9`) to [LayoutCategory], converting class 2
     * (`abandon`) into `HEADER` / `FOOTER` when positioned in the top/bottom 10% margin or `null`
     * when it is stray edge noise to ignore.
     */
    fun mapDocStructBenchClass(classId: Int, box: BoxBounds, origH: Int): LayoutCategory? {
        return when (classId) {
            0 -> LayoutCategory.TITLE
            1 -> LayoutCategory.PARAGRAPH
            2 -> { // "abandon" class in DocStructBench covers running headers, footers, page numbers, edge artifacts
                when {
                    box.bottom <= origH * 0.11f -> LayoutCategory.HEADER
                    box.top >= origH * 0.89f -> LayoutCategory.FOOTER
                    else -> null // Drop mid-page stray margin artifacts
                }
            }
            3 -> LayoutCategory.FIGURE
            4, 6, 9 -> LayoutCategory.CAPTION // figure_caption, table_caption, formula_caption
            5 -> LayoutCategory.TABLE
            7 -> LayoutCategory.FOOTNOTE // table_footnote
            8 -> LayoutCategory.EQUATION // isolate_formula
            else -> null
        }
    } // Close mapDocStructBenchClass

    private fun thresholdForDocStructClass(classId: Int): Float = when (classId) {
        5 -> TABLE_CONF_THRESHOLD
        3 -> FIGURE_CONF_THRESHOLD
        else -> DEFAULT_CONF_THRESHOLD
    }

    /**
     * Decodes `[N, 6]` rows in EITHER:
     * - YOLOv10 end-to-end layout: `[xmin, ymin, xmax, ymax, conf, class_id]` (default for `wybxc/DocLayout-YOLO-DocStructBench-onnx`), OR
     * - RT-DETR layout: `[class_id, conf, xmin, ymin, xmax, ymax]`.
     */
    fun decodeSixColumnDetections( // Decode [N, 6] end-to-end YOLOv10 or RT-DETR detections
        rows: Array<FloatArray>,
        transform: LetterboxTransform,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        val raw = ArrayList<LayoutBoundingBox>(rows.size.coerceAtMost(128))
        for (row in rows) {
            if (row.size < 6) continue

            // Detect YOLOv10 [xmin, ymin, xmax, ymax, conf, class_id] vs RT-DETR [class_id, conf, xmin, ymin, xmax, ymax]
            val looksLikeYoloV10 = row[4] in 0.0f..1.001f &&
                row[5] in -0.01f..10.01f &&
                abs(row[5] - row[5].roundToInt()) < 0.02f &&
                row[2] > row[0] && row[3] > row[1]

            val xmin: Float
            val ymin: Float
            val xmax: Float
            val ymax: Float
            val score: Float
            val classId: Int

            if (looksLikeYoloV10) {
                xmin = row[0]
                ymin = row[1]
                xmax = row[2]
                ymax = row[3]
                score = row[4]
                classId = row[5].roundToInt()
            } else {
                classId = row[0].roundToInt()
                score = row[1]
                xmin = row[2]
                ymin = row[3]
                xmax = row[4]
                ymax = row[5]
            }

            if (score < thresholdForDocStructClass(classId)) continue
            // Handle models returning normalized [0..1] coords vs pixel [0..inputW] coords
            val isNormalized = xmax <= 1.05f && ymax <= 1.05f
            val x1 = if (isNormalized) xmin * transform.inputW else xmin
            val y1 = if (isNormalized) ymin * transform.inputH else ymin
            val x2 = if (isNormalized) xmax * transform.inputW else xmax
            val y2 = if (isNormalized) ymax * transform.inputH else ymax

            val bounds = transform.unprojectBox(x1, y1, x2, y2, origW, origH) ?: continue
            val category = mapDocStructBenchClass(classId, bounds, origH) ?: continue
            raw.add(LayoutBoundingBox(bounds.left, bounds.top, bounds.right, bounds.bottom, category, score))
        }
        return applyClassAwareNms(raw, NMS_IOU_THRESHOLD)
    } // Close decodeSixColumnDetections

    /**
     * Decodes Ultralytics transposed `[4 + numClasses, numAnchors]` tensor (e.g. `[14, 21504]`)
     * where channels `0..3` are `[cx, cy, w, h]` and channels `4..4+C-1` are class probabilities,
     * followed by class-aware Non-Maximum Suppression.
     */
    fun decodeTransposedYoloAnchors( // Decode [14, 21504] transposed Ultralytics YOLO output
        channels: Array<FloatArray>,
        transform: LetterboxTransform,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        if (channels.size < 5) return emptyList()
        val numClasses = channels.size - 4
        val numAnchors = channels[0].size
        if (numAnchors <= 0) return emptyList()

        val raw = ArrayList<LayoutBoundingBox>(64)
        for (a in 0 until numAnchors) {
            var bestClass = 0
            var bestProb = 0f
            for (c in 0 until numClasses) {
                val p = channels[4 + c][a]
                if (p > bestProb) {
                    bestProb = p
                    bestClass = c
                }
            }
            if (bestProb < thresholdForDocStructClass(bestClass)) continue

            val cx = channels[0][a]
            val cy = channels[1][a]
            val bw = channels[2][a]
            val bh = channels[3][a]
            if (bw <= 2f || bh <= 2f) continue

            val bounds = transform.unprojectBox(
                xmin = cx - bw * 0.5f,
                ymin = cy - bh * 0.5f,
                xmax = cx + bw * 0.5f,
                ymax = cy + bh * 0.5f,
                origW = origW,
                origH = origH
            ) ?: continue
            val category = mapDocStructBenchClass(bestClass, bounds, origH) ?: continue
            raw.add(LayoutBoundingBox(bounds.left, bounds.top, bounds.right, bounds.bottom, category, bestProb))
        }
        return applyClassAwareNms(raw, NMS_IOU_THRESHOLD)
    } // Close decodeTransposedYoloAnchors

    /**
     * Decodes row-major `[numAnchors, 4 + numClasses]` tensor (each row `[cx, cy, w, h, p0..pn]`).
     */
    fun decodeRowMajorYoloAnchors( // Decode [N, 14] row-major YOLO output
        rows: Array<FloatArray>,
        transform: LetterboxTransform,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        val raw = ArrayList<LayoutBoundingBox>(64)
        for (row in rows) {
            if (row.size < 5) continue
            var bestClass = 0
            var bestProb = 0f
            for (i in 4 until row.size) {
                if (row[i] > bestProb) {
                    bestProb = row[i]
                    bestClass = i - 4
                }
            }
            if (bestProb < thresholdForDocStructClass(bestClass)) continue
            val cx = row[0]
            val cy = row[1]
            val bw = row[2]
            val bh = row[3]
            if (bw <= 2f || bh <= 2f) continue
            val bounds = transform.unprojectBox(
                cx - bw * 0.5f, cy - bh * 0.5f, cx + bw * 0.5f, cy + bh * 0.5f, origW, origH
            ) ?: continue
            val category = mapDocStructBenchClass(bestClass, bounds, origH) ?: continue
            raw.add(LayoutBoundingBox(bounds.left, bounds.top, bounds.right, bounds.bottom, category, bestProb))
        }
        return applyClassAwareNms(raw, NMS_IOU_THRESHOLD)
    } // Close decodeRowMajorYoloAnchors

    /**
     * Class-aware Non-Maximum Suppression keeping the highest-confidence box when overlapping boxes
     * of the same category (or conflicting FIGURE/TABLE overlap) exceed [iouThreshold].
     */
    fun applyClassAwareNms( // Pure-JVM YOLO Non-Maximum Suppression
        boxes: List<LayoutBoundingBox>,
        iouThreshold: Float = NMS_IOU_THRESHOLD
    ): List<LayoutBoundingBox> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.confidence }
        val kept = ArrayList<LayoutBoundingBox>(sorted.size)
        for (cand in sorted) {
            val candBounds = cand.toBoxBounds()
            val suppressed = kept.any { existing ->
                val sameGroup = existing.category == cand.category ||
                    (existing.category.isHeadingClass && cand.category.isHeadingClass)
                sameGroup && existing.toBoxBounds().iou(candBounds) >= iouThreshold
            }
            if (!suppressed) kept.add(cand)
        }
        return kept
    } // Close applyClassAwareNms
} // Close DocLayoutYoloPostProcessor

/**
 * Pure-JVM post-processor for **Bodhan AI / AI4Bharat `IndicDocLayout` (`PPDocLayoutV3` RT-DETR)**
 * INT8 ONNX (`1024x1024` RGB `[0..1]`, 37 Indian-document layout classes + learned pairwise
 * reading-order matrix `order_logits`). 100% unit-testable on host JVM.
 */
object BodhanIndicLayoutPostProcessor { // Pure-JVM Bodhan AI IndicDocLayout 37-class + reading-order decoder

    const val DEFAULT_CONF_THRESHOLD = 0.35f
    const val TABLE_CONF_THRESHOLD = 0.30f
    const val FIGURE_CONF_THRESHOLD = 0.32f

    // Exact fixed 37-class label order from bodhan-ai/indic-ocr (idp_model_labels.py)
    val CLASSES_37 = arrayOf(
        "Question", "Paragraph", "Answer", "List", "Title", "Section-title", "Equation", "Table",
        "Diagram", "Image", "MCQ", "Infobox", "Sub-section-title", "Expression", "Image-caption",
        "Placeholder-text", "Chart", "Solved-example", "Footnote", "Table-caption",
        "Sub-sub-section-title", "Footer", "Header", "Code", "Page-number", "Chapter-title",
        "Chapter-end-section", "Folio", "Reference", "Table-of-contents", "Index", "Advertisement",
        "Author", "Dateline", "Contact-info", "Website-link", "Flag"
    )

    fun mapBodhanClass(classId: Int): LayoutCategory? = when (classId) {
        4, 25 -> LayoutCategory.TITLE // Title, Chapter-title
        5 -> LayoutCategory.SECTION_HEADING // Section-title
        12, 20 -> LayoutCategory.SUB_HEADING // Sub-section-title, Sub-sub-section-title
        7, 29, 30 -> LayoutCategory.TABLE // Table, Table-of-contents, Index
        8, 9, 36 -> LayoutCategory.FIGURE // Diagram, Image, Flag
        16 -> LayoutCategory.CHART // Chart
        6, 13 -> LayoutCategory.EQUATION // Equation, Expression
        14, 19 -> LayoutCategory.CAPTION // Image-caption, Table-caption
        22, 27, 33 -> LayoutCategory.HEADER // Header, Folio, Dateline
        21 -> LayoutCategory.FOOTER // Footer
        24 -> LayoutCategory.PAGE_NUMBER // Page-number
        18, 28 -> LayoutCategory.FOOTNOTE // Footnote, Reference
        3, 10 -> LayoutCategory.LIST_ITEM // List, MCQ
        0, 1, 2, 11, 15, 17, 23, 26, 31, 32, 34, 35 -> LayoutCategory.PARAGRAPH
        else -> null
    }

    private fun thresholdForBodhanClass(classId: Int): Float = when (classId) {
        7, 29, 30 -> TABLE_CONF_THRESHOLD
        8, 9, 16, 36 -> FIGURE_CONF_THRESHOLD
        else -> DEFAULT_CONF_THRESHOLD
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + kotlin.math.exp(-x.toDouble().coerceIn(-40.0, 40.0)))).toFloat()

    /**
     * Decodes Bodhan AI `IndicDocLayout` outputs (`logits [N, 37]`, `pred_boxes [N, 4]` normalized
     * `[cx, cy, w, h]`, optional `order_logits [N, N]` pairwise precedence) into ordered pixel boxes.
     */
    fun decodeBodhanDetections(
        logits: Array<FloatArray>,
        predBoxes: Array<FloatArray>,
        orderLogits: Array<FloatArray>?,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        val count = min(logits.size, predBoxes.size)
        if (count == 0) return emptyList()

        data class KeptItem(val queryIdx: Int, val box: LayoutBoundingBox)
        val kept = ArrayList<KeptItem>(32)
        for (i in 0 until count) {
            val rowLogits = logits[i]
            val rowBox = predBoxes[i]
            if (rowLogits.isEmpty() || rowBox.size < 4) continue

            var bestClass = 0
            var bestProb = -1f
            for (c in rowLogits.indices) {
                val p = sigmoid(rowLogits[c])
                if (p > bestProb) {
                    bestProb = p
                    bestClass = c
                }
            }
            if (bestProb < thresholdForBodhanClass(bestClass)) continue
            val cat = mapBodhanClass(bestClass) ?: continue

            val cx = rowBox[0]
            val cy = rowBox[1]
            val bw = rowBox[2]
            val bh = rowBox[3]
            val x1 = ((cx - bw * 0.5f) * origW).roundToInt().coerceIn(0, origW - 1)
            val y1 = ((cy - bh * 0.5f) * origH).roundToInt().coerceIn(0, origH - 1)
            val x2 = ((cx + bw * 0.5f) * origW).roundToInt().coerceIn(x1 + 1, origW)
            val y2 = ((cy + bh * 0.5f) * origH).roundToInt().coerceIn(y1 + 1, origH)
            if (x2 - x1 < 8 || y2 - y1 < 8) continue

            kept.add(KeptItem(i, LayoutBoundingBox(x1, y1, x2, y2, cat, bestProb)))
        }
        if (kept.isEmpty()) return emptyList()

        // Pairwise reading-order voting over kept queries when order_logits is present
        val orderedItems = if (orderLogits != null && orderLogits.size >= count && kept.size >= 2) {
            val winCounts = IntArray(kept.size)
            for (a in kept.indices) {
                val qa = kept[a].queryIdx
                val rowA = orderLogits.getOrNull(qa) ?: continue
                for (b in kept.indices) {
                    if (a == b) continue
                    val qb = kept[b].queryIdx
                    val score = if (qa < qb) {
                        rowA.getOrNull(qb) ?: 0f
                    } else {
                        -(orderLogits.getOrNull(qb)?.getOrNull(qa) ?: 0f)
                    }
                    if (score > 0f) winCounts[a]++
                }
            }
            kept.indices.sortedWith(
                compareByDescending<Int> { winCounts[it] }
                    .thenBy { kept[it].box.top }
                    .thenBy { kept[it].box.left }
            ).mapIndexed { rank, idx ->
                kept[idx].box.copy(readingOrder = rank + 1)
            }
        } else {
            kept.map { it.box }
        }

        val nmsKept = DocLayoutYoloPostProcessor.applyClassAwareNms(orderedItems, DocLayoutYoloPostProcessor.NMS_IOU_THRESHOLD)
        return if (orderLogits != null && orderLogits.size >= count) {
            nmsKept.sortedWith(
                compareBy<LayoutBoundingBox> { if (it.readingOrder > 0) it.readingOrder else Int.MAX_VALUE }
                    .thenBy { it.top }
                    .thenBy { it.left }
            ).mapIndexed { rank, box -> box.copy(readingOrder = rank + 1) }
        } else {
            nmsKept
        }
    }
} // Close BodhanIndicLayoutPostProcessor

/**
 * **Phase 3 Neural + OpenCV Hybrid Document Layout Engine**:
 * 1. Executes **DocLayout-YOLO-DocStructBench ONNX** (`1024x1024` letterboxed RGB `[0..1]`,
 *    supporting both YOLOv10 `[1, 300, 6]` and transposed `[1, 14, 21504]` + NMS) via Microsoft
 *    ONNX Runtime Mobile when `doclayout_yolo_docstructbench_imgsz1024.onnx` is installed.
 * 2. Works in **BOTH ML Kit Mode and AI Mode** to segment titles, paragraphs, labeled site maps,
 *    figures, captions, tables, footnotes, and multi-column bands with high precision.
 * 3. Fuses neural detections cleanly with OpenCV physical `RuledTableGrid` cuts, HSV court-stamp
 *    detection, and `iText7` native PDF embedded figure bounds.
 * 4. Degrades seamlessly to the 4-signal OpenCV + ML Kit heuristic segmenter when the optional
 *    ONNX model has not yet been downloaded.
 */
class IndicDocLayoutEngine( // Phase 3 DocLayout-YOLO ONNX + OpenCV hybrid layout engine
    private val modelFile: File? = null
) : AutoCloseable { // Open IndicDocLayoutEngine

    companion object {
        private const val TAG = "DocLayoutYolo"
        const val DEFAULT_INPUT_SIZE = 1024 // Official DocLayout-YOLO-DocStructBench input resolution
    }

    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private var modelInputW: Int = DEFAULT_INPUT_SIZE
    private var modelInputH: Int = DEFAULT_INPUT_SIZE
    private var isBodhanIndicModel: Boolean = false
    private var isInitialized = false

    val activeModelKind: String
        get() = when {
            !isModelReady -> "OpenCV 4-Signal"
            isBodhanIndicModel -> "Bodhan AI IndicDocLayout (37-class RT-DETR)"
            else -> "DocLayout-YOLO ONNX"
        }

    init {
        if (modelFile != null && modelFile.exists() && modelFile.length() > 100_000L) {
            tryInitializeOnnx(modelFile)
        }
    }

    private fun tryInitializeOnnx(file: File) { // Create ORT session and inspect input/output metadata
        try {
            val env = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(min(4, max(2, Runtime.getRuntime().availableProcessors() / 2)))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val session = env.createSession(file.absolutePath, opts)
            val firstInputInfo = session.inputInfo.values.firstOrNull()?.info as? TensorInfo
            val shape = firstInputInfo?.shape
            if (shape != null && shape.size == 4) {
                val h = shape[2].toInt()
                val w = shape[3].toInt()
                if (h in 320..2048 && w in 320..2048) {
                    modelInputH = h
                    modelInputW = w
                }
            }
            val outNames = session.outputNames.map { it.lowercase() }
            isBodhanIndicModel = outNames.contains("logits") && outNames.contains("pred_boxes")
            this.ortEnv = env
            this.ortSession = session
            this.isInitialized = true
            Log.i(TAG, "$activeModelKind loaded: ${file.name} (input=${modelInputW}x${modelInputH})")
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to initialize ONNX layout model (${file.name}): ${e.message}")
            this.isInitialized = false
        }
    } // Close tryInitializeOnnx

    val isModelReady: Boolean get() = isInitialized && ortSession != null

    /**
     * Detects document layout regions using **DocLayout-YOLO ONNX** (when installed) fused with
     * OpenCV ruled table grids and native PDF figure bounds, or falls back to the 4-signal OpenCV +
     * ML Kit heuristic segmenter when the ONNX file is absent.
     */
    fun detectLayout( // Unified neural + OpenCV layout detection entry point
        bitmap: Bitmap,
        ocrBlocks: List<OcrBlockData> = emptyList(),
        nativeFigureRects: List<Rect> = emptyList(),
        precomputedRuledGrids: List<RuledTableGrid>? = null
    ): List<LayoutBoundingBox> {
        if (isModelReady) {
            try {
                val t0 = System.currentTimeMillis()
                val onnxBoxes = runDocLayoutYoloInference(bitmap)
                if (onnxBoxes.isNotEmpty()) {
                    val fused = fuseNeuralWithOpenCvAndNative(
                        neuralBoxes = onnxBoxes,
                        bitmap = bitmap,
                        ocrBlocks = ocrBlocks,
                        nativeFigureRects = nativeFigureRects,
                        ruledGrids = precomputedRuledGrids ?: OpenCvTableAndFigureDetector.detectRuledTables(bitmap)
                    )
                    Log.i(TAG, "DocLayout-YOLO ONNX detected ${onnxBoxes.size} raw -> ${fused.size} fused boxes in ${System.currentTimeMillis() - t0}ms")
                    return assignReadingOrder(fused, bitmap.width, bitmap.height)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "DocLayout-YOLO ONNX inference failed, falling back to OpenCV heuristics: ${e.message}")
            }
        }

        return detectLayoutHeuristically(bitmap, ocrBlocks, nativeFigureRects, precomputedRuledGrids)
    } // Close detectLayout

    /**
     * Runs **DocLayout-YOLO** ONNX inference with aspect-preserving stride-32 letterboxing (`114` gray
     * fill) and `[0.0f..1.0f]` RGB CHW normalization.
     */
    private fun runDocLayoutYoloInference(bitmap: Bitmap): List<LayoutBoundingBox> { // Letterboxed 0..1 RGB NCHW forward pass
        val session = ortSession ?: return emptyList()
        val env = ortEnv ?: return emptyList()
        val origW = bitmap.width.coerceAtLeast(1)
        val origH = bitmap.height.coerceAtLeast(1)

        val transform = LetterboxTransform.compute(origW, origH, modelInputW, modelInputH)
        val prepared = Bitmap.createBitmap(modelInputW, modelInputH, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(modelInputW * modelInputH)
        try {
            val canvas = Canvas(prepared)
            if (isBodhanIndicModel) {
                // Bodhan AI IndicDocLayout (PPDocLayoutV3 / RT-DETR) resizes directly to 1024x1024 RGB [0..1]
                canvas.drawBitmap(bitmap, null, Rect(0, 0, modelInputW, modelInputH), Paint(Paint.FILTER_BITMAP_FLAG))
            } else {
                canvas.drawColor(Color.rgb(114, 114, 114)) // Standard YOLO letterbox gray padding
                val dstW = max(1, (origW * transform.scale).roundToInt())
                val dstH = max(1, (origH * transform.scale).roundToInt())
                val dstRect = Rect(
                    transform.padX.roundToInt(),
                    transform.padY.roundToInt(),
                    transform.padX.roundToInt() + dstW,
                    transform.padY.roundToInt() + dstH
                )
                canvas.drawBitmap(bitmap, null, dstRect, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            prepared.getPixels(pixels, 0, modelInputW, 0, 0, modelInputW, modelInputH)
        } finally {
            if (!prepared.isRecycled) prepared.recycle()
        }

        // Convert ARGB -> RGB planar [1, 3, H, W] strictly in [0.0f, 1.0f]
        val totalPixels = modelInputW * modelInputH
        val floatArray = FloatArray(3 * totalPixels)
        val gOffset = totalPixels
        val bOffset = totalPixels * 2
        val inv255 = 1.0f / 255.0f
        for (i in 0 until totalPixels) {
            val px = pixels[i]
            floatArray[i] = ((px shr 16) and 0xFF) * inv255
            floatArray[gOffset + i] = ((px shr 8) and 0xFF) * inv255
            floatArray[bOffset + i] = (px and 0xFF) * inv255
        }

        val floatBuffer = FloatBuffer.wrap(floatArray)
        val inputTensor = OnnxTensor.createTensor(
            env,
            floatBuffer,
            longArrayOf(1L, 3L, modelInputH.toLong(), modelInputW.toLong())
        )
        val firstInputName = session.inputNames.firstOrNull() ?: if (isBodhanIndicModel) "pixel_values" else "images"
        val inputsMap = mapOf(firstInputName to inputTensor)

        return try {
            val results = session.run(inputsMap)
            try {
                if (isBodhanIndicModel) {
                    parseBodhanIndicOutputs(results, origW, origH)
                } else {
                    parseYoloOnnxOutputs(results, transform, origW, origH)
                }
            } finally {
                results.close()
            }
        } finally {
            inputTensor.close()
        }
    } // Close runDocLayoutYoloInference

    private fun unwrap2dFloatMatrix(rawVal: Any?): Array<FloatArray>? = when (rawVal) {
        is Array<*> -> {
            val first = rawVal.firstOrNull()
            when (first) {
                is Array<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    first as? Array<FloatArray>
                }
                is FloatArray -> {
                    @Suppress("UNCHECKED_CAST")
                    rawVal as? Array<FloatArray>
                }
                else -> null
            }
        }
        else -> null
    }

    private fun parseBodhanIndicOutputs( // Decode Bodhan AI IndicDocLayout (logits, pred_boxes, order_logits)
        results: OrtSession.Result,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        var logitsMat: Array<FloatArray>? = null
        var boxesMat: Array<FloatArray>? = null
        var orderMat: Array<FloatArray>? = null
        for (entry in results) {
            val name = entry.key.lowercase()
            val tensor = entry.value as? OnnxTensor ?: continue
            val mat = unwrap2dFloatMatrix(tensor.value) ?: continue
            when {
                name.contains("order") -> orderMat = mat
                name.contains("box") -> boxesMat = mat
                name.contains("logit") -> logitsMat = mat
            }
        }
        val lg = logitsMat ?: return emptyList()
        val bx = boxesMat ?: return emptyList()
        return BodhanIndicLayoutPostProcessor.decodeBodhanDetections(lg, bx, orderMat, origW, origH)
    } // Close parseBodhanIndicOutputs

    private fun parseYoloOnnxOutputs( // Inspect output shape and route to YOLOv10 [N,6] vs transposed [14,N] decoder
        results: OrtSession.Result,
        transform: LetterboxTransform,
        origW: Int,
        origH: Int
    ): List<LayoutBoundingBox> {
        for (entry in results) {
            val tensor = entry.value as? OnnxTensor ?: continue
            val shape = tensor.info.shape
            val rawVal = tensor.value

            // Unwrap batch dimension [1, D1, D2] -> Array<FloatArray>
            val matrix2d: Array<FloatArray>? = when (rawVal) {
                is Array<*> -> {
                    val first = rawVal.firstOrNull()
                    when (first) {
                        is Array<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            first as? Array<FloatArray>
                        }
                        is FloatArray -> {
                            @Suppress("UNCHECKED_CAST")
                            rawVal as? Array<FloatArray>
                        }
                        else -> null
                    }
                }
                else -> null
            }
            if (matrix2d == null || matrix2d.isEmpty()) continue

            val rows = matrix2d.size
            val cols = matrix2d[0].size
            return when {
                // YOLOv10 end-to-end [1, 300, 6] or RT-DETR [1, N, 6]
                cols == 6 -> DocLayoutYoloPostProcessor.decodeSixColumnDetections(matrix2d, transform, origW, origH)
                // Ultralytics transposed [1, 14, 21504] (small row count = 4+numClasses, huge col count = anchors)
                rows in 5..45 && cols > rows * 4 -> DocLayoutYoloPostProcessor.decodeTransposedYoloAnchors(matrix2d, transform, origW, origH)
                // Row-major [1, N, 14]
                cols in 5..45 -> DocLayoutYoloPostProcessor.decodeRowMajorYoloAnchors(matrix2d, transform, origW, origH)
                else -> emptyList()
            }
        }
        return emptyList()
    } // Close parseYoloOnnxOutputs

    /**
     * Fuses neural **DocLayout-YOLO** boxes with OpenCV physical [ruledGrids], native PDF figures,
     * and any uncovered OCR text blocks so no recognized text is ever lost.
     */
    private fun fuseNeuralWithOpenCvAndNative( // Combine neural DocLayout-YOLO + OpenCV grids + native PDF figures
        neuralBoxes: List<LayoutBoundingBox>,
        bitmap: Bitmap,
        ocrBlocks: List<OcrBlockData>,
        nativeFigureRects: List<Rect>,
        ruledGrids: List<RuledTableGrid>
    ): List<LayoutBoundingBox> {
        val fused = neuralBoxes.toMutableList()
        val allOcrLines = ocrBlocks.flatMap { blk ->
            blk.lines.mapNotNull { ln ->
                val b = ln.boxBounds ?: return@mapNotNull null
                if (ln.text.isBlank()) return@mapNotNull null
                TextLineBox(ln.text.trim(), b.left, b.top, b.right, b.bottom, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, ln.confidence)
            }
        }
        val ruledBounds = ruledGrids.map { BoxBounds(it.left, it.top, it.right, it.bottom) }

        // Guard neural FIGURE/CHART detections against swallowing ruled tables or dense multi-line text/forms
        val pageAreaPx = bitmap.width.toLong() * bitmap.height.toLong()
        fused.removeAll { nb ->
            (nb.category == LayoutCategory.FIGURE || nb.category == LayoutCategory.CHART) &&
                PageLayoutModel.isTextDenseFalseFigure(
                    figBounds = nb.toBoxBounds(),
                    ocrLines = allOcrLines,
                    tableBoxes = ruledBounds,
                    nearCaptionAnchor = false,
                    pageAreaPx = pageAreaPx
                )
        }

        // 1. Ensure every confirmed OpenCV physical ruled table is represented (skipping degenerate 1-col margin frames)
        for (grid in ruledGrids) {
            val gBounds = BoxBounds(grid.left, grid.top, grid.right, grid.bottom)
            val insideLines = allOcrLines.filter { ln ->
                ln.centerX in gBounds.left.toFloat()..gBounds.right.toFloat() &&
                    ln.centerY in gBounds.top.toFloat()..gBounds.bottom.toFloat()
            }
            val preview = DocxLayoutGeometry.assignLinesToRuledGrid(insideLines, grid)
            val popCols = preview.columns.indices.count { col -> preview.rows.any { it.getOrNull(col).orEmpty().isNotEmpty() } }
            if (popCols <= 1 && insideLines.size >= 3) continue

            val alreadyTable = fused.any { nb ->
                nb.category.isTableClass && nb.toBoxBounds().iou(gBounds) >= 0.25f
            }
            if (!alreadyTable) {
                fused.add(LayoutBoundingBox(grid.left, grid.top, grid.right, grid.bottom, LayoutCategory.TABLE, 0.94f))
            }
        }

        // 1B. Phase 1 Union: Promote borderless multi-column tables (e.g., 3-col Circle Rate schedules)
        // that neural detectors labeled as PARAGRAPH blocks so columns stay aligned row-by-row in DOCX!
        val existingTables = fused.filter { it.category.isTableClass }.map { it.toBoxBounds() }
        val nonTableOcrBlocks = ocrBlocks.filter { blk ->
            val bb = blk.boxBounds ?: return@filter false
            existingTables.none { tb -> PageLayoutModel.intersectionOverMinArea(bb, tb) >= 0.30f }
        }
        val borderlessTables = detectTablesFromBlocks(nonTableOcrBlocks, bitmap.width, bitmap.height)
        for (bt in borderlessTables) {
            val btBounds = bt.toBoxBounds()
            val alreadyCovered = fused.any { nb ->
                nb.category.isTableClass && PageLayoutModel.intersectionOverMinArea(nb.toBoxBounds(), btBounds) >= 0.25f
            }
            if (!alreadyCovered) {
                // Remove subsumed non-table PARAGRAPH/HEADING boxes inside this promoted borderless table
                fused.removeAll { nb ->
                    !nb.category.isTableClass && !PageLayoutModel.isVisualFigureCategory(nb.category) &&
                        PageLayoutModel.isBoundsEnclosedIn(nb.toBoxBounds(), btBounds, 0.50)
                }
                fused.add(bt)
            }
        }

        // 2. Merge native embedded PDF figures not already covered by neural FIGURE detections
        for (nf in nativeFigureRects) {
            val nfBounds = BoxBounds(nf.left, nf.top, nf.right, nf.bottom)
            val covered = fused.any { nb ->
                (nb.category == LayoutCategory.FIGURE || nb.category == LayoutCategory.CHART || nb.category == LayoutCategory.STAMP) &&
                    nb.toBoxBounds().iou(nfBounds) >= 0.25f
            }
            if (!covered) {
                fused.add(LayoutBoundingBox(nf.left, nf.top, nf.right, nf.bottom, LayoutCategory.FIGURE, 0.96f))
            }
        }

        // 3. Ensure any OCR block missed by neural boxes (and NOT inside a FIGURE) gets a clean PARAGRAPH/HEADING box
        val figureRegions = fused.filter {
            it.category == LayoutCategory.FIGURE || it.category == LayoutCategory.CHART ||
                it.category == LayoutCategory.STAMP || it.category == LayoutCategory.SEAL
        }
        for (blk in ocrBlocks) {
            val bBounds = blk.boxBounds ?: continue
            val blkText = blk.lines.joinToString(" ") { it.text }.trim()
            if (blkText.isEmpty()) continue
            val isCaption = DocxLayoutGeometry.isMapOrFigureCaptionLine(blkText)
            if (!isCaption && figureRegions.any { fig -> PageLayoutModel.isBoundsEnclosedIn(bBounds, fig.toBoxBounds()) }) {
                continue
            }
            val alreadyCovered = fused.any { nb ->
                val nbBounds = nb.toBoxBounds()
                nbBounds.iou(bBounds) >= 0.15f ||
                    (bBounds.centerX in nbBounds.left.toFloat()..nbBounds.right.toFloat() &&
                        bBounds.centerY in nbBounds.top.toFloat()..nbBounds.bottom.toFloat())
            }
            if (!alreadyCovered) {
                val cat = when {
                    blk.isHeading && blk.fontSizePt >= 16 -> LayoutCategory.TITLE
                    blk.isHeading -> LayoutCategory.SECTION_HEADING
                    DocxLayoutGeometry.detectListOrClausePrefix(blkText) != null -> LayoutCategory.LIST_ITEM
                    else -> LayoutCategory.PARAGRAPH
                }
                fused.add(LayoutBoundingBox(bBounds.left, bBounds.top, bBounds.right, bBounds.bottom, cat, 0.85f))
            }
        }
        return fused
    } // Close fuseNeuralWithOpenCvAndNative

    /**
     * Clean-room heuristic layout segmenter (used automatically when DocLayout-YOLO ONNX is not yet
     * downloaded): combines OpenCV physical ruled tables, borderless line-level column clustering,
     * 4-signal map/diagram/stamp detection, caption anchoring, and multi-column XY-cut reading order.
     */
    fun detectLayoutHeuristically( // OpenCV + ML Kit heuristic layout segmenter
        bitmap: Bitmap,
        ocrBlocks: List<OcrBlockData>,
        nativeFigureRects: List<Rect> = emptyList(),
        precomputedRuledGrids: List<RuledTableGrid>? = null
    ): List<LayoutBoundingBox> {
        val width = bitmap.width.coerceAtLeast(1)
        val height = bitmap.height.coerceAtLeast(1)
        val boxes = mutableListOf<LayoutBoundingBox>()

        if (ocrBlocks.isEmpty()) {
            boxes.add(LayoutBoundingBox(0, 0, width, height, LayoutCategory.PARAGRAPH))
            return boxes
        }

        val headerThreshold = (height * 0.08f).toInt()
        val footerThreshold = (height * 0.92f).toInt()

        val bodyBlocks = mutableListOf<OcrBlockData>()
        for (block in ocrBlocks) {
            val bBounds = block.boxBounds ?: BoxBounds(
                (block.relativeLeftPercent * width).toInt(),
                (block.relativeTopPercent * height).toInt(),
                ((block.relativeLeftPercent + block.relativeWidthPercent) * width).toInt(),
                ((block.relativeTopPercent + 0.05f) * height).toInt()
            )
            val blockText = block.lines.joinToString(" ") { it.text }

            if (bBounds.bottom <= headerThreshold) {
                boxes.add(LayoutBoundingBox(bBounds.left, bBounds.top, bBounds.right, bBounds.bottom, LayoutCategory.HEADER, 0.95f))
            } else if (bBounds.top >= footerThreshold) {
                val cat = if (blockText.trim().all { it.isDigit() || it == '-' || it == '/' }) LayoutCategory.PAGE_NUMBER else LayoutCategory.FOOTER
                boxes.add(LayoutBoundingBox(bBounds.left, bBounds.top, bBounds.right, bBounds.bottom, cat, 0.95f))
            } else {
                bodyBlocks.add(block)
            }
        }

        // 1. Physical ruled tables via OpenCV morphological horizontal/vertical line grid extraction
        val tableBlocks = mutableSetOf<OcrBlockData>()
        val rawRuledGrids = precomputedRuledGrids ?: OpenCvTableAndFigureDetector.detectRuledTables(bitmap)
        val ruledGrids = PageLayoutModel.expandCurledTableRightEdges(rawRuledGrids, bodyBlocks, width)
        val tableRects = mutableListOf<Rect>()
        for (grid in ruledGrids) {
            val gridRect = Rect(grid.left, grid.top, grid.right, grid.bottom)
            val gBounds = BoxBounds(grid.left, grid.top, grid.right, grid.bottom)
            val enclosed = bodyBlocks.filter { b ->
                val bb = b.boxBounds ?: return@filter false
                (bb.centerX in gBounds.left.toFloat()..gBounds.right.toFloat() &&
                    bb.centerY in gBounds.top.toFloat()..gBounds.bottom.toFloat()) ||
                    PageLayoutModel.intersectionOverMinArea(bb, gBounds) >= 0.45f
            }
            if (enclosed.isEmpty()) continue

            // Guard against open legal margin borders wrapping full narrative prose into 1 populated column
            val gridLines = enclosed.flatMap { blk ->
                blk.lines.mapNotNull { ln ->
                    val lb = ln.boxBounds ?: return@mapNotNull null
                    if (ln.text.isBlank()) null else TextLineBox(ln.text.trim(), lb.left, lb.top, lb.right, lb.bottom)
                }
            }
            val assignedPreview = DocxLayoutGeometry.assignLinesToRuledGrid(gridLines, grid)
            val populatedCols = assignedPreview.columns.indices.count { colIdx ->
                assignedPreview.rows.any { row -> row.getOrNull(colIdx).orEmpty().isNotEmpty() }
            }
            val singleColBodyProseFrame = populatedCols <= 1 && gridLines.size >= 3
            if (!singleColBodyProseFrame) {
                boxes.add(LayoutBoundingBox(grid.left, grid.top, grid.right, grid.bottom, LayoutCategory.TABLE, 0.94f))
                tableRects.add(gridRect)
                tableBlocks.addAll(enclosed)
            }
        }

        // 2. Borderless multi-column tables from remaining body blocks
        val nonRuledBody = bodyBlocks.filter { it !in tableBlocks }
        val detectedTables = detectTablesFromBlocks(nonRuledBody, width, height)
        for (tableBox in detectedTables) {
            boxes.add(tableBox)
            tableRects.add(tableBox.rect)
            for (b in nonRuledBody) {
                val bb = b.boxBounds ?: continue
                if (tableBox.contains(bb.centerX.toInt(), bb.centerY.toInt())) {
                    tableBlocks.add(b)
                }
            }
        }

        // 3. Detect maps, hand-drawn diagrams, stamps/seals, and native PDF figures (4-signal detector)
        val allTextRects = ocrBlocks.mapNotNull { it.boundingBox }
        val allOcrLineBoxes = ocrBlocks.flatMap { blk ->
            blk.lines.mapNotNull { ln ->
                val b = ln.boxBounds ?: return@mapNotNull null
                if (ln.text.isBlank()) return@mapNotNull null
                TextLineBox(ln.text.trim(), b.left, b.top, b.right, b.bottom, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, ln.confidence)
            }
        }
        val figureBoxes = OpenCvTableAndFigureDetector.detectNonTextFigureRegions(
            bitmap = bitmap,
            textBoxes = allTextRects,
            tableBoxes = tableRects,
            ocrTextLines = allOcrLineBoxes,
            nativePdfFigureRects = nativeFigureRects
        )
        boxes.addAll(figureBoxes)

        // 4. Process remaining non-table body blocks (suppressing internal map-label blocks via unified PageLayoutModel rule)
        for (block in bodyBlocks) {
            if (block in tableBlocks) continue
            val bBounds = block.boxBounds ?: BoxBounds(
                (block.relativeLeftPercent * width).toInt(),
                (block.relativeTopPercent * height).toInt(),
                ((block.relativeLeftPercent + block.relativeWidthPercent) * width).toInt(),
                ((block.relativeTopPercent + 0.05f) * height).toInt()
            )
            val blockText = block.lines.joinToString(" ") { it.text }.trim()
            val isCaptionText = DocxLayoutGeometry.isMapOrFigureCaptionLine(blockText)

            if (!isCaptionText && figureBoxes.any { fig -> PageLayoutModel.isBoundsEnclosedIn(bBounds, fig.toBoxBounds()) }) {
                continue
            }

            val nearFigure = figureBoxes.any { fig ->
                val horizAlign = bBounds.right >= fig.left - width * 0.12f && bBounds.left <= fig.right + width * 0.12f
                val vertDist = min(abs(bBounds.top - fig.bottom), abs(fig.top - bBounds.bottom))
                horizAlign && vertDist <= height * 0.08f
            }

            val category = when {
                isCaptionText && nearFigure -> LayoutCategory.CAPTION
                block.isHeading && block.fontSizePt >= 16 -> LayoutCategory.TITLE
                block.isHeading && block.fontSizePt >= 13 -> LayoutCategory.SECTION_HEADING
                block.isHeading -> LayoutCategory.SUB_HEADING
                DocxLayoutGeometry.detectListOrClausePrefix(blockText) != null -> LayoutCategory.LIST_ITEM
                else -> LayoutCategory.PARAGRAPH
            }
            boxes.add(LayoutBoundingBox(bBounds.left, bBounds.top, bBounds.right, bBounds.bottom, category, 0.90f))
        }

        return assignReadingOrder(boxes, width, height)
    } // Close detectLayoutHeuristically

    private fun detectTablesFromBlocks(
        blocks: List<OcrBlockData>,
        pageWidth: Int,
        pageHeight: Int
    ): List<LayoutBoundingBox> {
        val tables = mutableListOf<LayoutBoundingBox>()
        if (blocks.isEmpty()) return emptyList()

        val lineBoxes = blocks.flatMap { blk ->
            val withLineBoxes = blk.lines.mapNotNull { ln ->
                val b = ln.boxBounds ?: return@mapNotNull null
                if (ln.text.isBlank()) return@mapNotNull null
                TextLineBox(ln.text.trim(), b.left, b.top, b.right, b.bottom, ln.isTitleOrHeading || blk.isHeading, blk.fontSizePt, ln.confidence)
            }
            if (withLineBoxes.isNotEmpty()) {
                withLineBoxes
            } else {
                val b = blk.boxBounds
                if (b != null) listOf(TextLineBox(blk.lines.joinToString(" ") { it.text }, b.left, b.top, b.right, b.bottom, blk.isHeading, blk.fontSizePt))
                else emptyList()
            }
        }
        if (lineBoxes.size < 4) return emptyList()

        val visualRows = DocxLayoutGeometry.groupLinesIntoVisualRows(lineBoxes)
        val minColGapPx = max(24, (pageWidth * 0.035f).toInt())

        val isTabularRow = BooleanArray(visualRows.size) { rIdx ->
            val row = visualRows[rIdx]
            if (row.size < 2) false
            else (0 until row.size - 1).any { i -> (row[i + 1].left - row[i].right) >= minColGapPx }
        }

        var r = 0
        while (r < visualRows.size) {
            if (!isTabularRow[r]) {
                r++
                continue
            }
            val clusterRows = mutableListOf<List<TextLineBox>>()
            var tabularCount = 0
            var gapStreak = 0
            var k = r
            while (k < visualRows.size) {
                val row = visualRows[k]
                val prevBottom = clusterRows.lastOrNull()?.maxOfOrNull { it.bottom } ?: row.minOf { it.top }
                val rowTop = row.minOf { it.top }
                val verticalJump = rowTop - prevBottom
                if (clusterRows.isNotEmpty() && verticalJump > pageHeight * 0.09f) break

                if (isTabularRow[k]) {
                    clusterRows.add(row)
                    tabularCount++
                    gapStreak = 0
                } else if (gapStreak < 1 && k + 1 < visualRows.size && isTabularRow[k + 1] &&
                    row.maxOf { it.right } - row.minOf { it.left } < pageWidth * 0.72f
                ) {
                    clusterRows.add(row)
                    gapStreak++
                } else {
                    break
                }
                k++
            }

            if (tabularCount >= 2) {
                val clusterLines = clusterRows.flatten()
                val cols = DocxLayoutGeometry.clusterColumnBins(clusterLines, pageWidth)
                val isGenuineTable = when {
                    cols.size >= 3 -> true
                    cols.size == 2 && tabularCount >= 3 -> {
                        val rightCol = cols[1]
                        val rightColLines = clusterLines.filter { DocxLayoutGeometry.mapLineToColumnIndex(it, cols) == 1 }
                        val numericRightRatio = if (rightColLines.isNotEmpty()) {
                            rightColLines.count { DocxLayoutGeometry.isNumericOrCurrencyCell(it.text) }.toFloat() / rightColLines.size.toFloat()
                        } else 0f
                        numericRightRatio >= 0.35f && rightCol.width < pageWidth * 0.42f
                    }
                    else -> false
                }
                if (isGenuineTable) {
                    val minX = clusterLines.minOf { it.left }
                    val minY = clusterLines.minOf { it.top }
                    val maxX = clusterLines.maxOf { it.right }
                    val maxY = clusterLines.maxOf { it.bottom }
                    tables.add(LayoutBoundingBox(minX, minY, maxX, maxY, LayoutCategory.TABLE, 0.88f))
                }
            }
            r = max(r + 1, k)
        }
        return tables
    } // Close detectTablesFromBlocks

    fun assignReadingOrder(
        boxes: List<LayoutBoundingBox>,
        pageWidth: Int,
        pageHeight: Int
    ): List<LayoutBoundingBox> {
        return DocxLayoutGeometry.orderMultiColumnBands(boxes, pageWidth, pageHeight)
    }

    override fun close() {
        try {
            ortSession?.close()
            ortSession = null
            isInitialized = false
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
} // Close IndicDocLayoutEngine
