package com.example.scanocr // Declare root application package for MainActivity entry point

import android.Manifest // Runtime POST_NOTIFICATIONS permission on Android 13+
import android.content.Intent // Handle notification tap intents navigating straight to Saved Documents
import android.content.pm.PackageManager // Check runtime notification permission grant state
import android.os.Build // Inspect runtime Android API level for TIRAMISU notification permission
import android.os.Bundle // Import Bundle for Activity saved-instance lifecycle state
import android.widget.Toast // Import Toast for brief user confirmation notifications
import androidx.activity.ComponentActivity // Import ComponentActivity base class hosting Jetpack Compose
import androidx.activity.compose.setContent // Import setContent extension to mount Compose UI hierarchy
import androidx.activity.result.contract.ActivityResultContracts // Request runtime POST_NOTIFICATIONS permission cleanly
import androidx.compose.foundation.layout.Box // Import Box layout container for root fullscreen surface
import androidx.compose.foundation.layout.fillMaxSize // Import fillMaxSize modifier to occupy entire window
import androidx.compose.runtime.mutableStateOf // Import mutableStateOf for observable Compose page list state
import androidx.compose.runtime.remember // Import remember to retain state across Compose recompositions
import androidx.compose.ui.Modifier // Import Modifier for Compose layout configuration
import androidx.core.content.ContextCompat // Safely query runtime permission status
import androidx.lifecycle.ViewModel // Import ViewModel base class for custom factory typing
import androidx.lifecycle.ViewModelProvider // Import ViewModelProvider to scope CameraViewModel to Activity lifecycle
import androidx.lifecycle.lifecycleScope // Import lifecycleScope to run coroutines tied to Activity lifecycle
import com.example.scanocr.background.BackgroundProcessingManager // Publish foreground document saves into global live notification strip
import com.example.scanocr.background.BackgroundProcessingTask // Live task state model for global activity bar
import com.example.scanocr.background.BackgroundTaskType // Task type badge for foreground document saves
import com.example.scanocr.data.ScannedPageData // Import ScannedPageData model representing each captured page
import com.example.scanocr.ui.ScanScreen // Import ScanScreen root coordinator composable
import com.example.scanocr.ui.theme.ScanOCRTheme // Import ScanOCRTheme Dark Brown & Glass Material3 theme
import kotlinx.coroutines.Dispatchers // Import Dispatchers to run cache housekeeping off the main thread
import kotlinx.coroutines.launch // Import launch builder for asynchronous PDF/DOCX export coroutines
import org.opencv.android.OpenCVLoader // Import OpenCVLoader to initialize native C++ computer vision libraries

/**
 * MainActivity is the single-activity entry point of the ScanOCR application.
 * Initializes native OpenCV binaries, scopes ViewModel/service dependencies safely,
 * manages deterministic resource cleanup, and mounts the Compose UI root.
 */
class MainActivity : ComponentActivity() { // Define main launcher Activity inheriting ComponentActivity

    companion object {
        const val EXTRA_OPEN_SAVED_DOCUMENTS = "com.example.scanocr.extra.OPEN_SAVED_DOCUMENTS"
        const val EXTRA_RUN_OPTION1_GPU_BENCH = "com.example.scanocr.extra.RUN_OPTION1_GPU_BENCH"
        const val EXTRA_BENCH_MODELS = "com.example.scanocr.extra.BENCH_MODELS"
    }

    private lateinit var cameraViewModel: CameraViewModel // Hold lifecycle-surviving CameraViewModel instance
    private lateinit var pdfGenerationService: PdfGenerationService // Hold PDF & spatially-accurate DOCX export service
    private val openSavedDocsRequest = mutableStateOf(false) // Triggered when user taps a phone progress notification

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* User chose notification preference; foreground services still run safely */ }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SAVED_DOCUMENTS, false)) {
            openSavedDocsRequest.value = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) { // Initialize native libraries, services, and Compose UI on startup
        super.onCreate(savedInstanceState) // Execute ComponentActivity superclass initialization
        if (intent?.getBooleanExtra(EXTRA_OPEN_SAVED_DOCUMENTS, false) == true) {
            openSavedDocsRequest.value = true
        }

        // Request POST_NOTIFICATIONS on Android 13+ so live document OCR & background model download notifications appear
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        try { // Load bundled native OpenCV C++ shared library for SIMD edge detection and filtering
            OpenCVLoader.initLocal() // Initialize local OpenCV native runtime with modern 16 KB compliant loader
        } catch (e: Exception) { // Guard against missing native ABI binary on exotic architectures
            e.printStackTrace() // Log initialization warning without crashing the application
        } // End OpenCV initialization block

        val safeAppContext = applicationContext // Capture applicationContext once to prevent Activity context leaks
        cameraViewModel = ViewModelProvider(this, object : ViewModelProvider.Factory { // Obtain or reuse CameraViewModel via Factory
            @Suppress("UNCHECKED_CAST") // Suppress safe generic ViewModel cast warning
            override fun <T : ViewModel> create(modelClass: Class<T>): T { // Instantiate CameraViewModel when first created
                return CameraViewModel(safeAppContext) as T // Pass applicationContext strictly (OWASP MASVS-CODE-3)
            } // Close Factory.create method
        })[CameraViewModel::class.java] // Retrieve lifecycle-retained CameraViewModel instance

        pdfGenerationService = PdfGenerationService(safeAppContext) // Initialize PDF & DOCX generation service with applicationContext

        lifecycleScope.launch(Dispatchers.IO) { pruneStaleCacheFiles(safeAppContext.cacheDir) } // Reclaim disk from orphaned page JPEGs / import copies of earlier sessions

        // Debug-only Option 1 Mali GPU benchmark trigger via Foreground Service (immune to Samsung FreecessController screen-off freeze)
        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable && intent?.getBooleanExtra(EXTRA_RUN_OPTION1_GPU_BENCH, false) == true) {
            val modelsCsv = intent.getStringExtra(EXTRA_BENCH_MODELS) ?: "qwen2_vl_2b,qwen3_5_0_8b_vl"
            val svcIntent = Intent(safeAppContext, com.example.scanocr.background.BackgroundProcessingService::class.java).apply {
                action = com.example.scanocr.background.BackgroundProcessingService.ACTION_RUN_OPTION1_GPU_BENCH
                putExtra(com.example.scanocr.background.BackgroundProcessingService.EXTRA_BENCH_MODELS, modelsCsv)
            }
            ContextCompat.startForegroundService(safeAppContext, svcIntent)
        }

        setContent { // Mount Jetpack Compose UI hierarchy into the Activity window
            ScanOCRTheme { // Apply custom Dark Brown, Caramel Gold, and Frosted Glass Material3 theme
                val savedPages = remember { mutableStateOf<List<ScannedPageData>>(emptyList()) } // Hold reactive list of active scanned pages

                Box(modifier = Modifier.fillMaxSize()) { // Expand root container across full display area
                    ScanScreen( // Render primary screen coordinator handling Camera, Review, Gallery, and Viewer flows
                        pdfService = pdfGenerationService, // Provide PDF & DOCX generation service
                        onScanned = { scannedPage -> // Handle newly captured and perspective-cropped page
                            scannedPage?.let { page -> // Proceed when captured page data is non-null
                                val currentList = savedPages.value // Snapshot current immutable list of pages
                                page.pageNumber = currentList.size + 1 // Assign 1-based sequential page number
                                savedPages.value = currentList + page // Append page without extra wrapper list allocation
                            } // Close null-safe let block
                        }, // End onScanned callback
                        onSaveDocument = { outputType, format, customName, onComplete -> // Handle user document export from review screen
                            lifecycleScope.launch { // Execute OCR + PDF/DOCX compilation asynchronously off UI thread
                                val saveTaskId = "save_${System.currentTimeMillis()}"
                                val pageCount = savedPages.value.size
                                val docLabel = customName?.takeIf { it.isNotBlank() } ?: "Scanned Document"
                                BackgroundProcessingManager.updateTask(
                                    BackgroundProcessingTask(
                                        id = saveTaskId,
                                        type = BackgroundTaskType.DOCUMENT_SAVE,
                                        documentName = docLabel,
                                        totalPages = pageCount,
                                        statusMessage = "Processing & saving $pageCount page(s) as ${outputType.name}..."
                                    )
                                )
                                try {
                                when (outputType) { // Dispatch export based on user-chosen OutputType
                                    PdfGenerationService.OutputType.BOTH -> { // Export both PDF and format-accurate DOCX together
                                        val (pdfFile, docxFile) = pdfGenerationService.saveBothPdfAndDocxToDocuments( // Run single-pass OCR + dual export
                                            pages = savedPages.value, // Pass user-edited clarity-enhanced pages
                                            customName = customName, // Pass user-specified base filename
                                            format = format // Pass selected page dimension format (Original/A4/Letter)
                                        ) // End dual PDF+DOCX save call
                                        if (pdfFile != null && docxFile != null) { // Both PDF and DOCX saved cleanly
                                            Toast.makeText( // Notify user with exact saved filenames
                                                safeAppContext, // Use leak-free applicationContext for Toast
                                                "Saved PDF & DOCX to Documents/ScanOCR:\n${pdfFile.name} & ${docxFile.name}", // Confirmation text
                                                Toast.LENGTH_LONG // Display long duration toast
                                            ).show() // Show toast popup
                                            onComplete(pdfFile, docxFile) // Trigger FormatAccurateDocumentViewerScreen transition
                                        } else if (pdfFile != null || docxFile != null) { // Partial success (one format succeeded)
                                            val name = (pdfFile ?: docxFile)?.name // Resolve surviving file's display name
                                            Toast.makeText( // Notify partial completion
                                                safeAppContext, // Use leak-free applicationContext
                                                "Saved $name to Documents/ScanOCR", // Confirmation text
                                                Toast.LENGTH_LONG // Display long duration toast
                                            ).show() // Show toast popup
                                            onComplete(pdfFile, docxFile) // Notify completion callback
                                            savedPages.value = emptyList() // Clear session pages after standalone save
                                        } else { // Both exports failed
                                            Toast.makeText( // Notify user of save failure
                                                safeAppContext, // Use leak-free applicationContext
                                                "Failed to save documents", // Error message
                                                Toast.LENGTH_SHORT // Display short duration toast
                                            ).show() // Show toast popup
                                            onComplete(null, null) // Signal failure to review screen UI
                                        } // End BOTH result handling
                                    } // End OutputType.BOTH branch

                                    PdfGenerationService.OutputType.PDF -> { // Export standalone PDF document only
                                        val savedFile = pdfGenerationService.savePdfToDocuments( // Generate image-only PDF without unnecessary OCR delay
                                            pages = savedPages.value, // Pass edited pages
                                            customName = customName, // Pass custom document title
                                            format = format // Pass selected page size format
                                        ) // End standalone PDF save call
                                        if (savedFile != null) { // PDF export succeeded
                                            Toast.makeText( // Show saved PDF location toast
                                                safeAppContext, // Use leak-free applicationContext
                                                "PDF saved to Documents/ScanOCR/${savedFile.name}", // Confirmation text
                                                Toast.LENGTH_LONG // Display long duration toast
                                            ).show() // Show toast popup
                                            savedPages.value.forEach { page -> // Clear any transient OCR fields for PDF-only session
                                                page.ocrText = null // Clear transient text reference
                                                page.ocrBlocks = null // Clear transient layout blocks reference
                                            } // End per-page cleanup
                                            onComplete(savedFile, null) // Deliver saved PDF file to UI callback
                                            savedPages.value = emptyList() // Reset captured session pages
                                        } else { // PDF export failed
                                            Toast.makeText( // Show PDF save error toast
                                                safeAppContext, // Use leak-free applicationContext
                                                "Failed to save PDF", // Error text
                                                Toast.LENGTH_SHORT // Display short duration toast
                                            ).show() // Show toast popup
                                            onComplete(null, null) // Signal failure to caller
                                        } // End PDF result handling
                                    } // End OutputType.PDF branch

                                    PdfGenerationService.OutputType.DOCX -> { // Export standalone format-accurate Word DOCX only
                                        val savedFile = pdfGenerationService.saveDocxToDocuments( // Run clarity-enhanced OCR and build spatial DOCX
                                            pages = savedPages.value, // Pass edited pages
                                            customName = customName, // Pass custom document title
                                            format = format // Pass selected page size format
                                        ) // End standalone DOCX save call
                                        if (savedFile != null) { // DOCX export succeeded
                                            Toast.makeText( // Show saved DOCX location toast
                                                safeAppContext, // Use leak-free applicationContext
                                                "DOCX saved to Documents/ScanOCR/${savedFile.name}", // Confirmation text
                                                Toast.LENGTH_LONG // Display long duration toast
                                            ).show() // Show toast popup
                                            onComplete(null, savedFile) // Deliver saved DOCX file to UI callback
                                            savedPages.value = emptyList() // Reset captured session pages
                                        } else { // DOCX export failed
                                            Toast.makeText( // Show DOCX save error toast
                                                safeAppContext, // Use leak-free applicationContext
                                                "Failed to save DOCX", // Error text
                                                Toast.LENGTH_SHORT // Display short duration toast
                                            ).show() // Show toast popup
                                            onComplete(null, null) // Signal failure to caller
                                        } // End DOCX result handling
                                    } // End OutputType.DOCX branch
                                } // End OutputType when-block
                                BackgroundProcessingManager.updateTask(
                                    BackgroundProcessingTask(
                                        id = saveTaskId,
                                        type = BackgroundTaskType.DOCUMENT_SAVE,
                                        documentName = docLabel,
                                        currentPage = pageCount,
                                        totalPages = pageCount,
                                        statusMessage = "Saved $docLabel to Documents/ScanOCR",
                                        isCompleted = true
                                    )
                                )
                                } catch (e: Throwable) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    e.printStackTrace()
                                    val msg = e.localizedMessage ?: e.javaClass.simpleName
                                    BackgroundProcessingManager.updateTask(
                                        BackgroundProcessingTask(
                                            id = saveTaskId,
                                            type = BackgroundTaskType.DOCUMENT_SAVE,
                                            documentName = docLabel,
                                            statusMessage = "Save failed: $msg",
                                            isError = true,
                                            errorMessage = msg
                                        )
                                    )
                                    Toast.makeText(safeAppContext, "Save failed: $msg", Toast.LENGTH_LONG).show()
                                    onComplete(null, null)
                                }
                            } // End lifecycleScope save coroutine
                        }, // End onSaveDocument callback
                        cameraState = cameraViewModel.cameraState, // Bind reactive camera capture state flow
                        detectedLanguage = cameraViewModel.detectedLanguage, // Bind reactive detected language flow
                        onDetectedLanguageChange = { lang -> cameraViewModel.setDetectedLanguage(lang) }, // Forward language updates to ViewModel
                        savedPages = savedPages, // Pass mutable list state of active scanned pages
                        onProcessImage = { bitmap, filter, corners, callback -> // Delegate capture vision processing to CameraViewModel
                            cameraViewModel.processImage(bitmap, filter, corners, callback) // Run off-main-thread crop + filter pipeline
                        }, // End onProcessImage delegate
                        openGalleryRequest = openSavedDocsRequest, // Navigate directly to Saved Documents when user taps a phone notification
                        onConsumeOpenGalleryRequest = { openSavedDocsRequest.value = false }
                    ) // Close ScanScreen invocation
                } // Close root fullscreen Box
            } // Close ScanOCRTheme wrapper
        } // Close setContent block
    } // Close onCreate lifecycle method

    override fun onDestroy() { // Release native OCR resources held by PdfGenerationService when Activity is destroyed
        if (::pdfGenerationService.isInitialized) { // Verify service was initialized before closing
            pdfGenerationService.close() // Free native ML Kit recognizers inside PdfGenerationService
        } // Close initialization check
        super.onDestroy() // Execute ComponentActivity superclass teardown
    } // Close onDestroy lifecycle method

    /**
     * Deletes temporary page JPEGs / import copies older than 24 h that earlier sessions left in
     * `cacheDir` (`scanned_page_*`, `pdf_p_*`, `imported_img_*`, `docx_text_page_*`, `import_*`,
     * `trans_*`). Newer files are kept so an in-flight background OCR / translation job is never disturbed.
     */
    private fun pruneStaleCacheFiles(cacheDir: java.io.File) {
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        val prefixes = listOf("scanned_page_", "pdf_p_", "imported_img_", "docx_text_page_", "import_", "trans_")
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff && prefixes.any { f.name.startsWith(it) }) {
                    f.delete()
                }
            }
        } catch (_: Throwable) { /* best-effort housekeeping only */ }
    } // Close pruneStaleCacheFiles
} // Close MainActivity class
