package com.example.scanocr.ai // Declare package for ScanOCR AI engine definitions

/**
 * ProcessingEngine selects among three 100% on-device OCR architectures:
 * - [ML_KIT]: **Option 4 — Hybrid ML Kit + Tesseract Targeted Verification** (Google ML Kit primary
 *   recognition with OpenCV conditioning + Tesseract 5 LSTM targeted verification on low-confidence
 *   lines, numeric/PAN/GSTIN/currency tokens, and faint missed zones).
 * - [TESSERACT]: **Option 1 + Option 2 — Pure Tesseract + Leptonica + DocLayout-YOLO** (100%
 *   Tesseract 5 LSTM OCR with Leptonica shadow flattening & deskew, DocLayout-YOLO ONNX layout
 *   segmentation, and per-table-cell Tesseract recognition — zero Google ML Kit OCR).
 * - [AI]: Hybrid (ML Kit + Tesseract) + compact `<2 GB` on-device LiteRT-LM Vision VLM escalation
 *   on handwritten and heavily degraded crops.
 */
enum class ProcessingEngine( // Define selectable on-device OCR processing modes
    val shortBadge: String,
    val glyph: String,
    val displayLabel: String
) {
    ML_KIT(
        shortBadge = "ML+T",
        glyph = "⚡",
        displayLabel = "Hybrid ML Kit + Tesseract"
    ),
    TESSERACT(
        shortBadge = "TESS",
        glyph = "◈",
        displayLabel = "Tesseract + Leptonica + YOLO"
    ),
    AI(
        shortBadge = "AI",
        glyph = "✦",
        displayLabel = "On-Device AI Hybrid"
    )
} // End ProcessingEngine enum
