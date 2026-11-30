package com.example.scanocr.ai // Declare on-device AI model lifecycle and storage manager package

import android.content.Context // Android Context for SharedPreferences, ContentResolver, and app storage
import android.net.Uri // Uri for importing user-picked local model files via Storage Access Framework
import android.os.Environment // Locate public Downloads and /sdcard model directories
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
import java.io.BufferedInputStream // Minimize read syscalls during large downloads
import java.io.BufferedOutputStream // Batch disk writes in 128 KB chunks
import java.io.File // Local model storage and directory discovery
import java.io.FileOutputStream // Writing downloaded and imported model files
import java.net.HttpURLConnection // HTTPS model weight streaming
import java.net.URL // Parsing and validating HTTPS model endpoints
import java.util.Locale // Deterministic numeric file-size formatting
import java.util.concurrent.ConcurrentHashMap // Lock-free O(1) model validation caching
import java.util.zip.ZipFile // Verify legacy MediaPipe .task archive entries

/**
 * Manages compact (<2 GB) on-device multimodal Vision-Language Model lifecycle (HTTPS downloads,
 * local storage auto-discovery, O(1) header validation caching, and Google LiteRT-LM execution)
 * for Qwen2-VL 2B, InternVL3.5 2B / 1B, and Apple FastVLM 0.5B.
 */
class AiModelManager private constructor(private val context: Context) { // Thread-safe singleton AI Model Manager

    private data class ValidationCacheEntry( // Immutable cache record avoiding redundant disk header/ZIP reads
        val length: Long,
        val lastModified: Long,
        val isValid: Boolean
    )

    companion object { // Preference keys, buffer constants, and double-checked singleton instance
        const val PREF_NAME = "ai_model_prefs"
        const val KEY_ENGINE_MODE = "pref_engine_mode"
        const val KEY_CUSTOM_PATH = "pref_custom_model_path"
        const val KEY_SELECTED_AI_MODEL = "pref_selected_ai_model"
        private const val IO_BUFFER_BYTES = 131_072 // 128 KB streaming buffer for multi-GB model I/O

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

    private val modelSearchDirectories: List<File> by lazy { // Ordered distinct search directories
        val dirs = ArrayList<File>(8)
        dirs.add(File(context.filesDir, "models")) // Priority 1: app-private internal filesDir/models
        context.getExternalFilesDir(null)?.let { dirs.add(File(it, "models")) } // Priority 2: app-specific external files/models
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (downloadsDir != null) {
            dirs.add(File(downloadsDir, "ScanOCR_Models")) // Priority 3: Downloads/ScanOCR_Models
            dirs.add(downloadsDir) // Priority 4: public Downloads folder (discovers Qwen2-VL-2B.litertlm etc.)
        }
        val sdcard = Environment.getExternalStorageDirectory()
        if (sdcard != null) {
            dirs.add(File(sdcard, "models")) // Priority 5: /sdcard/models
            dirs.add(sdcard) // Priority 6: /sdcard root
        }
        dirs.add(File("/sdcard/Download")) // Priority 7: explicit /sdcard/Download symlink
        dirs.add(File("/sdcard/models")) // Priority 8: explicit /sdcard/models path
        dirs.add(File("/sdcard")) // Priority 9: explicit /sdcard symlink used by ADB pushes
        dirs.distinctBy { it.absolutePath }
    }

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

    init {
        scope.launch { checkAndLoadModel() }
    }

    fun selectModelType(type: AiModelType) {
        _selectedModelType.value = type
        prefs.edit().putString(KEY_SELECTED_AI_MODEL, type.id).apply()
        scope.launch { checkAndLoadModel() }
    }

    fun toggleEngineMode(): ProcessingEngine {
        val newMode = if (_engineMode.value == ProcessingEngine.AI) {
            ProcessingEngine.ML_KIT
        } else {
            ProcessingEngine.AI
        }
        setEngineMode(newMode)
        return newMode
    }

    fun setEngineMode(mode: ProcessingEngine) {
        val previous = _engineMode.value
        _engineMode.value = mode
        prefs.edit().putString(KEY_ENGINE_MODE, mode.name).apply()
        if (mode == ProcessingEngine.ML_KIT) {
            // Release VLM native memory immediately when user selects Fast Mode (Google ML Kit)
            unloadInference()
        } else if (previous != ProcessingEngine.AI || !isModelReady) {
            scope.launch { checkAndLoadModel() }
        }
    }

    /**
     * Releases any loaded LiteRT-LM / MediaPipe native runtime so Fast Mode (Google ML Kit)
     * operates with zero idle VLM RAM overhead.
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
        _statusMessage.value = if (file != null) {
            "Fast Mode (Google ML Kit) • ${type.displayName} ready on disk"
        } else {
            "Fast Mode (Google ML Kit Active)"
        }
    }

    val isModelReady: Boolean
        get() = inferenceService?.isReady == true

    val isVisionModelReady: Boolean
        get() = inferenceService?.isVisionReady == true

    fun getModelFile(): File? = _modelFileState.value

    fun getIndicDocLayoutEngine(): com.example.scanocr.conversion.IndicDocLayoutEngine {
        return com.example.scanocr.conversion.IndicDocLayoutEngine(null)
    }

    fun getIndicBlockOcrEngine(): com.example.scanocr.conversion.IndicBlockOcrEngine {
        return com.example.scanocr.conversion.IndicBlockOcrEngine(null)
    }

    /**
     * Returns a map of supported <2 GB multimodal vision models to their verified local File on disk (or null).
     */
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
                if (isValidModelBundle(candidate)) {
                    return candidate
                }
            }
        }
        return null
    }

    /**
     * Verifies whether a file is a genuine Google LiteRT-LM (`.litertlm`, 'LITERTLM' magic header)
     * or <2 GB MediaPipe `.task` PKZIP bundle. Memoized in-memory for <0.05ms repeat lookups.
     */
    fun isValidModelBundle(file: File?): Boolean {
        if (file == null || !file.exists()) return false
        val length = file.length()
        if (length < 1_000_000L) return false // Reject tiny/empty placeholder files under 1 MB
        val lastMod = file.lastModified()
        val absPath = file.absolutePath

        val cached = validationCache[absPath]
        if (cached != null && cached.length == length && cached.lastModified == lastMod) {
            return cached.isValid
        }

        val valid = try {
            val header = ByteArray(8)
            val read = file.inputStream().use { stream -> stream.read(header) }
            val isLitertLm = read >= 8 &&
                header[0] == 'L'.code.toByte() && header[1] == 'I'.code.toByte() &&
                header[2] == 'T'.code.toByte() && header[3] == 'E'.code.toByte() &&
                header[4] == 'R'.code.toByte() && header[5] == 'T'.code.toByte() &&
                header[6] == 'L'.code.toByte() && header[7] == 'M'.code.toByte()
            val isPkZip = read >= 4 &&
                header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() && header[3] == 0x04.toByte()

            when {
                isLitertLm -> true // Native LiteRT-LM multimodal container (supports >2 GB bundles like Gemma 4 E4B)
                isPkZip && length < 2_147_483_648L -> { // <2 GB ZIP32 MediaPipe .task archive
                    ZipFile(file).use { zf ->
                        zf.getEntry("TF_LITE_PREFILL_DECODE") != null || zf.getEntry("MODEL") != null
                    }
                }
                else -> false
            }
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

        // Auto-discover any other installed Gemma bundle on disk (e.g. Downloads/gemma-4-E4B-it.litertlm)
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
                // Keep VLM unloaded while Fast Mode (Google ML Kit) is selected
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

    /**
     * Streams compact (<2 GB) `.litertlm` weights over enforced HTTPS with 128 KB buffered I/O and atomic rename.
     */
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
                    throw Exception("Downloaded file is not a verified LiteRT-LM (.litertlm) or <2GB .task bundle.")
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

    /**
     * Imports a user-selected local <2 GB `.litertlm` or `.task` bundle using 128 KB buffered I/O.
     */
    suspend fun importLocalModelFile(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
        val currentType = _selectedModelType.value
        val targetFile = File(modelsDir, currentType.defaultFilename)
        val tempImportFile = File(modelsDir, "import_temp_${currentType.id}.bin")

        try {
            _statusMessage.value = "Importing selected Vision model file..."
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
                _statusMessage.value = "Selected file must be a valid .litertlm or <2 GB .task bundle."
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
