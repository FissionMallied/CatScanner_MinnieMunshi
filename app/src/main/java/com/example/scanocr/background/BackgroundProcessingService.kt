package com.example.scanocr.background // Declare package for background document processing foreground service

import android.app.NotificationChannel // Create system notification channels for Android 8.0+ (API 26+)
import android.app.NotificationManager // Interface with Android system notification service
import android.app.PendingIntent // Create pending intents allowing user to return to MainActivity from notification
import android.app.Service // Android base Service component for background execution
import android.content.Context // Android context for system services, intents, and file operations
import android.content.Intent // Intent for component communication and action dispatch
import android.content.pm.ServiceInfo // Foreground service type flags for Android 10+ (API 29+) and Android 14+ (API 34+)
import android.os.Build // Inspect runtime Android OS API level
import android.os.IBinder // Service binding interface (unused for started service)
import androidx.core.app.NotificationCompat // Build backwards-compatible notifications across all Android versions
import com.example.scanocr.DocumentImportService // Import offline PDF/DOCX rendering and parsing service
import com.example.scanocr.MainActivity // Main application activity launched on notification tap
import com.example.scanocr.PdfGenerationService // Import PDF and DOCX generation service
import com.example.scanocr.R // Reference vector drawable resources for notification icons
import com.example.scanocr.SupportedTranslationLanguage // Reference supported Google ML Kit target translation languages
import com.example.scanocr.TranslationOutcome // Sealed result model representing translation outcomes
import com.example.scanocr.TranslationService // Import offline Google ML Kit document translation service
import kotlinx.coroutines.CancellationException // Distinguish user-triggered cancellation from task errors
import kotlinx.coroutines.CoroutineScope // Define coroutine scope tied to service lifecycle
import kotlinx.coroutines.Dispatchers // IO dispatcher for non-blocking file, OCR, and translation operations
import kotlinx.coroutines.Job // Track per-task coroutine Job handles for targeted task cancellation
import kotlinx.coroutines.SupervisorJob // Prevent one child task failure from cancelling sibling background tasks
import kotlinx.coroutines.cancel // Cleanly cancel coroutine scope on service destruction
import kotlinx.coroutines.ensureActive // Cooperatively halt work when cancelled
import kotlinx.coroutines.launch // Launch background processing coroutines
import java.io.File // Represent target document files on filesystem
import java.util.concurrent.ConcurrentHashMap // Thread-safe map of taskId -> active coroutine Job
import java.util.concurrent.atomic.AtomicInteger // Track overlapping background jobs before stopping foreground service

class BackgroundProcessingService : Service() { // Foreground Service executing long-running OCR, translation, and conversion tasks

    companion object { // Define intent action constants, extra keys, and notification parameters
        const val ACTION_START_OCR = "com.example.scanocr.action.START_OCR" // Action to start background OCR
        const val ACTION_START_TRANSLATION = "com.example.scanocr.action.START_TRANSLATION" // Action to start background translation
        const val ACTION_START_CONVERSION = "com.example.scanocr.action.START_CONVERSION" // Action to convert PDF to DOCX in background
        const val ACTION_CANCEL_TASK = "com.example.scanocr.action.CANCEL_TASK" // Action to cancel a specific running background task
        const val ACTION_CANCEL_ALL_TASKS = "com.example.scanocr.action.CANCEL_ALL_TASKS" // Action to cancel all running background tasks
        const val ACTION_RUN_OPTION1_GPU_BENCH = "com.example.scanocr.action.RUN_OPTION1_GPU_BENCH" // Debug-only foreground Mali GPU benchmark

        const val EXTRA_FILE_PATH = "extra_file_path" // Extra key for target document file absolute path
        const val EXTRA_EXPORT_DOCX = "extra_export_docx" // Extra key indicating whether OCR should also produce DOCX
        const val EXTRA_TARGET_LANG = "extra_target_lang" // Extra key for target translation language enum name
        const val EXTRA_TASK_ID = "extra_task_id" // Extra key for correlating task identifier
        const val EXTRA_BENCH_MODELS = "extra_bench_models" // Comma-separated AI model IDs for Option 1 GPU benchmark

        private const val CHANNEL_ID = "scanocr_bg_tasks_channel" // Notification channel ID for background processing
        private const val NOTIFICATION_ID = 2001 // Sticky foreground notification ID
        private const val COMPLETION_NOTIFICATION_ID = 2002 // Ephemeral completion notification ID
        private const val CANCEL_PENDING_INTENT_REQ = 2010 // Base PendingIntent request code for notification Cancel action
    } // End of companion object

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO) // Coroutine scope running on background IO thread
    private val activeJobCount = AtomicInteger(0) // Prevent one finishing job from killing a concurrent background job
    private val runningJobs = ConcurrentHashMap<String, Job>() // Track active Job by taskId for surgical user cancellation
    @Volatile
    private var lastNotifiedTaskId: String? = null // Track taskId shown on foreground notification for Cancel button targeting
    private lateinit var notificationManager: NotificationManager // NotificationManager system service reference
    private lateinit var importService: DocumentImportService // Reusable document and image import service
    private lateinit var pdfService: PdfGenerationService // Reusable PDF and DOCX generation service
    private lateinit var translationService: TranslationService // Reusable Google ML Kit translation service

    override fun onCreate() { // Initialize system services, notification channel, OpenCV conditioning, and document engines
        super.onCreate() // Invoke superclass onCreate
        try { com.example.scanocr.ImageProcessor() } catch (_: Throwable) {} // Ensure OpenCV conditioning is initialized even if started before MainActivity
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager // Acquire NotificationManager
        importService = DocumentImportService(this) // Initialize offline import service
        pdfService = PdfGenerationService(this) // Initialize PDF and DOCX generation service
        translationService = TranslationService(this) // Initialize Google ML Kit translation service
        createNotificationChannel() // Ensure notification channel is registered with Android OS
    } // End of onCreate

    override fun onBind(intent: Intent?): IBinder? = null // Started service does not provide IPC binding

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { // Dispatch background action requested by intent
        if (intent == null) { // Guard against null intents delivered on process recreation
            if (activeJobCount.get() <= 0) stopSelf()
            return START_NOT_STICKY // Do not recreate empty service
        } // End null intent check

        // Handle user-triggered cancellation from UI or Android notification Cancel action button
        when (intent.action) {
            ACTION_CANCEL_TASK -> {
                val targetId = intent.getStringExtra(EXTRA_TASK_ID) ?: lastNotifiedTaskId
                if (!targetId.isNullOrBlank()) {
                    cancelRunningJobById(targetId)
                } else {
                    cancelAllRunningJobs()
                }
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ALL_TASKS -> {
                cancelAllRunningJobs()
                return START_NOT_STICKY
            }
        }

        // Debug-only foreground Option 1 Mali GPU benchmark (prevents Samsung FreecessController from freezing process on screen-off)
        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable && intent.action == ACTION_RUN_OPTION1_GPU_BENCH) {
            val modelsArg = intent.getStringExtra(EXTRA_BENCH_MODELS)
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("qwen2_vl_2b", "qwen3_5_0_8b_vl")
            startForegroundWithNotification("ScanOCR GPU Benchmark", "Running Option 1 Mali GPU vs CPU benchmark...")
            activeJobCount.incrementAndGet()
            serviceScope.launch {
                try {
                    com.example.scanocr.ai.Option1GpuBenchmarkRunner.runAndWriteReport(applicationContext, modelsArg)
                } catch (e: Throwable) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    android.util.Log.e("ScanOCR_GpuBench", "Option 1 foreground benchmark failed", e)
                } finally {
                    finishBackgroundJob()
                }
            }
            return START_NOT_STICKY
        }

        val filePath = intent.getStringExtra(EXTRA_FILE_PATH) // Extract target file absolute path
        val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: "task_${System.currentTimeMillis()}" // Extract or generate task ID
        if (filePath.isNullOrBlank()) { // Ensure target file path is valid
            stopSelf() // Abort if missing target file path
            return START_NOT_STICKY // Do not restart without payload
        } // End file path check

        val file = File(filePath) // Wrap path in File object
        if (!file.exists()) { // Verify target file exists on disk
            stopSelf() // Abort if target file does not exist
            return START_NOT_STICKY // Do not restart without file
        } // End file existence check

        // Promote service to foreground immediately with initial placeholder notification (with Cancel action)
        lastNotifiedTaskId = taskId
        startForegroundWithNotification("ScanOCR Background Engine", "Initializing background task on ${file.name}...", taskId) // Start foreground

        when (intent.action) { // Branch according to requested background processing action
            ACTION_START_OCR -> { // Execute background OCR on document
                val exportDocx = intent.getBooleanExtra(EXTRA_EXPORT_DOCX, true) // Read DOCX export preference
                processOcrInBackground(file, exportDocx, taskId) // Launch background OCR coroutine
            } // End ACTION_START_OCR
            ACTION_START_CONVERSION -> { // Execute background PDF to DOCX conversion
                processConversionInBackground(file, taskId) // Launch background PDF to DOCX coroutine
            } // End ACTION_START_CONVERSION
            ACTION_START_TRANSLATION -> { // Execute background Google ML Kit translation
                val langName = intent.getStringExtra(EXTRA_TARGET_LANG) ?: SupportedTranslationLanguage.ENGLISH.name // Read target language name
                val targetLang = try { // Parse language enum safely
                    SupportedTranslationLanguage.valueOf(langName) // Resolve enum constant
                } catch (_: Exception) { // Fall back to English on invalid name
                    SupportedTranslationLanguage.ENGLISH // Default target
                } // End language resolution
                processTranslationInBackground(file, targetLang, taskId) // Launch background translation coroutine
            } // End ACTION_START_TRANSLATION
            else -> stopSelf() // Stop service on unrecognized action
        } // End action branch

        return START_NOT_STICKY // Do not auto-restart if terminated by OS
    } // End of onStartCommand

    private fun cancelRunningJobById(taskId: String) {
        BackgroundProcessingManager.markTaskCancelled(taskId, "Cancelled by user")
        val job = runningJobs.remove(taskId)
        job?.cancel(CancellationException("Cancelled by user"))
        if (runningJobs.isEmpty() && activeJobCount.get() <= 0) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            stopSelf()
        } else {
            val remainingId = runningJobs.keys.firstOrNull()
            if (remainingId != null) {
                lastNotifiedTaskId = remainingId
                val remainingTask = BackgroundProcessingManager.activeTasks.value.firstOrNull { it.id == remainingId }
                if (remainingTask != null) {
                    updateNotification(
                        title = "ScanOCR: ${remainingTask.type.displayName}",
                        message = remainingTask.statusMessage,
                        current = remainingTask.currentPage,
                        total = remainingTask.totalPages,
                        isIndeterminate = remainingTask.totalPages <= 0,
                        taskId = remainingId
                    )
                }
            }
        }
    }

    private fun cancelAllRunningJobs() {
        val ids = runningJobs.keys.toList()
        for (id in ids) {
            BackgroundProcessingManager.markTaskCancelled(id, "Cancelled by user")
            runningJobs.remove(id)?.cancel(CancellationException("Cancelled by user"))
        }
        if (activeJobCount.get() <= 0) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            stopSelf()
        }
    }

    private fun finishBackgroundJob(taskId: String? = null) {
        if (taskId != null) {
            runningJobs.remove(taskId)
            BackgroundProcessingManager.unregisterCancelHandler(taskId)
        }
        if (activeJobCount.decrementAndGet() <= 0) {
            activeJobCount.set(0)
            lastNotifiedTaskId = null
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
            stopSelf()
        } else {
            val nextId = runningJobs.keys.firstOrNull()
            if (nextId != null) {
                lastNotifiedTaskId = nextId
            }
        }
    }

    private fun processOcrInBackground(file: File, exportDocx: Boolean, taskId: String) { // Run multi-pass OCR on Dispatchers.IO
        activeJobCount.incrementAndGet()
        val job = serviceScope.launch { // Launch background OCR coroutine
            try { // Guard OCR execution against exceptions & native/memory errors
                coroutineContext.ensureActive()
                updateNotification("ScanOCR: Background OCR", "Reading pages from ${file.name}...", 0, 0, true, taskId) // Update status
                BackgroundProcessingManager.updateTask( // Publish live task state to UI
                    BackgroundProcessingTask( // Construct OCR task state
                        id = taskId, // Task identifier
                        type = BackgroundTaskType.OCR, // Task type
                        documentName = file.name, // Target file
                        statusMessage = "Reading pages from ${file.name}..." // Status caption
                    ) // End task state
                ) // End updateTask

                val isPdf = DocumentImportService.isPdfFile(file) // Detect PDF via extension OR %PDF- magic bytes
                val pages = if (isPdf) { // Render and OCR PDF pages
                    importService.importPdfForOcr(file) { current, total -> // Receive live per-page OCR progress
                        val msg = "Running OCR on page $current of $total: ${file.name}" // Format progress string
                        updateNotification("ScanOCR: Background OCR", msg, current, total, false, taskId) // Update notification on phone
                        BackgroundProcessingManager.updateTask( // Update UI state
                            BackgroundProcessingTask( // Construct active page task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.OCR, // Task type
                                documentName = file.name, // Target file
                                currentPage = current, // Current page index
                                totalPages = total, // Total page count
                                statusMessage = msg // Live progress caption
                            ) // End task construction
                        ) // End updateTask
                    } // End importPdfForOcr
                } else { // Parse and OCR DOCX pages
                    importService.importDocxForOcr(file) { current, total -> // Receive per-page progress
                        val msg = "Extracting & OCRing page $current of $total: ${file.name}" // Format progress string
                        updateNotification("ScanOCR: Background OCR", msg, current, total, false, taskId) // Update phone notification
                        BackgroundProcessingManager.updateTask( // Update UI state
                            BackgroundProcessingTask( // Construct active page task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.OCR, // Task type
                                documentName = file.name, // Target file
                                currentPage = current, // Current page index
                                totalPages = total, // Total page count
                                statusMessage = msg // Live progress caption
                            ) // End task construction
                        ) // End updateTask
                    } // End importDocxForOcr
                } // End PDF vs DOCX branch

                coroutineContext.ensureActive()
                if (pages.isEmpty()) { // Check if pages could not be extracted
                    val detail = importService.lastImportError?.let { " ($it)" }.orEmpty()
                    val errMsg = "Could not process ${file.name}$detail" // Surface exact diagnostic reason instead of generic failure
                    notifyTaskFailed("ScanOCR: OCR Incomplete", errMsg) // Show failure notification on phone
                    BackgroundProcessingManager.updateTask( // Update UI with error
                        BackgroundProcessingTask( // Construct error task
                            id = taskId, // Task ID
                            type = BackgroundTaskType.OCR, // Task type
                            documentName = file.name, // Target file
                            statusMessage = errMsg, // Error status
                            isError = true, // Mark error flag
                            errorMessage = errMsg // Attach message
                        ) // End error task
                    ) // End updateTask
                } else { // Save OCR output as editable Word .docx only (no duplicate PDF)
                    updateNotification("ScanOCR: Background OCR", "Saving editable Word .docx document...", 0, 0, true, taskId) // Update saving status
                    val cleanBase = file.nameWithoutExtension.removeSuffix("_OCR") // Strip previous OCR suffix
                    val outputBaseName = "${cleanBase}_OCR" // Target output base filename
                    val savedDocx = pdfService.saveDocxToDocuments(pages, customName = outputBaseName) // Save editable Word .docx only
                    if (savedDocx == null || !savedDocx.exists() || savedDocx.length() == 0L) {
                        val saveErr = pdfService.lastSaveError?.let { " ($it)" }.orEmpty()
                        val errMsg = "Could not save Word .docx for ${file.name}$saveErr"
                        notifyTaskFailed("ScanOCR: Save Failed", errMsg)
                        BackgroundProcessingManager.updateTask(
                            BackgroundProcessingTask(
                                id = taskId,
                                type = BackgroundTaskType.OCR,
                                documentName = file.name,
                                statusMessage = errMsg,
                                isError = true,
                                errorMessage = errMsg
                            )
                        )
                    } else {
                        val finalTargetName = savedDocx.name // Verified written Word filename
                        val successMsg = "OCR Complete! Saved $finalTargetName in Documents/ScanOCR" // Format success message
                        notifyTaskCompleted("ScanOCR: OCR Complete", successMsg) // Show completion notification on phone
                        BackgroundProcessingManager.updateTask( // Update UI with completion
                            BackgroundProcessingTask( // Construct completed task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.OCR, // Task type
                                documentName = file.name, // Target file
                                targetFileName = finalTargetName, // Output file
                                currentPage = pages.size,
                                totalPages = pages.size,
                                statusMessage = successMsg, // Success status
                                isCompleted = true // Mark completed
                            ) // End completed task
                        ) // End updateTask
                    }
                } // End pages empty check
            } catch (e: CancellationException) { // Clean cooperative cancellation without posting error notification
                BackgroundProcessingManager.markTaskCancelled(taskId, "Background OCR cancelled by user")
                throw e
            } catch (e: Throwable) { // Catch Exception AND Error (e.g., OOM/native) so task never hangs forever
                e.printStackTrace() // Log stack trace
                val detail = e.localizedMessage ?: e.javaClass.simpleName
                val errMsg = "Background OCR failed: $detail" // Format error string
                notifyTaskFailed("ScanOCR: OCR Error", errMsg) // Post error notification
                BackgroundProcessingManager.updateTask( // Update UI with error state
                    BackgroundProcessingTask( // Construct error task
                        id = taskId, // Task ID
                        type = BackgroundTaskType.OCR, // Task type
                        documentName = file.name, // Target file
                        statusMessage = errMsg, // Error message
                        isError = true, // Mark error
                        errorMessage = errMsg // Set error description
                    ) // End error task
                ) // End updateTask
            } finally { // Stop foreground service once last task completes
                finishBackgroundJob(taskId)
            } // End try-catch-finally
        } // End serviceScope.launch
        runningJobs[taskId] = job
        BackgroundProcessingManager.registerCancelHandler(taskId) { job.cancel(CancellationException("Cancelled by user")) }
    } // End of processOcrInBackground method

    private fun processConversionInBackground(file: File, taskId: String) { // Convert PDF to editable Word DOCX in background
        activeJobCount.incrementAndGet()
        val job = serviceScope.launch { // Launch background conversion coroutine
            try { // Guard conversion execution against exceptions & errors
                coroutineContext.ensureActive()
                updateNotification("ScanOCR: PDF to DOCX", "Converting ${file.name} to Word .docx...", 0, 0, true, taskId) // Initial notification
                BackgroundProcessingManager.updateTask( // Update UI state
                    BackgroundProcessingTask( // Construct conversion task
                        id = taskId, // Task ID
                        type = BackgroundTaskType.PDF_TO_DOCX, // Task type
                        documentName = file.name, // Source PDF
                        statusMessage = "Rasterizing and reconstructing Word layout from ${file.name}..." // Status message
                    ) // End task construction
                ) // End updateTask

                val pages = importService.importPdfForOcr(file) { current, total -> // Render PDF pages and reconstruct layout
                    val msg = "Converting PDF page $current of $total to Word layout..." // Format progress string
                    updateNotification("ScanOCR: PDF to DOCX", msg, current, total, false, taskId) // Update notification on phone
                    BackgroundProcessingManager.updateTask( // Update UI state
                        BackgroundProcessingTask( // Construct active page task
                            id = taskId, // Task ID
                            type = BackgroundTaskType.PDF_TO_DOCX, // Task type
                            documentName = file.name, // Source PDF
                            currentPage = current, // Current page index
                            totalPages = total, // Total page count
                            statusMessage = msg // Live progress caption
                        ) // End task construction
                    ) // End updateTask
                } // End importPdfForOcr

                coroutineContext.ensureActive()
                if (pages.isEmpty()) { // Verify pages were extracted
                    val errMsg = "Could not extract pages from PDF: ${file.name}" // Format error string
                    notifyTaskFailed("ScanOCR: Conversion Incomplete", errMsg) // Post failure notification
                    BackgroundProcessingManager.updateTask( // Update UI with error
                        BackgroundProcessingTask( // Construct error task
                            id = taskId, // Task ID
                            type = BackgroundTaskType.PDF_TO_DOCX, // Task type
                            documentName = file.name, // Source PDF
                            statusMessage = errMsg, // Error status
                            isError = true, // Mark error
                            errorMessage = errMsg // Attach message
                        ) // End error task
                    ) // End updateTask
                } else { // Save converted DOCX document
                    updateNotification("ScanOCR: PDF to DOCX", "Writing formatted Word .docx to Documents/ScanOCR...", 0, 0, true, taskId) // Update status
                    val cleanBase = file.nameWithoutExtension.removeSuffix("_Converted") // Strip prior converted suffix
                    val outputBaseName = "${cleanBase}_Converted" // Target output DOCX filename base
                    val savedDocx = pdfService.saveDocxToDocuments(pages, customName = outputBaseName) // Save formatted DOCX file
                    if (savedDocx == null || !savedDocx.exists() || savedDocx.length() == 0L) {
                        val saveErr = pdfService.lastSaveError?.let { " ($it)" }.orEmpty()
                        val errMsg = "Could not save converted Word .docx for ${file.name}$saveErr"
                        notifyTaskFailed("ScanOCR: Save Failed", errMsg)
                        BackgroundProcessingManager.updateTask(
                            BackgroundProcessingTask(
                                id = taskId,
                                type = BackgroundTaskType.PDF_TO_DOCX,
                                documentName = file.name,
                                statusMessage = errMsg,
                                isError = true,
                                errorMessage = errMsg
                            )
                        )
                    } else {
                        val savedFileName = savedDocx.name // Verified written DOCX filename
                        val successMsg = "Conversion Complete! Saved $savedFileName in Documents/ScanOCR" // Format success message
                        notifyTaskCompleted("ScanOCR: PDF to DOCX Complete", successMsg) // Post completion notification
                        BackgroundProcessingManager.updateTask( // Update UI with completion
                            BackgroundProcessingTask( // Construct completed task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.PDF_TO_DOCX, // Task type
                                documentName = file.name, // Source PDF
                                targetFileName = savedFileName, // Output DOCX
                                currentPage = pages.size,
                                totalPages = pages.size,
                                statusMessage = successMsg, // Success status
                                isCompleted = true // Mark completed
                            ) // End completed task
                        ) // End updateTask
                    }
                } // End pages empty check
            } catch (e: CancellationException) {
                BackgroundProcessingManager.markTaskCancelled(taskId, "PDF to Word conversion cancelled by user")
                throw e
            } catch (e: Throwable) { // Catch Exception AND Error so conversion task never stays stuck forever
                e.printStackTrace() // Log stack trace
                val detail = e.localizedMessage ?: e.javaClass.simpleName
                val errMsg = "PDF to DOCX conversion failed: $detail" // Format error string
                notifyTaskFailed("ScanOCR: Conversion Error", errMsg) // Post error notification
                BackgroundProcessingManager.updateTask( // Update UI with error state
                    BackgroundProcessingTask( // Construct error task
                        id = taskId, // Task ID
                        type = BackgroundTaskType.PDF_TO_DOCX, // Task type
                        documentName = file.name, // Source PDF
                        statusMessage = errMsg, // Error status
                        isError = true, // Mark error
                        errorMessage = errMsg // Attach message
                    ) // End error task
                ) // End updateTask
            } finally { // Stop foreground service once last job finishes
                finishBackgroundJob(taskId)
            } // End try-catch-finally
        } // End serviceScope.launch
        runningJobs[taskId] = job
        BackgroundProcessingManager.registerCancelHandler(taskId) { job.cancel(CancellationException("Cancelled by user")) }
    } // End of processConversionInBackground method

    private fun processTranslationInBackground(file: File, targetLang: SupportedTranslationLanguage, taskId: String) { // Run translation in background
        activeJobCount.incrementAndGet()
        val job = serviceScope.launch { // Launch background translation coroutine
            try { // Guard translation execution against exceptions & errors
                coroutineContext.ensureActive()
                val initialMsg = "Translating ${file.name} to ${targetLang.displayName} (100% Google ML Kit)..." // Format status message
                updateNotification("ScanOCR: Document Translation", initialMsg, 0, 0, true, taskId) // Post initial notification
                BackgroundProcessingManager.updateTask( // Update UI state
                    BackgroundProcessingTask( // Construct translation task
                        id = taskId, // Task ID
                        type = BackgroundTaskType.TRANSLATION, // Task type
                        documentName = file.name, // Target file
                        statusMessage = initialMsg // Status message
                    ) // End task construction
                ) // End updateTask

                val outcome = translationService.translateDocument(file, targetLang) // Perform offline Google ML Kit translation
                coroutineContext.ensureActive()
                when (outcome) { // Handle structured translation outcome
                    is TranslationOutcome.Success -> { // Translation completed successfully
                        val successMsg = "Translated to ${outcome.targetLanguage.displayName}! Saved ${outcome.file.name}" // Format success message
                        notifyTaskCompleted("ScanOCR: Translation Complete", successMsg) // Post completion notification
                        BackgroundProcessingManager.updateTask( // Update UI state
                            BackgroundProcessingTask( // Construct completed task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.TRANSLATION, // Task type
                                documentName = file.name, // Target file
                                targetFileName = outcome.file.name, // Saved filename
                                statusMessage = successMsg, // Success message
                                isCompleted = true // Mark completed
                            ) // End completed task
                        ) // End updateTask
                    } // End Success
                    is TranslationOutcome.AlreadyEnglish -> { // Source was already in English
                        notifyTaskCompleted("ScanOCR: Notice", outcome.message) // Post notice notification
                        BackgroundProcessingManager.updateTask( // Update UI state
                            BackgroundProcessingTask( // Construct notice task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.TRANSLATION, // Task type
                                documentName = file.name, // Target file
                                statusMessage = outcome.message, // Notice message
                                isCompleted = true // Mark completed
                            ) // End notice task
                        ) // End updateTask
                    } // End AlreadyEnglish
                    is TranslationOutcome.Error -> { // Translation encountered an error
                        notifyTaskFailed("ScanOCR: Translation Failed", outcome.message) // Post error notification
                        BackgroundProcessingManager.updateTask( // Update UI state
                            BackgroundProcessingTask( // Construct error task
                                id = taskId, // Task ID
                                type = BackgroundTaskType.TRANSLATION, // Task type
                                documentName = file.name, // Target file
                                statusMessage = outcome.message, // Error message
                                isError = true, // Mark error
                                errorMessage = outcome.message // Attach error message
                            ) // End error task
                        ) // End updateTask
                    } // End Error
                } // End outcome when block
            } catch (e: CancellationException) {
                BackgroundProcessingManager.markTaskCancelled(taskId, "Translation cancelled by user")
                throw e
            } catch (e: Throwable) { // Catch Exception AND Error so translation task never stays stuck forever
                e.printStackTrace() // Log stack trace
                val detail = e.localizedMessage ?: e.javaClass.simpleName
                val errMsg = "Background translation failed: $detail" // Format error string
                notifyTaskFailed("ScanOCR: Translation Error", errMsg) // Post error notification
                BackgroundProcessingManager.updateTask( // Update UI with error state
                    BackgroundProcessingTask( // Construct error task
                        id = taskId, // Task ID
                        type = BackgroundTaskType.TRANSLATION, // Task type
                        documentName = file.name, // Target file
                        statusMessage = errMsg, // Error message
                        isError = true, // Mark error
                        errorMessage = errMsg // Attach error message
                    ) // End error task
                ) // End updateTask
            } finally { // Stop foreground service once last job finishes
                finishBackgroundJob(taskId)
            } // End try-catch-finally
        } // End serviceScope.launch
        runningJobs[taskId] = job
        BackgroundProcessingManager.registerCancelHandler(taskId) { job.cancel(CancellationException("Cancelled by user")) }
    } // End of processTranslationInBackground method

    private fun startForegroundWithNotification(title: String, message: String, taskId: String? = null) { // Start foreground with initial notification
        val notification = buildProgressNotification(title, message, 0, 0, true, taskId) // Build indeterminate notification with Cancel button
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) { // Android 10+ (API 29+) requires foreground service type flag
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) // Start with dataSync type
        } else { // Legacy Android versions
            startForeground(NOTIFICATION_ID, notification) // Start standard foreground
        } // End API version check
    } // End of startForegroundWithNotification method

    private fun updateNotification(title: String, message: String, current: Int, total: Int, isIndeterminate: Boolean = false, taskId: String? = null) { // Update ongoing notification
        if (taskId != null) lastNotifiedTaskId = taskId
        val notification = buildProgressNotification(title, message, current, total, isIndeterminate, taskId ?: lastNotifiedTaskId) // Build updated notification
        notificationManager.notify(NOTIFICATION_ID, notification) // Post notification update to system notification shade
    } // End of updateNotification method

    private fun buildProgressNotification( // Construct ongoing NotificationCompat with progress bar, tap-to-open, and Cancel action
        title: String, // Notification title heading
        message: String, // Detailed status text
        current: Int, // Current progress count
        total: Int, // Maximum progress count
        isIndeterminate: Boolean, // Whether progress is indeterminate
        taskId: String? = null // Active taskId targeted by the Cancel action button
    ) = NotificationCompat.Builder(this, CHANNEL_ID) // Initialize builder with channel ID
        .setSmallIcon(R.drawable.ic_picture_as_pdf) // Set PDF/document vector icon
        .setContentTitle(title) // Set title heading
        .setContentText(message) // Set status description text
        .setStyle(NotificationCompat.BigTextStyle().bigText(message)) // Support multi-line status text in expanded view
        .setProgress(if (isIndeterminate) 0 else total, if (isIndeterminate) 0 else current, isIndeterminate) // Set animated progress bar
        .setOngoing(true) // Keep notification sticky so user cannot swipe it away while processing
        .setOnlyAlertOnce(true) // Prevent repeated audible alerts on every page progress tick
        .setContentIntent(createOpenAppPendingIntent()) // Return to MainActivity when user taps notification
        .addAction(0, "Cancel", createCancelTaskPendingIntent(taskId)) // Allow instant cooperative cancellation straight from notification tray!
        .build() // Build immutable Notification object

    private fun createCancelTaskPendingIntent(taskId: String?): PendingIntent {
        val intent = Intent(this, BackgroundProcessingService::class.java).apply {
            action = if (taskId != null) ACTION_CANCEL_TASK else ACTION_CANCEL_ALL_TASKS
            if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getService(this, CANCEL_PENDING_INTENT_REQ, intent, flags)
    }

    private fun notifyTaskCompleted(title: String, message: String) { // Post completion notification to system tray
        val notification = NotificationCompat.Builder(this, CHANNEL_ID) // Initialize builder
            .setSmallIcon(R.drawable.ic_picture_as_pdf) // Vector icon
            .setContentTitle(title) // Title
            .setContentText(message) // Message
            .setStyle(NotificationCompat.BigTextStyle().bigText(message)) // Expandable text
            .setAutoCancel(true) // Automatically dismiss when tapped
            .setContentIntent(createOpenAppPendingIntent()) // Return to app on tap
            .build() // Build notification
        notificationManager.notify(COMPLETION_NOTIFICATION_ID, notification) // Post completion notification
    } // End of notifyTaskCompleted method

    private fun notifyTaskFailed(title: String, message: String) { // Post failure notification to system tray
        val notification = NotificationCompat.Builder(this, CHANNEL_ID) // Initialize builder
            .setSmallIcon(R.drawable.ic_delete) // Error/delete icon
            .setContentTitle(title) // Title
            .setContentText(message) // Message
            .setStyle(NotificationCompat.BigTextStyle().bigText(message)) // Expandable text
            .setAutoCancel(true) // Automatically dismiss when tapped
            .setContentIntent(createOpenAppPendingIntent()) // Return to app on tap
            .build() // Build notification
        notificationManager.notify(COMPLETION_NOTIFICATION_ID, notification) // Post error notification
    } // End of notifyTaskFailed method

    private fun createOpenAppPendingIntent(): PendingIntent { // Create PendingIntent opening MainActivity -> Saved Documents
        val intent = Intent(this, MainActivity::class.java).apply { // Explicit intent to MainActivity
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_SAVED_DOCUMENTS, true) // Jump straight to Saved Documents static activity view
        } // End intent configuration
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) { // Android 6.0+ requires IMMUTABLE flag
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE // Immutable pending intent
        } else { // Legacy Android
            PendingIntent.FLAG_UPDATE_CURRENT // Mutable pending intent
        } // End flags check
        return PendingIntent.getActivity(this, 0, intent, flags) // Return constructed PendingIntent
    } // End of createOpenAppPendingIntent method

    private fun createNotificationChannel() { // Register background processing NotificationChannel on Android 8.0+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) { // Channel required for Android 8.0+ (API 26+)
            val channel = NotificationChannel( // Construct NotificationChannel
                CHANNEL_ID, // Channel ID
                "ScanOCR Background Processing", // Human-readable channel name shown in Android settings
                NotificationManager.IMPORTANCE_LOW // Low importance so background page ticks never ring or vibrate
            ).apply { // Configure channel description
                description = "Live progress notifications for background OCR, translation, and PDF-to-Word conversions." // Description
            } // End channel configuration
            notificationManager.createNotificationChannel(channel) // Register channel with system
        } // End API 26+ check
    } // End of createNotificationChannel method

    override fun onDestroy() { // Clean up coroutine scope and native resources on service destruction
        super.onDestroy() // Invoke superclass onDestroy
        serviceScope.cancel() // Cancel all running coroutines
        importService.close() // Release native OCR recognizers
        translationService.close() // Release native ML Kit translation clients
    } // End of onDestroy
} // End of BackgroundProcessingService class
