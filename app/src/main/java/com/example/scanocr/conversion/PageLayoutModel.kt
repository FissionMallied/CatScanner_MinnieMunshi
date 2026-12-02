package com.example.scanocr.conversion // Conversion package for unified typed page layout IR

import android.graphics.Bitmap // Optional page bitmap for neural/OpenCV layout pass
import android.graphics.Rect // Optional native PDF figure bounds
import com.example.scanocr.data.OcrBlockData // OCR text blocks
import com.example.scanocr.ocr.BoxBounds // Pure-Kotlin bounding box
import kotlin.math.max // Overlap math
import kotlin.math.min // Overlap math

/**
 * Unified, single-pass typed **Page Layout Intermediate Representation (IR)** shared across:
 * 1. **AI Mode escalation** (`CropEscalationPlanner` uses `figureBoxes` & `ruledGrids` to skip map
 *    interiors and avoid merging across table column boundaries).
 * 2. **Layout-first PDF Translation** (`TranslationGlossaryAndMasker` translates tables cell-by-cell
 *    and computes translated map legends once).
 * 3. **Format-Accurate Word Reconstruction** (`PdfLayoutReconstructor`, `DocxTableWriter`,
 *    `DocxFigureWriter` render directly from the precomputed layout without re-running OpenCV/ONNX!).
 */
data class PageLayoutModel( // Single-source-of-truth layout IR computed once per page
    val pageWidthPx: Int,
    val pageHeightPx: Int,
    val layoutBoxes: List<LayoutBoundingBox>, // Topologically ordered regions (DocLayout-YOLO ONNX or OpenCV 4-signal)
    val ruledGrids: List<RuledTableGrid>, // OpenCV physical table grids with merged-cell spans
    val figureBoxes: List<LayoutBoundingBox>, // Visual FIGURE / CHART / STAMP / SEAL regions
    val tableBoxes: List<LayoutBoundingBox> // All TABLE regions (ruled + borderless)
) {
    /**
     * Scales this precomputed layout IR proportionally when a page bitmap is downscaled for RAM safety
     * (e.g., long multi-page PDF translation), keeping 1:1 coordinate alignment without re-running OpenCV!
     */
    fun scaledTo(newWidth: Int, newHeight: Int): PageLayoutModel { // Rescale IR coordinates cleanly
        if (pageWidthPx <= 0 || pageHeightPx <= 0 || (pageWidthPx == newWidth && pageHeightPx == newHeight)) {
            return this
        }
        val sx = newWidth.toFloat() / pageWidthPx.toFloat()
        val sy = newHeight.toFloat() / pageHeightPx.toFloat()
        fun scaleBox(b: LayoutBoundingBox) = LayoutBoundingBox(
            left = (b.left * sx).toInt(),
            top = (b.top * sy).toInt(),
            right = (b.right * sx).toInt(),
            bottom = (b.bottom * sy).toInt(),
            category = b.category,
            confidence = b.confidence,
            readingOrder = b.readingOrder,
            columnIndex = b.columnIndex
        )
        val newBoxes = layoutBoxes.map(::scaleBox)
        val newGrids = ruledGrids.map { g ->
            g.copy(
                left = (g.left * sx).toInt(),
                top = (g.top * sy).toInt(),
                right = (g.right * sx).toInt(),
                bottom = (g.bottom * sy).toInt(),
                horizontalYs = g.horizontalYs.map { (it * sy).toInt() },
                verticalXs = g.verticalXs.map { (it * sx).toInt() }
            )
        }
        return PageLayoutModel(
            pageWidthPx = newWidth,
            pageHeightPx = newHeight,
            layoutBoxes = newBoxes,
            ruledGrids = newGrids,
            figureBoxes = newBoxes.filter { isVisualFigureCategory(it.category) },
            tableBoxes = newBoxes.filter { it.category.isTableClass }
        )
    } // Close scaledTo

    companion object {
        const val FIGURE_ENCLOSURE_THRESHOLD = 0.55 // Single canonical overlap threshold across entire app!

        fun isVisualFigureCategory(category: LayoutCategory): Boolean {
            return category == LayoutCategory.FIGURE ||
                category == LayoutCategory.CHART ||
                category == LayoutCategory.STAMP ||
                category == LayoutCategory.SEAL
        }

        /**
         * Single canonical predicate deciding whether a text box [inner] is enclosed inside a
         * visual [container] (map/diagram/stamp) by at least [threshold] (default `0.55`).
         * Eliminates all 4 previously duplicated `>= 0.55` overlap loops across the codebase!
         */
        fun isBoundsEnclosedIn( // Pure-JVM enclosure check (never calls Android Rect stub methods)
            inner: BoxBounds,
            container: BoxBounds,
            threshold: Double = FIGURE_ENCLOSURE_THRESHOLD
        ): Boolean {
            val ox = max(0, min(container.right, inner.right) - max(container.left, inner.left))
            val oy = max(0, min(container.bottom, inner.bottom) - max(container.top, inner.top))
            if (ox <= 0 || oy <= 0) return false
            val innerArea = (inner.width.toLong() * inner.height.toLong()).coerceAtLeast(1L)
            return (ox.toLong() * oy.toLong()).toDouble() / innerArea.toDouble() >= threshold
        }

        /**
         * Symmetric overlap ratio normalized by the smaller box area (`intersection / min(areaA, areaB)`).
         * Replaces fragile 1-pixel `ox > 0 && oy > 0` checks across layout & table matching.
         */
        fun intersectionOverMinArea(a: BoxBounds, b: BoxBounds): Float {
            val ox = max(0, min(a.right, b.right) - max(a.left, b.left))
            val oy = max(0, min(a.bottom, b.bottom) - max(a.top, b.top))
            if (ox <= 0 || oy <= 0) return 0f
            val areaA = a.width.toLong() * a.height.toLong()
            val areaB = b.width.toLong() * b.height.toLong()
            val minArea = kotlin.math.min(areaA, areaB).coerceAtLeast(1L)
            return ((ox.toLong() * oy.toLong()).toDouble() / minArea.toDouble()).toFloat()
        }

        /**
         * Guards against misclassifying a ruled invoice table, payment summary, or dense multi-line
         * text block as a non-text `FIGURE` (which would hide all its OCR text inside a raster image).
         */
        fun isTextDenseFalseFigure(
            figBounds: BoxBounds,
            ocrLines: List<TextLineBox>,
            tableBoxes: List<BoxBounds>,
            nearCaptionAnchor: Boolean = false,
            pageAreaPx: Long = 0L
        ): Boolean {
            if (tableBoxes.any { t -> intersectionOverMinArea(figBounds, t) >= 0.25f }) {
                return true
            }
            if (nearCaptionAnchor || ocrLines.isEmpty()) return false
            val inside = ocrLines.filter { ln ->
                ln.text.isNotBlank() &&
                    ln.centerX in figBounds.left.toFloat()..figBounds.right.toFloat() &&
                    ln.centerY in figBounds.top.toFloat()..figBounds.bottom.toFloat()
            }
            if (inside.size < 5) return false
            val rows = DocxLayoutGeometry.groupLinesIntoVisualRows(inside)
            if (rows.size < 3) return false
            val meanConf = inside.map { it.confidence }.average().toFloat()
            val figArea = (figBounds.width.toLong() * figBounds.height.toLong()).coerceAtLeast(1L)
            val textArea = inside.sumOf { (it.right - it.left).coerceAtLeast(1).toLong() * (it.bottom - it.top).coerceAtLeast(1).toLong() }
            val densityRatio = textArea.toDouble() / figArea.toDouble()
            // Giant candidate figures (>= 30% of page) enclosing >= 8 OCR lines across >= 4 visual rows
            // (e.g., dense printed/handwritten Treasury Challan forms) must NEVER swallow editable page text!
            val swallowsDenseForm = pageAreaPx > 0L &&
                (figArea.toDouble() / pageAreaPx.toDouble()) >= 0.30 &&
                inside.size >= 8 && rows.size >= 4
            return swallowsDenseForm || (meanConf >= 0.72f && rows.size >= 3 && inside.size >= 5) || densityRatio >= 0.22
        }

        /**
         * Refines detected ruled tables against actual OCR word/line bounds:
         * 1. Prunes phantom internal `horizontalYs` / `verticalXs` that slice directly through the
         *    interior of `>= 2` OCR lines/words (e.g. dense product descriptions or `|` separators).
         * 2. Expands wide ruled tables (`>= 55%` page width) to absorb horizontally-adjacent right-hand
         *    table columns strictly inside the same Y-band when page curl breaks the far-right border.
         */
        fun expandCurledTableRightEdges(
            grids: List<RuledTableGrid>,
            ocrBlocks: List<OcrBlockData>,
            pageWidthPx: Int
        ): List<RuledTableGrid> {
            if (grids.isEmpty() || ocrBlocks.isEmpty() || pageWidthPx <= 0) return grids
            val allLines = ocrBlocks.flatMap { it.lines }.filter { it.text.isNotBlank() && it.boxBounds != null }
            val allWords = allLines.flatMap { it.words }.filter { it.text.isNotBlank() && it.boxBounds != null }

            return grids.map { rawGrid ->
                // Step 1: Prune phantom internal cuts that slice straight through OCR words/lines
                val insideLines = allLines.filter { ln ->
                    val b = ln.boxBounds!!
                    b.centerX in rawGrid.left.toFloat()..rawGrid.right.toFloat() &&
                        b.centerY in rawGrid.top.toFloat()..rawGrid.bottom.toFloat()
                }
                val insideWords = allWords.filter { w ->
                    val b = w.boxBounds!!
                    b.centerX in rawGrid.left.toFloat()..rawGrid.right.toFloat() &&
                        b.centerY in rawGrid.top.toFloat()..rawGrid.bottom.toFloat()
                }
                val rawYs = rawGrid.horizontalYs.sorted()
                val cleanYs = if (rawYs.size >= 3 && insideLines.isNotEmpty()) {
                    val kept = mutableListOf(rawYs.first())
                    for (i in 1 until rawYs.size - 1) {
                        val yCut = rawYs[i]
                        val slicedLines = insideLines.count { ln ->
                            val b = ln.boxBounds!!
                            val pad = max(3, (b.height * 0.25f).toInt())
                            yCut > b.top + pad && yCut < b.bottom - pad
                        }
                        if (slicedLines < 2) kept.add(yCut)
                    }
                    kept.add(rawYs.last())
                    kept
                } else rawYs

                val rawXs = rawGrid.verticalXs.sorted()
                val cleanXs = if (rawXs.size >= 3 && insideWords.isNotEmpty()) {
                    val kept = mutableListOf(rawXs.first())
                    for (i in 1 until rawXs.size - 1) {
                        val xCut = rawXs[i]
                        val slicedWords = insideWords.count { w ->
                            val b = w.boxBounds!!
                            xCut > b.left + 5 && xCut < b.right - 5
                        }
                        if (slicedWords < 2) kept.add(xCut)
                    }
                    kept.add(rawXs.last())
                    kept
                } else rawXs

                val cutsChanged = cleanYs.size != rawYs.size || cleanXs.size != rawXs.size
                val grid = if (cutsChanged) {
                    rawGrid.copy(
                        horizontalYs = cleanYs,
                        verticalXs = cleanXs,
                        cellMerges = emptyList() // Clear stale merge indices after pruning phantom cuts
                    )
                } else rawGrid

                // Step 2: Expand wide curled tables to absorb adjacent right-hand columns in the same Y-band
                val gW = grid.right - grid.left
                val gH = grid.bottom - grid.top
                if (gW < pageWidthPx * 0.55f || gH < 60) {
                    grid
                } else {
                    val adjRight = ocrBlocks.filter { blk ->
                        val bb = blk.boxBounds ?: return@filter false
                        val insideYBand = bb.top >= grid.top - 32 && bb.bottom <= grid.bottom + 42 &&
                            DocxLayoutGeometry.verticalOverlapRatio(bb.top, bb.bottom, grid.top, grid.bottom) >= 0.55f
                        val touchesRight = bb.left >= grid.right - (pageWidthPx * 0.12f) &&
                            bb.left <= grid.right + (pageWidthPx * 0.08f) &&
                            bb.right > grid.right + 12
                        insideYBand && touchesRight
                    }
                    if (adjRight.isEmpty()) {
                        grid
                    } else {
                        val newRight = max(grid.right, adjRight.maxOf { it.boxBounds!!.right + 6 }.coerceAtMost(pageWidthPx))
                        val updatedXs = (grid.verticalXs + newRight).distinct().sorted()
                        grid.copy(right = newRight, verticalXs = updatedXs)
                    }
                }
            }
        }

        /**
         * Analyzes a page ONCE using the active Phase 3 **DocLayout-YOLO ONNX** engine (or OpenCV
         * 4-signal heuristic fallback) + OpenCV ruled table detection and returns a reusable
         * [PageLayoutModel].
         */
        fun analyzePage( // Single-pass page layout analyzer shared by AI Mode, Translation & DOCX Writer
            bitmap: Bitmap?,
            ocrBlocks: List<OcrBlockData>,
            pageWidthPx: Int,
            pageHeightPx: Int,
            nativeFigureRects: List<Rect> = emptyList(),
            layoutEngine: IndicDocLayoutEngine? = null,
            precomputedRuledGrids: List<RuledTableGrid>? = null // Reuse ML Kit Stage 4A grids (same bitmap) instead of re-running OpenCV
        ): PageLayoutModel {
            val rawRuledGrids = if (bitmap != null) {
                precomputedRuledGrids ?: OpenCvTableAndFigureDetector.detectRuledTables(bitmap)
            } else {
                emptyList()
            }
            val ruledGrids = expandCurledTableRightEdges(rawRuledGrids, ocrBlocks, pageWidthPx)

            val boxes = if (layoutEngine != null && bitmap != null) {
                layoutEngine.detectLayout(bitmap, ocrBlocks, nativeFigureRects, precomputedRuledGrids = ruledGrids)
            } else if (bitmap != null) {
                IndicDocLayoutEngine().use {
                    it.detectLayoutHeuristically(bitmap, ocrBlocks, nativeFigureRects, precomputedRuledGrids = ruledGrids)
                }
            } else {
                buildHeuristicWithoutBitmap(ocrBlocks, pageWidthPx, pageHeightPx, nativeFigureRects)
            }

            return PageLayoutModel(
                pageWidthPx = pageWidthPx,
                pageHeightPx = pageHeightPx,
                layoutBoxes = boxes,
                ruledGrids = ruledGrids,
                figureBoxes = boxes.filter { isVisualFigureCategory(it.category) },
                tableBoxes = boxes.filter { it.category.isTableClass }
            )
        }

        private fun buildHeuristicWithoutBitmap(
            blocks: List<OcrBlockData>,
            pageWidth: Int,
            pageHeight: Int,
            nativeFigRects: List<Rect>
        ): List<LayoutBoundingBox> {
            val raw = mutableListOf<LayoutBoundingBox>()
            val figBoxes = nativeFigRects.map { LayoutBoundingBox(it.left, it.top, it.right, it.bottom, LayoutCategory.FIGURE, 0.96f) }
            raw.addAll(figBoxes)

            for (block in blocks) {
                val bBounds = block.boxBounds ?: continue
                val blockText = block.lines.joinToString(" ") { it.text }.trim()
                val isCap = DocxLayoutGeometry.isMapOrFigureCaptionLine(blockText)
                if (!isCap && figBoxes.any { fig -> isBoundsEnclosedIn(bBounds, fig.toBoxBounds()) }) {
                    continue
                }
                val cat = when {
                    isCap && figBoxes.isNotEmpty() -> LayoutCategory.CAPTION
                    block.isHeading && block.fontSizePt >= 16 -> LayoutCategory.TITLE
                    block.isHeading && block.fontSizePt >= 13 -> LayoutCategory.SECTION_HEADING
                    block.isHeading -> LayoutCategory.SUB_HEADING
                    DocxLayoutGeometry.detectListOrClausePrefix(blockText) != null -> LayoutCategory.LIST_ITEM
                    else -> LayoutCategory.PARAGRAPH
                }
                raw.add(LayoutBoundingBox(bBounds.left, bBounds.top, bBounds.right, bBounds.bottom, cat, 0.9f))
            }
            return if (raw.isNotEmpty()) DocxLayoutGeometry.orderMultiColumnBands(raw, pageWidth, pageHeight) else emptyList()
        }
    } // Close companion object
} // Close PageLayoutModel
