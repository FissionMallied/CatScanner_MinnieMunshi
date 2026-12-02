package com.example.scanocr.ocr // Dedicated OCR orchestration layer

import android.content.Context // Application context for shared singletons
import android.graphics.Bitmap // Page raster bitmap
import android.graphics.Rect // Optional native PDF embedded figure bounds
import com.example.scanocr.DetectedLanguage // Detected page language
import com.example.scanocr.OcrResult // Structured OCR output
import com.example.scanocr.OcrService // App-scoped shared ML Kit OCR service
import com.example.scanocr.ai.AiModelManager // Active mode, VLM & Phase 3 DocLayout-YOLO ONNX manager
import com.example.scanocr.ai.ProcessingEngine // ML_KIT vs AI processing mode
import com.example.scanocr.conversion.PageLayoutModel // Unified single-pass typed layout IR
import com.example.scanocr.conversion.PdfPageGraphicsMetadata // Native PDF figure projection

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
        val layoutEngine = aiManager.getIndicDocLayoutEngine()

        // 1. Primary text extraction: Option 1+2 Pure Tesseract OR Option 4 Hybrid ML Kit + Tesseract
        val mlRes = if (usePureTesseract) {
            ocrService.recognizePageWithTesseractArchitecture(
                bitmap = rawBitmap,
                pageWidthPt = pageWidthPt,
                layoutEngine = layoutEngine,
                allowAlignment = true
            )
        } else {
            ocrService.recognizePageWithMlKitArchitecture(
                bitmap = rawBitmap,
                pageWidthPt = pageWidthPt,
                skipHandwritingCropReOcrForVlm = useAiVlm
            )
        }
        val alignedBmp = mlRes.alignedBitmap

        // 2. Project native PDF embedded figures accurately through -appliedDeskewDegrees!
        val deskewedNativeFigs = pdfPageMeta?.toDeskewedPixelRects(
            bitmapWidth = alignedBmp.width,
            bitmapHeight = alignedBmp.height,
            appliedDeskewDegrees = mlRes.appliedDeskewDegrees
        ).orEmpty()

        // 3. Single-pass layout analysis (Phase 3 DocLayout-YOLO ONNX when installed, else 4-signal ruled/figure detector)
        val initialLayout = PageLayoutModel.analyzePage(
            bitmap = alignedBmp,
            ocrBlocks = mlRes.ocrResult.blocks,
            pageWidthPx = alignedBmp.width,
            pageHeightPx = alignedBmp.height,
            nativeFigureRects = deskewedNativeFigs,
            layoutEngine = layoutEngine,
            precomputedRuledGrids = mlRes.ocrResult.ruledGrids
        )

        // 4. Optional Stage 2 AI Mode (<2 GB LiteRT-LM Vision) respecting figure, table & cross-page context!
        val finalOcr = if (useAiVlm) {
            aiManager.inferenceService?.processTwoStageHybridOcr(
                bitmap = alignedBmp,
                mlKitResult = mlRes.ocrResult,
                detectedLang = mlRes.detectedLanguage,
                pageIndex = pageNumber,
                pageLayout = initialLayout,
                previousPageContext = previousPageContext
            ) ?: mlRes.ocrResult
        } else {
            mlRes.ocrResult
        }

        // If AI Mode recovered brand-new missed handwritten ink blocks, refresh layout IR once so Word includes them
        val finalLayout = if (finalOcr.blocks.size != mlRes.ocrResult.blocks.size) {
            PageLayoutModel.analyzePage(
                bitmap = alignedBmp,
                ocrBlocks = finalOcr.blocks,
                pageWidthPx = alignedBmp.width,
                pageHeightPx = alignedBmp.height,
                nativeFigureRects = deskewedNativeFigs,
                layoutEngine = layoutEngine,
                precomputedRuledGrids = mlRes.ocrResult.ruledGrids
            )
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
        val layoutEngine = aiManager.getIndicDocLayoutEngine()

        val (mlResult, lang) = if (usePureTesseract) {
            val tessRes = ocrService.recognizePageWithTesseractArchitecture(
                bitmap = bitmap,
                pageWidthPt = pageWidthPt,
                layoutEngine = layoutEngine,
                allowAlignment = false
            )
            Pair(tessRes.ocrResult, tessRes.detectedLanguage)
        } else {
            ocrService.recognizeTextDetailedAuto(
                bitmap = bitmap,
                pageWidthPt = pageWidthPt,
                skipHandwritingCropReOcrForVlm = useAiVlm
            )
        }

        val initialLayout = PageLayoutModel.analyzePage(
            bitmap = bitmap,
            ocrBlocks = mlResult.blocks,
            pageWidthPx = bitmap.width,
            pageHeightPx = bitmap.height,
            nativeFigureRects = emptyList(),
            layoutEngine = layoutEngine,
            precomputedRuledGrids = mlResult.ruledGrids
        )

        val finalOcr = if (useAiVlm) {
            aiManager.inferenceService?.processTwoStageHybridOcr(
                bitmap = bitmap,
                mlKitResult = mlResult,
                detectedLang = lang,
                pageIndex = pageNumber,
                pageLayout = initialLayout,
                previousPageContext = previousPageContext
            ) ?: mlResult
        } else {
            mlResult
        }

        val finalLayout = if (finalOcr.blocks.size != mlResult.blocks.size) {
            PageLayoutModel.analyzePage(
                bitmap = bitmap,
                ocrBlocks = finalOcr.blocks,
                pageWidthPx = bitmap.width,
                pageHeightPx = bitmap.height,
                nativeFigureRects = emptyList(),
                layoutEngine = layoutEngine,
                precomputedRuledGrids = mlResult.ruledGrids
            )
        } else {
            initialLayout
        }

        return Triple(finalOcr, lang, finalLayout)
    } // Close recognizeInPlace
} // Close DocumentOcrCoordinator
