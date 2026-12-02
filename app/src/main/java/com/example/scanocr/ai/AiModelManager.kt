package com.example.scanocr.ai // Declare on-device AI & DocLayout-YOLO ONNX model lifecycle manager

import android.content.Context // Android Context for SharedPreferences, ContentResolver, and app storage
import android.net.Uri // Uri for importing user-picked local model files via Storage Access Framework
import android.os.Environment // Locate public Downloads and /sdcard model directories
import com.example.scanocr.background.ModelDownloadService // Foreground service for resumable background model downloads
import com.example.scanocr.conversion.IndicDocLayoutEngine // Phase 3 DocLayout-YOLO ONNX layout engine
import kotlinx.coroutines.CoroutineScope // CoroutineScope for asynchronous model downloads and initialization
import kotlinx.coroutines.Dispatchers // Dispatchers.IO for non-blocking disk and network operations
import kotlinx.coroutines.Job // Track and cancel active downloads or superseded initializations
import kotlinx.coroutines.SupervisorJob // Prevent one failed task from cancelling sibling jobs
import kotlinx.coroutines.flow.MutableStateFlow // Reactive UI state updates
import kotlinx.coroutines.flow.StateFlow // Read-only state exposure to Compose UI
import kotlinx.coroutines.flow.asStateFlow // Safe immutable StateFlow wrapping
import kotlinx.coroutines.isActive // Instant cooperative download cancellation
import kotlinx.coroutines.launch // Background coroutine launcher
import kotlinx.coroutines.sync.Mutex // Serialize native LiteRT-LM init/unload so two engines never race on GPU/CPU
import kotlinx.coroutines.sync.withLock // Exception-safe lifecycle serialization
import kotlinx.coroutines.withContext // Enforce IO dispatcher execution
import java.io.BufferedInputStream // Minimize read syscalls during downloads
import java.io.BufferedOutputStream // Batch disk writes in 128 KB chunks
import java.io.File // Local model storage and directory discovery
import java.io.FileOutputStream // Writing downloaded and imported model files
import java.net.HttpURLConnection // HTTPS model weight streaming
import java.net.URL // Parsing and validating HTTPS model endpoints
import java.util.Locale // Deterministic numeric file-size formatting
import java.util.concurrent.ConcurrentHashMap // Lock-free O(1) model validation caching

/**
 * Manages:
 * 1. Compact (<2 GB) on-device **Google LiteRT-LM** Vision-Language Models (`.litertlm`: Qwen2-VL 2B,
 *    InternVL3.5 2B / 1B, Apple FastVLM 0.5B) for AI-mode low-confidence handwriting escalation.
 * 2. **Phase 3 DocLayout-YOLO ONNX** (`doclayout_yolo_docstructbench_imgsz1024.onnx`, ~77 MB) on
 *    Microsoft ONNX Runtime Mobile for neural document layout segmentation (titles, tables, labeled
 *    site maps, diagrams, captions, footnotes) active across BOTH ML Kit Mode and AI Mode.
 */
/**
 * Selectable on-device ONNX neural layout engines active across ALL 3 OCR modes
 * (`⚡ ML+T`, `◈ TESS`, and `✦ AI`):
 * - [DOCLAYOUT_YOLO]: DocLayout-YOLO DocStructBench (`1024x1024`, ~77 MB, 10 classes).
 * - [BODHAN_INDIC_OCR]: IITM Bodhan AI / AI4Bharat `IndicDocLayout` (`PPDocLayoutV3` RT-DETR INT8,
 *   ~107 MB, 37 Indian-document classes + learned pairwise reading order).
 */
enum class LayoutModelType(
    val id: String,
    val displayName: String,
    val defaultFilename: String,
    val downloadUrl: String,
    val approxSizeMb: Int,
    val description: String,
    val candidateFilenames: List<String>
) {
    DOCLAYOUT_YOLO(
        id = "doclayout_yolo",
        displayName = "DocLayout-YOLO ONNX",
        defaultFilename = "doclayout_yolo_docstructbench_imgsz1024.onnx",
        downloadUrl = "https://huggingface.co/wybxc/DocLayout-YOLO-DocStructBench-onnx/resolve/main/doclayout_yolo_docstructbench_imgsz1024.onnx",
        approxSizeMb = 72,
        description = "10-class DocStructBench layout model (~72 MB). Strong on maps, figures, formulas & invoices.",
        candidateFilenames = listOf(
            "doclayout_yolo_docstructbench_imgsz1024.onnx",
            "doclayout_yolo_docstructbench.onnx",
            "doclayout_yolo.onnx",
            "doclayout-yolo.onnx"
        )
    ),
    BODHAN_INDIC_OCR(
        id = "bodhan_indic_ocr",
        displayName = "Bodhan AI IndicOCR Layout",
        defaultFilename = "indic_doclayout_int8.onnx",
        downloadUrl = "https://huggingface.co/adidsh/indic-ocr-int8-onnx/resolve/main/onnx/indic_doclayout_int8.onnx",
        approxSizeMb = 107,
        description = "IITM Bodhan AI / AI4Bharat 37-class Indian-document RT-DETR INT8 (~107 MB) with learned reading order.",
        candidateFilenames = listOf(
            "indic_doclayout_int8.onnx",
            "indic_doclayout.onnx",
            "bodhan_indic_doclayout.onnx"
        )
    );

    companion object {
        fun fromId(id: String?): LayoutModelType = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DOCLAYOUT_YOLO
    }
}

/**
 * Explicit lifecycle state of the currently selected AI Vision or Neural Layout model,
 * powering unmistakable visual status badges (`Loading`, `Loaded`, `Active`, `Not Loaded`, etc.).
 */
enum class AiModelRuntimeState(val badgeLabel: String) {
    NOT_INSTALLED("Not Installed"),
    PAUSED_RESUMABLE("Paused • Resumable"),
    DOWNLOADING("Downloading"),
    INSTALLED_NOT_LOADED("Installed • Not Loaded"),
    LOADING("Loading Model..."),
    LOADED_STANDBY("Loaded • Standby"),
    ACTIVE("Active"),
    ERROR("Load Error")
}

/**
 * Live reactive snapshot for any active or recently paused/failed background model download,
 * rendered both in the AI Hub and in the global in-app notification bar.
 */
data class ModelDownloadSnapshot(
    val modelId: String,
    val displayName: String,
    val isLayoutModel: Boolean,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val progress: Float,
    val speedBytesPerSec: Long = 0L,
    val statusText: String,
    val isDownloading: Boolean = false,
    val isPausedResumable: Boolean = false,
    val isError: Boolean = false,
    val isCompleted: Boolean = false
)

class AiModelManager private constructor(private val context: Context) { // Thread-safe singleton model manager

    private data class ValidationCacheEntry(
        val length: Long,
        val lastModified: Long,
        val isValid: Boolean
    )

    companion object {
        const val PREF_NAME = "ai_model_prefs"
        const val KEY_ENGINE_MODE = "pref_engine_mode"
        const val KEY_CUSTOM_PATH = "pref_custom_model_path"
        const val KEY_SELECTED_AI_MODEL = "pref_selected_ai_model"
        const val KEY_GPU_EXECUTION_MODE = "pref_gpu_execution_mode"
        const val KEY_CUSTOM_LAYOUT_ONNX_PATH = "pref_custom_layout_onnx_path"
        const val KEY_SELECTED_LAYOUT_MODEL = "pref_selected_layout_model"
        private const val IO_BUFFER_BYTES = 131_072 // 128 KB streaming buffer

        // Phase 3 DocLayout-YOLO-DocStructBench ONNX (~72 MB, ungated, stride-32 1024x1024)
        const val DOCLAYOUT_YOLO_DISPLAY_NAME = "DocLayout-YOLO ONNX"
        const val DOCLAYOUT_YOLO_DEFAULT_FILENAME = "doclayout_yolo_docstructbench_imgsz1024.onnx"
        const val DOCLAYOUT_YOLO_DOWNLOAD_URL =
            "https://huggingface.co/wybxc/DocLayout-YOLO-DocStructBench-onnx/resolve/main/doclayout_yolo_docstructbench_imgsz1024.onnx"
        const val DOCLAYOUT_YOLO_APPROX_SIZE_MB = 72
        val DOCLAYOUT_YOLO_CANDIDATE_FILENAMES = LayoutModelType.DOCLAYOUT_YOLO.candidateFilenames

        // Bodhan AI / AI4Bharat IndicOCR Stage 1 Layout INT8 ONNX (~107 MB, 37 Indian-doc classes)
        const val BODHAN_INDIC_LAYOUT_DEFAULT_FILENAME = "indic_doclayout_int8.onnx"
        const val BODHAN_INDIC_LAYOUT_DOWNLOAD_URL =
            "https://huggingface.co/adidsh/indic-ocr-int8-onnx/resolve/main/onnx/indic_doclayout_int8.onnx"

        @Volatile
        private var instance: AiModelManager? = null

        fun getInstance(context: Context): AiModelManager {
            return instance ?: synchronized(this) {
                instance ?: AiModelManager(context.applicationContext).also { instance = it }
            }
        }
    } // Close companion object

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val validationCache = ConcurrentHashMap<String, ValidationCacheEntry>()

    private val modelSearchDirectories: List<File> by lazy {
        val dirs = ArrayList<File>(8)
        dirs.add(File(context.filesDir, "models"))
        context.getExternalFilesDir(null)?.let { dirs.add(File(it, "models")) }
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (downloadsDir != null) {
            dirs.add(File(downloadsDir, "ScanOCR_Models"))
            dirs.add(downloadsDir)
        }
        val sdcard = Environment.getExternalStorageDirectory()
        if (sdcard != null) {
            dirs.add(File(sdcard, "models"))
            dirs.add(sdcard)
        }
        dirs.add(File("/sdcard/Download"))
        dirs.add(File("/sdcard/models"))
        dirs.add(File("/sdcard"))
        dirs.distinctBy { it.absolutePath }
    }

    // ---- Vision VLM (<2 GB LiteRT-LM) State ----
    private val _engineMode = MutableStateFlow(
        try {
            ProcessingEngine.valueOf(prefs.getString(KEY_ENGINE_MODE, ProcessingEngine.AI.name) ?: ProcessingEngine.AI.name)
        } catch (_: Exception) {
            ProcessingEngine.AI
        }
    )
    val engineMode: StateFlow<ProcessingEngine> = _engineMode.asStateFlow()

    private val _selectedModelType = MutableStateFlow(
        AiModelType.fromId(prefs.getString(KEY_SELECTED_AI_MODEL, AiModelType.QWEN2_VL_2B.id))
    )
    val selectedModelType: StateFlow<AiModelType> = _selectedModelType.asStateFlow()

    private val _gpuExecutionMode = MutableStateFlow(
        AiGpuExecutionMode.fromId(prefs.getString(KEY_GPU_EXECUTION_MODE, AiGpuExecutionMode.AUTO_SAFE.id))
    )
    val gpuExecutionMode: StateFlow<AiGpuExecutionMode> = _gpuExecutionMode.asStateFlow()

    private val _lastGpuProbeRecord = MutableStateFlow<AiGpuProbeRecord?>(null)
    val lastGpuProbeRecord: StateFlow<AiGpuProbeRecord?> = _lastGpuProbeRecord.asStateFlow()

    private val _modelFileState = MutableStateFlow<File?>(null)
    val modelFileState: StateFlow<File?> = _modelFileState.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _statusMessage = MutableStateFlow("Google ML Kit Ready • Checking <2 GB Vision Model...")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _runtimeState = MutableStateFlow(AiModelRuntimeState.NOT_INSTALLED)
    val runtimeState: StateFlow<AiModelRuntimeState> = _runtimeState.asStateFlow()

    private val _loadedModelType = MutableStateFlow<AiModelType?>(null)
    val loadedModelType: StateFlow<AiModelType?> = _loadedModelType.asStateFlow()

    private val _activeBackendState = MutableStateFlow("")
    val activeBackendState: StateFlow<String> = _activeBackendState.asStateFlow()

    private val _aiDownloadSnapshot = MutableStateFlow<ModelDownloadSnapshot?>(null)
    val aiDownloadSnapshot: StateFlow<ModelDownloadSnapshot?> = _aiDownloadSnapshot.asStateFlow()

    private val modelLifecycleMutex = Mutex()
    private var initJob: Job? = null
    @Volatile
    var inferenceService: AiInferenceService? = null
        private set

    // ---- Phase 3 Neural Layout Engine State (DocLayout-YOLO ONNX / Bodhan AI IndicOCR Layout) ----
    private val _selectedLayoutModelType = MutableStateFlow(
        LayoutModelType.fromId(prefs.getString(KEY_SELECTED_LAYOUT_MODEL, LayoutModelType.DOCLAYOUT_YOLO.id))
    )
    val selectedLayoutModelType: StateFlow<LayoutModelType> = _selectedLayoutModelType.asStateFlow()

    private val _layoutModelFileState = MutableStateFlow<File?>(null)
    val layoutModelFileState: StateFlow<File?> = _layoutModelFileState.asStateFlow()

    private val _isDownloadingLayoutModel = MutableStateFlow(false)
    val isDownloadingLayoutModel: StateFlow<Boolean> = _isDownloadingLayoutModel.asStateFlow()

    private val _layoutDownloadProgress = MutableStateFlow(0f)
    val layoutDownloadProgress: StateFlow<Float> = _layoutDownloadProgress.asStateFlow()

    private val _layoutStatusMessage = MutableStateFlow("OpenCV 4-Signal Layout Active • Neural Layout ONNX optional")
    val layoutStatusMessage: StateFlow<String> = _layoutStatusMessage.asStateFlow()

    private val _layoutRuntimeState = MutableStateFlow(AiModelRuntimeState.NOT_INSTALLED)
    val layoutRuntimeState: StateFlow<AiModelRuntimeState> = _layoutRuntimeState.asStateFlow()

    private val _layoutDownloadSnapshot = MutableStateFlow<ModelDownloadSnapshot?>(null)
    val layoutDownloadSnapshot: StateFlow<ModelDownloadSnapshot?> = _layoutDownloadSnapshot.asStateFlow()

    private val layoutEngineLock = Any()
    @Volatile
    private var cachedLayoutEngine: IndicDocLayoutEngine? = null
    @Volatile
    private var cachedLayoutModelPath: String? = null

    private val modelsDir: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    init {
        scope.launch {
            checkAndLoadLayoutModel()
            if (!Option1GpuBenchmarkRunner.isBenchmarkActive) {
                checkAndLoadModel(allowAutoFallback = true)
            }
        }
    }

    fun selectModelType(type: AiModelType) {
        _selectedModelType.value = type
        prefs.edit().putString(KEY_SELECTED_AI_MODEL, type.id).apply()
        scope.launch { checkAndLoadModel(allowAutoFallback = false) }
    }

    fun setGpuExecutionMode(mode: AiGpuExecutionMode) {
        if (_gpuExecutionMode.value == mode) return
        _gpuExecutionMode.value = mode
        prefs.edit().putString(KEY_GPU_EXECUTION_MODE, mode.id).apply()
        val loadedFile = _modelFileState.value
        val type = _selectedModelType.value
        if (loadedFile != null && (_engineMode.value == ProcessingEngine.AI || inferenceService != null)) {
            initInference(loadedFile, type, forceReload = true)
        }
    }

    fun resetMaliGpuProbeAndReload() {
        AiGpuProbeStore(context).clearAll()
        _lastGpuProbeRecord.value = null
        val loadedFile = _modelFileState.value
        val type = _selectedModelType.value
        if (_gpuExecutionMode.value != AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED) {
            _gpuExecutionMode.value = AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED
            prefs.edit().putString(KEY_GPU_EXECUTION_MODE, AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED.id).apply()
        }
        if (loadedFile != null) {
            initInference(loadedFile, type, forceReload = true, bypassProbeCache = true)
        }
    }

    fun toggleEngineMode(): ProcessingEngine {
        val newMode = when (_engineMode.value) {
            ProcessingEngine.ML_KIT -> ProcessingEngine.TESSERACT
            ProcessingEngine.TESSERACT -> ProcessingEngine.AI
            ProcessingEngine.AI -> ProcessingEngine.ML_KIT
        }
        setEngineMode(newMode)
        return newMode
    }

    fun setEngineMode(mode: ProcessingEngine) {
        val previous = _engineMode.value
        _engineMode.value = mode
        prefs.edit().putString(KEY_ENGINE_MODE, mode.name).apply()
        if (mode != ProcessingEngine.AI) {
            unloadInference()
        } else if (previous != ProcessingEngine.AI || !isModelReady) {
            scope.launch { checkAndLoadModel(allowAutoFallback = false) }
        } else {
            refreshRuntimeStateForSelected()
        }
    }

    /**
     * Explicitly loads the currently selected installed AI model into LiteRT-LM memory so the user
     * can trigger model loading directly from the AI Hub dropdown and observe `Loading` -> `Active`.
     */
    fun loadSelectedModel(activateAiMode: Boolean = true) {
        if (activateAiMode && _engineMode.value != ProcessingEngine.AI) {
            _engineMode.value = ProcessingEngine.AI
            prefs.edit().putString(KEY_ENGINE_MODE, ProcessingEngine.AI.name).apply()
        }
        scope.launch {
            val type = _selectedModelType.value
            val file = findValidModelFileForType(type)
            if (file != null) {
                _modelFileState.value = file
                initInference(file, type)
            } else {
                refreshRuntimeStateForSelected()
            }
        }
    }

    /**
     * Releases any loaded LiteRT-LM Vision native runtime so non-AI modes (Hybrid ML Kit + Tesseract
     * or Pure Tesseract + Leptonica + DocLayout-YOLO) run with zero idle VLM RAM overhead.
     */
    fun unloadInference() {
        initJob?.cancel()
        initJob = null
        val old = inferenceService
        inferenceService = null
        _loadedModelType.value = null
        _activeBackendState.value = ""
        if (old != null) {
            scope.launch {
                modelLifecycleMutex.withLock {
                    try { old.close() } catch (_: Throwable) {}
                }
            }
        }
        refreshRuntimeStateForSelected()
    }

    fun getPartialDownloadInfo(type: AiModelType): ResumableModelDownloader.PartialDownloadInfo? =
        ResumableModelDownloader.getPartialInfo(modelsDir, type.id)

    fun getPartialLayoutDownloadInfo(type: LayoutModelType): ResumableModelDownloader.PartialDownloadInfo? =
        ResumableModelDownloader.getPartialInfo(modelsDir, type.id)

    fun getAllPartialAiDownloads(): Map<AiModelType, ResumableModelDownloader.PartialDownloadInfo?> =
        AiModelType.entries.associateWith { getPartialDownloadInfo(it) }

    fun getAllPartialLayoutDownloads(): Map<LayoutModelType, ResumableModelDownloader.PartialDownloadInfo?> =
        LayoutModelType.entries.associateWith { getPartialLayoutDownloadInfo(it) }

    fun dismissAiDownloadBanner() {
        val snap = _aiDownloadSnapshot.value
        if (snap != null && !snap.isDownloading) _aiDownloadSnapshot.value = null
    }

    fun dismissLayoutDownloadBanner() {
        val snap = _layoutDownloadSnapshot.value
        if (snap != null && !snap.isDownloading) _layoutDownloadSnapshot.value = null
    }

    private fun refreshRuntimeStateForSelected() {
        val type = _selectedModelType.value
        val activeDl = _aiDownloadSnapshot.value
        if (_isDownloading.value && activeDl?.modelId == type.id) {
            _runtimeState.value = AiModelRuntimeState.DOWNLOADING
            return
        }
        if (initJob?.isActive == true && _loadedModelType.value == null) {
            _runtimeState.value = AiModelRuntimeState.LOADING
            return
        }
        val svc = inferenceService
        if (svc != null && svc.isReady && svc.modelType == type) {
            _loadedModelType.value = type
            _activeBackendState.value = svc.activeBackend
            _runtimeState.value = if (_engineMode.value == ProcessingEngine.AI) {
                AiModelRuntimeState.ACTIVE
            } else {
                AiModelRuntimeState.LOADED_STANDBY
            }
            _statusMessage.value = if (_engineMode.value == ProcessingEngine.AI) {
                "${type.displayName} Active • ${svc.activeBackend}"
            } else {
                "${type.displayName} Loaded (Standby) • Switch to ✦ AI mode to activate"
            }
            return
        }
        val installed = _modelFileState.value?.takeIf {
            isValidModelBundle(it) && type.candidateFilenames.any { n -> n.equals(it.name, ignoreCase = true) }
        } ?: findValidModelFileForType(type)

        if (installed != null) {
            _modelFileState.value = installed
            _runtimeState.value = AiModelRuntimeState.INSTALLED_NOT_LOADED
            _statusMessage.value = "${type.displayName} installed (${formatFileSize(installed.length())}) • Not loaded in memory"
            return
        }
        _modelFileState.value = null
        val partial = getPartialDownloadInfo(type)
        if (partial != null && partial.bytesDownloaded > 0L) {
            _runtimeState.value = AiModelRuntimeState.PAUSED_RESUMABLE
            val totalStr = if (partial.expectedTotalBytes > 0L) {
                " / ${ResumableModelDownloader.formatBytes(partial.expectedTotalBytes)}"
            } else {
                " / ~${type.approxSizeMb} MB"
            }
            _statusMessage.value = "${type.displayName} download paused at ${ResumableModelDownloader.formatBytes(partial.bytesDownloaded)}$totalStr • Tap Resume to continue"
        } else {
            _runtimeState.value = AiModelRuntimeState.NOT_INSTALLED
            _statusMessage.value = "${type.displayName} not downloaded • Download in background (~${type.approxSizeMb} MB) or import .litertlm"
        }
    }

    val isModelReady: Boolean
        get() = inferenceService?.isReady == true

    val isVisionModelReady: Boolean
        get() = inferenceService?.isVisionReady == true

    val isLayoutModelReady: Boolean
        get() = cachedLayoutEngine?.isModelReady == true

    fun getModelFile(): File? = _modelFileState.value

    fun selectLayoutModelType(type: LayoutModelType) {
        _selectedLayoutModelType.value = type
        _layoutModelFileState.value = null // Clear stale file reference immediately so next call loads the newly selected model
        prefs.edit().putString(KEY_SELECTED_LAYOUT_MODEL, type.id).apply()
        scope.launch { checkAndLoadLayoutModel() }
    }

    fun getAvailableLayoutModels(): Map<LayoutModelType, File?> {
        val searchDirs = modelSearchDirectories
        return LayoutModelType.entries.associateWith { type ->
            findValidLayoutOnnxFileForType(type, searchDirs)
        }
    }

    private fun findValidLayoutOnnxFileForType(type: LayoutModelType, searchDirs: List<File> = modelSearchDirectories): File? {
        for (filename in type.candidateFilenames) {
            for (dir in searchDirs) {
                val cand = File(dir, filename)
                if (isValidOnnxLayoutModel(cand)) return cand
            }
        }
        return null
    }

    /**
     * Returns the shared cached **Phase 3 `IndicDocLayoutEngine`** backed by the selected neural
     * ONNX layout model (`DocLayout-YOLO` or `Bodhan AI IndicOCR Layout`) when installed, or clean
     * OpenCV + ML Kit heuristic fallback otherwise.
     * Note: Callers should NOT close the returned shared engine!
     */
    fun getIndicDocLayoutEngine(): IndicDocLayoutEngine {
        val selectedType = _selectedLayoutModelType.value
        val modelFile = _layoutModelFileState.value?.takeIf { isValidOnnxLayoutModel(it) } ?: findValidLayoutOnnxFile()
        val path = modelFile?.absolutePath
        synchronized(layoutEngineLock) {
            val existing = cachedLayoutEngine
            if (existing != null && cachedLayoutModelPath == path) {
                return existing
            }
            try { existing?.close() } catch (_: Exception) {}
            val created = IndicDocLayoutEngine(modelFile)
            cachedLayoutEngine = created
            cachedLayoutModelPath = path
            if (modelFile != null) {
                _layoutModelFileState.value = modelFile
                _layoutStatusMessage.value = if (created.isModelReady) {
                    "${created.activeModelKind} Active (${formatFileSize(modelFile.length())}) • All 3 OCR Modes"
                } else {
                    "${selectedType.displayName} failed to load • Using OpenCV 4-Signal Layout"
                }
            }
            return created
        }
    } // Close getIndicDocLayoutEngine

    fun checkAndLoadLayoutModel(): File? {
        val selectedType = _selectedLayoutModelType.value
        val found = findValidLayoutOnnxFileForType(selectedType)
        _layoutModelFileState.value = found
        if (found != null) {
            _layoutRuntimeState.value = AiModelRuntimeState.LOADING
            _layoutStatusMessage.value = "Loading ${selectedType.displayName} (${formatFileSize(found.length())})..."
            val engine = getIndicDocLayoutEngine()
            if (engine.isModelReady) {
                _layoutRuntimeState.value = AiModelRuntimeState.ACTIVE
                _layoutStatusMessage.value = "${engine.activeModelKind} Active (${formatFileSize(found.length())}) • Neural Tables, Maps & Figures"
            } else {
                _layoutRuntimeState.value = AiModelRuntimeState.ERROR
                _layoutStatusMessage.value = "OpenCV 4-Signal Layout Active • Could not initialize ${found.name}"
            }
        } else {
            val partial = getPartialLayoutDownloadInfo(selectedType)
            if (_isDownloadingLayoutModel.value && _layoutDownloadSnapshot.value?.modelId == selectedType.id) {
                _layoutRuntimeState.value = AiModelRuntimeState.DOWNLOADING
            } else if (partial != null && partial.bytesDownloaded > 0L) {
                _layoutRuntimeState.value = AiModelRuntimeState.PAUSED_RESUMABLE
                _layoutStatusMessage.value = "${selectedType.displayName} download paused at ${ResumableModelDownloader.formatBytes(partial.bytesDownloaded)} • Tap Resume"
            } else {
                _layoutRuntimeState.value = AiModelRuntimeState.NOT_INSTALLED
                _layoutStatusMessage.value = "OpenCV 4-Signal Layout Active • Download ${selectedType.displayName} (~${selectedType.approxSizeMb} MB)"
            }
        }
        return found
    } // Close checkAndLoadLayoutModel

    private fun findValidLayoutOnnxFile(): File? {
        val selectedType = _selectedLayoutModelType.value
        findValidLayoutOnnxFileForType(selectedType)?.let { return it }
        val customPath = prefs.getString(KEY_CUSTOM_LAYOUT_ONNX_PATH, null)
        if (!customPath.isNullOrBlank()) {
            val f = File(customPath)
            if (isValidOnnxLayoutModel(f) && selectedType.candidateFilenames.any { it.equals(f.name, ignoreCase = true) }) {
                return f
            }
        }
        // Fallback: if selected layout model isn't installed yet, check the other neural layout engine
        for (other in LayoutModelType.entries) {
            if (other == selectedType) continue
            findValidLayoutOnnxFileForType(other)?.let { return it }
        }
        if (!customPath.isNullOrBlank()) {
            val f = File(customPath)
            if (isValidOnnxLayoutModel(f)) return f
            prefs.edit().remove(KEY_CUSTOM_LAYOUT_ONNX_PATH).apply()
        }
        return null
    } // Close findValidLayoutOnnxFile

    /**
     * Validates a downloaded/imported `.onnx` layout model file (size >= 2 MB, `.onnx` protobuf
     * binary header — rejecting truncated HTML error pages, ZIP archives, or `.litertlm` files).
     */
    fun isValidOnnxLayoutModel(file: File?): Boolean {
        if (file == null || !file.exists()) return false
        val length = file.length()
        if (length < 2_000_000L) return false
        return try {
            val header = ByteArray(16)
            val read = file.inputStream().use { it.read(header) }
            if (read < 8) return false
            // Reject HTML pages ("<!DOC", "<html"), PKZIP ("PK.."), or LITERTLM containers
            val prefixAscii = String(header, 0, minOf(read, 8), Charsets.US_ASCII)
            if (prefixAscii.startsWith("<") || prefixAscii.startsWith("PK") || prefixAscii.startsWith("LITERTLM")) {
                return false
            }
            // ONNX ModelProto begins with field 1 varint (ir_version -> tag 0x08) or protobuf length-delimited field
            val b0 = header[0].toInt() and 0xFF
            b0 == 0x08 || b0 == 0x12 || b0 == 0x1A || b0 == 0x3A
        } catch (_: Exception) {
            false
        }
    } // Close isValidOnnxLayoutModel

    /**
     * Launches a resumable background download of the selected neural layout ONNX model
     * (`DocLayout-YOLO` ~72 MB or `Bodhan AI IndicOCR Layout` ~107 MB) via [ModelDownloadService]
     * with live Android notification progress and HTTP Range resume.
     */
    fun startLayoutModelDownload(customUrl: String? = null, forceRestart: Boolean = false) {
        if (_isDownloadingLayoutModel.value) return
        val selectedType = _selectedLayoutModelType.value
        val existingBytes = if (forceRestart) 0L else (getPartialLayoutDownloadInfo(selectedType)?.bytesDownloaded ?: 0L)
        val totalApprox = selectedType.approxSizeMb.toLong() * 1024L * 1024L
        _isDownloadingLayoutModel.value = true
        _layoutRuntimeState.value = AiModelRuntimeState.DOWNLOADING
        _layoutDownloadProgress.value = if (totalApprox > 0L) (existingBytes.toFloat() / totalApprox.toFloat()).coerceIn(0f, 0.99f) else 0f
        _layoutStatusMessage.value = if (existingBytes > 0L) {
            "Resuming ${selectedType.displayName} from ${ResumableModelDownloader.formatBytes(existingBytes)}..."
        } else {
            "Starting background download for ${selectedType.displayName}..."
        }
        _layoutDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = selectedType.id,
            displayName = selectedType.displayName,
            isLayoutModel = true,
            bytesDownloaded = existingBytes,
            totalBytes = totalApprox,
            progress = _layoutDownloadProgress.value,
            statusText = _layoutStatusMessage.value,
            isDownloading = true
        )
        ModelDownloadService.startLayoutDownload(context, selectedType, customUrl, forceRestart)
    } // Close startLayoutModelDownload

    fun cancelLayoutModelDownload() {
        ModelDownloadService.pauseLayoutDownload(context)
    } // Close cancelLayoutModelDownload

    fun discardPartialLayoutDownload(type: LayoutModelType = _selectedLayoutModelType.value) {
        ResumableModelDownloader.clearPartialFiles(modelsDir, type.id)
        if (_layoutDownloadSnapshot.value?.modelId == type.id && !_isDownloadingLayoutModel.value) {
            _layoutDownloadSnapshot.value = null
        }
        scope.launch { checkAndLoadLayoutModel() }
    }

    internal fun onLayoutDownloadProgress(layoutType: LayoutModelType, event: ResumableModelDownloader.ProgressEvent) {
        _isDownloadingLayoutModel.value = true
        _layoutDownloadProgress.value = event.progressFraction
        if (_selectedLayoutModelType.value == layoutType) {
            _layoutRuntimeState.value = AiModelRuntimeState.DOWNLOADING
            _layoutStatusMessage.value = event.statusText
        }
        _layoutDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = layoutType.id,
            displayName = layoutType.displayName,
            isLayoutModel = true,
            bytesDownloaded = event.bytesDownloaded,
            totalBytes = event.totalBytes,
            progress = event.progressFraction,
            speedBytesPerSec = event.speedBytesPerSec,
            statusText = event.statusText,
            isDownloading = true
        )
    }

    internal fun onLayoutDownloadCompleted(layoutType: LayoutModelType, finalFile: File) {
        _isDownloadingLayoutModel.value = false
        _layoutDownloadProgress.value = 1f
        prefs.edit().putString(KEY_CUSTOM_LAYOUT_ONNX_PATH, finalFile.absolutePath).apply()
        _layoutDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = layoutType.id,
            displayName = layoutType.displayName,
            isLayoutModel = true,
            bytesDownloaded = finalFile.length(),
            totalBytes = finalFile.length(),
            progress = 1f,
            statusText = "${layoutType.displayName} downloaded (${formatFileSize(finalFile.length())}) • Ready",
            isCompleted = true
        )
        if (_selectedLayoutModelType.value == layoutType) {
            _layoutModelFileState.value = finalFile
            scope.launch { checkAndLoadLayoutModel() }
        }
    }

    internal fun onLayoutDownloadPausedOrFailed(
        layoutType: LayoutModelType,
        message: String,
        isError: Boolean,
        bytesSaved: Long,
        totalBytes: Long
    ) {
        _isDownloadingLayoutModel.value = false
        val prog = if (totalBytes > 0L) (bytesSaved.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f) else 0f
        _layoutDownloadProgress.value = prog
        _layoutDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = layoutType.id,
            displayName = layoutType.displayName,
            isLayoutModel = true,
            bytesDownloaded = bytesSaved,
            totalBytes = totalBytes,
            progress = prog,
            statusText = message,
            isDownloading = false,
            isPausedResumable = bytesSaved > 0L,
            isError = isError
        )
        if (_selectedLayoutModelType.value == layoutType) {
            _layoutStatusMessage.value = message
            _layoutRuntimeState.value = when {
                bytesSaved > 0L -> AiModelRuntimeState.PAUSED_RESUMABLE
                isError -> AiModelRuntimeState.ERROR
                else -> AiModelRuntimeState.NOT_INSTALLED
            }
        }
    }

    suspend fun importLocalLayoutModelFile(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val selectedType = _selectedLayoutModelType.value
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val targetFile = File(modelsDir, selectedType.defaultFilename)
        val tempFile = File(modelsDir, "import_temp_layout.onnx")
        try {
            _layoutStatusMessage.value = "Importing local ${selectedType.displayName} (.onnx)..."
            val copied = context.contentResolver.openInputStream(uri)?.use { rawIn ->
                BufferedInputStream(rawIn, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile), IO_BUFFER_BYTES).use { output ->
                        input.copyTo(output, bufferSize = IO_BUFFER_BYTES)
                        output.flush()
                        true
                    }
                }
            } ?: false
            if (!copied || !isValidOnnxLayoutModel(tempFile)) {
                if (tempFile.exists()) tempFile.delete()
                _layoutStatusMessage.value = "Selected file is not a valid DocLayout-YOLO .onnx model."
                return@withContext false
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            _layoutModelFileState.value = targetFile
            prefs.edit().putString(KEY_CUSTOM_LAYOUT_ONNX_PATH, targetFile.absolutePath).apply()
            _layoutRuntimeState.value = AiModelRuntimeState.LOADING
            val engine = getIndicDocLayoutEngine()
            _layoutRuntimeState.value = if (engine.isModelReady) AiModelRuntimeState.ACTIVE else AiModelRuntimeState.ERROR
            engine.isModelReady
        } catch (e: Exception) {
            if (tempFile.exists()) tempFile.delete()
            _layoutStatusMessage.value = "Failed to import ONNX layout model: ${e.localizedMessage}"
            false
        }
    } // Close importLocalLayoutModelFile

    fun getAvailableModels(): Map<AiModelType, File?> {
        val searchDirs = modelSearchDirectories
        return AiModelType.entries.associateWith { type ->
            findFirstValidCandidate(type, searchDirs)
        }
    }

    private fun findFirstValidCandidate(type: AiModelType, searchDirs: List<File>): File? {
        for (filename in type.candidateFilenames) {
            for (dir in searchDirs) {
                val candidate = File(dir, filename)
                if (isValidModelBundle(candidate)) return candidate
            }
        }
        return null
    }

    /**
     * Verifies whether [file] is a genuine Google LiteRT-LM (`.litertlm`, `'LITERTLM'` magic header)
     * multimodal vision bundle. Memoized in-memory for `< 0.05 ms` repeat lookups.
     */
    fun isValidModelBundle(file: File?): Boolean {
        if (file == null || !file.exists()) return false
        val length = file.length()
        if (length < 1_000_000L) return false
        val lastMod = file.lastModified()
        val absPath = file.absolutePath

        val cached = validationCache[absPath]
        if (cached != null && cached.length == length && cached.lastModified == lastMod) {
            return cached.isValid
        }

        val valid = try {
            val header = ByteArray(8)
            val read = file.inputStream().use { stream -> stream.read(header) }
            read >= 8 &&
                header[0] == 'L'.code.toByte() && header[1] == 'I'.code.toByte() &&
                header[2] == 'T'.code.toByte() && header[3] == 'E'.code.toByte() &&
                header[4] == 'R'.code.toByte() && header[5] == 'T'.code.toByte() &&
                header[6] == 'L'.code.toByte() && header[7] == 'M'.code.toByte()
        } catch (_: Exception) {
            false
        }

        validationCache[absPath] = ValidationCacheEntry(length, lastMod, valid)
        return valid
    } // Close isValidModelBundle

    private fun findValidModelFileForType(type: AiModelType, searchDirs: List<File> = modelSearchDirectories): File? {
        val customPathStr = prefs.getString(KEY_CUSTOM_PATH, null)
        val validCustomFile = customPathStr?.let { path ->
            val f = File(path)
            if (isValidModelBundle(f)) f else {
                prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                null
            }
        }
        return validCustomFile?.takeIf {
            type.candidateFilenames.any { name -> name.equals(it.name, ignoreCase = true) }
        } ?: findFirstValidCandidate(type, searchDirs)
    }

    fun checkAndLoadModel(allowAutoFallback: Boolean = false): File? {
        var currentType = _selectedModelType.value
        val searchDirs = modelSearchDirectories

        var foundSelected = findValidModelFileForType(currentType, searchDirs)

        if (foundSelected == null && allowAutoFallback) {
            for (altType in AiModelType.entries) {
                if (altType == currentType) continue
                val altFile = findFirstValidCandidate(altType, searchDirs)
                if (altFile != null) {
                    currentType = altType
                    foundSelected = altFile
                    _selectedModelType.value = altType
                    prefs.edit().putString(KEY_SELECTED_AI_MODEL, altType.id).apply()
                    break
                }
            }
        }

        if (foundSelected != null) {
            val alreadyLoaded = _modelFileState.value?.absolutePath == foundSelected.absolutePath &&
                inferenceService?.modelType == currentType && isModelReady
            _modelFileState.value = foundSelected
            if (_engineMode.value != ProcessingEngine.AI) {
                if (inferenceService != null && inferenceService?.modelType != currentType) {
                    unloadInference()
                } else {
                    refreshRuntimeStateForSelected()
                }
            } else if (!alreadyLoaded) {
                _runtimeState.value = AiModelRuntimeState.LOADING
                _statusMessage.value = "${currentType.displayName} Found (${formatFileSize(foundSelected.length())}) • Loading..."
                initInference(foundSelected, currentType)
            } else {
                refreshRuntimeStateForSelected()
            }
            return foundSelected
        }

        _modelFileState.value = null
        refreshRuntimeStateForSelected()
        return null
    } // Close checkAndLoadModel

    private fun initInference(
        file: File,
        modelType: AiModelType = _selectedModelType.value,
        forceReload: Boolean = false,
        bypassProbeCache: Boolean = false
    ) {
        val prevJob = initJob
        prevJob?.cancel()
        val gpuMode = _gpuExecutionMode.value
        _runtimeState.value = AiModelRuntimeState.LOADING
        _statusMessage.value = "Loading ${modelType.displayName} (${formatFileSize(file.length())}) [${gpuMode.shortBadge}]..."
        initJob = scope.launch {
            modelLifecycleMutex.withLock {
                if (!isActive) return@withLock
                // Skip redundant re-init if the exact same model file and GPU mode are already loaded and ready!
                val currentSvc = inferenceService
                if (!forceReload && currentSvc != null && currentSvc.isReady && currentSvc.modelType == modelType &&
                    currentSvc.gpuExecutionMode == gpuMode &&
                    _modelFileState.value?.absolutePath == file.absolutePath
                ) {
                    refreshRuntimeStateForSelected()
                    return@withLock
                }
                try {
                    try { inferenceService?.close() } catch (_: Throwable) {}
                    inferenceService = null
                    _loadedModelType.value = null
                    _activeBackendState.value = ""
                    val service = AiInferenceService(
                        context = context,
                        modelFile = file,
                        modelType = modelType,
                        gpuExecutionMode = gpuMode,
                        bypassProbeCache = bypassProbeCache
                    )
                    if (!isActive) {
                        try { service.close() } catch (_: Throwable) {}
                        return@withLock
                    }
                    inferenceService = service
                    _activeBackendState.value = service.activeBackend
                    _lastGpuProbeRecord.value = service.lastMaliProbeRecord
                    if (service.isReady) {
                        _loadedModelType.value = modelType
                        _runtimeState.value = if (_engineMode.value == ProcessingEngine.AI) {
                            AiModelRuntimeState.ACTIVE
                        } else {
                            AiModelRuntimeState.LOADED_STANDBY
                        }
                        _statusMessage.value = if (_engineMode.value == ProcessingEngine.AI) {
                            "${modelType.displayName} Active • ${service.activeBackend}"
                        } else {
                            "${modelType.displayName} Loaded (Standby) • Switch to ✦ AI mode to activate"
                        }
                    } else {
                        _loadedModelType.value = null
                        _runtimeState.value = AiModelRuntimeState.ERROR
                        if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) {
                            prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                        }
                        _statusMessage.value = "${modelType.displayName} Unavailable (${service.activeBackend}) • Using Google ML Kit"
                    }
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    e.printStackTrace()
                    _loadedModelType.value = null
                    _runtimeState.value = AiModelRuntimeState.ERROR
                    if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) {
                        prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                    }
                    _statusMessage.value = "Init Failed: ${e.localizedMessage} • Using Google ML Kit"
                }
            }
        }
    } // Close initInference

    fun startDownload(customUrl: String? = null, forceRestart: Boolean = false) {
        if (_isDownloading.value) return
        val currentType = _selectedModelType.value
        val existingBytes = if (forceRestart) 0L else (getPartialDownloadInfo(currentType)?.bytesDownloaded ?: 0L)
        val totalApprox = currentType.approxSizeMb.toLong() * 1024L * 1024L
        _isDownloading.value = true
        _runtimeState.value = AiModelRuntimeState.DOWNLOADING
        _downloadProgress.value = if (totalApprox > 0L) (existingBytes.toFloat() / totalApprox.toFloat()).coerceIn(0f, 0.99f) else 0f
        _statusMessage.value = if (existingBytes > 0L) {
            "Resuming ${currentType.displayName} from ${ResumableModelDownloader.formatBytes(existingBytes)}..."
        } else {
            "Starting background download for ${currentType.displayName}..."
        }
        _aiDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = currentType.id,
            displayName = currentType.displayName,
            isLayoutModel = false,
            bytesDownloaded = existingBytes,
            totalBytes = totalApprox,
            progress = _downloadProgress.value,
            statusText = _statusMessage.value,
            isDownloading = true
        )
        ModelDownloadService.startAiDownload(context, currentType, customUrl, forceRestart)
    } // Close startDownload

    fun cancelDownload() {
        ModelDownloadService.pauseAiDownload(context)
    }

    fun discardPartialDownload(type: AiModelType = _selectedModelType.value) {
        ResumableModelDownloader.clearPartialFiles(modelsDir, type.id)
        if (_aiDownloadSnapshot.value?.modelId == type.id && !_isDownloading.value) {
            _aiDownloadSnapshot.value = null
        }
        refreshRuntimeStateForSelected()
    }

    internal fun onAiDownloadProgress(modelType: AiModelType, event: ResumableModelDownloader.ProgressEvent) {
        _isDownloading.value = true
        _downloadProgress.value = event.progressFraction
        if (_selectedModelType.value == modelType) {
            _runtimeState.value = AiModelRuntimeState.DOWNLOADING
            _statusMessage.value = event.statusText
        }
        _aiDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = modelType.id,
            displayName = modelType.displayName,
            isLayoutModel = false,
            bytesDownloaded = event.bytesDownloaded,
            totalBytes = event.totalBytes,
            progress = event.progressFraction,
            speedBytesPerSec = event.speedBytesPerSec,
            statusText = event.statusText,
            isDownloading = true
        )
    }

    internal fun onAiDownloadCompleted(modelType: AiModelType, finalFile: File) {
        validationCache.remove(finalFile.absolutePath)
        _isDownloading.value = false
        _downloadProgress.value = 1f
        _aiDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = modelType.id,
            displayName = modelType.displayName,
            isLayoutModel = false,
            bytesDownloaded = finalFile.length(),
            totalBytes = finalFile.length(),
            progress = 1f,
            statusText = "${modelType.displayName} downloaded (${formatFileSize(finalFile.length())}) • Ready",
            isCompleted = true
        )
        if (_selectedModelType.value == modelType) {
            _modelFileState.value = finalFile
            if (_engineMode.value == ProcessingEngine.AI) {
                initInference(finalFile, modelType)
            } else {
                refreshRuntimeStateForSelected()
            }
        }
    }

    internal fun onAiDownloadPausedOrFailed(
        modelType: AiModelType,
        message: String,
        isError: Boolean,
        bytesSaved: Long,
        totalBytes: Long
    ) {
        _isDownloading.value = false
        val prog = if (totalBytes > 0L) (bytesSaved.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f) else 0f
        _downloadProgress.value = prog
        _aiDownloadSnapshot.value = ModelDownloadSnapshot(
            modelId = modelType.id,
            displayName = modelType.displayName,
            isLayoutModel = false,
            bytesDownloaded = bytesSaved,
            totalBytes = totalBytes,
            progress = prog,
            statusText = message,
            isDownloading = false,
            isPausedResumable = bytesSaved > 0L,
            isError = isError
        )
        if (_selectedModelType.value == modelType) {
            _statusMessage.value = message
            _runtimeState.value = when {
                bytesSaved > 0L -> AiModelRuntimeState.PAUSED_RESUMABLE
                isError -> AiModelRuntimeState.ERROR
                else -> AiModelRuntimeState.NOT_INSTALLED
            }
        }
    }

    suspend fun importLocalModelFile(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val currentType = _selectedModelType.value
        val targetFile = File(modelsDir, currentType.defaultFilename)
        val tempImportFile = File(modelsDir, "import_temp_${currentType.id}.litertlm")

        try {
            _statusMessage.value = "Importing selected LiteRT-LM Vision model file..."
            val copied = context.contentResolver.openInputStream(uri)?.use { rawInput ->
                BufferedInputStream(rawInput, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(tempImportFile), IO_BUFFER_BYTES).use { output ->
                        input.copyTo(output, bufferSize = IO_BUFFER_BYTES)
                        output.flush()
                        true
                    }
                }
            } ?: false

            if (!copied || !tempImportFile.exists() || tempImportFile.length() < 1_000_000L) {
                if (tempImportFile.exists()) tempImportFile.delete()
                _statusMessage.value = "Selected file could not be read or is too small."
                return@withContext false
            }

            validationCache.remove(tempImportFile.absolutePath)
            if (isValidModelBundle(tempImportFile)) {
                if (targetFile.exists()) targetFile.delete()
                if (!tempImportFile.renameTo(targetFile)) {
                    tempImportFile.copyTo(targetFile, overwrite = true)
                    tempImportFile.delete()
                }
                validationCache.remove(targetFile.absolutePath)
                _modelFileState.value = targetFile
                prefs.edit().putString(KEY_CUSTOM_PATH, targetFile.absolutePath).apply()
                initInference(targetFile, currentType)
                return@withContext true
            } else {
                tempImportFile.delete()
                _statusMessage.value = "Selected file must be a valid .litertlm bundle."
                return@withContext false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            if (tempImportFile.exists()) tempImportFile.delete()
            _statusMessage.value = "Failed to import model: ${e.localizedMessage}"
            return@withContext false
        }
    } // Close importLocalModelFile

    private fun formatFileSize(bytes: Long): String {
        return when {
            bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0)
            bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
            bytes >= 1_000L -> String.format(Locale.US, "%.1f KB", bytes / 1_000.0)
            else -> "$bytes B"
        }
    }
} // Close AiModelManager class
