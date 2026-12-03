package com.example.scanocr.ocr // Dedicated OCR orchestration layer

import android.content.Context // Application context for shared singletons
import android.graphics.Bitmap // Page raster bitmap
import android.graphics.Rect // Optional native PDF embedded figure bounds
import android.util.Log // Error & fallback diagnostics
import com.example.scanocr.DetectedLanguage // Detected page language
import com.example.scanocr.OcrResult // Structured OCR output
import com.example.scanocr.OcrService // App-scoped shared ML Kit OCR service
import com.example.scanocr.ai.AiModelManager // Active mode, VLM & Phase 3 DocLayout-YOLO ONNX manager
import com.example.scanocr.ai.ProcessingEngine // ML_KIT vs AI processing mode
import com.example.scanocr.conversion.LayoutBoundingBox // Safe fallback layout boxes
import com.example.scanocr.conversion.LayoutCategory // Safe fallback layout categories
import com.example.scanocr.conversion.PageLayoutModel // Unified single-pass typed layout IR
import com.example.scanocr.conversion.PdfPageGraphicsMetadata // Native PDF figure projection
import kotlinx.coroutines.CancellationException // Always rethrow coroutine cancellation instead of triggering fallback OCR engines
import kotlinx.coroutines.ensureActive // Check cancellation between OCR, layout, and VLM stages
import kotlin.coroutines.coroutineContext

/**
 * Unified output returned by [DocumentOcrCoordinator] for any scanned/imported page in either
 * **ML Kit Mode** or **AI Mode**, carrying the aligned bitmap, final OCR result, and single-pass
 * [PageLayoutModel] IR so translation and Word export never re-run layout detection redundantly.
 */
data class DocumentOcrPageResult( // Single unified OCR + layout result bundle
    val ocrResult: OcrResult,
    val detectedLanguage: DetectedLanguage,
    val alignedBitmap: Bitmap,
    val appliedDeskewDegrees: Float,
    val nativeFigureRects: List<Rect>,
    val layoutModel: PageLayoutModel,
    val trailingContext: String = "" // Forward-ordered tail lines/table headers passed to Page i+1
) // Close DocumentOcrPageResult

/**
 * Single centralized **OCR & Layout Coordinator** eliminating 6 duplicated `if (isAiMode)` branches
 * across `CameraViewModel`, `DocumentImportService`, `PdfGenerationService`, and `TranslationService`:
 * 1. Shares ONE app-scoped [OcrService] singleton (`OcrService.getInstance`) — 100% ML Kit text extraction.
 * 2. Shares ONE cached Phase 3 `DocLayout-YOLO ONNX` engine (`AiModelManager.getIndicDocLayoutEngine`)
 *    active across **BOTH ML Kit Mode and AI Mode**.
 * 3. Runs single-pass [PageLayoutModel.analyzePage] ONCE per page, feeding layout bounds into AI Mode
 *    (`CropEscalationPlanner` skips map interiors & respects table column borders!) and exposing the
 *    exact IR for downstream translation & Word `.docx` reconstruction.
 * 4. Avoids double latency in AI Mode by skipping ML Kit Stage 5 handwriting crop re-OCR (`< 0.62`)
 *    when the `<2 GB` Vision VLM is active and ready.
 */
class DocumentOcrCoordinator(private val context: Context) { // Centralized ML Kit + AI + DocLayout-YOLO coordinator

    private val ocrService: OcrService by lazy { OcrService.getInstance(context) }
    private val aiManager: AiModelManager by lazy { AiModelManager.getInstance(context) }

    companion object {
        /**
         * **Upgrade #6 — Forward-Ordered Cross-Page Sliding Context**:
         * Extracts the last 2-3 non-empty lines (and active table column headers if the page ends
         * inside a table) in **chronological forward order** (`<= 300` chars) so Page `i+1` retains
         * party names, village names, and table continuity across page breaks.
         */
        fun computeTrailingContext( // Extract forward-ordered sliding context for Page i+1
            ocrResult: OcrResult,
            layoutModel: PageLayoutModel? = null
        ): String {
            val allLines = ocrResult.blocks.flatMap { it.lines }
                .map { it.text.trim() }
                .filter { it.length >= 2 }
            if (allLines.isEmpty()) return ""

            val tail = ArrayList<String>(4)
            // If the final layout box on the page is a TABLE, include its top row as active table columns
            val lastBox = layoutModel?.layoutBoxes?.lastOrNull { !it.category.isHeaderFooterClass }
            if (lastBox != null && lastBox.category.isTableClass) {
                val tblLines = ocrResult.blocks.flatMap { it.lines }.filter { ln ->
                    val b = ln.boxBounds ?: return@filter false
                    b.centerX in lastBox.left.toFloat()..lastBox.right.toFloat() &&
                        b.centerY in lastBox.top.toFloat()..lastBox.bottom.toFloat()
                }
                if (tblLines.isNotEmpty()) {
                    val minTop = tblLines.minOf { it.boxBounds?.top ?: Int.MAX_VALUE }
                    val topRowHeader = tblLines.filter { (it.boxBounds?.top ?: Int.MAX_VALUE) <= minTop + 28 }
                        .sortedBy { it.boxBounds?.left ?: 0 }
                        .joinToString(" | ") { it.text.trim() }
                    if (topRowHeader.isNotBlank()) {
                        tail.add("[Active Table Columns]: $topRowHeader")
                    }
                }
            }

            // Append final 3 non-empty lines in exact top-to-bottom forward order
            val lastThree = allLines.takeLast(3)
            tail.addAll(lastThree)
            return tail.joinToString("\n").take(300)
        } // Close computeTrailingContext
    }

    /**
     * Full aligned page recognition dispatching across all 3 on-device architectures:
     * - [ProcessingEngine.TESSERACT]: **Option 1 + Option 2** (100% Pure Tesseract 5 + Leptonica +
     *   DocLayout-YOLO + per-table-cell OCR; zero ML Kit OCR calls).
     * - [ProcessingEngine.ML_KIT]: **Option 4** (Hybrid Google ML Kit + Tesseract 5 targeted crop &
     *   numeric verification with OpenCV image conditioning).
     * - [ProcessingEngine.AI]: Option 4 Hybrid + optional `<2 GB` LiteRT-LM Vision VLM escalation.
     */
    suspend fun recognizePageAligned( // Used by PDF import & PDF translation
        rawBitmap: Bitmap,
        pageWidthPt: Float = if (rawBitmap.width > rawBitmap.height) 842f else 595f,
        pdfPageMeta: PdfPageGraphicsMetadata? = null,
        pageNumber: Int = 1,
        previousPageContext: String = "",
        engineOverride: ProcessingEngine? = null
    ): DocumentOcrPageResult {
        val activeEngine = engineOverride ?: aiManager.engineMode.value
        val usePureTesseract = activeEngine == ProcessingEngine.TESSERACT
        val useAiVlm = activeEngine == ProcessingEngine.AI && aiManager.isVisionModelReady
        val layoutEngine = try {
            aiManager.getIndicDocLayoutEngine()
        } catch (t: Throwable) {
            Log.w("DocOcrCoord", "Layout engine unavailable, using heuristic fallback: ${t.message}")
            null
        }

        // 1. Primary text extraction with cross-engine crash/failure protection (never swallows CancellationException!)
        coroutineContext.ensureActive()
        val mlRes = if (usePureTesseract) {
            try {
                ocrService.recognizePageWithTesseractArchitecture(
                    bitmap = rawBitmap,
                    pageWidthPt = pageWidthPt,
                    layoutEngine = layoutEngine,
                    allowAlignment = true
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e("DocOcrCoord", "Pure Tesseract page OCR failed, falling back to Hybrid ML+T: ${t.message}", t)
                ocrService.recognizePageWithMlKitArchitecture(
                    bitmap = rawBitmap,
                    pageWidthPt = pageWidthPt,
                    skipHandwritingCropReOcrForVlm = false
                )
            }
        } else {
            try {
                ocrService.recognizePageWithMlKitArchitecture(
                    bitmap = rawBitmap,
                    pageWidthPt = pageWidthPt,
                    skipHandwritingCropReOcrForVlm = useAiVlm
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e("DocOcrCoord", "Hybrid ML+T page OCR failed, rescuing with Pure Tesseract: ${t.message}", t)
                try {
                    ocrService.recognizePageWithTesseractArchitecture(
                        bitmap = rawBitmap,
                        pageWidthPt = pageWidthPt,
                        layoutEngine = null,
                        allowAlignment = false
                    )
                } catch (t2: Throwable) {
                    if (t2 is CancellationException) throw t2
                    Log.e("DocOcrCoord", "Tesseract rescue also failed on page $pageNumber: ${t2.message}", t2)
                    MlKitPageRecognitionResult(
                        ocrResult = OcrResult(null, emptyList(), rawBitmap.width, rawBitmap.height),
                        detectedLanguage = DetectedLanguage.UNKNOWN,
                        alignedBitmap = rawBitmap,
                        appliedDeskewDegrees = 0f
                    )
                }
            }
        }
        val alignedBmp = mlRes.alignedBitmap
        coroutineContext.ensureActive()

        // 2. Project native PDF embedded figures accurately through -appliedDeskewDegrees!
        val deskewedNativeFigs = try {
            pdfPageMeta?.toDeskewedPixelRects(
                bitmapWidth = alignedBmp.width,
                bitmapHeight = alignedBmp.height,
                appliedDeskewDegrees = mlRes.appliedDeskewDegrees
            ).orEmpty()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            emptyList()
        }

        // 3. Single-pass layout analysis (guarded so a layout/ONNX error NEVER discards extracted OCR text!)
        val initialLayout = try {
            PageLayoutModel.analyzePage(
                bitmap = alignedBmp,
                ocrBlocks = mlRes.ocrResult.blocks,
                pageWidthPx = alignedBmp.width,
                pageHeightPx = alignedBmp.height,
                nativeFigureRects = deskewedNativeFigs,
                layoutEngine = layoutEngine,
                precomputedRuledGrids = mlRes.ocrResult.ruledGrids
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w("DocOcrCoord", "PageLayoutModel.analyzePage failed safely on page $pageNumber: ${t.message}")
            buildFallbackTextOnlyLayout(mlRes.ocrResult.blocks, alignedBmp.width, alignedBmp.height)
        }
        coroutineContext.ensureActive()

        // 4. Optional Stage 2 AI Mode (<2 GB LiteRT-LM Vision) respecting figure, table & cross-page context!
        val finalOcr = if (useAiVlm) {
            try {
                aiManager.inferenceService?.processTwoStageHybridOcr(
                    bitmap = alignedBmp,
                    mlKitResult = mlRes.ocrResult,
                    detectedLang = mlRes.detectedLanguage,
                    pageIndex = pageNumber,
                    pageLayout = initialLayout,
                    previousPageContext = previousPageContext
                ) ?: mlRes.ocrResult
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w("DocOcrCoord", "AI VLM escalation failed safely on page $pageNumber: ${t.message}")
                mlRes.ocrResult
            }
        } else {
            mlRes.ocrResult
        }

        // If AI Mode recovered brand-new missed handwritten ink blocks, refresh layout IR once so Word includes them
        val finalLayout = if (finalOcr.blocks.size != mlRes.ocrResult.blocks.size) {
            try {
                PageLayoutModel.analyzePage(
                    bitmap = alignedBmp,
                    ocrBlocks = finalOcr.blocks,
                    pageWidthPx = alignedBmp.width,
                    pageHeightPx = alignedBmp.height,
                    nativeFigureRects = deskewedNativeFigs,
                    layoutEngine = layoutEngine,
                    precomputedRuledGrids = mlRes.ocrResult.ruledGrids
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                initialLayout
            }
        } else {
            initialLayout
        }

        return DocumentOcrPageResult(
            ocrResult = finalOcr,
            detectedLanguage = mlRes.detectedLanguage,
            alignedBitmap = alignedBmp,
            appliedDeskewDegrees = mlRes.appliedDeskewDegrees,
            nativeFigureRects = deskewedNativeFigs,
            layoutModel = finalLayout,
            trailingContext = computeTrailingContext(finalOcr, finalLayout)
        )
    } // Close recognizePageAligned

    /**
     * In-place page recognition preserving the caller's exact bitmap coordinates (used by CameraX
     * review & image/DOCX import where the sheet is already perspective-cropped).
     */
    suspend fun recognizeInPlace( // Used by CameraViewModel, PdfGenerationService & image imports
        bitmap: Bitmap,
        pageWidthPt: Float = if (bitmap.width > bitmap.height) 842f else 595f,
        pageNumber: Int = 1,
        previousPageContext: String = "",
        engineOverride: ProcessingEngine? = null
    ): Triple<OcrResult, DetectedLanguage, PageLayoutModel> {
        val activeEngine = engineOverride ?: aiManager.engineMode.value
        val usePureTesseract = activeEngine == ProcessingEngine.TESSERACT
        val useAiVlm = activeEngine == ProcessingEngine.AI && aiManager.isVisionModelReady
        val layoutEngine = try {
            aiManager.getIndicDocLayoutEngine()
        } catch (t: Throwable) {
            Log.w("DocOcrCoord", "Layout engine unavailable in recognizeInPlace: ${t.message}")
            null
        }

        coroutineContext.ensureActive()
        val (mlResult, lang) = if (usePureTesseract) {
            try {
                val tessRes = ocrService.recognizePageWithTesseractArchitecture(
                    bitmap = bitmap,
                    pageWidthPt = pageWidthPt,
                    layoutEngine = layoutEngine,
                    allowAlignment = false
                )
                Pair(tessRes.ocrResult, tessRes.detectedLanguage)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e("DocOcrCoord", "Pure Tesseract in-place failed, falling back to Hybrid ML+T: ${t.message}", t)
                ocrService.recognizeTextDetailedAuto(bitmap, pageWidthPt, skipHandwritingCropReOcrForVlm = false)
            }
        } else {
            try {
                ocrService.recognizeTextDetailedAuto(
                    bitmap = bitmap,
                    pageWidthPt = pageWidthPt,
                    skipHandwritingCropReOcrForVlm = useAiVlm
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e("DocOcrCoord", "Hybrid ML+T in-place failed, rescuing with Pure Tesseract: ${t.message}", t)
                try {
                    val tessRes = ocrService.recognizePageWithTesseractArchitecture(
                        bitmap = bitmap,
                        pageWidthPt = pageWidthPt,
                        layoutEngine = null,
                        allowAlignment = false
                    )
                    Pair(tessRes.ocrResult, tessRes.detectedLanguage)
                } catch (t2: Throwable) {
                    if (t2 is CancellationException) throw t2
                    Pair(OcrResult(null, emptyList(), bitmap.width, bitmap.height), DetectedLanguage.UNKNOWN)
                }
            }
        }
        coroutineContext.ensureActive()

        val initialLayout = try {
            PageLayoutModel.analyzePage(
                bitmap = bitmap,
                ocrBlocks = mlResult.blocks,
                pageWidthPx = bitmap.width,
                pageHeightPx = bitmap.height,
                nativeFigureRects = emptyList(),
                layoutEngine = layoutEngine,
                precomputedRuledGrids = mlResult.ruledGrids
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w("DocOcrCoord", "Layout analysis failed safely in recognizeInPlace: ${t.message}")
            buildFallbackTextOnlyLayout(mlResult.blocks, bitmap.width, bitmap.height)
        }
        coroutineContext.ensureActive()

        val finalOcr = if (useAiVlm) {
            try {
                aiManager.inferenceService?.processTwoStageHybridOcr(
                    bitmap = bitmap,
                    mlKitResult = mlResult,
                    detectedLang = lang,
                    pageIndex = pageNumber,
                    pageLayout = initialLayout,
                    previousPageContext = previousPageContext
                ) ?: mlResult
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w("DocOcrCoord", "AI VLM escalation failed safely in recognizeInPlace: ${t.message}")
                mlResult
            }
        } else {
            mlResult
        }

        val finalLayout = if (finalOcr.blocks.size != mlResult.blocks.size) {
            try {
                PageLayoutModel.analyzePage(
                    bitmap = bitmap,
                    ocrBlocks = finalOcr.blocks,
                    pageWidthPx = bitmap.width,
                    pageHeightPx = bitmap.height,
                    nativeFigureRects = emptyList(),
                    layoutEngine = layoutEngine,
                    precomputedRuledGrids = mlResult.ruledGrids
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                initialLayout
            }
        } else {
            initialLayout
        }

        return Triple(finalOcr, lang, finalLayout)
    } // Close recognizeInPlace

    private fun buildFallbackTextOnlyLayout(
        blocks: List<com.example.scanocr.data.OcrBlockData>,
        pageW: Int,
        pageH: Int
    ): PageLayoutModel {
        val w = pageW.coerceAtLeast(1)
        val h = pageH.coerceAtLeast(1)
        val boxes = blocks.mapIndexed { idx, blk ->
            val b = blk.boxBounds
            LayoutBoundingBox(
                left = b?.left ?: 0,
                top = b?.top ?: (blk.relativeTopPercent * h).toInt(),
                right = b?.right ?: w,
                bottom = b?.bottom ?: ((blk.relativeTopPercent + 0.06f) * h).toInt().coerceAtMost(h),
                category = if (blk.isHeading) LayoutCategory.SECTION_HEADING else LayoutCategory.PARAGRAPH,
                confidence = 0.85f,
                readingOrder = idx + 1
            )
        }.ifEmpty {
            listOf(LayoutBoundingBox(0, 0, w, h, LayoutCategory.PARAGRAPH, 0.5f, 1))
        }
        return PageLayoutModel(
            pageWidthPx = w,
            pageHeightPx = h,
            layoutBoxes = boxes,
            ruledGrids = emptyList(),
            figureBoxes = emptyList(),
            tableBoxes = emptyList()
        )
    }
} // Close DocumentOcrCoordinator
