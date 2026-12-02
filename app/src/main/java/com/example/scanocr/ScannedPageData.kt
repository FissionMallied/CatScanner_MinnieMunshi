package com.example.scanocr.data // Declare data model package for scanned pages and OCR layout blocks

import android.graphics.Bitmap // Import Android Bitmap for holding decoded and filtered page images
import android.graphics.PointF // Import PointF for normalized 2D quadrilateral corner coordinates
import android.graphics.Rect // Import Rect for pixel-space bounding boxes of OCR lines and blocks
import com.example.scanocr.ImageProcessor // Import ImageProcessor for referencing EnhancementFilter presets
import com.example.scanocr.conversion.PageLayoutModel // Shared typed layout intermediate representation (IR)
import com.example.scanocr.ocr.BoxBounds // Pure-Kotlin platform-independent bounding box

/**
 * Text alignment classification for spatially accurate document layout reconstruction.
 */
enum class TextAlignmentType {
    LEFT,
    CENTER,
    RIGHT,
    JUSTIFY
}

/**
 * Word/element-level ML Kit OCR token capturing individual word bounding box and confidence score.
 */
data class OcrWordData(
    val text: String,
    val boundingBox: Rect? = null,
    val confidence: Float = 1.0f
) {
    val boxBounds: BoxBounds? get() = BoxBounds.fromRect(boundingBox)
}

/**
 * Single line of OCR text with bounding box, ML Kit tilt angle, tilt-immune glyph height,
 * per-word ML Kit elements, recognition confidence, provenance, and polish status.
 */
data class OcrLineData(
    val text: String,
    val boundingBox: Rect? = null,
    val isTitleOrHeading: Boolean = false,
    val endsWithPunctuation: Boolean = false,
    val confidence: Float = 1.0f,
    val engineSource: String = "ML_KIT",
    val angle: Float = 0f,
    val glyphHeightPx: Float = 0f,
    val words: List<OcrWordData> = emptyList(),
    val isOrthographicallyPolished: Boolean = false // Prevents redundant downstream correctText() re-runs
) {
    val boxBounds: BoxBounds? get() = BoxBounds.fromRect(boundingBox)
}

/**
 * Cohesive paragraph or block of text with spatial coordinates from the scanned image.
 */
data class OcrBlockData(
    val lines: List<OcrLineData>,
    val boundingBox: Rect? = null,
    val alignment: TextAlignmentType = TextAlignmentType.LEFT,
    val isHeading: Boolean = false,
    val fontSizePt: Int = 11,
    val relativeTopPercent: Float = 0f,
    val relativeLeftPercent: Float = 0f,
    val relativeWidthPercent: Float = 1f,
    val inkColorHex: String? = null,
    val isBoldDetected: Boolean = false
) {
    val boxBounds: BoxBounds? get() = BoxBounds.fromRect(boundingBox)
}

/**
 * Data class representing a single scanned page of a document.
 */
data class ScannedPageData(
    var bitmap: Bitmap?,
    var imagePath: String?,
    var pageNumber: Int = 1,
    var ocrText: String? = null,
    var ocrBlocks: List<OcrBlockData>? = null,
    var originalBitmap: Bitmap? = null,
    var appliedFilter: ImageProcessor.EnhancementFilter = ImageProcessor.EnhancementFilter.MAGIC_COLOR,
    var filterIntensity: Float = 1.0f,
    var rawOriginalBitmap: Bitmap? = null,
    var detectedCorners: List<PointF>? = null,
    var isAutoCropped: Boolean = true,
    var detectedLanguage: String? = null,
    var pageWidthPt: Float = 595f,
    var pageHeightPt: Float = 842f,
    var embeddedFigureRects: List<Rect>? = null,
    var figureTranslatedLegends: Map<Int, String>? = null,
    var precomputedLayout: PageLayoutModel? = null // Reuses single-pass layout IR between translation & DOCX writer
) {
    override fun equals(other: Any?): Boolean = when (other) {
        is ScannedPageData -> this.bitmap === other.bitmap && this.pageNumber == other.pageNumber
        else -> false
    }

    override fun hashCode(): Int {
        var result = System.identityHashCode(bitmap)
        result = 31 * result + pageNumber
        return result
    }
}
