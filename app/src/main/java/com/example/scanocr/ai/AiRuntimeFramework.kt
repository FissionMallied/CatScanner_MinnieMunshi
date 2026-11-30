package com.example.scanocr.ai // Declare package for on-device AI runtime frameworks

/**
 * Supported on-device execution frameworks powering ScanOCR models:
 * 1. GOOGLE_LITERT: Google LiteRT-LM (.litertlm) for compact (<2 GB) multimodal Vision-Language Models
 *    (Qwen2-VL 2B, InternVL3.5 2B / 1B, Apple FastVLM 0.5B).
 * 2. ONNX_RUNTIME: Optional Microsoft ONNX Runtime Mobile for local layout analysis models (.onnx).
 */
enum class AiRuntimeFramework( // Define execution runtime classification for local AI models
    val displayName: String, // Human-readable framework name for UI display
    val defaultExtension: String, // Canonical model file extension associated with runtime
    val description: String // Concise description of runtime capabilities and acceleration
) { // Begin AiRuntimeFramework entries
    GOOGLE_LITERT( // Google's official LiteRT-LM mobile neural runtime
        displayName = "Google LiteRT-LM", // Display label shown in model cards and UI status
        defaultExtension = ".litertlm", // File extension for LiteRT-LM binary weight containers
        description = "Google's official on-device multimodal runtime with GPU and XNNPACK CPU acceleration for <2 GB Vision-Language Models." // Runtime details
    ), // End GOOGLE_LITERT entry

    ONNX_RUNTIME( // Optional Microsoft ONNX Runtime Mobile for local layout analysis
        displayName = "ONNX Runtime", // Display label shown in model cards and UI status
        defaultExtension = ".onnx", // File extension for Open Neural Network Exchange graph files
        description = "Microsoft ONNX Runtime Mobile for optional local document layout analysis." // Runtime details
    ); // End ONNX_RUNTIME entry and enum list

    val badgeLabel: String get() = "$displayName ($defaultExtension)" // Composite label for UI chips and cards
} // Close AiRuntimeFramework enum
