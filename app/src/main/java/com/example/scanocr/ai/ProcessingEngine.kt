package com.example.scanocr.ai // Declare package for ScanOCR AI engine definitions

/**
 * ProcessingEngine toggles between fast offline OCR (Google ML Kit Latin & Devanagari with
 * native paragraph/layout preservation) and the full multimodal hybrid pipeline (Google ML Kit
 * + compact <2 GB on-device LiteRT-LM Vision escalation on low-confidence handwritten and
 * degraded document crops).
 */
enum class ProcessingEngine { // Define selectable on-device OCR processing modes
    ML_KIT, // Fast offline Google ML Kit OCR preserving native spatial paragraph layout
    AI // Hybrid pipeline adding <2 GB LiteRT-LM Vision escalation in-place on low-confidence crops
} // End ProcessingEngine enum
