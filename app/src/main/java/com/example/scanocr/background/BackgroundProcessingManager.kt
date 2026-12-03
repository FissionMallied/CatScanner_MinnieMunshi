package com.example.scanocr.background // Declare package for background processing coordination and notification tracking

import android.content.Context // Provide Android Context for launching foreground service and querying system services
import android.content.Intent // Construct explicit intents to launch BackgroundProcessingService
import androidx.core.content.ContextCompat // Safely start foreground service across all Android API versions
import com.example.scanocr.SupportedTranslationLanguage // Reference supported Google ML Kit target translation languages
import kotlinx.coroutines.flow.MutableStateFlow // Hold reactive mutable state for active background processing tasks
import kotlinx.coroutines.flow.StateFlow // Expose read-only reactive state for Compose UI observers
import kotlinx.coroutines.flow.asStateFlow // Downcast MutableStateFlow to read-only StateFlow interface
import java.io.File // Represent target document files on local filesystem

enum class BackgroundTaskType(val displayName: String) { // Enumerate distinct document operations tracked in live UI
    OCR("Background OCR"), // OCR text recognition producing an editable Word .docx file
    TRANSLATION("Document Translation"), // Offline neural machine translation powered 100% by Google ML Kit
    PDF_TO_DOCX("PDF to Word Conversion"), // Document format conversion transforming PDF into editable Word .docx
    DOCUMENT_SAVE("Saving Document"), // Foreground scanned pages PDF/DOCX compilation
    IMPORT_OCR("Import & OCR") // Importing an external document and generating editable Word .docx
} // End of BackgroundTaskType enum

data class BackgroundProcessingTask( // Immutable snapshot describing active or recently completed document processing task
    val id: String, // Unique identifier for the task
    val type: BackgroundTaskType, // High-level operation category (OCR, Translation, PDF to DOCX, Save)
    val documentName: String, // Filename of the document being processed
    val targetFileName: String? = null, // Anticipated or final generated output filename
    val currentPage: Int = 0, // Current 1-based page index being processed
    val totalPages: Int = 0, // Total number of pages in the target document
    val statusMessage: String, // Human-readable status description displayed on phone notification and in-app banner
    val isCompleted: Boolean = false, // True if task finished successfully
    val isError: Boolean = false, // True if task terminated with an exception
    val errorMessage: String? = null, // Optional diagnostic error message if failed
    val updatedAtMs: Long = System.currentTimeMillis(), // Timestamp for ordering newest active tasks first
    val isCancelled: Boolean = false // True if task was cancelled by user
) {
    /** True while this task is actively running (neither completed, failed, nor cancelled). */
    val isRunning: Boolean
        get() = !isCompleted && !isError && !isCancelled
} // End of BackgroundProcessingTask data class

object BackgroundProcessingManager { // Thread-safe singleton coordinating live document tasks across all screens
    private val tasksLock = Any()
    private val cancelHandlers = mutableMapOf<String, () -> Unit>()
    private val cancelledTaskIds = mutableSetOf<String>()

    private val _activeTasks = MutableStateFlow<List<BackgroundProcessingTask>>(emptyList())
    /** All currently processing and recently completed/failed/cancelled document tasks. */
    val activeTasks: StateFlow<List<BackgroundProcessingTask>> = _activeTasks.asStateFlow()

    private val _activeTask = MutableStateFlow<BackgroundProcessingTask?>(null)
    /** Most recently updated document task (kept for backwards compatibility with GalleryScreen auto-refresh). */
    val activeTask: StateFlow<BackgroundProcessingTask?> = _activeTask.asStateFlow()

    fun updateTask(task: BackgroundProcessingTask?) {
        synchronized(tasksLock) {
            if (task == null) {
                _activeTask.value = null
                _activeTasks.value = emptyList()
                cancelHandlers.clear()
                cancelledTaskIds.clear()
                return
            }
            // Prevent stale in-flight progress callbacks from resurrecting a task the user already cancelled
            if (task.id in cancelledTaskIds && task.isRunning) {
                return
            }
            if (!task.isRunning) {
                cancelHandlers.remove(task.id)
            }
            if (task.isCancelled) {
                cancelledTaskIds.add(task.id)
            }
            val stamped = task.copy(updatedAtMs = System.currentTimeMillis())
            val current = _activeTasks.value.toMutableList()
            val idx = current.indexOfFirst { it.id == stamped.id }
            if (idx >= 0) {
                current[idx] = stamped
            } else {
                current.add(0, stamped)
            }
            // Keep all active running tasks plus at most 3 recent finished/cancelled cards so the panel stays uncluttered
            val running = current.filter { it.isRunning }
            val finished = current.filter { !it.isRunning }.sortedByDescending { it.updatedAtMs }.take(3)
            val merged = running + finished
            _activeTasks.value = merged
            _activeTask.value = stamped
        }
    }

    /** Registers an in-process cancellation callback (e.g. coroutine Job.cancel) for a foreground or service task. */
    fun registerCancelHandler(taskId: String, onCancel: () -> Unit) {
        synchronized(tasksLock) {
            if (taskId in cancelledTaskIds) {
                try { onCancel() } catch (_: Throwable) {}
            } else {
                cancelHandlers[taskId] = onCancel
            }
        }
    }

    /** Removes a previously registered cancellation callback once a task finishes. */
    fun unregisterCancelHandler(taskId: String) {
        synchronized(tasksLock) {
            cancelHandlers.remove(taskId)
        }
    }

    /** Returns true if [taskId] has been cancelled by the user. */
    fun isTaskCancelled(taskId: String): Boolean {
        synchronized(tasksLock) {
            return taskId in cancelledTaskIds
        }
    }

    /** Marks a task as cancelled in StateFlow without throwing if already terminal. */
    fun markTaskCancelled(taskId: String, reason: String = "Cancelled by user") {
        synchronized(tasksLock) {
            cancelledTaskIds.add(taskId)
            cancelHandlers.remove(taskId)
            val current = _activeTasks.value.toMutableList()
            val idx = current.indexOfFirst { it.id == taskId }
            if (idx >= 0) {
                val existing = current[idx]
                if (!existing.isCompleted) {
                    val updated = existing.copy(
                        statusMessage = reason,
                        isCompleted = false,
                        isError = false,
                        isCancelled = true,
                        updatedAtMs = System.currentTimeMillis()
                    )
                    current[idx] = updated
                    val running = current.filter { it.isRunning }
                    val finished = current.filter { !it.isRunning }.sortedByDescending { it.updatedAtMs }.take(3)
                    _activeTasks.value = running + finished
                    _activeTask.value = updated
                }
            }
        }
    }

    /**
     * Cancels a specific running document processing task cooperatively:
     * - Marks task as cancelled immediately so UI reflects the cancellation right away.
     * - Invokes any registered in-process cancel handler (foreground dialogs / save jobs / service jobs).
     * - Sends [BackgroundProcessingService.ACTION_CANCEL_TASK] when [context] is non-null.
     * Returns true if a running task matched [taskId].
     */
    fun cancelTask(context: Context?, taskId: String): Boolean {
        val handler: (() -> Unit)?
        val wasRunning: Boolean
        synchronized(tasksLock) {
            val existing = _activeTasks.value.firstOrNull { it.id == taskId }
            wasRunning = existing?.isRunning == true || cancelHandlers.containsKey(taskId)
            cancelledTaskIds.add(taskId)
            handler = cancelHandlers.remove(taskId)
        }
        markTaskCancelled(taskId, "Cancelled by user")
        try { handler?.invoke() } catch (_: Throwable) {}
        if (context != null) {
            try {
                val intent = Intent(context, BackgroundProcessingService::class.java).apply {
                    action = BackgroundProcessingService.ACTION_CANCEL_TASK
                    putExtra(BackgroundProcessingService.EXTRA_TASK_ID, taskId)
                }
                context.startService(intent)
            } catch (_: Throwable) {}
        }
        return wasRunning
    }

    /**
     * Cancels every currently running document task and notifies [BackgroundProcessingService].
     * Returns the number of running tasks cancelled.
     */
    fun cancelAllRunningTasks(context: Context?): Int {
        val runningIds: List<String>
        val handlers = mutableListOf<() -> Unit>()
        synchronized(tasksLock) {
            runningIds = _activeTasks.value.filter { it.isRunning }.map { it.id }
            for (id in runningIds) {
                cancelledTaskIds.add(id)
                cancelHandlers.remove(id)?.let { handlers.add(it) }
            }
            cancelHandlers.values.forEach { handlers.add(it) }
            cancelHandlers.clear()
        }
        for (id in runningIds) {
            markTaskCancelled(id, "Cancelled by user")
        }
        handlers.forEach { h -> try { h() } catch (_: Throwable) {} }
        if (context != null) {
            try {
                val intent = Intent(context, BackgroundProcessingService::class.java).apply {
                    action = BackgroundProcessingService.ACTION_CANCEL_ALL_TASKS
                }
                context.startService(intent)
            } catch (_: Throwable) {}
        }
        return runningIds.size
    }

    fun dismissTask(taskId: String) {
        synchronized(tasksLock) {
            val remaining = _activeTasks.value.filterNot { it.id == taskId }
            _activeTasks.value = remaining
            cancelHandlers.remove(taskId)
            if (_activeTask.value?.id == taskId) {
                _activeTask.value = remaining.firstOrNull()
            }
        }
    }

    fun clearCompletedTasks() {
        synchronized(tasksLock) {
            val stillRunning = _activeTasks.value.filter { it.isRunning }
            _activeTasks.value = stillRunning
            _activeTask.value = stillRunning.firstOrNull()
        }
    }

    fun clearTask() {
        synchronized(tasksLock) {
            _activeTasks.value = emptyList()
            _activeTask.value = null
            cancelHandlers.clear()
            cancelledTaskIds.clear()
        }
    }

    fun startBackgroundOcr(
        context: Context,
        file: File,
        runDocxExport: Boolean = true
    ) {
        val cleanBase = file.nameWithoutExtension.removeSuffix("_OCR")
        val task = BackgroundProcessingTask(
            id = "ocr_${System.currentTimeMillis()}",
            type = BackgroundTaskType.OCR,
            documentName = file.name,
            targetFileName = "${cleanBase}_OCR.docx",
            statusMessage = "Starting background OCR on ${file.name}..."
        )
        updateTask(task)

        val intent = Intent(context, BackgroundProcessingService::class.java).apply {
            action = BackgroundProcessingService.ACTION_START_OCR
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath)
            putExtra(BackgroundProcessingService.EXTRA_EXPORT_DOCX, runDocxExport)
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun startBackgroundTranslation(
        context: Context,
        file: File,
        targetLanguage: SupportedTranslationLanguage
    ) {
        val cleanBaseName = file.nameWithoutExtension.replace(Regex("""_Translated_[A-Z]{2}"""), "")
        val anticipatedTargetName = "${cleanBaseName}_Translated_${targetLanguage.fileSuffix}.docx"
        val task = BackgroundProcessingTask(
            id = "trans_${System.currentTimeMillis()}",
            type = BackgroundTaskType.TRANSLATION,
            documentName = file.name,
            targetFileName = anticipatedTargetName,
            statusMessage = "Translating ${file.name} to ${targetLanguage.displayName} (100% Google ML Kit)..."
        )
        updateTask(task)

        val intent = Intent(context, BackgroundProcessingService::class.java).apply {
            action = BackgroundProcessingService.ACTION_START_TRANSLATION
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath)
            putExtra(BackgroundProcessingService.EXTRA_TARGET_LANG, targetLanguage.name)
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun startBackgroundPdfToDocx(
        context: Context,
        file: File
    ) {
        val anticipatedTargetName = "${file.nameWithoutExtension}_Converted.docx"
        val task = BackgroundProcessingTask(
            id = "conv_${System.currentTimeMillis()}",
            type = BackgroundTaskType.PDF_TO_DOCX,
            documentName = file.name,
            targetFileName = anticipatedTargetName,
            statusMessage = "Converting ${file.name} to Word .docx in background..."
        )
        updateTask(task)

        val intent = Intent(context, BackgroundProcessingService::class.java).apply {
            action = BackgroundProcessingService.ACTION_START_CONVERSION
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath)
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id)
        }
        ContextCompat.startForegroundService(context, intent)
    }
}
