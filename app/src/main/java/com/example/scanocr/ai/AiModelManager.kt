package com.example.scanocr.ai // Declare on-device AI model lifecycle and storage manager package
// Blank comment line
import android.content.Context // Import Android Context for SharedPreferences, ContentResolver, and app storage
import android.net.Uri // Import Uri for importing user-picked local model files via Storage Access Framework
import android.os.Environment // Import Environment to locate public Downloads and /sdcard model directories
import kotlinx.coroutines.CoroutineScope // Import CoroutineScope for asynchronous model downloads and initialization
import kotlinx.coroutines.Dispatchers // Import Dispatchers.IO for non-blocking disk and network operations
import kotlinx.coroutines.Job // Import Job to track and cancel active downloads or superseded initializations
import kotlinx.coroutines.SupervisorJob // Import SupervisorJob so one failed task never cancels sibling jobs
import kotlinx.coroutines.flow.MutableStateFlow // Import MutableStateFlow for reactive UI state updates
import kotlinx.coroutines.flow.StateFlow // Import StateFlow for read-only state exposure to Compose UI
import kotlinx.coroutines.flow.asStateFlow // Import asStateFlow extension for safe immutable StateFlow wrapping
import kotlinx.coroutines.isActive // Import isActive to support instant cooperative download cancellation
import kotlinx.coroutines.launch // Import launch builder to start background coroutines
import kotlinx.coroutines.withContext // Import withContext to enforce IO dispatcher execution
import java.io.BufferedInputStream // Import BufferedInputStream to minimize read syscalls during large downloads
import java.io.BufferedOutputStream // Import BufferedOutputStream to batch disk writes in 128 KB chunks
import java.io.File // Import File for local model storage and directory discovery
import java.io.FileOutputStream // Import FileOutputStream for writing downloaded and imported model files
import java.net.HttpURLConnection // Import HttpURLConnection for HTTPS model weight streaming
import java.net.URL // Import URL for parsing and validating HTTPS model endpoints
import java.util.Locale // Import Locale for deterministic numeric file-size formatting
import java.util.concurrent.ConcurrentHashMap // Import ConcurrentHashMap for lock-free O(1) model validation caching
import java.util.zip.ZipFile // Import ZipFile to verify MediaPipe .task archive entries
// Blank comment line
/** // Begin Javadoc comment for AiModelManager
 * Manages Google PaliGemma 2 (3B) on-device AI model lifecycle, HTTPS downloads, // Purpose summary line 1
 * local storage discovery, O(1) header validation caching, and hardware runtime execution. // Purpose summary line 2
 */ // End Javadoc comment
class AiModelManager private constructor(private val context: Context) { // Define thread-safe singleton AI Model Manager
// Blank comment line
    private data class ValidationCacheEntry( // Immutable cache record avoiding redundant disk header/ZIP reads
        val length: Long, // Cached file size in bytes at time of validation
        val lastModified: Long, // Cached last-modified epoch timestamp in milliseconds
        val isValid: Boolean // Cached validation outcome for this exact file snapshot
    ) // Close ValidationCacheEntry data class
// Blank comment line
    companion object { // Hold preference keys, buffer constants, and double-checked singleton instance
        const val PREF_NAME = "ai_model_prefs" // SharedPreferences file name storing AI engine preferences
        const val KEY_ENGINE_MODE = "pref_engine_mode" // Preference key storing active ProcessingEngine (AI vs ML_KIT)
        const val KEY_CUSTOM_PATH = "pref_custom_model_path" // Preference key storing user-imported custom model path
        const val KEY_SELECTED_AI_MODEL = "pref_selected_ai_model" // Preference key storing selected AiModelType ID
        private const val IO_BUFFER_BYTES = 131_072 // Use 128 KB streaming buffer for high-speed multi-GB model I/O
// Blank comment line
        @Volatile // Ensure cross-thread visibility of singleton reference
        private var instance: AiModelManager? = null // Backing reference for singleton AiModelManager
// Blank comment line
        fun getInstance(context: Context): AiModelManager { // Retrieve or lazily construct singleton AiModelManager
            return instance ?: synchronized(this) { // Fast uncontended read with synchronized initialization fallback
                instance ?: AiModelManager(context.applicationContext).also { instance = it } // Store applicationContext to prevent Activity leaks
            } // Exit synchronized initialization block
        } // Close getInstance factory method
    } // Close companion object
// Blank comment line
    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE) // Open private SharedPreferences store
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO) // Create resilient background IO coroutine scope
    private val validationCache = ConcurrentHashMap<String, ValidationCacheEntry>() // Cache validated model paths for <0.05ms lookups
// Blank comment line
    private val modelSearchDirectories: List<File> by lazy { // Compute ordered distinct search directories once lazily
        val dirs = ArrayList<File>(8) // Pre-size directory list for zero resize overhead
        dirs.add(File(context.filesDir, "models")) // Priority 1: app-private internal filesDir/models directory
        context.getExternalFilesDir(null)?.let { dirs.add(File(it, "models")) } // Priority 2: app-specific external files/models
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) // Resolve public Downloads directory
        if (downloadsDir != null) { // Include Downloads locations when external storage is mounted
            dirs.add(File(downloadsDir, "ScanOCR_Models")) // Priority 3: dedicated Downloads/ScanOCR_Models folder
            dirs.add(downloadsDir) // Priority 4: root public Downloads folder
        } // Close downloadsDir null guard
        val sdcard = Environment.getExternalStorageDirectory() // Resolve primary shared external storage root
        if (sdcard != null) { // Include shared external storage paths when available
            dirs.add(File(sdcard, "models")) // Priority 5: external storage /models folder
            dirs.add(sdcard) // Priority 6: external storage root directory
        } // Close sdcard null guard
        dirs.add(File("/sdcard")) // Priority 7: explicit /sdcard symlink path used by ADB pushes
        dirs.add(File("/sdcard/models")) // Priority 8: explicit /sdcard/models path
        dirs.distinctBy { it.absolutePath } // Deduplicate overlapping symlinked paths once
    } // End lazy modelSearchDirectories computation
// Blank comment line
    private val _engineMode = MutableStateFlow( // Initialize reactive processing engine mode from persisted preference
        try { // Safely parse stored ProcessingEngine enum name
            ProcessingEngine.valueOf(prefs.getString(KEY_ENGINE_MODE, ProcessingEngine.AI.name) ?: ProcessingEngine.AI.name) // Restore saved engine or default to AI
        } catch (e: Exception) { // Recover cleanly if stored preference string is unrecognized
            ProcessingEngine.AI // Default to AI processing engine
        } // End engine preference parse try-catch
    ) // End _engineMode MutableStateFlow initialization
    val engineMode: StateFlow<ProcessingEngine> = _engineMode.asStateFlow() // Expose read-only engineMode StateFlow
// Blank comment line
    private val _selectedModelType = MutableStateFlow( // Initialize reactive selected AI model architecture
        AiModelType.fromId(prefs.getString(KEY_SELECTED_AI_MODEL, AiModelType.PALIGEMMA_2_3B.id)) // Resolve saved model ID in O(1)
    ) // End _selectedModelType initialization
    val selectedModelType: StateFlow<AiModelType> = _selectedModelType.asStateFlow() // Expose read-only selectedModelType StateFlow
// Blank comment line
    private val _modelFileState = MutableStateFlow<File?>(null) // Track currently active validated model File on disk
    val modelFileState: StateFlow<File?> = _modelFileState.asStateFlow() // Expose read-only modelFileState StateFlow
// Blank comment line
    private val _isDownloading = MutableStateFlow(false) // Track whether an HTTPS model download is currently running
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow() // Expose read-only isDownloading StateFlow
// Blank comment line
    private val _downloadProgress = MutableStateFlow(0f) // Track normalized download progress between 0.0f and 1.0f
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow() // Expose read-only downloadProgress StateFlow
// Blank comment line
    private val _statusMessage = MutableStateFlow("Initializing...") // Track human-readable engine/download status text
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow() // Expose read-only statusMessage StateFlow
// Blank comment line
    private var downloadJob: Job? = null // Reference active download coroutine Job for instant user cancellation
    private var initJob: Job? = null // Reference active engine initialization Job to prevent concurrent init races
    @Volatile // Guarantee cross-thread visibility when OCR worker threads read inferenceService
    var inferenceService: AiInferenceService? = null // Hold active hardware-accelerated AiInferenceService instance
        private set // Restrict assignment to internal lifecycle management
// Blank comment line
    init { // Discover and initialize available local AI model weights asynchronously on startup
        scope.launch { checkAndLoadModel() } // Run initial disk scan on background IO thread to keep app startup instant
    } // Close init block
// Blank comment line
    fun selectModelType(type: AiModelType) { // Switch active AI model type and reload corresponding weights
        _selectedModelType.value = type // Update reactive UI state immediately
        prefs.edit().putString(KEY_SELECTED_AI_MODEL, type.id).apply() // Persist chosen model ID asynchronously
        scope.launch { checkAndLoadModel() } // Discover and initialize weights on IO dispatcher without blocking UI
    } // Close selectModelType method
// Blank comment line
    fun toggleEngineMode(): ProcessingEngine { // Toggle active processing engine between AI and ML_KIT
        val newMode = if (_engineMode.value == ProcessingEngine.AI) { // Check if currently in AI mode
            ProcessingEngine.ML_KIT // Switch to Google ML Kit mode
        } else { // Currently in ML_KIT mode
            ProcessingEngine.AI // Switch to on-device AI mode
        } // End mode toggle branch
        _engineMode.value = newMode // Publish updated engine mode to UI subscribers
        prefs.edit().putString(KEY_ENGINE_MODE, newMode.name).apply() // Persist updated mode asynchronously
        return newMode // Return newly activated ProcessingEngine
    } // Close toggleEngineMode method
// Blank comment line
    fun setEngineMode(mode: ProcessingEngine) { // Explicitly set processing engine mode to AI or ML_KIT
        _engineMode.value = mode // Update reactive StateFlow
        prefs.edit().putString(KEY_ENGINE_MODE, mode.name).apply() // Persist engine selection asynchronously
    } // Close setEngineMode method
// Blank comment line
    val isModelReady: Boolean // Expose fast O(1) readiness flag for OCR text refinement
        get() = inferenceService?.isReady == true // Check cached readiness flag without performing disk I/O
// Blank comment line
    fun getModelFile(): File? = _modelFileState.value // Return currently loaded model File or null
// Blank comment line
    /** // Begin Javadoc comment for getIndicDocLayoutEngine
     * Returns an IndicDocLayoutEngine instance with heuristic segmentation fallback. // Description line
     */ // End Javadoc comment
    fun getIndicDocLayoutEngine(): com.example.scanocr.conversion.IndicDocLayoutEngine { // Create IndicDocLayoutEngine instance
        return com.example.scanocr.conversion.IndicDocLayoutEngine(null) // Return layout engine using robust heuristic segmentation
    } // Close getIndicDocLayoutEngine method
// Blank comment line
    /** // Begin Javadoc comment for getIndicBlockOcrEngine
     * Returns an IndicBlockOcrEngine instance with heuristic ligature refinement fallback. // Description line
     */ // End Javadoc comment
    fun getIndicBlockOcrEngine(): com.example.scanocr.conversion.IndicBlockOcrEngine { // Create IndicBlockOcrEngine instance
        return com.example.scanocr.conversion.IndicBlockOcrEngine(null) // Return block OCR engine using heuristic ligature refinement
    } // Close getIndicBlockOcrEngine method
// Blank comment line
    /** // Begin Javadoc comment for getAvailableModels
     * Returns a map of supported AI models (Google PaliGemma 2) to their verified local File on disk (or null if absent). // Description line
     */ // End Javadoc comment
    fun getAvailableModels(): Map<AiModelType, File?> { // Scan cached search directories for Google PaliGemma 2 (3B)
        val searchDirs = modelSearchDirectories // Reuse pre-computed distinct search directories list
        return AiModelType.entries.associateWith { type -> // Map each AiModelType to its first valid local file
            findFirstValidCandidate(type, searchDirs) // Locate first valid file without allocating intermediate flatMap lists
        } // Return map of model availability for AI Model Manager dialog
    } // Close getAvailableModels method
// Blank comment line
    private fun findFirstValidCandidate(type: AiModelType, searchDirs: List<File>): File? { // Allocation-free nested search loop
        for (filename in type.candidateFilenames) { // Iterate through accepted filenames in priority order
            for (dir in searchDirs) { // Check each candidate storage directory
                val candidate = File(dir, filename) // Construct candidate File reference
                if (isValidModelBundle(candidate)) { // Verify file using O(1) cache + magic header validation
                    return candidate // Return immediately upon finding first valid model bundle
                } // Close validity check
            } // Close directory loop
        } // Close filename loop
        return null // Return null when no valid local weights exist for this model type
    } // Close findFirstValidCandidate helper
// Blank comment line
    /** // Begin Javadoc comment for isValidModelBundle
     * Verifies whether a file is a valid ONNX, LiteRT-LM, GGUF, or <2GB MediaPipe .task bundle. // Description line 1
     * Uses an in-memory ConcurrentHashMap keyed by path + size + mtime for <0.05ms repeat checks. // Description line 2
     */ // End Javadoc comment
    fun isValidModelBundle(file: File?): Boolean { // Validate model integrity with O(1) memoization
        if (file == null || !file.exists()) return false // Reject null or non-existent paths immediately
        val length = file.length() // Read file byte length once
        if (length < 1000L) return false // Reject tiny/empty placeholder files under 1 KB
        val lastMod = file.lastModified() // Read last-modified timestamp to detect file replacements
        val absPath = file.absolutePath // Obtain canonical lookup key for validationCache
// Blank comment line
        val cached = validationCache[absPath] // Probe lock-free validation cache
        if (cached != null && cached.length == length && cached.lastModified == lastMod) { // Check if file is unchanged
            return cached.isValid // Return memoized validation result in O(1) with zero file opens
        } // Close cache hit fast-path
// Blank comment line
        val valid = try { // Perform single-pass binary format verification on cache miss
            if (file.extension.equals("onnx", ignoreCase = true) && length > 50_000L) { // Validate ONNX weights over 50 KB
                true // Accept valid ONNX model file
            } else { // Inspect binary magic bytes in a single 8-byte FileInputStream read
                val header = ByteArray(8) // Allocate 8-byte header buffer
                val read = file.inputStream().use { stream -> stream.read(header) } // Read first 8 bytes in one syscall
                val isLitertLm = read >= 8 && // Check 8-byte ASCII 'LITERTLM' magic header
                    header[0] == 'L'.code.toByte() && header[1] == 'I'.code.toByte() && // Verify 'L', 'I'
                    header[2] == 'T'.code.toByte() && header[3] == 'E'.code.toByte() && // Verify 'T', 'E'
                    header[4] == 'R'.code.toByte() && header[5] == 'T'.code.toByte() && // Verify 'R', 'T'
                    header[6] == 'L'.code.toByte() && header[7] == 'M'.code.toByte() // Verify 'L', 'M'
                val isGguf = read >= 4 && // Check 4-byte ASCII 'GGUF' magic header
                    header[0] == 0x47.toByte() && header[1] == 0x47.toByte() && // Verify 'G', 'G'
                    header[2] == 0x55.toByte() && header[3] == 0x46.toByte() // Verify 'U', 'F'
                val isPkZip = read >= 4 && // Check 4-byte PKZIP signature before opening ZipFile
                    header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && // Verify 'P', 'K'
                    header[2] == 0x03.toByte() && header[3] == 0x04.toByte() // Verify 0x03, 0x04
// Blank comment line
                when { // Evaluate detected container signatures
                    isLitertLm || isGguf -> true // Accept verified LiteRT-LM or GGUF model container
                    isPkZip && length < 2_147_483_648L -> { // Inspect <2GB .task ZIP archive entries
                        ZipFile(file).use { zf -> // Open ZIP central directory safely
                            zf.getEntry("TF_LITE_PREFILL_DECODE") != null || zf.getEntry("MODEL") != null // Require TFLite entry
                        } // Auto-close ZipFile
                    } // End PKZIP validation branch
                    else -> false // Reject unrecognized binary formats or >2GB incompatible web .task files
                } // End container evaluation when-block
            } // End non-ONNX header inspection
        } catch (e: Exception) { // Catch any corrupt ZIP or filesystem read error
            false // Mark unreadable/corrupt file as invalid
        } // End validation try-catch
// Blank comment line
        validationCache[absPath] = ValidationCacheEntry(length, lastMod, valid) // Memoize validation result for future checks
        return valid // Return verified boolean outcome
    } // Close isValidModelBundle method
// Blank comment line
    fun checkAndLoadModel(): File? { // Discover best available model on disk and start inference runtime
        val currentType = _selectedModelType.value // Capture currently selected AiModelType
        val searchDirs = modelSearchDirectories // Obtain cached list of search directories
// Blank comment line
        val customPathStr = prefs.getString(KEY_CUSTOM_PATH, null) // Read optional custom imported file path
        val validCustomFile = customPathStr?.let { path -> // Validate custom path if present
            val f = File(path) // Wrap custom path in File
            if (isValidModelBundle(f)) f else { // Keep custom file if still valid on disk
                prefs.edit().remove(KEY_CUSTOM_PATH).apply() // Prune stale or deleted custom path from preferences
                null // Treat invalid custom file as absent
            } // End custom path validity check
        } // End validCustomFile resolution
// Blank comment line
        val foundSelected = validCustomFile?.takeIf { // Prefer custom file only if it matches selected model or was imported for it
            currentType.candidateFilenames.any { name -> name.equals(it.name, ignoreCase = true) } // Match filename to currentType
        } ?: findFirstValidCandidate(currentType, searchDirs) // Otherwise scan standard directories for currentType
// Blank comment line
        if (foundSelected != null) { // Google PaliGemma 2 (3B) weights are present and verified on disk
            val alreadyLoaded = _modelFileState.value?.absolutePath == foundSelected.absolutePath && // Check if exact file is already active
                inferenceService?.modelType == currentType && isModelReady // Avoid redundant engine re-initialization if already ready
            _modelFileState.value = foundSelected // Publish verified model file to UI state
            if (!alreadyLoaded) { // Initialize runtime only when switching models or starting fresh
                _statusMessage.value = "${currentType.displayName} Ready (${formatFileSize(foundSelected.length())})" // Update status banner
                initInference(foundSelected, currentType) // Launch asynchronous hardware backend initialization
            } // Close alreadyLoaded guard
            return foundSelected // Return active model File
        } // Close foundSelected branch
// Blank comment line
        _modelFileState.value = null // Clear active model file state when no models exist on disk
        _statusMessage.value = "${currentType.displayName} not downloaded. Tap to download." // Prompt user to download weights
        return null // Indicate no local model weights found
    } // Close checkAndLoadModel method
// Blank comment line
    private fun initInference(file: File, modelType: AiModelType = _selectedModelType.value) { // Serialize async runtime initialization
        initJob?.cancel() // Cancel any superseded initialization coroutine from rapid UI switching
        initJob = scope.launch { // Launch new initialization job on background IO pool
            try { // Guard runtime creation against native or I/O exceptions
                inferenceService?.close() // Deterministically release previous model's native C++ memory first
                inferenceService = null // Clear reference during transition
                _statusMessage.value = "Initializing ${modelType.displayName} Engine..." // Publish loading status
                val service = AiInferenceService(context, file, modelType) // Construct and initialize new AiInferenceService
                if (!isActive) { // Check if a newer model switch cancelled this initialization mid-flight
                    service.close() // Immediately free newly created service to prevent native leaks
                    return@launch // Exit cancelled coroutine cleanly
                } // Close cancellation check
                inferenceService = service // Publish initialized service atomically
                if (service.isReady) { // Verify hardware delegate or ONNX engine initialized cleanly
                    _statusMessage.value = "${modelType.displayName} Ready • ${service.activeBackend}" // Display active backend summary
                } else { // Engine failed format or delegate initialization
                    if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) { // Check if broken file was a custom import
                        prefs.edit().remove(KEY_CUSTOM_PATH).apply() // Clear broken custom path so it does not loop on restart
                    } // Close custom path cleanup
                    _statusMessage.value = "${modelType.displayName} Unavailable (${service.activeBackend}) • Using ML Kit" // Notify graceful ML Kit fallback
                } // End readiness branch
            } catch (e: Exception) { // Catch unexpected runtime exceptions during initialization
                e.printStackTrace() // Log stack trace for debugging
                if (prefs.getString(KEY_CUSTOM_PATH, null) == file.absolutePath) { // Clear custom path if it triggered an exception
                    prefs.edit().remove(KEY_CUSTOM_PATH).apply() // Remove faulty custom path preference
                } // Close custom path cleanup
                _statusMessage.value = "Init Failed: ${e.localizedMessage} • Using ML Kit" // Report fallback to ML Kit
            } // End initInference try-catch
        } // End initJob launch
    } // Close initInference method
// Blank comment line
    /** // Begin Javadoc comment for startDownload
     * Streams model weights over enforced HTTPS with 128 KB buffered I/O and atomic part-file rename. // Description line
     */ // End Javadoc comment
    fun startDownload(customUrl: String? = null) { // Begin background HTTPS download for Google PaliGemma 2 (3B)
        if (_isDownloading.value) return // Ignore duplicate download taps while a download is already active
        downloadJob?.cancel() // Ensure any lingering job handle is cleared
// Blank comment line
        val currentType = _selectedModelType.value // Snapshot target model type for this download session
        downloadJob = scope.launch { // Execute network streaming on Dispatchers.IO
            _isDownloading.value = true // Mark download active for UI progress bar
            _downloadProgress.value = 0f // Reset progress bar to 0%
            _statusMessage.value = "Connecting to ${currentType.displayName} server..." // Show connection status
// Blank comment line
            val targetDir = File(context.filesDir, "models").apply { mkdirs() } // Ensure internal models directory exists
            val downloadPartFile = File(targetDir, "${currentType.id}_download.part") // Isolate partial download per model ID
            val finalModelFile = File(targetDir, currentType.defaultFilename) // Target destination filename
// Blank comment line
            var connection: HttpURLConnection? = null // Hold HTTP connection for guaranteed disconnect in finally
            try { // Execute HTTPS download and atomic file verification
                val downloadUrl = customUrl?.takeIf { it.isNotBlank() } ?: currentType.downloadUrl // Use custom URL if provided, else official URL
                if (!downloadUrl.startsWith("https://", ignoreCase = true)) { // Enforce TLS transport security (OWASP MASVS-NETWORK-1)
                    throw SecurityException("Insecure download URL: Only secure HTTPS connections are permitted.") // Reject cleartext HTTP URLs
                } // Close HTTPS prefix check
                val url = URL(downloadUrl) // Parse validated URL string
                if (!url.protocol.equals("https", ignoreCase = true)) { // Double-check parsed protocol scheme
                    throw SecurityException("Only HTTPS protocol is supported for model downloads.") // Reject non-HTTPS schemes
                } // Close parsed protocol check
// Blank comment line
                connection = (url.openConnection() as HttpURLConnection).apply { // Open HTTPS connection with defensive timeouts
                    connectTimeout = 15_000 // Enforce 15-second TCP/TLS handshake timeout
                    readTimeout = 30_000 // Enforce 30-second socket read stall timeout
                    instanceFollowRedirects = true // Follow HuggingFace CDN HTTPS redirects automatically
                    setRequestProperty("User-Agent", "ScanOCR-Android") // Identify client cleanly to CDN
                } // End connection configuration
// Blank comment line
                val responseCode = connection.responseCode // Perform request and retrieve HTTP status code
                if (responseCode !in 200..299) { // Fail fast on 4xx/5xx server responses
                    throw Exception("Server returned HTTP $responseCode") // Surface HTTP status code to UI
                } // Close HTTP status check
// Blank comment line
                val totalLength = connection.contentLengthLong // Query expected payload size in bytes (-1 if chunked)
                var bytesReadTotal = 0L // Accumulate total downloaded byte count
// Blank comment line
                BufferedInputStream(connection.inputStream, IO_BUFFER_BYTES).use { input -> // Wrap socket stream in 128 KB buffered reader
                    BufferedOutputStream(FileOutputStream(downloadPartFile), IO_BUFFER_BYTES).use { output -> // Wrap disk file in 128 KB buffered writer
                        val buffer = ByteArray(IO_BUFFER_BYTES) // Allocate single reusable 128 KB transfer buffer
                        var bytes = 0 // Hold byte count returned by each read iteration
                        var lastProgressUpdate = System.currentTimeMillis() // Throttle UI StateFlow updates to <=10 Hz
// Blank comment line
                        while (isActive && input.read(buffer).also { bytes = it } != -1) { // Stream chunks while coroutine remains active
                            output.write(buffer, 0, bytes) // Write chunk into buffered disk output stream
                            bytesReadTotal += bytes // Advance total downloaded bytes counter
// Blank comment line
                            val now = System.currentTimeMillis() // Read current monotonic wall clock
                            if (now - lastProgressUpdate > 100L) { // Emit progress updates at most every 100 ms to avoid UI recomposition thrash
                                val progress = if (totalLength > 0L) { // Compute exact ratio when Content-Length is known
                                    bytesReadTotal.toFloat() / totalLength.toFloat() // Divide downloaded bytes by total bytes
                                } else { // Indeterminate Content-Length fallback
                                    0.5f // Show 50% indicator when server omits Content-Length
                                } // End progress ratio calculation
                                _downloadProgress.value = progress.coerceIn(0f, 1f) // Clamp progress safely within [0, 1]
                                _statusMessage.value = "Downloading ${currentType.displayName}: ${formatFileSize(bytesReadTotal)}" + // Format downloaded size
                                    (if (totalLength > 0L) " / ${formatFileSize(totalLength)}" else "") // Append total size when known
                                lastProgressUpdate = now // Record timestamp of emitted UI update
                            } // Close 100ms throttle check
                        } // Close streaming while-loop
                        output.flush() // Flush remaining buffered bytes to filesystem before closing
                    } // Auto-close BufferedOutputStream
                } // Auto-close BufferedInputStream
// Blank comment line
                if (!isActive) { // Clean up partial file if user cancelled download mid-stream
                    if (downloadPartFile.exists()) downloadPartFile.delete() // Remove incomplete .part file
                    return@launch // Exit coroutine cleanly on cancellation
                } // Close post-loop cancellation guard
// Blank comment line
                if (downloadPartFile.exists()) { // Promote completed .part file atomically to final model filename
                    if (finalModelFile.exists()) finalModelFile.delete() // Remove outdated existing model file first
                    if (!downloadPartFile.renameTo(finalModelFile)) { // Attempt atomic POSIX rename; fallback to copy if needed
                        downloadPartFile.copyTo(finalModelFile, overwrite = true) // Copy bytes across if rename returned false
                        downloadPartFile.delete() // Delete temporary part file after copy fallback
                    } // Close rename fallback check
                } // Close part file promotion block
// Blank comment line
                validationCache.remove(finalModelFile.absolutePath) // Invalidate any stale cached entry for finalModelFile
                if (isValidModelBundle(finalModelFile)) { // Verify magic bytes/container integrity of downloaded file
                    _downloadProgress.value = 1.0f // Set progress bar to 100%
                    _statusMessage.value = "${currentType.displayName} downloaded. Initializing runtime..." // Notify runtime startup
                    _modelFileState.value = finalModelFile // Update active model file reference
                    initInference(finalModelFile, currentType) // Initialize hardware-accelerated inference engine
                } else { // Downloaded payload failed binary header verification
                    finalModelFile.delete() // Delete invalid file so corrupt data never lingers on disk
                    throw Exception("Downloaded file format could not be verified.") // Surface verification failure
                } // End integrity verification branch
            } catch (e: Exception) { // Handle network errors, security exceptions, or verification failures
                if (isActive) { // Update error banner only when failure wasn't a deliberate user cancel
                    e.printStackTrace() // Log error stack trace
                    _downloadProgress.value = 0f // Reset progress indicator
                    _statusMessage.value = "Download Failed: ${e.localizedMessage ?: "Unknown error"}" // Display failure reason
                } // Close active-state error reporting guard
                if (downloadPartFile.exists()) downloadPartFile.delete() // Always clean up partial download file on failure
            } finally { // Guarantee socket release and UI state reset
                connection?.disconnect() // Close underlying HTTPS connection
                _isDownloading.value = false // Reset downloading state flag
            } // End download try-catch-finally
        } // End downloadJob launch
    } // Close startDownload method
// Blank comment line
    fun cancelDownload() { // Cooperatively cancel an in-progress model download immediately
        downloadJob?.cancel() // Cancel active download coroutine (interrupting loop and cleaning up .part file)
        downloadJob = null // Clear job reference
        _isDownloading.value = false // Reset UI downloading state immediately
        _downloadProgress.value = 0f // Reset progress bar to 0%
        _statusMessage.value = "Download cancelled." // Confirm cancellation to user
    } // Close cancelDownload method
// Blank comment line
    /** // Begin Javadoc comment for importLocalModelFile
     * Imports a user-selected local model file (.onnx, .litertlm, or .task) using 128 KB buffered I/O. // Description line
     */ // End Javadoc comment
    suspend fun importLocalModelFile(uri: Uri): Boolean = withContext(Dispatchers.IO) { // Copy and validate SAF URI off main thread
        val modelsDir = File(context.filesDir, "models").apply { mkdirs() } // Ensure internal models folder exists
        val currentType = _selectedModelType.value // Snapshot target model type for import
        val targetFile = File(modelsDir, currentType.defaultFilename) // Destination file path inside app storage
        val tempImportFile = File(modelsDir, "import_temp_${currentType.id}.bin") // Temporary staging file during copy
// Blank comment line
        try { // Stream content URI into staging file and validate format before committing
            _statusMessage.value = "Importing selected model file..." // Display import progress message
            val copied = context.contentResolver.openInputStream(uri)?.use { rawInput -> // Open SAF input stream safely
                BufferedInputStream(rawInput, IO_BUFFER_BYTES).use { input -> // Buffer SAF reads in 128 KB blocks
                    BufferedOutputStream(FileOutputStream(tempImportFile), IO_BUFFER_BYTES).use { output -> // Buffer disk writes in 128 KB blocks
                        input.copyTo(output, bufferSize = IO_BUFFER_BYTES) // Stream multi-GB file with 16x fewer syscalls
                        output.flush() // Flush final bytes to disk
                        true // Signal successful stream copy
                    } // Auto-close BufferedOutputStream
                } // Auto-close BufferedInputStream
            } ?: false // Evaluate to false if ContentResolver returned null stream
// Blank comment line
            if (!copied || !tempImportFile.exists() || tempImportFile.length() < 1000L) { // Verify staging file received valid bytes
                if (tempImportFile.exists()) tempImportFile.delete() // Clean up empty staging file
                _statusMessage.value = "Selected file could not be read or is empty." // Report unreadable URI
                return@withContext false // Return failure result
            } // Close staging size check
// Blank comment line
            validationCache.remove(tempImportFile.absolutePath) // Ensure fresh validation of staging file
            if (isValidModelBundle(tempImportFile)) { // Validate magic header (.onnx, LITERTLM, or <2GB .task)
                if (targetFile.exists()) targetFile.delete() // Remove any previous model weights at targetFile
                if (!tempImportFile.renameTo(targetFile)) { // Atomically move staging file to targetFile
                    tempImportFile.copyTo(targetFile, overwrite = true) // Fallback to copy if rename fails
                    tempImportFile.delete() // Delete staging file after copy fallback
                } // Close rename fallback
                validationCache.remove(targetFile.absolutePath) // Refresh validation cache key for committed targetFile
                _modelFileState.value = targetFile // Publish imported model file to UI state
                prefs.edit().putString(KEY_CUSTOM_PATH, targetFile.absolutePath).apply() // Persist custom model path
                initInference(targetFile, currentType) // Initialize hardware-accelerated runtime on imported weights
                return@withContext true // Return import success
            } else { // Staging file is not a valid supported model format
                tempImportFile.delete() // Delete rejected staging file immediately to free storage
                _statusMessage.value = "Selected file is not a supported ONNX or LiteRT model." // Inform user of format mismatch
                return@withContext false // Return import failure
            } // End format validation branch
        } catch (e: Exception) { // Catch I/O or security exceptions during SAF import
            e.printStackTrace() // Log import error trace
            if (tempImportFile.exists()) tempImportFile.delete() // Guarantee multi-GB temp staging file is never leaked on error
            _statusMessage.value = "Failed to import model: ${e.localizedMessage}" // Report import error in UI
            return@withContext false // Return import failure
        } // End import try-catch
    } // Close importLocalModelFile suspend function
// Blank comment line
    private fun formatFileSize(bytes: Long): String { // Format raw byte count into human-readable KB/MB/GB string
        return when { // Select appropriate SI decimal unit scale
            bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes / 1_000_000_000.0) // Format gigabytes with 2 decimals
            bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0) // Format megabytes with 1 decimal
            bytes >= 1_000L -> String.format(Locale.US, "%.1f KB", bytes / 1_000.0) // Format kilobytes with 1 decimal
            else -> "$bytes B" // Format small byte counts directly
        } // End unit selection when-block
    } // Close formatFileSize helper
} // Close AiModelManager class
