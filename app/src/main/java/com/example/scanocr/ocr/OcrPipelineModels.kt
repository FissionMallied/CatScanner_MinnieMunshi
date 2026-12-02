package com.example.scanocr.ocr // Declare dedicated on-device OCR utilities package

import android.graphics.Rect // Import Android Rect for platform interoperability
import kotlin.math.max // Import max for box dimension clamping
import kotlin.math.min // Import min for box intersection math

/**
 * Pure-Kotlin axis-aligned integer bounding box used by OCR geometry and crop escalation
 * logic so all spatial algorithms work identically on Android and in host JVM unit tests.
 */
data class BoxBounds( // Platform-independent pixel bounding rectangle
    val left: Int, // Left X coordinate in pixels
    val top: Int, // Top Y coordinate in pixels
    val right: Int, // Right X coordinate in pixels
    val bottom: Int // Bottom Y coordinate in pixels
) { // Open BoxBounds body
    val width: Int get() = (right - left).coerceAtLeast(0) // Non-negative pixel width
    val height: Int get() = (bottom - top).coerceAtLeast(0) // Non-negative pixel height
    val centerX: Float get() = (left + right) * 0.5f // Horizontal midpoint
    val centerY: Float get() = (top + bottom) * 0.5f // Vertical midpoint
    val area: Int get() = width * height // Pixel area

    fun toRect(): Rect = Rect(left, top, right, bottom) // Convert to Android Rect on device

    fun union(other: BoxBounds): BoxBounds = BoxBounds( // Compute enclosing union rectangle
        left = min(left, other.left),
        top = min(top, other.top),
        right = max(right, other.right),
        bottom = max(bottom, other.bottom)
    ) // Close union

    fun verticalOverlapRatio(other: BoxBounds): Float { // Fraction of shorter box's height overlapping vertically
        val interTop = max(top, other.top)
        val interBot = min(bottom, other.bottom)
        val interH = (interBot - interTop).coerceAtLeast(0)
        val minH = min(height, other.height).coerceAtLeast(1)
        return interH.toFloat() / minH.toFloat()
    } // Close verticalOverlapRatio

    fun horizontalOverlapRatio(other: BoxBounds): Float { // Fraction of narrower box's width overlapping horizontally
        val interLeft = max(left, other.left)
        val interRight = min(right, other.right)
        val interW = (interRight - interLeft).coerceAtLeast(0)
        val minW = min(width, other.width).coerceAtLeast(1)
        return interW.toFloat() / minW.toFloat()
    } // Close horizontalOverlapRatio

    fun iou(other: BoxBounds): Float { // Intersection-over-Union in [0, 1]
        val interLeft = max(left, other.left)
        val interTop = max(top, other.top)
        val interRight = min(right, other.right)
        val interBottom = min(bottom, other.bottom)
        val interArea = (interRight - interLeft).coerceAtLeast(0) * (interBottom - interTop).coerceAtLeast(0)
        if (interArea <= 0) return 0f
        val unionArea = (area + other.area - interArea).coerceAtLeast(1)
        return interArea.toFloat() / unionArea.toFloat()
    } // Close iou

    companion object { // Conversion helpers
        fun fromRect(rect: Rect?): BoxBounds? { // Safely wrap Android Rect into BoxBounds
            if (rect == null) return null
            return BoxBounds(rect.left, rect.top, rect.right, rect.bottom)
        } // Close fromRect
    } // Close companion object
} // Close BoxBounds data class

/**
 * Platform-independent line descriptor mapped back to its parent ML Kit block & line indices so
 * Stage 2 on-device Vision escalation can upgrade weak/handwritten lines IN-PLACE without
 * breaking ML Kit's clean paragraph structure or introducing fragmented text boxes.
 */
data class OcrLineCandidate( // Immutable line record for VLM escalation planning
    val text: String, // Best text hypothesis for this line
    val confidence: Float, // Recognition confidence in [0.0, 1.0]
    val bounds: BoxBounds, // Pixel bounding box in page coordinates
    val engineSource: String = OcrEngineSource.ML_KIT, // Engine provenance ("ML_KIT" or "VLM_VISION")
    val isHeading: Boolean = false, // Heading flag preserved from layout analysis
    val blockIndex: Int = -1, // Parent OcrBlockData index for in-place structure-preserving updates
    val lineIndex: Int = -1 // Line index inside parent OcrBlockData
) // Close OcrLineCandidate

/**
 * Per-page diagnostic trace recording how the ML Kit OCR Architecture (multi-pass variants,
 * bilingual fusion, 2x crop re-OCR, deskew) and optional Stage 2 Vision contributed to the page.
 */
data class OcrPipelineTrace( // Structured telemetry for debugging and CER benchmarking
    val mlKitLineCount: Int = 0, // Number of lines originally detected by primary OCR engine
    val vlmRegionsAttempted: Int = 0, // Low-confidence strip crops sent to on-device Vision VLM
    val vlmRegionsAccepted: Int = 0, // Strip crops where Vision VLM output passed validation
    val meanConfidence: Float = 1.0f, // Final mean line confidence across page
    val deskewDegreesApplied: Float = 0f, // Line.angle / Leptonica / projection deskew angle applied
    val mlKitVariantsRun: Int = 1, // Total full-page recognition passes executed (1..5)
    val mlKitLinesUpgradedByVoting: Int = 0, // Lines improved via multi-variant voting
    val mlKitLinesUpgradedByCropReOcr: Int = 0, // Low-confidence lines improved via 2x crop re-OCR
    val mlKitBilingualLinesFused: Int = 0, // ASCII/Latin lines upgraded via Latin fusion on Indic pages
    val tesseractCropsAttempted: Int = 0, // Targeted crops/cells sent to Tesseract 5 LSTM
    val tesseractLinesUpgraded: Int = 0 // Lines/tokens/cells upgraded or extracted by Tesseract 5 LSTM
) // Close OcrPipelineTrace

/**
 * Canonical provenance labels attached to each recognized OCR line.
 */
object OcrEngineSource { // Engine attribution constants
    const val ML_KIT = "ML_KIT" // Google ML Kit on-device recognizer (Pass 1 Latin & Devanagari)
    const val ML_KIT_MULTI_PASS = "ML_KIT_MULTI_PASS" // Google ML Kit on OpenCV-conditioned variant (blue-ink/Sauvola/rule-removed)
    const val ML_KIT_CROP = "ML_KIT_CROP" // Google ML Kit 2x upscaled & line-deskewed low-confidence crop re-OCR
    const val ML_KIT_BILINGUAL = "ML_KIT_BILINGUAL" // Google ML Kit Latin-script fusion inside an Indic-dominant page
    const val TESSERACT_VERIFY = "TESSERACT_VERIFY" // Option 4: Tesseract 5 LSTM targeted verification/crop upgrade
    const val TESSERACT_FULL_PAGE = "TESSERACT_FULL_PAGE" // Option 1: Pure Tesseract 5 + Leptonica + DocLayout-YOLO page OCR
    const val TESSERACT_TABLE_CELL = "TESSERACT_TABLE_CELL" // Option 2: Layout-first per-table-cell Tesseract 5 OCR
    const val VLM_VISION = "VLM_VISION" // Optional on-device <2 GB LiteRT-LM multimodal Vision-Language Model
} // Close OcrEngineSource
