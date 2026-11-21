package com.example.scanocr.ai // Declare package for on-device AI runtime frameworks
// Comment line
/** // Begin Javadoc comment for AiRuntimeFramework
 * Supported on-device execution frameworks powering ScanOCR AI models: // Documentation summary line 1
 * 1. GOOGLE_LITERT: Google's official LiteRT / MediaPipe GenAI mobile runtime (.litertlm / .task). // Documentation description line 2
 * 2. ONNX_RUNTIME: Microsoft ONNX Runtime Mobile for quantized Google PaliGemma 2 (3B) inference (.onnx). // Documentation description line 3
 */ // End Javadoc comment
enum class AiRuntimeFramework( // Define execution runtime classification for local AI models
    val displayName: String, // Human-readable framework name for UI display
    val defaultExtension: String, // Canonical model file extension associated with runtime
    val description: String // Concise description of runtime capabilities and acceleration
) { // Begin AiRuntimeFramework entries
    GOOGLE_LITERT( // Google's official LiteRT / MediaPipe GenAI mobile neural runtime
        displayName = "Google LiteRT", // Display label shown in model cards and UI status
        defaultExtension = ".litertlm", // File extension for LiteRT-LM binary weight containers
        description = "Google's official on-device runtime with OpenCL GPU and XNNPACK CPU acceleration." // Runtime details
    ), // End GOOGLE_LITERT entry
// Blank separator line
    ONNX_RUNTIME( // Microsoft ONNX Runtime Mobile for high-performance neural models
        displayName = "ONNX Runtime", // Display label shown in model cards and UI status
        defaultExtension = ".onnx", // File extension for Open Neural Network Exchange graph files
        description = "Microsoft ONNX Runtime Mobile optimized for Google PaliGemma 2 (3B) quantized execution." // Runtime details
    ); // End ONNX_RUNTIME entry and enum list
// Blank separator line
    val badgeLabel: String get() = "$displayName ($defaultExtension)" // Composite label for UI chips and cards
} // Close AiRuntimeFramework enum
