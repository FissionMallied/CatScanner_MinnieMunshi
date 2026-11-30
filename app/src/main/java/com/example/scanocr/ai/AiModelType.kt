package com.example.scanocr.ai // Declare on-device AI model configuration package

/**
 * Supported compact (<2 GB) on-device multimodal Vision-Language Models for low-confidence
 * Devanagari (Hindi, Marathi, Sanskrit) and English crop escalation (handwriting and severely
 * degraded scans) alongside Google ML Kit.
 *
 * All models are ungated, strictly under 2 GB on disk, and execute 100% on-device via
 * Google LiteRT-LM (`.litertlm`) with zero cloud OCR fallback.
 */
enum class AiModelType( // Define enum encapsulating metadata, hardware contract, filenames, and URLs for <2 GB VLMs
    val id: String, // Stable persistence identifier stored in SharedPreferences
    val displayName: String, // Human-readable model title shown in UI badges and dialogs
    val badge: String, // Short capability highlight pill displayed in AI Model Manager
    val parameterCount: String, // Parameter scale label (e.g., "2B VLM", "1B VLM", "0.5B VLM")
    val defaultFilename: String, // Canonical local filename used when downloading or importing weights
    val candidateFilenames: List<String>, // Ordered list of recognized filenames scanned across device directories
    val approxSizeMb: Int, // Approximate disk footprint in MiB (strictly <2000 MB / <2 GB)
    val downloadUrl: String, // Default HTTPS HuggingFace URL for direct ungated on-device download
    val promptPrefix: String, // Canonical task prompt prefix for multimodal Devanagari & English OCR
    val description: String, // Concise summary of model strengths, scripts, and hardware profile
    val runtimeFramework: AiRuntimeFramework, // Execution framework (Google LiteRT-LM)
    val primaryFormat: String, // File format extension (.litertlm)
    val preferCpuVisionBackend: Boolean = false, // True when vision tower has ops better kept on CPU (e.g., InternViT)
    val recommendedMaxTokens: Int = 1024, // Safe context budget matching exported LiteRT-LM prefill signatures
    val supportsThinkingToggle: Boolean = false // True only for models exposing explicit ThinkingConfig channels
) { // Open AiModelType enum entries
    QWEN2_VL_2B( // Recommended default: sharpest 672x672 ViT + multilingual Qwen2-1.5B decoder under 2 GB
        id = "qwen2_vl_2b",
        displayName = "Qwen2-VL 2B",
        badge = "Recommended • <2 GB",
        parameterCount = "2B VLM",
        defaultFilename = "Qwen2-VL-2B.litertlm",
        candidateFilenames = listOf(
            "Qwen2-VL-2B.litertlm",
            "qwen2-vl-2b.litertlm",
            "Qwen2-VL-2B-Instruct.litertlm"
        ),
        approxSizeMb = 1701, // 1,783,808,000 bytes (1.78 GB decimal / 1.70 GiB)
        downloadUrl = "https://huggingface.co/litert-community/Qwen2-VL-2B/resolve/main/Qwen2-VL-2B.litertlm",
        promptPrefix = "Read all printed and handwritten text in this image verbatim.",
        description = "Apache-2.0 multilingual VLM (672×672 ViT + Qwen2-1.5B int4, 1.78 GB). Best Devanagari (Hindi/Marathi) & English OCR accuracy under 2 GB with full GPU/CPU acceleration.",
        runtimeFramework = AiRuntimeFramework.GOOGLE_LITERT,
        primaryFormat = ".litertlm",
        preferCpuVisionBackend = false,
        recommendedMaxTokens = 2048,
        supportsThinkingToggle = false
    ),

    INTERNVL3_5_2B( // Strong document & multilingual VLM powered by Qwen3-1.7B int4 under 1.6 GB
        id = "internvl3_5_2b",
        displayName = "InternVL3.5 2B",
        badge = "Doc & Qwen3 VLM",
        parameterCount = "2B VLM",
        defaultFilename = "InternVL3_5-2B.litertlm",
        candidateFilenames = listOf(
            "InternVL3_5-2B.litertlm",
            "internvl3_5-2b.litertlm",
            "InternVL3.5-2B.litertlm"
        ),
        approxSizeMb = 1541, // 1,615,527,936 bytes (1.62 GB decimal / 1.54 GiB)
        downloadUrl = "https://huggingface.co/litert-community/InternVL3_5-2B/resolve/main/model.litertlm",
        promptPrefix = "Read all printed and handwritten text in this image verbatim.",
        description = "Apache-2.0 document VLM (448×448 InternViT + Qwen3-1.7B int4, 1.62 GB). Strong multilingual Devanagari vocabulary and OCRBench document reading.",
        runtimeFramework = AiRuntimeFramework.GOOGLE_LITERT,
        primaryFormat = ".litertlm",
        preferCpuVisionBackend = true, // Per litert-community card: InternViT uses BROADCAST_TO/GATHER_ND best run on CPU
        recommendedMaxTokens = 1024,
        supportsThinkingToggle = false
    ),

    FASTVLM_0_5B( // Apple FastVLM-0.5B: ultra-fast FastViTHD vision encoder + Qwen2-0.5B decoder (~1.1 GB)
        id = "fastvlm_0_5b",
        displayName = "Apple FastVLM 0.5B",
        badge = "Fastest Vision",
        parameterCount = "0.5B VLM",
        defaultFilename = "FastVLM-0.5B.litertlm",
        candidateFilenames = listOf(
            "FastVLM-0.5B.litertlm",
            "fastvlm-0.5b.litertlm",
            "FastVLM-0.5B.qualcomm.sm8750.litertlm",
            "FastVLM-0.5B.qualcomm.sm8850.litertlm"
        ),
        approxSizeMb = 1103, // 1,156,342,768 bytes (1.16 GB decimal / 1.10 GiB)
        downloadUrl = "https://huggingface.co/litert-community/FastVLM-0.5B/resolve/main/FastVLM-0.5B.litertlm",
        promptPrefix = "Read all text in this image verbatim.",
        description = "Ultra-low-latency CVPR FastViTHD vision encoder + Qwen2-0.5B multilingual decoder (1.16 GB). Fastest on-device time-to-first-token on mobile CPU and GPU.",
        runtimeFramework = AiRuntimeFramework.GOOGLE_LITERT,
        primaryFormat = ".litertlm",
        preferCpuVisionBackend = false,
        recommendedMaxTokens = 1024,
        supportsThinkingToggle = false
    ),

    INTERNVL3_5_1B( // Sub-800 MB ultra-light Qwen3-0.6B multimodal VLM for 4-6 GB budget Android phones
        id = "internvl3_5_1b",
        displayName = "InternVL3.5 1B",
        badge = "Ultra-Light <800 MB",
        parameterCount = "1B VLM",
        defaultFilename = "InternVL3_5-1B.litertlm",
        candidateFilenames = listOf(
            "InternVL3_5-1B.litertlm",
            "internvl3_5-1b.litertlm",
            "InternVL3.5-1B.litertlm"
        ),
        approxSizeMb = 782, // 819,838,976 bytes (0.82 GB decimal / 782 MiB)
        downloadUrl = "https://huggingface.co/litert-community/InternVL3_5-1B/resolve/main/model.litertlm",
        promptPrefix = "Read all printed and handwritten text in this image verbatim.",
        description = "Ultra-compact Apache-2.0 VLM (448×448 InternViT + Qwen3-0.6B int4, 820 MB). Ideal for 4–6 GB RAM phones with fast on-device multilingual OCR escalation.",
        runtimeFramework = AiRuntimeFramework.GOOGLE_LITERT,
        primaryFormat = ".litertlm",
        preferCpuVisionBackend = true, // Per litert-community card: InternViT runs reliably on CPU while decoder uses GPU/CPU
        recommendedMaxTokens = 1024,
        supportsThinkingToggle = false
    ); // End AiModelType enum entries

    val runtimeTag: String get() = "${runtimeFramework.displayName} ($primaryFormat)" // UI badge label combining runtime and file format

    companion object { // Define static lookup helpers for AiModelType
        private val byIdMap: Map<String, AiModelType> = entries.associateBy { it.id.lowercase() } // Pre-index enum entries by lowercase ID once for O(1) lookup

        fun fromId(id: String?): AiModelType { // Resolve persisted string ID to AiModelType in O(1) time
            if (id.isNullOrBlank()) return QWEN2_VL_2B // Default to recommended <2 GB Qwen2-VL 2B
            return byIdMap[id.lowercase()] ?: QWEN2_VL_2B // Gracefully migrate legacy >2 GB IDs (gemma_4_e2b/e4b, gemma_3n, paligemma) to Qwen2-VL 2B
        } // Close fromId helper
    } // Close companion object
} // Close AiModelType enum
