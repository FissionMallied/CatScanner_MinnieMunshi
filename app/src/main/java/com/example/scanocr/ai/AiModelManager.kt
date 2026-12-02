package com.example.scanocr.ai // Declare on-device AI & DocLayout-YOLO ONNX model lifecycle manager

import android.content.Context // Android Context for SharedPreferences, ContentResolver, and app storage
import android.net.Uri // Uri for importing user-picked local model files via Storage Access Framework
import android.os.Environment // Locate public Downloads and /sdcard model directories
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
        const val KEY_CUSTOM_LAYOUT_ONNX_PATH = "pref_custom_layout_onnx_path"
        private const val IO_BUFFER_BYTES = 131_072 // 128 KB streaming buffer

        // Phase 3 DocLayout-YOLO-DocStructBench ONNX (~77 MB, ungated, stride-32 1024x1024)
        const val DOCLAYOUT_YOLO_DISPLAY_NAME = "DocLayout-YOLO ONNX"
        const val DOCLAYOUT_YOLO_DEFAULT_FILENAME = "doclayout_yolo_docstructbench_imgsz1024.onnx"
        const val DOCLAYOUT_YOLO_DOWNLOAD_URL =
            "https://huggingface.co/wybxc/DocLayout-YOLO-DocStructBench-onnx/resolve/main/doclayout_yolo_docstructbench_imgsz1024.onnx"
        const val DOCLAYOUT_YOLO_APPROX_SIZE_MB = 77
        val DOCLAYOUT_YOLO_CANDIDATE_FILENAMES = listOf(
            "doclayout_yolo_docstructbench_imgsz1024.onnx",
            "doclayout_yolo_docstructbench.onnx",
            "doclayout_yolo.onnx",
            "doclayout-yolo.onnx"
        )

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

    private val _modelFileState = MutableStateFlow<File?>(null)
    val modelFileState: StateFlow<File?> = _modelFileState.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _statusMessage = MutableStateFlow("Google ML Kit Ready • Checking <2 GB Vision Model...")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private var downloadJob: Job? = null
    private var initJob: Job? = null
    @Volatile
    var inferenceService: AiInferenceService? = null
        private set

    // ---- Phase 3 DocLayout-YOLO ONNX State (active in BOTH ML Kit Mode & AI Mode) ----
    private val _layoutModelFileState = MutableStateFlow<File?>(null)
    val layoutModelFileState: StateFlow<File?> = _layoutModelFileState.asStateFlow()

    private val _isDownloadingLayoutModel = MutableStateFlow(false)
    val isDownloadingLayoutModel: StateFlow<Boolean> = _isDownloadingLayoutModel.asStateFlow()

    private val _layoutDownloadProgress = MutableStateFlow(0f)
    val layoutDownloadProgress: StateFlow<Float> = _layoutDownloadProgress.asStateFlow()

    private val _layoutStatusMessage = MutableStateFlow("OpenCV 4-Signal Layout Active • DocLayout-YOLO ONNX optional (~77 MB)")
    val layoutStatusMessage: StateFlow<String> = _layoutStatusMessage.asStateFlow()

    private var layoutDownloadJob: Job? = null
    private val layoutEngineLock = Any()
    @Volatile
    private var cachedLayoutEngine: IndicDocLayoutEngine? = null
    @Volatile
    private var cachedLayoutModelPath: String? = null

    init {
        scope.launch {
            checkAndLoadLayoutModel()
            checkAndLoadModel()
        }
    }

    fun selectModelType(type: AiModelType) {
        _selectedModelType.value = type
        prefs.edit().putString(KEY_SELECTED_AI_MODEL, type.id).apply()
        scope.launch { checkAndLoadModel() }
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
            scope.launch { checkAndLoadModel() }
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
        if (old != null) {
            scope.launch {
                try { old.close() } catch (_: Exception) {}
            }
        }
        val file = _modelFileState.value
        val type = _selectedModelType.value
        val activeLabel = _engineMode.value.displayLabel
        _statusMessage.value = if (file != null) {
            "$activeLabel • ${type.displayName} ready on disk"
        } else {
            "$activeLabel Active"
        }
    }

    val isModelReady: Boolean
        get() = inferenceService?.isReady == true

    val isVisionModelReady: Boolean
        get() = inferenceService?.isVisionReady == true

    val isLayoutModelReady: Boolean
        get() = cachedLayoutEngine?.isModelReady == true

    fun getModelFile(): File? = _modelFileState.value

    /**
     * Returns the shared cached **Phase 3 `IndicDocLayoutEngine`** backed by `DocLayout-YOLO` ONNX
     * when installed on disk, or clean OpenCV + ML Kit heuristic fallback otherwise.
     * Note: Callers should NOT close the returned shared engine!
     */
    fun getIndicDocLayoutEngine(): IndicDocLayoutEngine {
        val modelFile = _layoutModelFileState.value ?: findValidLayoutOnnxFile()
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
                    "$DOCLAYOUT_YOLO_DISPLAY_NAME Active (${formatFileSize(modelFile.length())}) • ML Kit & AI Format Mode"
                } else {
                    "DocLayout-YOLO ONNX failed to load • Using OpenCV 4-Signal Layout"
                }
            }
            return created
        }
    } // Close getIndicDocLayoutEngine

    fun checkAndLoadLayoutModel(): File? {
        val found = findValidLayoutOnnxFile()
        _layoutModelFileState.value = found
        if (found != null) {
            val engine = getIndicDocLayoutEngine()
            _layoutStatusMessage.value = if (engine.isModelReady) {
                "$DOCLAYOUT_YOLO_DISPLAY_NAME Active (${formatFileSize(found.length())}) • Neural Tables, Maps & Figures"
            } else {
                "OpenCV 4-Signal Layout Active • Could not initialize ${found.name}"
            }
        } else {
            _layoutStatusMessage.value = "OpenCV 4-Signal Layout Active • Download $DOCLAYOUT_YOLO_DISPLAY_NAME (~${DOCLAYOUT_YOLO_APPROX_SIZE_MB} MB)"
        }
        return found
    } // Close checkAndLoadLayoutModel

    private fun findValidLayoutOnnxFile(): File? {
        val customPath = prefs.getString(KEY_CUSTOM_LAYOUT_ONNX_PATH, null)
        if (!customPath.isNullOrBlank()) {
            val f = File(customPath)
            if (isValidOnnxLayoutModel(f)) return f
            prefs.edit().remove(KEY_CUSTOM_LAYOUT_ONNX_PATH).apply()
        }
        for (filename in DOCLAYOUT_YOLO_CANDIDATE_FILENAMES) {
            for (dir in modelSearchDirectories) {
                val cand = File(dir, filename)
                if (isValidOnnxLayoutModel(cand)) return cand
            }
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
     * Streams Phase 3 **DocLayout-YOLO ONNX** (~77 MB) over enforced HTTPS with 128 KB buffered I/O.
     */
    fun startLayoutModelDownload(customUrl: String? = null) {
        if (_isDownloadingLayoutModel.value) return
        layoutDownloadJob?.cancel()
        layoutDownloadJob = scope.launch {
            _isDownloadingLayoutModel.value = true
            _layoutDownloadProgress.value = 0f
            _layoutStatusMessage.value = "Connecting to DocLayout-YOLO ONNX repository..."

            val targetDir = File(context.filesDir, "models").apply { mkdirs() }
            val partFile = File(targetDir, "doclayout_yolo_download.part")
            val finalFile = File(targetDir, DOCLAYOUT_YOLO_DEFAULT_FILENAME)
            var connection: HttpURLConnection? = null

            try {
                val downloadUrl = customUrl?.takeIf { it.isNotBlank() } ?: DOCLAYOUT_YOLO_DOWNLOAD_URL
                if (!downloadUrl.startsWith("https://", ignoreCase = true)) {
                    throw SecurityException("Only secure HTTPS URLs are permitted.")
                }
                val url = URL(downloadUrl)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ScanOCR-Android")
                }
                val code = connection.responseCode
                if (code !in 200..299) throw Exception("Server returned HTTP $code")

                val totalLen = connection.contentLengthLong
                var bytesRead = 0L
                BufferedInputStream(connection.inputStream, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(partFile), IO_BUFFER_BYTES).use { output ->
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        var n = 0
                        var lastUiMs = System.currentTimeMillis()
                        while (isActive && input.read(buf).also { n = it } != -1) {
                            output.write(buf, 0, n)
                            bytesRead += n
                            val now = System.currentTimeMillis()
                            if (now - lastUiMs > 100L) {
                                _layoutDownloadProgress.value = if (totalLen > 0L) (bytesRead.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f) else 0.5f
                                _layoutStatusMessage.value = "Downloading $DOCLAYOUT_YOLO_DISPLAY_NAME: ${formatFileSize(bytesRead)}" +
                                    (if (totalLen > 0L) " / ${formatFileSize(totalLen)}" else "")
                                lastUiMs = now
                            }
                        }
                        output.flush()
                    }
                }
                if (!isActive) {
                    if (partFile.exists()) partFile.delete()
                    return@launch
                }
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                if (isValidOnnxLayoutModel(finalFile)) {
                    _layoutDownloadProgress.value = 1.0f
                    _layoutModelFileState.value = finalFile
                    prefs.edit().putString(KEY_CUSTOM_LAYOUT_ONNX_PATH, finalFile.absolutePath).apply()
                    val engine = getIndicDocLayoutEngine()
                    _layoutStatusMessage.value = if (engine.isModelReady) {
                        "$DOCLAYOUT_YOLO_DISPLAY_NAME Active (${formatFileSize(finalFile.length())}) • Neural Format Engine Ready"
                    } else {
                        "Downloaded ONNX could not be opened • Using OpenCV 4-Signal Layout"
                    }
                } else {
                    finalFile.delete()
                    throw Exception("Downloaded file is not a valid ONNX protobuf model.")
                }
            } catch (e: Exception) {
                if (isActive) {
                    _layoutDownloadProgress.value = 0f
                    _layoutStatusMessage.value = "Layout Download Failed: ${e.localizedMessage ?: "Unknown error"}"
                }
                if (partFile.exists()) partFile.delete()
            } finally {
                connection?.disconnect()
                _isDownloadingLayoutModel.value = false
            }
        }
    } // Close startLayoutModelDownload

    fun cancelLayoutModelDownload() {
        layoutDownloadJob?.cancel()
        layoutDownloadJob = null
        _isDownloadingLayoutModel.value = false
        _layoutDownloadProgress.value = 0f
        _layoutStatusMessage.value = "DocLayout-YOLO download cancelled."
    } // Close cancelLayoutModelDownload

    suspend fun importLocalLayoutModelFile(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val targetFile = File(modelsDir, DOCLAYOUT_YOLO_DEFAULT_FILENAME)
        val tempFile = File(modelsDir, "import_temp_doclayout.onnx")
        try {
            _layoutStatusMessage.value = "Importing local DocLayout-YOLO .onnx model..."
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
            val engine = getIndicDocLayoutEngine()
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

    fun checkAndLoadModel(): File? {
        var currentType = _selectedModelType.value
        val searchDirs = modelSearchDirectories

        val customPathStr = prefs.getString(KEY_CUSTOM_PATH, null)
        val validCustomFile = customPathStr?.let { path ->
            val f = File(path)
            if (isValidModelBundle(f)) f else {
                prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                null
            }
        }

        var foundSelected = validCustomFile?.takeIf {
            currentType.candidateFilenames.any { name -> name.equals(it.name, ignoreCase = true) }
        } ?: findFirstValidCandidate(currentType, searchDirs)

        if (foundSelected == null) {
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
                if (inferenceService != null) {
                    unloadInference()
                } else {
                    _statusMessage.value = "Fast Mode (Google ML Kit) • ${currentType.displayName} ready on disk"
                }
            } else if (!alreadyLoaded) {
                _statusMessage.value = "${currentType.displayName} Found (${formatFileSize(foundSelected.length())}) • Loading..."
                initInference(foundSelected, currentType)
            }
            return foundSelected
        }

        _modelFileState.value = null
        _statusMessage.value = "Google ML Kit Active • Download ${currentType.displayName} (<2 GB) for handwriting vision escalation."
        return null
    } // Close checkAndLoadModel

    private fun initInference(file: File, modelType: AiModelType = _selectedModelType.value) {
        initJob?.cancel()
        initJob = scope.launch {
            try {
                inferenceService?.close()
                inferenceService = null
                _statusMessage.value = "Initializing ${modelType.displayName} LiteRT-LM Vision Engine..."
                val service = AiInferenceService(context, file, modelType)
                if (!isActive) {
                    service.close()
                    return@launch
                }
                inferenceService = service
                if (service.isReady) {
                    _statusMessage.value = "${modelType.displayName} Ready • ${service.activeBackend}"
                } else {
                    if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) {
                        prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                    }
                    _statusMessage.value = "${modelType.displayName} Unavailable (${service.activeBackend}) • Using Google ML Kit"
                }
            } catch (e: Exception) {
                e.printStackTrace()
                if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) {
                    prefs.edit().remove(KEY_CUSTOM_PATH).apply()
                }
                _statusMessage.value = "Init Failed: ${e.localizedMessage} • Using Google ML Kit"
            }
        }
    } // Close initInference

    fun startDownload(customUrl: String? = null) {
        if (_isDownloading.value) return
        downloadJob?.cancel()

        val currentType = _selectedModelType.value
        downloadJob = scope.launch {
            _isDownloading.value = true
            _downloadProgress.value = 0f
            _statusMessage.value = "Connecting to ${currentType.displayName} repository..."

            val targetDir = File(context.filesDir, "models").apply { mkdirs() }
            val downloadPartFile = File(targetDir, "${currentType.id}_download.part")
            val finalModelFile = File(targetDir, currentType.defaultFilename)

            var connection: HttpURLConnection? = null
            try {
                val downloadUrl = customUrl?.takeIf { it.isNotBlank() } ?: currentType.downloadUrl
                if (!downloadUrl.startsWith("https://", ignoreCase = true)) {
                    throw SecurityException("Insecure download URL: Only secure HTTPS connections are permitted.")
                }
                val url = URL(downloadUrl)
                if (!url.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Only HTTPS protocol is supported for model downloads.")
                }

                connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "ScanOCR-Android")
                }

                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    throw Exception("Server returned HTTP $responseCode")
                }

                val totalLength = connection.contentLengthLong
                var bytesReadTotal = 0L

                BufferedInputStream(connection.inputStream, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(downloadPartFile), IO_BUFFER_BYTES).use { output ->
                        val buffer = ByteArray(IO_BUFFER_BYTES)
                        var bytes = 0
                        var lastProgressUpdate = System.currentTimeMillis()

                        while (isActive && input.read(buffer).also { bytes = it } != -1) {
                            output.write(buffer, 0, bytes)
                            bytesReadTotal += bytes

                            val now = System.currentTimeMillis()
                            if (now - lastProgressUpdate > 100L) {
                                val progress = if (totalLength > 0L) {
                                    bytesReadTotal.toFloat() / totalLength.toFloat()
                                } else {
                                    0.5f
                                }
                                _downloadProgress.value = progress.coerceIn(0f, 1f)
                                _statusMessage.value = "Downloading ${currentType.displayName}: ${formatFileSize(bytesReadTotal)}" +
                                    (if (totalLength > 0L) " / ${formatFileSize(totalLength)}" else "")
                                lastProgressUpdate = now
                            }
                        }
                        output.flush()
                    }
                }

                if (!isActive) {
                    if (downloadPartFile.exists()) downloadPartFile.delete()
                    return@launch
                }

                if (downloadPartFile.exists()) {
                    if (finalModelFile.exists()) finalModelFile.delete()
                    if (!downloadPartFile.renameTo(finalModelFile)) {
                        downloadPartFile.copyTo(finalModelFile, overwrite = true)
                        downloadPartFile.delete()
                    }
                }

                validationCache.remove(finalModelFile.absolutePath)
                if (isValidModelBundle(finalModelFile)) {
                    _downloadProgress.value = 1.0f
                    _statusMessage.value = "${currentType.displayName} downloaded. Initializing LiteRT-LM..."
                    _modelFileState.value = finalModelFile
                    initInference(finalModelFile, currentType)
                } else {
                    finalModelFile.delete()
                    throw Exception("Downloaded file is not a verified LiteRT-LM (.litertlm) bundle.")
                }
            } catch (e: Exception) {
                if (isActive) {
                    e.printStackTrace()
                    _downloadProgress.value = 0f
                    _statusMessage.value = "Download Failed: ${e.localizedMessage ?: "Unknown error"}"
                }
                if (downloadPartFile.exists()) downloadPartFile.delete()
            } finally {
                connection?.disconnect()
                _isDownloading.value = false
            }
        }
    } // Close startDownload

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _isDownloading.value = false
        _downloadProgress.value = 0f
        _statusMessage.value = "Download cancelled."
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
