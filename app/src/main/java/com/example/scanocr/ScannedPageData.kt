package com.example.scanocr.data // Declare data model package for scanned pages and OCR layout blocks

import android.graphics.Bitmap // Import Android Bitmap for holding decoded and filtered page images
import android.graphics.PointF // Import PointF for normalized 2D quadrilateral corner coordinates
import android.graphics.Rect // Import Rect for pixel-space bounding boxes of OCR lines and blocks
import com.example.scanocr.ImageProcessor // Import ImageProcessor for referencing EnhancementFilter presets

/**
 * Text alignment classification for spatially accurate document layout reconstruction.
 */
enum class TextAlignmentType { // Define enumeration of supported horizontal paragraph alignments
    LEFT, // Left-aligned paragraph text
    CENTER, // Horizontally centered heading or paragraph text
    RIGHT, // Right-aligned header, date, or signature block text
    JUSTIFY // Full-width justified multi-line body paragraph text
} // Close TextAlignmentType enum

/**
 * Single line of OCR text with bounding box, recognition confidence, provenance, and formatting metadata.
 */
data class OcrLineData( // Define immutable data holder for one recognized text line
    val text: String, // Recognized Unicode text content of this line
    val boundingBox: Rect? = null, // Pixel bounding rectangle of this line in the source image
    val isTitleOrHeading: Boolean = false, // True when font scale indicates a title or section heading
    val endsWithPunctuation: Boolean = false, // True when the line terminates with sentence punctuation
    val confidence: Float = 1.0f, // Per-line recognition confidence in 0.0..1.0 (from ML Kit or <2 GB Vision VLM)
    val engineSource: String = "ML_KIT" // Provenance tag ("ML_KIT" or "VLM_VISION") for trace & routing
) // Close OcrLineData data class

/**
 * Cohesive paragraph or block of text with spatial coordinates from the scanned image.
 * Preserves original line breaks, paragraphing, layout alignment, font sizing, and spacing.
 */
data class OcrBlockData( // Define immutable data holder for a spatial OCR text block
    val lines: List<OcrLineData>, // Ordered list of recognized text lines belonging to this block
    val boundingBox: Rect? = null, // Union pixel bounding rectangle enclosing the entire block
    val alignment: TextAlignmentType = TextAlignmentType.LEFT, // Detected horizontal alignment of the block
    val isHeading: Boolean = false, // True when the block represents a prominent document heading
    val fontSizePt: Int = 11, // Estimated typographic font size in points for DOCX/PDF rendering
    val relativeTopPercent: Float = 0f, // Normalized top Y offset (0.0 to 1.0) relative to page height
    val relativeLeftPercent: Float = 0f, // Normalized left X offset (0.0 to 1.0) relative to page width
    val relativeWidthPercent: Float = 1f // Normalized block width (0.0 to 1.0) relative to page width
) // Close OcrBlockData data class

/**
 * Data class representing a single scanned page of a document.
 * Holds current enhanced bitmap, original unenhanced bitmap for lossless filter adjustments,
 * raw uncropped capture for re-cropping, deferred OCR layout blocks, and language metadata.
 */
data class ScannedPageData( // Define mutable page state holder for multi-page scanning workflows
    var bitmap: Bitmap?, // Currently active enhanced/cropped Bitmap displayed and exported for this page
    var imagePath: String?, // Absolute filesystem path to the cached preview image on internal storage
    var pageNumber: Int = 1, // 1-based sequential page index within the current multi-page document
    var ocrText: String? = null, // Full recognized text of the edited page (populated on demand at save time)
    var ocrBlocks: List<OcrBlockData>? = null, // Spatial OCR blocks preserving columns, spacing, and alignment
    var originalBitmap: Bitmap? = null, // Unenhanced perspective-cropped Bitmap for lossless filter switching
    var appliedFilter: ImageProcessor.EnhancementFilter = ImageProcessor.EnhancementFilter.MAGIC_COLOR, // Active enhancement filter preset
    var filterIntensity: Float = 1.0f, // Blend strength of the applied filter from 0.0f (raw) to 1.0f (full)
    var rawOriginalBitmap: Bitmap? = null, // Full-frame uncropped camera Bitmap enabling interactive re-cropping
    var detectedCorners: List<PointF>? = null, // Four normalized corner points (0..1) defining the crop quad
    var isAutoCropped: Boolean = true, // True when perspective auto-crop was applied to rawOriginalBitmap
    var detectedLanguage: String? = null // Human-readable label of the detected script/language and engine
) { // Open ScannedPageData class body
    override fun equals(other: Any?): Boolean = when (other) { // Override structural equality for fast Compose state diffing
        is ScannedPageData -> this.bitmap === other.bitmap && this.pageNumber == other.pageNumber // Compare bitmap pointer identity and page index in O(1)
        else -> false // Return false when compared against any non-ScannedPageData instance
    } // Close equals method

    override fun hashCode(): Int { // Override hashCode consistently with pointer-identity equals
        var result = System.identityHashCode(bitmap) // Compute O(1) identity hash of the active Bitmap reference
        result = 31 * result + pageNumber // Mix in the 1-based page number using prime multiplier 31
        return result // Return combined integer hash code
    } // Close hashCode method
} // Close ScannedPageData data class
