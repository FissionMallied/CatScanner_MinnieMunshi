package com.example.scanocr.ai // Declare on-device AI and processing engine package
// Blank comment line
/** // Begin Javadoc comment for ProcessingEngine
 * Processing engine used for OCR text extraction and refinement. // Document engine purpose
 * Note: All document and text translation exclusively uses Google ML Kit; AI is strictly for OCR. // Document strict translation boundary
 * - AI: Google PaliGemma 2 (3B) hardware-accelerated multimodal model for English and Devanagari OCR. // AI engine definition
 * - ML_KIT: Google ML Kit on-device text recognition and neural translation models. // ML Kit engine definition
 */ // End Javadoc comment
enum class ProcessingEngine { // Define enumeration of available OCR engines
    AI, // Hardware-accelerated local Google PaliGemma 2 (3B) model for English and Devanagari OCR
    ML_KIT // Google ML Kit Latin/Devanagari text recognition and neural translation
} // Close ProcessingEngine enum
