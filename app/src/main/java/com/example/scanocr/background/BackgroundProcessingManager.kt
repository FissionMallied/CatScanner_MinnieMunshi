package com.example.scanocr.background // Declare package for background processing coordination and notification tracking

import android.content.Context // Provide Android Context for launching foreground service and querying system services
import android.content.Intent // Construct explicit intents to launch BackgroundProcessingService
import androidx.core.content.ContextCompat // Safely start foreground service across all Android API versions
import com.example.scanocr.SupportedTranslationLanguage // Reference supported Google ML Kit target translation languages
import kotlinx.coroutines.flow.MutableStateFlow // Hold reactive mutable state for active background processing tasks
import kotlinx.coroutines.flow.StateFlow // Expose read-only reactive state for Compose UI observers
import kotlinx.coroutines.flow.asStateFlow // Downcast MutableStateFlow to read-only StateFlow interface
import java.io.File // Represent target document files on local filesystem

enum class BackgroundTaskType(val displayName: String) { // Enumerate distinct document operations supported in background
    OCR("Background OCR"), // OCR text recognition producing searchable PDF and DOCX
    TRANSLATION("Document Translation"), // Offline neural machine translation powered 100% by Google ML Kit
    PDF_TO_DOCX("PDF to Word Conversion") // Document format conversion transforming PDF into editable Word .docx
} // End of BackgroundTaskType enum

data class BackgroundProcessingTask( // Immutable snapshot describing active or recently completed background task
    val id: String, // Unique identifier for the background task
    val type: BackgroundTaskType, // High-level operation category (OCR, Translation, PDF to DOCX)
    val documentName: String, // Filename of the document being processed
    val targetFileName: String? = null, // Anticipated or final generated output filename
    val currentPage: Int = 0, // Current 1-based page index being processed
    val totalPages: Int = 0, // Total number of pages in the target document
    val statusMessage: String, // Human-readable status description displayed on phone notification and in-app banner
    val isCompleted: Boolean = false, // True if task finished successfully
    val isError: Boolean = false, // True if task terminated with an exception
    val errorMessage: String? = null // Optional diagnostic error message if failed
) // End of BackgroundProcessingTask data class

object BackgroundProcessingManager { // Thread-safe singleton coordinating background service commands and UI observation
    private val _activeTask = MutableStateFlow<BackgroundProcessingTask?>(null) // Private mutable state holder for active task
    val activeTask: StateFlow<BackgroundProcessingTask?> = _activeTask.asStateFlow() // Public read-only StateFlow observed by GalleryScreen

    fun updateTask(task: BackgroundProcessingTask?) { // Update reactive task state on main thread or background dispatcher
        _activeTask.value = task // Publish updated task snapshot to all observing UI composables
    } // End of updateTask method

    fun clearTask() { // Clear active task state once dismissed or acknowledged by user
        _activeTask.value = null // Reset active task to null
    } // End of clearTask method

    fun startBackgroundOcr( // Start long-running background OCR task via BackgroundProcessingService
        context: Context, // Android Context to launch service
        file: File, // Target PDF or DOCX file to process
        runDocxExport: Boolean = true // Flag indicating whether to also produce matching Word .docx
    ) { // Begin startBackgroundOcr
        val task = BackgroundProcessingTask( // Construct initial task state model
            id = "ocr_${System.currentTimeMillis()}", // Generate unique timestamped ID
            type = BackgroundTaskType.OCR, // Mark as OCR task
            documentName = file.name, // Record target filename
            statusMessage = "Starting background OCR on ${file.name}..." // Set initial status
        ) // End task construction
        _activeTask.value = task // Publish initial task to UI StateFlow

        val intent = Intent(context, BackgroundProcessingService::class.java).apply { // Construct service intent
            action = BackgroundProcessingService.ACTION_START_OCR // Specify OCR service action
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath) // Pass target file absolute path
            putExtra(BackgroundProcessingService.EXTRA_EXPORT_DOCX, runDocxExport) // Pass DOCX export preference flag
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id) // Pass task ID for notification correlation
        } // End intent construction
        ContextCompat.startForegroundService(context, intent) // Start Foreground Service with live phone notification
    } // End of startBackgroundOcr method

    fun startBackgroundTranslation( // Start long-running background translation task via BackgroundProcessingService
        context: Context, // Android Context to launch service
        file: File, // Target document file to translate
        targetLanguage: SupportedTranslationLanguage // Selected Google ML Kit target language
    ) { // Begin startBackgroundTranslation
        val cleanBaseName = file.nameWithoutExtension.replace(Regex("""_Translated_[A-Z]{2}"""), "") // Strip prior translation suffix
        val anticipatedTargetName = "${cleanBaseName}_Translated_${targetLanguage.fileSuffix}.docx" // Compute target filename
        val task = BackgroundProcessingTask( // Construct initial translation task state
            id = "trans_${System.currentTimeMillis()}", // Generate unique timestamped ID
            type = BackgroundTaskType.TRANSLATION, // Mark as Translation task
            documentName = file.name, // Record source filename
            targetFileName = anticipatedTargetName, // Record anticipated target filename
            statusMessage = "Translating ${file.name} to ${targetLanguage.displayName} (100% Google ML Kit)..." // Initial status
        ) // End task construction
        _activeTask.value = task // Publish initial task to UI StateFlow

        val intent = Intent(context, BackgroundProcessingService::class.java).apply { // Construct service intent
            action = BackgroundProcessingService.ACTION_START_TRANSLATION // Specify translation service action
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath) // Pass file absolute path
            putExtra(BackgroundProcessingService.EXTRA_TARGET_LANG, targetLanguage.name) // Pass enum name of target language
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id) // Pass task ID
        } // End intent construction
        ContextCompat.startForegroundService(context, intent) // Start Foreground Service with live phone notification
    } // End of startBackgroundTranslation method

    fun startBackgroundPdfToDocx( // Start long-running PDF-to-DOCX conversion in the background
        context: Context, // Android Context to launch service
        file: File // Target PDF file to convert into Word .docx
    ) { // Begin startBackgroundPdfToDocx
        val anticipatedTargetName = "${file.nameWithoutExtension}_Converted.docx" // Compute target DOCX filename
        val task = BackgroundProcessingTask( // Construct initial conversion task state
            id = "conv_${System.currentTimeMillis()}", // Generate unique timestamped ID
            type = BackgroundTaskType.PDF_TO_DOCX, // Mark as PDF_TO_DOCX conversion task
            documentName = file.name, // Record source PDF filename
            targetFileName = anticipatedTargetName, // Record target DOCX filename
            statusMessage = "Converting ${file.name} to Word .docx in background..." // Initial status
        ) // End task construction
        _activeTask.value = task // Publish initial task to UI StateFlow

        val intent = Intent(context, BackgroundProcessingService::class.java).apply { // Construct service intent
            action = BackgroundProcessingService.ACTION_START_CONVERSION // Specify conversion service action
            putExtra(BackgroundProcessingService.EXTRA_FILE_PATH, file.absolutePath) // Pass PDF file path
            putExtra(BackgroundProcessingService.EXTRA_TASK_ID, task.id) // Pass task ID
        } // End intent construction
        ContextCompat.startForegroundService(context, intent) // Start Foreground Service with live phone notification
    } // End of startBackgroundPdfToDocx method
} // End of BackgroundProcessingManager singleton
