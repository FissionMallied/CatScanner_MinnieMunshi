package com.example.scanocr.ai // Declare on-device AI model configuration package
// Blank comment line
/** // Begin Javadoc comment for AiModelType
 * Supported AI Models for on-device document OCR, layout reconstruction, // Describe model capabilities
 * and multi-lingual text extraction across Latin, Devanagari, and Indic scripts. // Detail script support
 * Consolidated strictly to Google PaliGemma 2 (3B). // Emphasize single model consolidation
 */ // End Javadoc comment
enum class AiModelType( // Define enum encapsulating metadata, filenames, and URLs for Google PaliGemma 2 (3B)
    val id: String, // Stable persistence identifier stored in SharedPreferences
    val displayName: String, // Human-readable model title shown in UI badges and dialogs
    val badge: String, // Short capability highlight pill displayed in AI Model Manager
    val parameterCount: String, // Parameter scale label (e.g., "3B VLM")
    val defaultFilename: String, // Canonical local filename used when downloading or importing weights
    val candidateFilenames: List<String>, // Ordered list of recognized filenames scanned across device directories
    val approxSizeMb: Int, // Approximate disk footprint in megabytes for UI storage guidance
    val downloadUrl: String, // Default HTTPS HuggingFace URL for direct on-device weight download
    val promptPrefix: String, // Model-specific instruction prefix token sequence ("ocr\n")
    val description: String, // Concise summary of model strengths, scripts, and hardware profile
    val runtimeFramework: AiRuntimeFramework, // Execution framework (Google LiteRT or ONNX Runtime)
    val primaryFormat: String // File format extension (.onnx, .litertlm, .task)
) { // Open AiModelType enum entries
    PALIGEMMA_2_3B( // Configure Google's premier 3B Vision-Language Model (SigLIP 400M + Gemma 2 2.6B)
        id = "paligemma_2_3b", // Unique persistence ID for Google PaliGemma 2 (3B)
        displayName = "Google PaliGemma 2 (3B)", // Display name shown in UI
        badge = "Google Multimodal VLM", // Capability badge text
        parameterCount = "3B VLM", // Parameter scale summary
        defaultFilename = "paligemma2-3b-pt-224-q4.onnx", // Default target filename on internal storage
        candidateFilenames = listOf( // Accepted local filenames when scanning /sdcard and app storage
            "paligemma2-3b-pt-224-q4.onnx", // Primary INT4 quantized PaliGemma 2 ONNX filename
            "decoder_model_merged_q4.onnx", // Official HuggingFace ONNX export filename
            "paligemma2-3b-pt-224.onnx", // Full-name PaliGemma 2 ONNX alias
            "paligemma2-3b.onnx", // Short PaliGemma 2 ONNX alias
            "paligemma2_3b_pt_224.onnx", // Underscored ONNX alias
            "paligemma2-3b-pt-224.litertlm", // LiteRT-LM binary container alias
            "paligemma2-3b.litertlm", // Short LiteRT-LM container alias
            "paligemma2-3b-pt-224.task", // MediaPipe GenAI task archive alias
            "paligemma2-3b.task", // Short task archive alias
            "paligemma2-3b.bin" // Raw binary weight alias
        ), // End candidateFilenames list for Google PaliGemma 2 (3B)
        approxSizeMb = 1637, // Approximate 1.63 GB INT4 disk footprint
        downloadUrl = "https://huggingface.co/onnx-community/paligemma2-3b-pt-224/resolve/main/onnx/decoder_model_merged_q4.onnx", // Official HTTPS quantized ONNX weight URL
        promptPrefix = "ocr\n", // Canonical task prefix expected by Google PaliGemma 2 for OCR
        description = "Google's premier 3B multimodal vision-language model (SigLIP + Gemma 2). Outstanding accuracy for English and Devanagari (Hindi, Marathi, Sanskrit) OCR with spatial layout preservation.", // Detailed UI description
        runtimeFramework = AiRuntimeFramework.ONNX_RUNTIME, // Runs via ONNX Runtime Mobile or Google LiteRT
        primaryFormat = ".onnx" // Primary ONNX format
    ); // End PALIGEMMA_2_3B entry and enum constants list
// Blank comment line
    val runtimeTag: String get() = "${runtimeFramework.displayName} ($primaryFormat)" // UI badge label combining runtime and file format
// Blank comment line
    companion object { // Define static lookup helpers for AiModelType
        private val byIdMap: Map<String, AiModelType> = entries.associateBy { it.id.lowercase() } // Pre-index enum entries by lowercase ID once for O(1) lookup
// Blank comment line
        fun fromId(id: String?): AiModelType { // Resolve persisted string ID to AiModelType in O(1) time
            if (id.isNullOrBlank()) return PALIGEMMA_2_3B // Default immediately to PALIGEMMA_2_3B when ID is null or empty
            return byIdMap[id.lowercase()] ?: PALIGEMMA_2_3B // Perform O(1) hash lookup with safe fallback to PALIGEMMA_2_3B
        } // Close fromId helper
    } // Close companion object
} // Close AiModelType enum
