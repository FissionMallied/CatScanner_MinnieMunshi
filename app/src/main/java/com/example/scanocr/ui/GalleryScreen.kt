package com.example.scanocr.ui // Declare UI package for ScanOCR saved documents gallery and translation workflows

import android.content.Context // Provide Android Context for intents, FileProvider, MediaScanner, and Toasts
import android.content.Intent // Build VIEW and SEND intents to open or share saved PDF and DOCX files
import android.media.MediaScannerConnection // Index newly imported files into Android MediaStore
import android.net.Uri // Represent content URIs returned by Android system document and image pickers
import android.widget.Toast // Show brief user status notifications across import, delete, and translation flows
import androidx.activity.compose.rememberLauncherForActivityResult // Register Activity Result contracts inside Compose
import androidx.activity.result.contract.ActivityResultContracts // Provide OpenDocument and OpenMultipleDocuments contracts
import androidx.compose.foundation.BorderStroke // Draw borders on language selection cards and format chips
import androidx.compose.foundation.background // Fill PDF/DOCX file type icon badges with solid brand colors
import androidx.compose.foundation.clickable // Enable tap interactions on document cards, language cards, and import options
import androidx.compose.foundation.horizontalScroll // Enable horizontal scrolling across the filter chip row
import androidx.compose.foundation.layout.* // Provide Column, Row, Box, Spacer, weight, padding, and size modifiers
import androidx.compose.foundation.lazy.LazyColumn // Efficiently virtualize scrolling list of saved document cards
import androidx.compose.foundation.lazy.items // Bind memoized document list items with stable file path keys
import androidx.compose.foundation.rememberScrollState // Persist horizontal and vertical scroll states
import androidx.compose.foundation.shape.RoundedCornerShape // Shape cards, badges, buttons, and icon tiles with rounded corners
import androidx.compose.foundation.verticalScroll // Allow dialog contents to scroll vertically on smaller screens
import androidx.compose.material3.* // Provide Material 3 Scaffold, TopAppBar, FilterChip, Card, AlertDialog, and Buttons
import androidx.compose.runtime.* // Provide Composable state, remember memoization, DisposableEffect, and coroutines
import androidx.compose.ui.Alignment // Align icons, badges, empty-state views, and dialog rows
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip file type badges and format selector cards to rounded shapes
import androidx.compose.ui.graphics.Color // Define PDF red, Word blue, imported purple, and translated green colors
import androidx.compose.ui.platform.LocalContext // Retrieve active Android Context inside Compose
import androidx.compose.ui.res.painterResource // Load vector drawable icons from app resources
import androidx.compose.ui.text.font.FontWeight // Configure Bold, SemiBold, Medium, and Normal typography weights
import androidx.compose.ui.text.style.TextOverflow // Ellipsize long document filenames cleanly on a single line
import androidx.compose.ui.unit.dp // Specify density-independent pixel dimensions
import androidx.compose.ui.unit.sp // Specify scale-independent pixel font sizes
import androidx.core.content.FileProvider // Generate secure content:// URIs for opening and sharing saved files
import com.example.scanocr.DocumentImportService // Service handling offline PDF, DOCX, and multi-image imports
import com.example.scanocr.PdfGenerationService // Service managing saved PDF/DOCX creation, listing, and deletion
import com.example.scanocr.R // Reference vector drawable resource identifiers
import com.example.scanocr.SupportedTranslationLanguage // Enum listing supported Indic and English translation targets
import com.example.scanocr.TranslationOutcome // Sealed result representing translation success, already-English, or error
import com.example.scanocr.TranslationService // Service performing offline Google ML Kit document translation
import com.example.scanocr.ai.AiModelManager // Manager coordinating AI vs ML Kit engine mode and model readiness
import com.example.scanocr.ai.ProcessingEngine // Enum distinguishing on-device AI vs Google ML Kit engine mode
import com.example.scanocr.background.BackgroundProcessingManager // Singleton coordinator managing background tasks and StateFlow
import com.example.scanocr.background.BackgroundProcessingTask // Model snapshot describing active long-running background task
import com.example.scanocr.background.BackgroundTaskType // Enum categorizing background tasks (OCR, Translation, PDF to DOCX)
import com.example.scanocr.ui.theme.* // Import CaramelAccent and ScanOCR theme palette tokens
import kotlinx.coroutines.CancellationException // Distinguish user-cancelled foreground jobs from real errors
import kotlinx.coroutines.Dispatchers // Provide IO dispatcher so filesystem and OCR work never blocks the UI thread
import kotlinx.coroutines.Job // Track active foreground OCR/translation/import Job so modal progress dialogs can cancel cleanly
import kotlinx.coroutines.launch // Launch asynchronous coroutines for document loading, importing, and translation
import kotlinx.coroutines.withContext // Switch coroutine context onto Dispatchers.IO for blocking file operations
import java.io.File // Represent saved document files and temporary import cache files
import java.io.FileInputStream // Stream bytes from temporary imported cache file
import java.io.FileOutputStream // Write imported document bytes into Documents/ScanOCR target file
import java.text.SimpleDateFormat // Format default timestamped filenames for multi-image PDF creation
import java.util.Date // Capture current timestamp when naming multi-image PDFs
import java.util.Locale // Use device default Locale when formatting timestamps

private val SANITIZE_IMPORT_REGEX = Regex("[^a-zA-Z0-9._-]") // Pre-compiled regex sanitizing imported filenames safely

enum class GalleryFilter { // Define filter tabs available at the top of the Saved Documents gallery
    ALL, // Show all saved PDF and Word .docx documents
    PDF, // Show only PDF documents
    DOCX, // Show only Word .docx documents
    IMPORTED // Show only externally imported documents
} // End of GalleryFilter enum

private fun isImportedDocument(doc: PdfGenerationService.SavedDocument): Boolean { // Check whether a saved document came from an external import
    return doc.name.startsWith("Imported_", ignoreCase = true) || // Match filenames starting with "Imported_"
        doc.name.contains("_Imported", ignoreCase = true) // Match filenames containing "_Imported" suffix/infix
} // End of isImportedDocument helper

/**
 * GalleryScreen displays all scanned PDF and DOCX documents saved in Documents/ScanOCR.
 * Includes Google ML Kit neural document translation with output language selection for:
 * Marathi, Gujarati, Bangla, Kannada, Tamil, Telugu, and English.
 */
@OptIn(ExperimentalMaterial3Api::class) // Opt into ExperimentalMaterial3Api for TopAppBar and FilterChip
@Composable // Mark function as a Jetpack Compose UI screen component
fun GalleryScreen( // Define Saved Documents gallery, import, and offline translation screen
    pdfService: PdfGenerationService, // Service providing saved document queries, PDF/DOCX saving, and deletion
    onBackToCamera: () -> Unit, // Callback navigating back to the live camera scanner
    onOpenFormatAccurateViewer: ((documentName: String, pdfFile: File?, docxFile: File?, pages: List<com.example.scanocr.data.ScannedPageData>) -> Unit)? = null // Callback opening Format-Accurate Document Viewer
) { // Begin GalleryScreen composable body
    val context = LocalContext.current // Obtain current Android Context
    val coroutineScope = rememberCoroutineScope() // Create coroutine scope tied to GalleryScreen lifecycle
    val translationService = remember { TranslationService(context) } // Instantiate offline document translation service
    val importService = remember { DocumentImportService(context) } // Instantiate offline document & image import service
    val aiModelManager = remember { AiModelManager.getInstance(context) } // Obtain singleton AI model manager
    val engineMode by aiModelManager.engineMode.collectAsState() // Observe active AI vs ML Kit processing engine
    var showAiSetupDialog by remember { mutableStateOf(false) } // Track visibility of AI Model Hub setup dialog

    var documents by remember { mutableStateOf<List<PdfGenerationService.SavedDocument>>(emptyList()) } // Hold loaded list of saved documents
    val activeBgTask by BackgroundProcessingManager.activeTask.collectAsState() // Observe active long-running background tasks (OCR, Translation, PDF to DOCX)
    var documentToDelete by remember { mutableStateOf<PdfGenerationService.SavedDocument?>(null) } // Hold document awaiting delete confirmation
    var documentToTranslate by remember { mutableStateOf<PdfGenerationService.SavedDocument?>(null) } // Hold document selected for translation
    var documentToOcr by remember { mutableStateOf<PdfGenerationService.SavedDocument?>(null) } // Hold document selected for running OCR
    var documentToConvert by remember { mutableStateOf<PdfGenerationService.SavedDocument?>(null) } // Hold document selected for PDF to DOCX conversion
    var isOcrProcessing by remember { mutableStateOf(false) } // Track active OCR progress dialog visibility
    var ocrProgressText by remember { mutableStateOf("Running OCR...") } // Hold live progress message inside OCR dialog
    var selectedOutputLanguage by remember { mutableStateOf(SupportedTranslationLanguage.ENGLISH) } // Track chosen target translation language
    var isTopLangMenuExpanded by remember { mutableStateOf(false) } // Track expansion state of top language dropdown
    var englishAlertMessage by remember { mutableStateOf<String?>(null) } // Hold notice message when source is already English
    var isTranslating by remember { mutableStateOf(false) } // Track active translation progress dialog visibility
    var translatingTargetLang by remember { mutableStateOf(SupportedTranslationLanguage.ENGLISH) } // Track language shown in translating dialog
    var currentFilter by remember { mutableStateOf(GalleryFilter.ALL) } // Track active filter chip selection
    var searchQuery by remember { mutableStateOf("") } // Track filename search text

    var pendingImport by remember { mutableStateOf<Pair<File, String>?>(null) } // Hold cached (tempFile, displayName) awaiting import action
    var pendingImageUris by remember { mutableStateOf<List<Uri>?>(null) } // Hold selected image URIs awaiting multi-image PDF setup
    var isImportMenuExpanded by remember { mutableStateOf(false) } // Track expansion state of top-bar Import dropdown menu
    var isImportProcessing by remember { mutableStateOf(false) } // Track active import/OCR progress dialog visibility
    var importStatusText by remember { mutableStateOf("Processing...") } // Hold live progress message inside import dialog
    var activeForegroundJob by remember { mutableStateOf<Job?>(null) } // Cancellable handle for on-screen OCR / Translation / Import / Viewer
    var activeForegroundTaskId by remember { mutableStateOf<String?>(null) } // Tracked taskId (if any) for active foreground job

    fun cancelActiveForegroundJob() {
        val tid = activeForegroundTaskId
        if (tid != null) {
            BackgroundProcessingManager.cancelTask(null, tid)
        }
        activeForegroundJob?.cancel(CancellationException("Cancelled by user"))
        activeForegroundJob = null
        activeForegroundTaskId = null
        isOcrProcessing = false
        isTranslating = false
        isImportProcessing = false
        Toast.makeText(context, "Task cancelled", Toast.LENGTH_SHORT).show()
    }

    DisposableEffect(Unit) { // Tie native ML Kit translators and OCR recognizers to GalleryScreen composition lifecycle
        onDispose { // Release native clients and any abandoned temp cache file when leaving GalleryScreen
            translationService.close() // Close native ML Kit Translator and LanguageIdentifier clients
            importService.close() // Close native ML Kit Latin & Devanagari TextRecognizer clients to prevent native memory leak
            pendingImport?.first?.let { leftoverFile -> // Check for any unconsumed temporary import file in cacheDir
                if (leftoverFile.exists()) { // Verify leftover temporary file still exists on disk
                    leftoverFile.delete() // Delete orphaned cache file on screen disposal
                } // End of leftover file existence check
            } // End of leftover pendingImport cleanup
        } // End of onDispose cleanup callback
    } // End of DisposableEffect lifecycle hook

    fun deleteTempFileAsync(file: File) { // Helper deleting a temporary cache file asynchronously on Dispatchers.IO
        coroutineScope.launch(Dispatchers.IO) { // Run file deletion off the main UI thread
            if (file.exists()) { // Check whether temporary cache file still exists
                file.delete() // Remove temporary file from app cacheDir to prevent storage leaks
            } // End of file existence check
        } // End of IO deletion coroutine
    } // End of deleteTempFileAsync helper

    fun openFormatAccurateViewerForDoc(doc: PdfGenerationService.SavedDocument) { // Extract pages and transition to in-app Format-Accurate Viewer
        activeForegroundJob?.cancel()
        activeForegroundTaskId = null
        activeForegroundJob = coroutineScope.launch { // Launch extraction coroutine off the main UI thread
            try { // Guard page rendering and OCR extraction against errors
                isImportProcessing = true // Show progress modal
                importStatusText = "Loading ${doc.name} into Format-Accurate Viewer..." // Set status
                val twinFile = if (doc.isDocx) { // Identify counterpart PDF file for DOCX
                    File(doc.file.parentFile, "${doc.file.nameWithoutExtension}.pdf") // Search for counterpart PDF
                } else { // Identify counterpart Word .docx file for PDF
                    File(doc.file.parentFile, "${doc.file.nameWithoutExtension}.docx") // Search for counterpart DOCX
                } // End twin file resolution
                val pdfFile = if (!doc.isDocx) doc.file else (if (twinFile.exists()) twinFile else null) // Resolve verified PDF File handle
                val docxFile = if (doc.isDocx) doc.file else (if (twinFile.exists()) twinFile else null) // Resolve verified DOCX File handle
                val pages = withContext(Dispatchers.IO) { // Render and OCR pages on background IO dispatcher
                    if (doc.isDocx) { // Extract pages from Word document
                        importService.importDocxForOcr(doc.file) // Parse DOCX pages and paragraphs
                    } else { // Extract pages from PDF document
                        importService.importPdfForOcr(doc.file) { cur, tot -> // Rasterize PDF pages and run OCR
                            importStatusText = "Rendering page $cur of $tot for Format-Accurate Viewer..." // Live progress message
                        } // End importPdfForOcr with progress
                    } // End docx vs pdf branch
                } // End background IO extraction block
                isImportProcessing = false // Dismiss progress modal
                if (pages.isNotEmpty() && onOpenFormatAccurateViewer != null) { // Verify extracted pages exist and callback is registered
                    onOpenFormatAccurateViewer.invoke(doc.name, pdfFile, docxFile, pages) // Navigate to FormatAccurateDocumentViewerScreen
                } else if (pages.isEmpty()) { // Alert user if no pages could be parsed
                    Toast.makeText(context, "Could not extract pages from ${doc.name}", Toast.LENGTH_SHORT).show() // Show error toast
                } else { // Fall back to opening external viewer if callback is null
                    openDocument(context, doc.file) // Open in system default viewer
                } // End pages check
            } catch (e: CancellationException) {
                isImportProcessing = false
                throw e
            } catch (e: Exception) { // Handle unexpected extraction failure
                isImportProcessing = false // Dismiss modal
                e.printStackTrace() // Log exception stack trace
                Toast.makeText(context, "Failed to load document: ${e.localizedMessage}", Toast.LENGTH_SHORT).show() // Show error toast
            } finally {
                activeForegroundJob = null
            } // End try-catch block
        } // End extraction coroutine
    } // End openFormatAccurateViewerForDoc helper

    fun refreshDocuments() { // Asynchronously reload saved PDF and DOCX files from Documents/ScanOCR off the UI thread
        coroutineScope.launch { // Launch coroutine on main scope
            val loaded = withContext(Dispatchers.IO) { // Perform directory listing and SimpleDateFormat formatting on IO pool
                pdfService.getSavedDocuments() // Fetch sorted SavedDocument metadata from storage
            } // End of background IO directory read
            documents = loaded // Commit loaded list to Compose state on main thread
        } // End of refreshDocuments coroutine
    } // End of refreshDocuments helper

    LaunchedEffect(Unit) { // Trigger initial non-blocking document scan when GalleryScreen first appears
        refreshDocuments() // Load saved documents asynchronously via Dispatchers.IO
    } // End of initial load LaunchedEffect

    LaunchedEffect(activeBgTask?.id, activeBgTask?.isCompleted, activeBgTask?.updatedAtMs) { // Refresh on EVERY completed task, even back-to-back completions!
        if (activeBgTask?.isCompleted == true) { // Check whether background task completed successfully
            refreshDocuments() // Reload saved documents from disk to display newly generated file
        } // End completed check
    } // End of auto-refresh LaunchedEffect

    val multipleImagesPickerLauncher = rememberLauncherForActivityResult( // Register multi-image picker for Images-to-PDF workflow
        contract = ActivityResultContracts.OpenMultipleDocuments() // Allow selecting multiple PNG/JPEG/WebP images
    ) { uris: List<Uri> -> // Receive list of selected image URIs
        if (uris.isNotEmpty()) { // Open PDF configuration dialog only when at least one image was chosen
            pendingImageUris = uris // Store selected image URIs to trigger Make PDF dialog
        } // End of non-empty URIs check
    } // End of multipleImagesPickerLauncher registration

    val filePickerLauncher = rememberLauncherForActivityResult( // Register single-file picker for PDF or Word .docx import
        contract = ActivityResultContracts.OpenDocument() // Use OpenDocument SAF contract
    ) { uri: Uri? -> // Receive selected document URI
        if (uri != null) { // Proceed only when user picked a document
            coroutineScope.launch { // Launch coroutine to copy content stream into local temp cache file
                try { // Guard URI stream copy against I/O or permission errors
                    isImportProcessing = true // Show processing dialog while copying large document
                    importStatusText = "Reading selected document..." // Update status message
                    val result = withContext(Dispatchers.IO) { // Copy content URI stream to cacheDir on background IO thread
                        importService.copyUriToTempFile(uri) // Produce Pair(tempFile, displayName)
                    } // End of IO copy block
                    isImportProcessing = false // Hide processing dialog once temp copy finishes
                    pendingImport = result // Open 3-option Import Action dialog for copied tempFile
                } catch (e: Exception) { // Handle copy or SecurityException errors cleanly
                    isImportProcessing = false // Hide processing dialog on failure
                    e.printStackTrace() // Log stack trace for debugging
                    Toast.makeText(context, "Failed to read file: ${e.localizedMessage}", Toast.LENGTH_LONG).show() // Show error Toast
                } // End of try-catch block
            } // End of file copy coroutine
        } // End of non-null URI check
    } // End of filePickerLauncher registration

    val conversionPdfPickerLauncher = rememberLauncherForActivityResult( // Register PDF picker specifically for background PDF-to-DOCX conversion
        contract = ActivityResultContracts.OpenDocument() // Use OpenDocument SAF contract
    ) { uri: Uri? -> // Receive selected PDF URI
        if (uri != null) { // Proceed only when user selected a file
            coroutineScope.launch { // Launch coroutine to copy and trigger background conversion
                try { // Guard I/O and conversion setup
                    isImportProcessing = true // Show modal status while copying PDF
                    importStatusText = "Importing PDF for background conversion..." // Set status
                    val result = withContext(Dispatchers.IO) { // Copy content URI stream to cacheDir
                        importService.copyUriToTempFile(uri) // Copy URI to temporary file
                    } // End IO copy
                    val cleanName = result.second.replace(SANITIZE_IMPORT_REGEX, "_") // Sanitize filename
                    val finalName = if (cleanName.startsWith("Imported_", ignoreCase = true)) cleanName else "Imported_$cleanName" // Prefix with Imported_
                    val targetFile = File(pdfService.getDocumentsDirectory(), finalName) // Target file in Documents/ScanOCR
                    withContext(Dispatchers.IO) { // Copy file to Documents/ScanOCR on IO thread
                        FileInputStream(result.first).use { input -> // Open stream
                            FileOutputStream(targetFile).use { output -> // Open stream
                                input.copyTo(output) // Stream bytes
                            } // End FileOutputStream
                        } // End FileInputStream
                        if (result.first.exists()) result.first.delete() // Clean up cache file
                    } // End IO block
                    isImportProcessing = false // Dismiss copying modal
                    refreshDocuments() // Reload documents list
                    BackgroundProcessingManager.startBackgroundPdfToDocx(context, targetFile) // Start background conversion service
                    Toast.makeText(context, "Converting ${targetFile.name} to Word in background! Check notification bar.", Toast.LENGTH_LONG).show() // Show start Toast
                } catch (e: Exception) { // Handle failure cleanly
                    isImportProcessing = false // Dismiss modal
                    e.printStackTrace() // Log exception
                    Toast.makeText(context, "Failed to start conversion: ${e.localizedMessage}", Toast.LENGTH_LONG).show() // Show error
                } // End try-catch
            } // End coroutine
        } // End non-null uri check
    } // End conversionPdfPickerLauncher registration

    val translationDocPickerLauncher = rememberLauncherForActivityResult( // Register document picker for background translation
        contract = ActivityResultContracts.OpenDocument() // Use OpenDocument SAF contract
    ) { uri: Uri? -> // Receive selected document URI
        if (uri != null) { // Proceed only when document was chosen
            coroutineScope.launch { // Launch coroutine to copy and trigger background translation
                try { // Guard I/O and translation setup
                    isImportProcessing = true // Show modal status while copying document
                    importStatusText = "Importing document for background translation..." // Set status
                    val result = withContext(Dispatchers.IO) { // Copy content URI stream to cacheDir
                        importService.copyUriToTempFile(uri) // Copy URI to temporary file
                    } // End IO copy
                    val cleanName = result.second.replace(SANITIZE_IMPORT_REGEX, "_") // Sanitize filename
                    val finalName = if (cleanName.startsWith("Imported_", ignoreCase = true)) cleanName else "Imported_$cleanName" // Prefix with Imported_
                    val targetFile = File(pdfService.getDocumentsDirectory(), finalName) // Target file in Documents/ScanOCR
                    withContext(Dispatchers.IO) { // Copy file to Documents/ScanOCR on IO thread
                        FileInputStream(result.first).use { input -> // Open stream
                            FileOutputStream(targetFile).use { output -> // Open stream
                                input.copyTo(output) // Stream bytes
                            } // End FileOutputStream
                        } // End FileInputStream
                        if (result.first.exists()) result.first.delete() // Clean up cache file
                    } // End IO block
                    isImportProcessing = false // Dismiss copying modal
                    refreshDocuments() // Reload documents list
                    BackgroundProcessingManager.startBackgroundTranslation(context, targetFile, selectedOutputLanguage) // Start background translation
                    Toast.makeText(context, "Translating ${targetFile.name} to ${selectedOutputLanguage.displayName} in background! Check notification bar.", Toast.LENGTH_LONG).show() // Show start Toast
                } catch (e: Exception) { // Handle failure cleanly
                    isImportProcessing = false // Dismiss modal
                    e.printStackTrace() // Log exception
                    Toast.makeText(context, "Failed to start translation: ${e.localizedMessage}", Toast.LENGTH_LONG).show() // Show error
                } // End try-catch
            } // End coroutine
        } // End non-null uri check
    } // End translationDocPickerLauncher registration

    val filteredDocuments = remember(documents, currentFilter, searchQuery) { // Memoize filtered list so opening menus does not re-filter documents
        val byType = when (currentFilter) { // Filter saved documents according to active filter chip
            GalleryFilter.ALL -> documents // Return full unfiltered list
            GalleryFilter.PDF -> documents.filter { !it.isDocx } // Keep only PDF files
            GalleryFilter.DOCX -> documents.filter { it.isDocx } // Keep only Word .docx files
            GalleryFilter.IMPORTED -> documents.filter { isImportedDocument(it) } // Keep only imported files
        } // End of currentFilter when expression
        val query = searchQuery.trim() // Normalize search text
        if (query.isEmpty()) byType else byType.filter { it.name.contains(query, ignoreCase = true) } // Apply case-insensitive filename search
    } // End of filteredDocuments remember block

    val pdfCount = remember(documents) { // Memoize PDF document count across unrelated UI recompositions
        documents.count { !it.isDocx } // Count saved PDF files once per documents list change
    } // End of pdfCount remember block

    val docxCount = remember(documents) { // Memoize Word .docx document count across unrelated UI recompositions
        documents.count { it.isDocx } // Count saved DOCX files once per documents list change
    } // End of docxCount remember block

    val importedCount = remember(documents) { // Memoize imported document count across unrelated UI recompositions
        documents.count { isImportedDocument(it) } // Count imported files once per documents list change
    } // End of importedCount remember block

    Scaffold( // Provide top app bar and main gallery content container
        topBar = { // Configure Gallery TopAppBar with back navigation, AI/ML toggle, and Import menu
            TopAppBar( // Render Material 3 TopAppBar
                title = { // Display screen title and storage folder subtitle
                    Column { // Stack title above folder path caption
                        Text( // Render primary screen heading
                            text = "Saved Documents", // Display gallery title
                            fontWeight = FontWeight.Bold // Emphasize title in bold
                        ) // End of title Text
                        Text( // Render public folder path subtitle
                            text = "Documents / ScanOCR", // Show folder location
                            style = MaterialTheme.typography.labelSmall, // Use compact labelSmall style
                            color = MaterialTheme.colorScheme.onSurfaceVariant // Tint subtitle in muted surface variant color
                        ) // End of folder subtitle Text
                    } // End of title Column
                }, // End of TopAppBar title slot
                navigationIcon = { // Render back arrow button returning to camera screen
                    IconButton(onClick = onBackToCamera) { // Invoke onBackToCamera callback on tap
                        Icon( // Display back arrow vector icon
                            painter = painterResource(R.drawable.ic_arrow_back), // Load back arrow drawable
                            contentDescription = "Back to Camera" // Provide accessibility label
                        ) // End of back arrow Icon
                    } // End of navigation IconButton
                }, // End of navigationIcon slot
                actions = { // Render AI/ML Engine Toggle beside Import dropdown button
                    Row( // Arrange engine toggle pill and Import button horizontally
                        verticalAlignment = Alignment.CenterVertically, // Center controls vertically
                        horizontalArrangement = Arrangement.spacedBy(8.dp), // Space toggle and Import button 8dp apart
                        modifier = Modifier.padding(end = 8.dp) // Add 8dp trailing margin from screen edge
                    ) { // Begin TopAppBar actions Row
                        // AI / ML Engine Toggle Icon (tap toggles AI vs ML Kit; long-press opens AI Hub)
                        EngineToggleIcon( // Render animated AI/ML toggle pill
                            engineMode = engineMode, // Bind current processing engine state
                            onToggle = { // Toggle active processing engine when tapped
                                val newMode = aiModelManager.toggleEngineMode() // Flip engine mode in manager
                                if (newMode == ProcessingEngine.AI && !aiModelManager.isModelReady) { // Prompt model setup if AI weights aren't ready
                                    showAiSetupDialog = true // Open AI Model Hub dialog
                                } else { // Announce newly selected document engine via Toast
                                    val activeModel = aiModelManager.selectedModelType.value.displayName
                                    val msg = when (newMode) {
                                        ProcessingEngine.AI -> "Document Engine: $activeModel"
                                        ProcessingEngine.TESSERACT -> "Document Engine: Tesseract + Leptonica + YOLO"
                                        ProcessingEngine.ML_KIT -> "Document Engine: Hybrid ML Kit + Tesseract"
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                } // End of model readiness check
                            }, // End of onToggle handler
                            onOpenModelSettings = { showAiSetupDialog = true } // Open AI Model Hub dialog on long-press
                        ) // End of EngineToggleIcon

                        Box { // Anchor Import dropdown menu to FilledTonalButton
                            FilledTonalButton( // Render tonal Import button opening import options menu
                                onClick = { isImportMenuExpanded = true }, // Expand Import dropdown menu on tap
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp) // Apply compact button padding
                            ) { // Begin Import button content
                                Icon( // Render small document icon inside Import button
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF/document drawable
                                    contentDescription = null, // Decorative icon paired with Import text
                                    modifier = Modifier.size(16.dp) // Size icon to 16dp
                                ) // End of Import Icon
                                Spacer(modifier = Modifier.width(6.dp)) // Space icon 6dp from Import text
                                Text("Import", fontSize = 13.sp, fontWeight = FontWeight.Bold) // Render Import label
                                Spacer(modifier = Modifier.width(4.dp)) // Space label 4dp from dropdown chevron
                                Text("▼", fontSize = 9.sp) // Render downward dropdown indicator arrow
                            } // End of Import FilledTonalButton

                            DropdownMenu( // Display two-item menu for importing images or PDF/DOCX documents
                                expanded = isImportMenuExpanded, // Control menu visibility
                                onDismissRequest = { isImportMenuExpanded = false } // Close menu on outside tap
                            ) { // Begin Import DropdownMenu content
                                DropdownMenuItem( // First option: convert multiple PNG/JPEG images into a PDF
                                    text = { // Render title and explanatory subtitle
                                        Column { // Stack option title and description
                                            Text("Import Images to PDF", fontWeight = FontWeight.Bold) // Show primary action title
                                            Text( // Show supported image formats hint
                                                "Select multiple PNG / JPEG images to make a PDF", // Describe multi-image import
                                                style = MaterialTheme.typography.bodySmall, // Use compact bodySmall typography
                                                color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                            ) // End of option subtitle Text
                                        } // End of option text Column
                                    }, // End of first DropdownMenuItem text slot
                                    leadingIcon = { // Render gallery icon beside Images-to-PDF option
                                        Icon( // Display gallery drawable
                                            painter = painterResource(R.drawable.ic_gallery), // Load gallery icon
                                            contentDescription = null, // Decorative leading icon
                                            tint = MaterialTheme.colorScheme.primary, // Tint icon in theme primary color
                                            modifier = Modifier.size(20.dp) // Size icon to 20dp
                                        ) // End of gallery leading Icon
                                    }, // End of leadingIcon slot
                                    onClick = { // Close menu and launch multi-image system picker
                                        isImportMenuExpanded = false // Collapse Import dropdown
                                        multipleImagesPickerLauncher.launch( // Launch SAF multi-document picker
                                            arrayOf( // Filter picker to common raster image MIME types
                                                "image/png", // Allow PNG images
                                                "image/jpeg", // Allow JPEG images
                                                "image/jpg", // Allow alternate JPG MIME tag
                                                "image/webp", // Allow WebP images
                                                "image/*" // Allow generic image MIME types
                                            ) // End of image MIME array
                                        ) // End of multipleImagesPickerLauncher.launch call
                                    } // End of Images-to-PDF click handler
                                ) // End of Images-to-PDF DropdownMenuItem

                                HorizontalDivider() // Separate image import option from PDF/Word import option

                                DropdownMenuItem( // Second option: import an existing PDF or Word document
                                    text = { // Render title and explanatory subtitle
                                        Column { // Stack option title and description
                                            Text("Import PDF / Word Document", fontWeight = FontWeight.Bold) // Show document import title
                                            Text( // Show supported document formats hint
                                                "Open existing PDF or Word file", // Describe PDF/Word import
                                                style = MaterialTheme.typography.bodySmall, // Use compact bodySmall typography
                                                color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                            ) // End of option subtitle Text
                                        } // End of option text Column
                                    }, // End of second DropdownMenuItem text slot
                                    leadingIcon = { // Render PDF/document icon beside document import option
                                        Icon( // Display PDF vector icon
                                            painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                            contentDescription = null, // Decorative leading icon
                                            tint = MaterialTheme.colorScheme.primary, // Tint icon in theme primary color
                                            modifier = Modifier.size(20.dp) // Size icon to 20dp
                                        ) // End of PDF leading Icon
                                    }, // End of leadingIcon slot
                                    onClick = { // Close menu and launch PDF/Word document picker
                                        isImportMenuExpanded = false // Collapse Import dropdown
                                        filePickerLauncher.launch( // Launch SAF single-document picker
                                            arrayOf( // Filter picker to PDF and Microsoft Word MIME types
                                                "application/pdf", // Allow PDF files
                                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", // Allow .docx files
                                                "application/msword" // Allow legacy .doc MIME classification
                                            ) // End of document MIME array
                                        ) // End of filePickerLauncher.launch call
                                    } // End of PDF/Word import click handler
                                ) // End of PDF/Word DropdownMenuItem
                            } // End of Import DropdownMenu
                        } // End of Import menu anchor Box
                    } // End of TopAppBar actions Row
                }, // End of TopAppBar actions slot
                colors = TopAppBarDefaults.topAppBarColors( // Style TopAppBar background with Material 3 surface color
                    containerColor = MaterialTheme.colorScheme.surface // Use theme surface color
                ) // End of TopAppBar colors
            ) // End of TopAppBar
        } // End of Scaffold topBar slot
    ) { padding -> // Receive inner Scaffold padding insets
        Column( // Stack translation language header, filter chips, and saved documents list vertically
            modifier = Modifier // Fill available screen height inside Scaffold insets
                .fillMaxSize() // Occupy full screen dimensions
                .padding(padding) // Apply TopAppBar content padding
        ) { // Begin main GalleryScreen Column
            // Static, non-floating ongoing document processing & background model download panel
            // (ONLY rendered in normal layout flow inside Saved Documents view; never floats over UI!)
            SavedDocumentsActivityPanel(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
            )

            // Horizontally Scrollable Capabilities Hub Bar (OCR -> PDF-to-DOCX -> Translation -> Importing by importance)
            Surface( // Render frosted rounded surface card hosting the slidable capabilities hub
                shape = RoundedCornerShape(12.dp), // Round container card corners to 12dp
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), // Fill with translucent surfaceVariant tint
                modifier = Modifier // Expand across width with outer margins
                    .fillMaxWidth() // Span full parent width
                    .padding(horizontal = 16.dp, vertical = 6.dp) // Pad card horizontally 16dp and vertically 6dp
            ) { // Begin capabilities hub Surface
                Row( // Lay out the four capability sections in a horizontally scrollable row
                    modifier = Modifier // Fill width with horizontal scrolling enabled
                        .fillMaxWidth() // Span full width
                        .horizontalScroll(rememberScrollState()) // Allow smooth horizontal sliding
                        .padding(8.dp), // Pad contents by 8dp
                    horizontalArrangement = Arrangement.spacedBy(10.dp), // Separate capability sections by 10dp
                    verticalAlignment = Alignment.CenterVertically // Center sections vertically
                ) { // Begin capabilities hub Row
                    // Priority 1: OCR Capabilities (Engine Toggle & Dedicated Document OCR Action)
                    Surface( // Render bordered card grouping OCR engine controls
                        shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                        color = MaterialTheme.colorScheme.surface, // Fill with clean surface color
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) // Frame with subtle outline border
                    ) { // Begin OCR section Surface
                        Row( // Lay out OCR label, engine badge, and Run OCR trigger horizontally
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), // Pad contents 10dp horizontal and 6dp vertical
                            verticalAlignment = Alignment.CenterVertically, // Center controls vertically
                            horizontalArrangement = Arrangement.spacedBy(6.dp) // Space buttons 6dp apart
                        ) { // Begin OCR section Row
                            Text( // Display section rank and heading
                                text = "1. OCR:", // Show section title
                                fontWeight = FontWeight.Bold, // Bolden section title
                                fontSize = 12.sp, // Set 12sp font size
                                color = MaterialTheme.colorScheme.primary // Tint in primary color
                            ) // End of OCR section Text
                            FilledTonalButton( // Render toggle button switching AI vs ML Kit engine mode
                                onClick = { // Toggle OCR engine on tap
                                    val newMode = aiModelManager.toggleEngineMode() // Flip engine mode in manager
                                    if (newMode == ProcessingEngine.AI && !aiModelManager.isModelReady) { // Prompt setup if model not ready
                                        showAiSetupDialog = true // Open AI Model Hub dialog
                                    } else { // Announce active OCR engine via Toast
                                        val activeModel = aiModelManager.selectedModelType.value.displayName
                                        val msg = when (newMode) {
                                            ProcessingEngine.AI -> "OCR Engine: $activeModel (English & Devanagari)"
                                            ProcessingEngine.TESSERACT -> "OCR Engine: Tesseract + Leptonica + DocLayout-YOLO"
                                            ProcessingEngine.ML_KIT -> "OCR Engine: Hybrid ML Kit + Tesseract"
                                        }
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "${engineMode.glyph} ${engineMode.shortBadge} OCR",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = when (engineMode) {
                                        ProcessingEngine.AI -> CaramelAccent
                                        ProcessingEngine.TESSERACT -> Color(0xFF00ACC1)
                                        ProcessingEngine.ML_KIT -> MaterialTheme.colorScheme.primary
                                    }
                                )
                            } // End of Engine Toggle FilledTonalButton
                            OutlinedButton( // Render button prompting to run OCR on an external or new document
                                onClick = { // Launch file chooser specifically to run offline OCR
                                    filePickerLauncher.launch( // Open SAF document picker
                                        arrayOf("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/msword") // Document MIME types
                                    ) // End of launch call
                                }, // End of onClick
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                            ) { // Begin Run OCR button content
                                Text("🔍 Run OCR", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render Run OCR label
                            } // End of Run OCR OutlinedButton
                        } // End of OCR section Row
                    } // End of OCR section Surface

                    // Priority 2: PDF to Word .docx Background Conversion
                    Surface( // Render bordered card grouping PDF to DOCX background conversion controls
                        shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                        color = MaterialTheme.colorScheme.surface, // Fill with clean surface color
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) // Frame with subtle outline border
                    ) { // Begin PDF to DOCX section Surface
                        Row( // Lay out section label and conversion trigger horizontally
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), // Pad contents 10dp horizontal and 6dp vertical
                            verticalAlignment = Alignment.CenterVertically, // Center controls vertically
                            horizontalArrangement = Arrangement.spacedBy(6.dp) // Space buttons 6dp apart
                        ) { // Begin PDF to DOCX section Row
                            Text( // Display section rank and heading
                                text = "2. PDF to DOCX:", // Show section title
                                fontWeight = FontWeight.Bold, // Bolden section title
                                fontSize = 12.sp, // Set 12sp font size
                                color = MaterialTheme.colorScheme.primary // Tint in primary color
                            ) // End of PDF to DOCX section Text
                            FilledTonalButton( // Render button launching PDF picker for background conversion
                                onClick = { // Launch PDF document picker
                                    conversionPdfPickerLauncher.launch( // Open SAF document chooser filtered to PDF
                                        arrayOf("application/pdf") // Allow PDF documents only
                                    ) // End of launch call
                                }, // End of onClick
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                            ) { // Begin PDF to DOCX button content
                                Text("📄 Convert PDF", fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render button label
                            } // End of FilledTonalButton
                        } // End of PDF to DOCX section Row
                    } // End of PDF to DOCX section Surface

                    // Priority 3: Translation Capabilities (Target Language Dropdown & 100% ML Kit Indicator)
                    Surface( // Render bordered card grouping offline translation controls
                        shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                        color = MaterialTheme.colorScheme.surface, // Fill with clean surface color
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) // Frame with subtle outline border
                    ) { // Begin translation section Surface
                        Row( // Lay out translation label and target language dropdown horizontally
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), // Pad contents 10dp horizontal and 6dp vertical
                            verticalAlignment = Alignment.CenterVertically, // Center controls vertically
                            horizontalArrangement = Arrangement.spacedBy(6.dp) // Space elements 6dp apart
                        ) { // Begin translation section Row
                            Text( // Display section rank and heading
                                text = "3. Translate:", // Show section title
                                fontWeight = FontWeight.Bold, // Bolden section title
                                fontSize = 12.sp, // Set 12sp font size
                                color = MaterialTheme.colorScheme.primary // Tint in primary color
                            ) // End of translation section Text
                            Box { // Anchor target language DropdownMenu to button
                                FilledTonalButton( // Render button displaying active target translation language
                                    onClick = { isTopLangMenuExpanded = true }, // Expand language menu on tap
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                    shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                                ) { // Begin language selector button content
                                    Icon( // Render translation vector icon
                                        painter = painterResource(R.drawable.ic_translate), // Load translate drawable
                                        contentDescription = null, // Decorative icon
                                        modifier = Modifier.size(13.dp) // Size icon to 13dp
                                    ) // End of translate Icon
                                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                                    Text(selectedOutputLanguage.displayName, fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render language display name
                                    Spacer(modifier = Modifier.width(4.dp)) // Space name 4dp from dropdown chevron
                                    Text("▼", fontSize = 8.sp) // Render downward arrow
                                } // End of language selector FilledTonalButton

                                DropdownMenu( // List all supported Google ML Kit target languages
                                    expanded = isTopLangMenuExpanded, // Control dropdown visibility
                                    onDismissRequest = { isTopLangMenuExpanded = false } // Close on outside tap
                                ) { // Begin DropdownMenu content
                                    Text( // Render informative menu header
                                        text = "Select Output Language (Google ML Kit)", // Menu title
                                        style = MaterialTheme.typography.labelSmall, // Use compact labelSmall style
                                        color = MaterialTheme.colorScheme.primary, // Tint header in primary color
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp) // Pad menu header
                                    ) // End of menu header Text
                                    SupportedTranslationLanguage.entries.forEach { lang -> // Iterate over all supported translation languages
                                        DropdownMenuItem( // Render selectable row for each language
                                            text = { // Lay out English name, native script, and active checkmark
                                                Row( // Arrange language names and checkmark horizontally
                                                    modifier = Modifier.fillMaxWidth(), // Span full item width
                                                    horizontalArrangement = Arrangement.SpaceBetween, // Separate text and checkmark
                                                    verticalAlignment = Alignment.CenterVertically // Center elements vertically
                                                ) { // Begin language row
                                                    Text( // Display bilingual language name
                                                        text = "${lang.displayName} (${lang.nativeName})", // Format bilingual label
                                                        fontWeight = if (selectedOutputLanguage == lang) FontWeight.Bold else FontWeight.Normal // Bolden active language
                                                    ) // End of language Text
                                                    if (selectedOutputLanguage == lang) { // Show checkmark if active
                                                        Spacer(modifier = Modifier.width(8.dp)) // Space before checkmark
                                                        Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold) // Render checkmark
                                                    } // End of checkmark conditional
                                                } // End of language row
                                            }, // End of text slot
                                            onClick = { // Select language and close menu
                                                selectedOutputLanguage = lang // Commit chosen output language
                                                isTopLangMenuExpanded = false // Collapse dropdown menu
                                            } // End of onClick
                                        ) // End of DropdownMenuItem
                                    } // End of SupportedTranslationLanguage loop
                                } // End of DropdownMenu
                            } // End of DropdownMenu anchor Box
                            OutlinedButton( // Render button importing document for background translation
                                onClick = { // Launch document picker for translation
                                    translationDocPickerLauncher.launch( // Open SAF document chooser
                                        arrayOf("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/msword") // Document MIME types
                                    ) // End of launch call
                                }, // End of onClick
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                            ) { // Begin Translate Document button content
                                Text("文 Translate Doc", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render button label
                            } // End of OutlinedButton
                        } // End of translation section Row
                    } // End of translation section Surface

                    // Priority 4: Importing Capabilities (Images to PDF & Document Import)
                    Surface( // Render bordered card grouping importing shortcuts
                        shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                        color = MaterialTheme.colorScheme.surface, // Fill with clean surface color
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) // Frame with subtle outline border
                    ) { // Begin importing section Surface
                        Row( // Lay out import label and shortcut buttons horizontally
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), // Pad contents 10dp horizontal and 6dp vertical
                            verticalAlignment = Alignment.CenterVertically, // Center controls vertically
                            horizontalArrangement = Arrangement.spacedBy(6.dp) // Space buttons 6dp apart
                        ) { // Begin importing section Row
                            Text( // Display section rank and heading
                                text = "4. Import:", // Show section title
                                fontWeight = FontWeight.Bold, // Bolden section title
                                fontSize = 12.sp, // Set 12sp font size
                                color = MaterialTheme.colorScheme.primary // Tint in primary color
                            ) // End of importing section Text
                            FilledTonalButton( // Render button creating PDF from selected gallery images
                                onClick = { // Launch multi-image system picker
                                    multipleImagesPickerLauncher.launch( // Open image picker
                                        arrayOf("image/png", "image/jpeg", "image/jpg", "image/webp", "image/*") // Filter to image MIME types
                                    ) // End of launch call
                                }, // End of onClick
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                            ) { // Begin Images to PDF button content
                                Icon( // Render gallery vector icon
                                    painter = painterResource(R.drawable.ic_gallery), // Load gallery drawable
                                    contentDescription = null, // Decorative icon
                                    modifier = Modifier.size(14.dp) // Size icon to 14dp
                                ) // End of gallery Icon
                                Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                                Text("+ Images to PDF", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render button label
                            } // End of Images to PDF FilledTonalButton
                            OutlinedButton( // Render button importing external PDF or Word documents
                                onClick = { // Launch SAF document picker
                                    filePickerLauncher.launch( // Open document picker
                                        arrayOf( // Filter to document MIME types
                                            "application/pdf", // Allow PDF
                                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", // Allow .docx
                                            "application/msword" // Allow .doc
                                        ) // End of document MIME array
                                    ) // End of launch call
                                }, // End of onClick
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Apply compact padding
                                shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                            ) { // Begin Import File button content
                                Icon( // Render document vector icon
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                    contentDescription = null, // Decorative icon
                                    modifier = Modifier.size(14.dp) // Size icon to 14dp
                                ) // End of document Icon
                                Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                                Text("Import File", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render button label
                            } // End of Import File OutlinedButton
                        } // End of importing section Row
                    } // End of importing section Surface
                } // End of capabilities hub Row
            } // End of capabilities hub Surface

            // Horizontally scrollable Filter Chips Row (All | PDF | Word .docx | Imported) using memoized counts
            if (documents.isNotEmpty()) { // Show search + filter bar only when at least one saved document exists
                OutlinedTextField( // Filename search field
                    value = searchQuery, // Bind search text
                    onValueChange = { searchQuery = it }, // Update query on typing
                    modifier = Modifier // Span width with margins
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    singleLine = true, // One-line search
                    placeholder = { Text("Search documents", fontSize = 13.sp) }, // Hint text
                    trailingIcon = { // Clear button when query is not empty
                        if (searchQuery.isNotEmpty()) {
                            TextButton(onClick = { searchQuery = "" }) { Text("Clear", fontSize = 12.sp, color = CaramelAccent) }
                        }
                    },
                    shape = RoundedCornerShape(14.dp), // Rounded glass field
                    colors = OutlinedTextFieldDefaults.colors( // Dark brown theme colors
                        focusedBorderColor = CaramelAccent,
                        unfocusedBorderColor = DarkBrown600,
                        focusedTextColor = WarmOffWhite,
                        unfocusedTextColor = WarmOffWhite,
                        cursorColor = CaramelAccent
                    )
                ) // End search field
                Row( // Arrange filter chips horizontally with scroll support
                    modifier = Modifier // Span width with horizontal scroll and padding
                        .fillMaxWidth() // Fill parent width
                        .horizontalScroll(rememberScrollState()) // Allow scrolling across chips on narrow screens
                        .padding(horizontal = 16.dp, vertical = 6.dp), // Pad chip row horizontally 16dp and vertically 6dp
                    horizontalArrangement = Arrangement.spacedBy(8.dp), // Separate filter chips by 8dp
                    verticalAlignment = Alignment.CenterVertically // Align chips vertically
                ) { // Begin filter chips Row
                    FilterChip( // Render "All" filter chip with total document count
                        selected = currentFilter == GalleryFilter.ALL, // Highlight when ALL filter is active
                        onClick = { currentFilter = GalleryFilter.ALL }, // Activate ALL filter on tap
                        label = { // Render single-line chip label
                            Text( // Display All count
                                text = "All (${documents.size})", // Show total saved document count
                                maxLines = 1, // Prevent wrapping inside chip
                                softWrap = false // Disable soft line breaks
                            ) // End of All chip Text
                        } // End of All chip label
                    ) // End of All FilterChip
                    FilterChip( // Render "PDF" filter chip using memoized pdfCount
                        selected = currentFilter == GalleryFilter.PDF, // Highlight when PDF filter is active
                        onClick = { currentFilter = GalleryFilter.PDF }, // Activate PDF filter on tap
                        label = { // Render single-line chip label
                            Text( // Display memoized PDF count
                                text = "PDF ($pdfCount)", // Show memoized PDF document count
                                maxLines = 1, // Prevent wrapping inside chip
                                softWrap = false // Disable soft line breaks
                            ) // End of PDF chip Text
                        } // End of PDF chip label
                    ) // End of PDF FilterChip
                    FilterChip( // Render "Word .docx" filter chip using memoized docxCount
                        selected = currentFilter == GalleryFilter.DOCX, // Highlight when DOCX filter is active
                        onClick = { currentFilter = GalleryFilter.DOCX }, // Activate DOCX filter on tap
                        label = { // Render single-line chip label
                            Text( // Display memoized DOCX count
                                text = "Word .docx ($docxCount)", // Show memoized Word document count
                                maxLines = 1, // Prevent wrapping inside chip
                                softWrap = false // Disable soft line breaks
                            ) // End of DOCX chip Text
                        } // End of DOCX chip label
                    ) // End of DOCX FilterChip
                    FilterChip( // Render "Imported" filter chip using memoized importedCount
                        selected = currentFilter == GalleryFilter.IMPORTED, // Highlight when IMPORTED filter is active
                        onClick = { currentFilter = GalleryFilter.IMPORTED }, // Activate IMPORTED filter on tap
                        label = { // Render single-line chip label
                            Text( // Display memoized imported count
                                text = "Imported ($importedCount)", // Show memoized imported document count
                                maxLines = 1, // Prevent wrapping inside chip
                                softWrap = false // Disable soft line breaks
                            ) // End of Imported chip Text
                        } // End of Imported chip label
                    ) // End of Imported FilterChip
                } // End of filter chips Row
            } // End of non-empty documents filter bar conditional

            Box( // Host LazyColumn document list, empty state, and modal AlertDialogs
                modifier = Modifier // Fill remaining screen height below filter chips
                    .fillMaxSize() // Expand to full width and height
                    .weight(1f) // Occupy remaining vertical space in Column
            ) { // Begin main content Box
                if (filteredDocuments.isEmpty()) { // Render informative empty state when no documents match filter
                    Column( // Center empty-state illustration, message, and quick action buttons
                        modifier = Modifier // Fill viewport with 32dp padding
                            .fillMaxSize() // Occupy full content box
                            .padding(32.dp), // Pad empty state generously
                        horizontalAlignment = Alignment.CenterHorizontally, // Center icon, text, and buttons horizontally
                        verticalArrangement = Arrangement.Center // Center content vertically
                    ) { // Begin empty-state Column
                        Icon( // Display large muted PDF/document outline icon
                            painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                            contentDescription = null, // Decorative empty-state illustration
                            modifier = Modifier.size(72.dp), // Size illustration to 72dp
                            tint = MaterialTheme.colorScheme.outline // Tint icon in subtle outline gray
                        ) // End of empty-state Icon
                        Spacer(modifier = Modifier.height(16.dp)) // Insert 16dp vertical gap below icon
                        Text( // Display context-sensitive empty-state heading
                            text = if (documents.isEmpty()) "No saved documents yet" else "No matching files", // Distinguish empty folder vs empty filter
                            style = MaterialTheme.typography.titleMedium, // Use titleMedium style
                            fontWeight = FontWeight.SemiBold // Render heading in semi-bold
                        ) // End of empty-state heading Text
                        Spacer(modifier = Modifier.height(8.dp)) // Insert 8dp gap above description
                        Text( // Explain where generated and imported files are stored
                            text = "Your generated PDF and .docx files, as well as imported documents, are stored in your phone's Documents/ScanOCR folder.", // Describe storage folder
                            style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                            color = MaterialTheme.colorScheme.onSurfaceVariant, // Tint description in muted surface variant
                            modifier = Modifier.padding(horizontal = 16.dp) // Add horizontal padding for comfortable line width
                        ) // End of empty-state description Text
                        Spacer(modifier = Modifier.height(24.dp)) // Insert 24dp gap above quick-start buttons
                        Column( // Stack primary Scan Document button above secondary Import buttons
                            modifier = Modifier // Span width with 24dp horizontal inset
                                .fillMaxWidth() // Fill parent width
                                .padding(horizontal = 24.dp), // Inset button group horizontally
                            horizontalAlignment = Alignment.CenterHorizontally, // Center buttons
                            verticalArrangement = Arrangement.spacedBy(10.dp) // Space button rows 10dp apart
                        ) { // Begin empty-state actions Column
                            Button( // Render primary CTA returning to camera scanner
                                onClick = onBackToCamera, // Navigate to camera on tap
                                modifier = Modifier.fillMaxWidth() // Expand button across group width
                            ) { // Begin Scan Document button content
                                Text("Scan Document", fontWeight = FontWeight.SemiBold) // Display Scan Document label
                            } // End of Scan Document Button
                            Row( // Place Images-to-PDF and Import File buttons side by side
                                modifier = Modifier.fillMaxWidth(), // Span group width
                                horizontalArrangement = Arrangement.spacedBy(8.dp), // Space secondary buttons 8dp apart
                                verticalAlignment = Alignment.CenterVertically // Align secondary buttons vertically
                            ) { // Begin secondary import buttons Row
                                FilledTonalButton( // Render Images to PDF shortcut button
                                    onClick = { // Launch multi-image picker directly
                                        multipleImagesPickerLauncher.launch( // Open SAF multi-image chooser
                                            arrayOf( // Pass supported image MIME types
                                                "image/png", // Allow PNG files
                                                "image/jpeg", // Allow JPEG files
                                                "image/jpg", // Allow JPG MIME alias
                                                "image/webp", // Allow WebP files
                                                "image/*" // Allow all raster images
                                            ) // End of image MIME array
                                        ) // End of launcher invocation
                                    }, // End of Images to PDF click handler
                                    modifier = Modifier.weight(1f), // Share 50% row width
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp) // Apply compact padding
                                ) { // Begin Images to PDF button content
                                    Icon( // Display gallery icon
                                        painter = painterResource(R.drawable.ic_gallery), // Load gallery drawable
                                        contentDescription = null, // Decorative icon
                                        modifier = Modifier.size(16.dp) // Size icon to 16dp
                                    ) // End of gallery Icon
                                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from label
                                    Text("Images to PDF", maxLines = 1) // Display single-line button text
                                } // End of Images to PDF FilledTonalButton
                                OutlinedButton( // Render Import File shortcut button
                                    onClick = { // Launch PDF/Word document picker directly
                                        filePickerLauncher.launch( // Open SAF document chooser
                                            arrayOf( // Pass PDF and Word MIME types
                                                "application/pdf", // Allow PDF files
                                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", // Allow .docx files
                                                "application/msword" // Allow legacy .doc files
                                            ) // End of document MIME array
                                        ) // End of launcher invocation
                                    }, // End of Import File click handler
                                    modifier = Modifier.weight(1f), // Share 50% row width
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp) // Apply compact padding
                                ) { // Begin Import File button content
                                    Icon( // Display PDF/document icon
                                        painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                        contentDescription = null, // Decorative icon
                                        modifier = Modifier.size(16.dp) // Size icon to 16dp
                                    ) // End of document Icon
                                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from label
                                    Text("Import File", maxLines = 1) // Display single-line button text
                                } // End of Import File OutlinedButton
                            } // End of secondary import buttons Row
                        } // End of empty-state actions Column
                    } // End of empty-state Column
                } else { // Render virtualized LazyColumn of saved document cards
                    LazyColumn( // Display scrollable list of matching PDF and DOCX files
                        modifier = Modifier.fillMaxSize(), // Fill content viewport
                        contentPadding = PaddingValues(16.dp), // Pad list edges by 16dp
                        verticalArrangement = Arrangement.spacedBy(12.dp) // Space document cards 12dp apart
                    ) { // Begin LazyColumn scope
                        items(filteredDocuments, key = { it.file.absolutePath }) { doc -> // Key each card by unique absolute file path
                            DocumentCard( // Render individual saved document card with open, ocr, translate, share, and delete actions
                                document = doc, // Pass SavedDocument metadata
                                onOpen = { openDocument(context, doc.file) }, // Open file in external viewer on card tap
                                onViewFormatAccurate = { openFormatAccurateViewerForDoc(doc) }, // Open document in format-accurate in-app viewer
                                onOcr = { documentToOcr = doc }, // Open OCR configuration dialog for this document
                                onConvertToDocx = if (!doc.isDocx) { { documentToConvert = doc } } else null, // Open conversion dialog for PDF files
                                onShare = { shareDocument(context, doc.file) }, // Launch system share chooser on share icon tap
                                onTranslate = { // Open translation target selector dialog for this document
                                    documentToTranslate = doc // Set target document for translation dialog
                                }, // End of onTranslate callback
                                onDelete = { documentToDelete = doc } // Open delete confirmation dialog for this document
                            ) // End of DocumentCard
                        } // End of LazyColumn items builder
                    } // End of LazyColumn
                } // End of empty vs populated list conditional

                // Delete confirmation AlertDialog
                documentToDelete?.let { doc -> // Show confirmation dialog whenever a document is queued for deletion
                    AlertDialog( // Render Material 3 confirmation dialog
                        onDismissRequest = { documentToDelete = null }, // Cancel deletion if dismissed outside
                        title = { Text("Delete Document") }, // Display dialog title
                        text = { Text("Are you sure you want to delete '${doc.name}'? This action cannot be undone.") }, // Warn user deletion is permanent
                        confirmButton = { // Render destructive Delete confirmation button
                            TextButton( // Trigger background file deletion and list refresh
                                onClick = { // Handle confirmed document deletion
                                    documentToDelete = null // Dismiss dialog immediately for responsive UX
                                    coroutineScope.launch { // Perform file deletion off the main UI thread
                                        val success = withContext(Dispatchers.IO) { // Delete file on IO thread pool
                                            pdfService.deleteSavedDocument(doc.file) // Remove file from Documents/ScanOCR
                                        } // End of IO deletion block
                                        if (success) { // Notify user and reload list when deletion succeeded
                                            Toast.makeText(context, "Deleted ${doc.name}", Toast.LENGTH_SHORT).show() // Show deletion Toast
                                            refreshDocuments() // Reload saved documents asynchronously
                                        } // End of deletion success check
                                    } // End of deletion coroutine
                                } // End of Delete confirm click handler
                            ) { // Begin Delete button content
                                Text("Delete", color = MaterialTheme.colorScheme.error) // Tint Delete label in error red
                            } // End of Delete TextButton
                        }, // End of confirmButton slot
                        dismissButton = { // Render Cancel button keeping the file intact
                            TextButton(onClick = { documentToDelete = null }) { // Clear pending deletion state
                                Text("Cancel") // Display Cancel label
                            } // End of Cancel TextButton
                        } // End of dismissButton slot
                    ) // End of Delete confirmation AlertDialog
                } // End of documentToDelete dialog block

                // PDF to Word .docx Background Conversion Dialog
                documentToConvert?.let { doc -> // Display conversion dialog when requested on a PDF card
                    AlertDialog( // Render Material 3 confirmation dialog
                        onDismissRequest = { documentToConvert = null }, // Close dialog on outside tap
                        title = { // Render title with leading Word document icon
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align icon and title horizontally
                                Icon( // Render PDF/document icon
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                    contentDescription = null, // Decorative title icon
                                    tint = MaterialTheme.colorScheme.primary, // Tint icon in primary color
                                    modifier = Modifier.size(24.dp) // Size icon to 24dp
                                ) // End of conversion title Icon
                                Spacer(modifier = Modifier.width(8.dp)) // Space icon 8dp from title
                                Text("Convert PDF to Word .docx") // Display dialog heading
                            } // End of title Row
                        }, // End of title slot
                        text = { // Render file details and background processing explanation
                            Column( // Stack document name and explanation vertically
                                modifier = Modifier // Fill dialog width with scroll support
                                    .fillMaxWidth() // Span full dialog width
                                    .verticalScroll(rememberScrollState()), // Enable scrolling
                                verticalArrangement = Arrangement.spacedBy(10.dp) // Space items 10dp apart
                            ) { // Begin conversion dialog Column
                                Text( // Display target file name
                                    text = "Target PDF: ${doc.name}", // Show PDF filename
                                    style = MaterialTheme.typography.bodyMedium, // Body typography
                                    fontWeight = FontWeight.SemiBold // Semi-bold
                                ) // End of target file Text

                                Surface( // Render background processing explanation card
                                    shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f), // Light tint
                                    modifier = Modifier.fillMaxWidth() // Span full dialog width
                                ) { // Begin explanation card Surface
                                    Column(modifier = Modifier.padding(10.dp)) { // Pad content by 10dp
                                        Text( // Heading for background conversion capability
                                            text = "⚙ Background Document Conversion", // Card title
                                            style = MaterialTheme.typography.labelMedium, // Label style
                                            fontWeight = FontWeight.Bold, // Bold
                                            color = MaterialTheme.colorScheme.primary // Primary tint
                                        ) // End card title Text
                                        Spacer(modifier = Modifier.height(4.dp)) // Space 4dp
                                        Text( // Explanatory bullet points
                                            text = "• Runs in the background with ongoing status bar notifications.\n• Continues processing even if you minimize or leave the app.\n• Extracts text & layouts using Google ML Kit and format reconstruction.\n• Creates '${doc.file.nameWithoutExtension}_Converted.docx' in Documents/ScanOCR.", // Explanation text
                                            style = MaterialTheme.typography.bodySmall, // Small body typography
                                            color = MaterialTheme.colorScheme.onSurfaceVariant // Muted color
                                        ) // End explanation Text
                                    } // End explanation Column
                                } // End explanation Surface
                            } // End conversion dialog Column
                        }, // End text slot
                        confirmButton = { // Primary button launching background conversion
                            Button( // Trigger background conversion service
                                onClick = { // Start background task
                                    val target = doc // Capture target document
                                    documentToConvert = null // Dismiss dialog
                                    BackgroundProcessingManager.startBackgroundPdfToDocx(context, target.file) // Start foreground service
                                    Toast.makeText(context, "Converting ${target.name} to Word in background! Check notification bar.", Toast.LENGTH_LONG).show() // Show Toast
                                } // End onClick
                            ) { // Begin button content
                                Text("Convert in Background") // Button label
                            } // End Button
                        }, // End confirmButton slot
                        dismissButton = { // Cancel button
                            TextButton(onClick = { documentToConvert = null }) { // Clear dialog state
                                Text("Cancel") // Cancel label
                            } // End TextButton
                        } // End dismissButton slot
                    ) // End of conversion AlertDialog
                } // End of documentToConvert conditional

                // Translate Document Dialog with interactive Output Language Selector
                documentToTranslate?.let { doc -> // Render translation dialog when user taps translate on a document card
                    var dialogTargetLanguage by remember(doc) { mutableStateOf(selectedOutputLanguage) } // Initialize dialog language from global selection
                    val cleanBaseName = remember(doc.file.nameWithoutExtension) { // Memoize stripped base filename
                        translationService.cleanTranslatedSuffix(doc.file.nameWithoutExtension) // Remove any prior _Translated_<LANG> suffix
                    } // End of cleanBaseName remember block
                    val targetFileName = "${cleanBaseName}_Translated_${dialogTargetLanguage.fileSuffix}.docx" // Preview exact output DOCX filename

                    AlertDialog( // Render Material 3 translation setup dialog
                        onDismissRequest = { documentToTranslate = null }, // Close dialog on outside tap
                        title = { // Render dialog title with leading translate icon
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align icon and title horizontally
                                Icon( // Display translate icon
                                    painter = painterResource(R.drawable.ic_translate), // Load translate drawable
                                    contentDescription = null, // Decorative dialog title icon
                                    tint = MaterialTheme.colorScheme.primary, // Tint icon in primary color
                                    modifier = Modifier.size(24.dp) // Size icon to 24dp
                                ) // End of translate title Icon
                                Spacer(modifier = Modifier.width(8.dp)) // Space icon 8dp from title text
                                Text("Translate Document") // Display dialog title text
                            } // End of dialog title Row
                        }, // End of title slot
                        text = { // Render scrollable language picker cards and output filename preview
                            Column( // Stack source filename, language cards, and output preview box
                                modifier = Modifier // Fill dialog width with vertical scroll
                                    .fillMaxWidth() // Span dialog content width
                                    .verticalScroll(rememberScrollState()), // Scroll cleanly across all 7 languages
                                verticalArrangement = Arrangement.spacedBy(10.dp) // Space sections 10dp apart
                            ) { // Begin dialog body Column
                                Text( // Display source document name
                                    text = "Document: ${doc.name}", // Format source filename
                                    style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                                    fontWeight = FontWeight.Medium // Render in medium weight
                                ) // End of source document Text

                                Text( // Display language selector prompt
                                    text = "Select Output Language:", // Prompt user to pick target language
                                    style = MaterialTheme.typography.labelLarge, // Use labelLarge typography
                                    color = MaterialTheme.colorScheme.primary, // Tint prompt in primary color
                                    fontWeight = FontWeight.Bold // Emphasize prompt in bold
                                ) // End of language prompt Text

                                // Selectable Language Cards for every SupportedTranslationLanguage
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { // Stack language option cards 6dp apart
                                    SupportedTranslationLanguage.entries.forEach { lang -> // Render card for each supported language
                                        val isSelected = dialogTargetLanguage == lang // Check if this language is currently selected
                                        Surface( // Render tappable language selection card
                                            shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), // Highlight active card
                                            border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null, // Outline active card
                                            modifier = Modifier // Expand across dialog width and handle tap
                                                .fillMaxWidth() // Span full width
                                                .clickable { // Select tapped language for both dialog and top bar
                                                    dialogTargetLanguage = lang // Update dialog language selection
                                                    selectedOutputLanguage = lang // Sync global output language header
                                                } // End of clickable modifier
                                        ) { // Begin language card Surface
                                            Row( // Place English/native language names on left and selection dot on right
                                                modifier = Modifier // Fill card width with compact padding
                                                    .fillMaxWidth() // Span card width
                                                    .padding(horizontal = 12.dp, vertical = 8.dp), // Pad card contents
                                                horizontalArrangement = Arrangement.SpaceBetween, // Push labels and dot apart
                                                verticalAlignment = Alignment.CenterVertically // Center labels and dot vertically
                                            ) { // Begin language card Row
                                                Column { // Stack English display name above native script name
                                                    Text( // Render English language name
                                                        text = lang.displayName, // Show display name
                                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium, // Bolden active item
                                                        fontSize = 13.sp // Set 13sp font size
                                                    ) // End of English name Text
                                                    Text( // Render native script language name (e.g., मराठी, ગુજરાતી, বাংলা)
                                                        text = lang.nativeName, // Show native script name
                                                        style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant // Match contrast to container
                                                    ) // End of native name Text
                                                } // End of language names Column
                                                if (isSelected) { // Show filled primary dot on selected language card
                                                    Text( // Render bullet indicator glyph
                                                        text = "●", // Display filled circle indicator
                                                        color = MaterialTheme.colorScheme.primary, // Tint indicator in primary color
                                                        fontWeight = FontWeight.Bold, // Render bold glyph
                                                        fontSize = 14.sp // Set 14sp glyph size
                                                    ) // End of selected indicator Text
                                                } // End of selected dot conditional
                                            } // End of language card Row
                                        } // End of language card Surface
                                    } // End of SupportedTranslationLanguage loop
                                } // End of language cards Column

                                Surface( // Render preview box showing output DOCX filename and preservation note
                                    shape = RoundedCornerShape(8.dp), // Round preview box corners to 8dp
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f), // Tint box lightly with primaryContainer
                                    modifier = Modifier.fillMaxWidth() // Span dialog width
                                ) { // Begin output preview Surface
                                    Column(modifier = Modifier.padding(10.dp)) { // Pad preview text by 10dp
                                        Text( // Show exact generated Word .docx filename
                                            text = "Output file: $targetFileName", // Format target output filename
                                            style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                            fontWeight = FontWeight.SemiBold // Emphasize filename in semi-bold
                                        ) // End of output filename Text
                                        Text( // Explain destination directory and layout preservation
                                            text = "Saved to Documents/ScanOCR with formatting & layout preserved.", // Describe output behavior
                                            style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                            color = MaterialTheme.colorScheme.onSurfaceVariant // Tint note in muted color
                                        ) // End of preservation note Text
                                    } // End of output preview Column
                                } // End of output preview Surface
                            } // End of dialog body Column
                        }, // End of text slot
                        confirmButton = { // Primary action starting background translation
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { // Arrange action buttons horizontally
                                OutlinedButton( // Render secondary button to translate directly on screen
                                    onClick = { // Start asynchronous translation workflow in foreground
                                        val targetDoc = doc // Capture document being translated
                                        val chosenLang = dialogTargetLanguage // Capture chosen output language
                                        documentToTranslate = null // Dismiss setup dialog before showing progress dialog

                                        activeForegroundJob?.cancel()
                                        val fgTransId = "fg_trans_${System.currentTimeMillis()}"
                                        activeForegroundTaskId = fgTransId
                                        val job = coroutineScope.launch { // Launch cancellable foreground translation coroutine
                                            try { // Guard inspection and translation calls
                                                translatingTargetLang = chosenLang // Set target language for progress dialog
                                                isTranslating = true // Display cancellable Translating progress dialog
                                                BackgroundProcessingManager.updateTask(
                                                    BackgroundProcessingTask(
                                                        id = fgTransId,
                                                        type = BackgroundTaskType.TRANSLATION,
                                                        documentName = targetDoc.name,
                                                        statusMessage = "Translating ${targetDoc.name} into ${chosenLang.displayName}..."
                                                    )
                                                )

                                                val outcome = translationService.translateDocument(targetDoc.file, chosenLang) // Run offline document translation
                                                when (outcome) { // Handle structured TranslationOutcome result
                                                    is TranslationOutcome.Success -> {
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTransId,
                                                                type = BackgroundTaskType.TRANSLATION,
                                                                documentName = targetDoc.name,
                                                                targetFileName = outcome.file.name,
                                                                statusMessage = "Translated to ${outcome.targetLanguage.displayName}: ${outcome.file.name}",
                                                                isCompleted = true
                                                            )
                                                        )
                                                        Toast.makeText(
                                                            context,
                                                            "Translated to ${outcome.targetLanguage.displayName} and saved:\n${outcome.file.name}",
                                                            Toast.LENGTH_LONG
                                                        ).show()
                                                        refreshDocuments()
                                                    }
                                                    is TranslationOutcome.AlreadyEnglish -> {
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTransId,
                                                                type = BackgroundTaskType.TRANSLATION,
                                                                documentName = targetDoc.name,
                                                                statusMessage = outcome.message,
                                                                isCompleted = true
                                                            )
                                                        )
                                                        Toast.makeText(context, outcome.message, Toast.LENGTH_LONG).show()
                                                        englishAlertMessage = outcome.message
                                                    }
                                                    is TranslationOutcome.Error -> {
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTransId,
                                                                type = BackgroundTaskType.TRANSLATION,
                                                                documentName = targetDoc.name,
                                                                statusMessage = outcome.message,
                                                                isError = true,
                                                                errorMessage = outcome.message
                                                            )
                                                        )
                                                        Toast.makeText(context, outcome.message, Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            } catch (e: CancellationException) {
                                                BackgroundProcessingManager.markTaskCancelled(fgTransId, "Translation cancelled by user")
                                                throw e
                                            } finally {
                                                BackgroundProcessingManager.unregisterCancelHandler(fgTransId)
                                                isTranslating = false
                                                if (activeForegroundTaskId == fgTransId) {
                                                    activeForegroundTaskId = null
                                                    activeForegroundJob = null
                                                }
                                            }
                                        }
                                        activeForegroundJob = job
                                        BackgroundProcessingManager.registerCancelHandler(fgTransId) {
                                            job.cancel(CancellationException("Cancelled by user"))
                                        }
                                    } // End of foreground click handler
                                ) { // Begin OutlinedButton content
                                    Text("Run on Screen") // Screen action label
                                } // End of OutlinedButton

                                Button( // Primary button launching background translation service
                                    onClick = { // Start background translation task
                                        val targetDoc = doc // Capture target document
                                        val chosenLang = dialogTargetLanguage // Capture chosen target language
                                        documentToTranslate = null // Dismiss dialog
                                        BackgroundProcessingManager.startBackgroundTranslation(context, targetDoc.file, chosenLang) // Launch Foreground Service
                                        Toast.makeText(context, "Translating ${targetDoc.name} in background! Check notification bar.", Toast.LENGTH_LONG).show() // Show Toast
                                    } // End background onClick
                                ) { // Begin Button content
                                    Text("Translate in Background") // Background CTA label
                                } // End of Button
                            } // End Row
                        }, // End of confirmButton slot
                        dismissButton = { // Render Cancel button closing translation setup dialog
                            TextButton(onClick = { documentToTranslate = null }) { // Clear pending translation state
                                Text("Cancel") // Display Cancel label
                            } // End of Cancel TextButton
                        } // End of dismissButton slot
                    ) // End of Translate Document AlertDialog
                } // End of documentToTranslate dialog block

                // OCR Document Dialog for executing offline OCR on any saved PDF or DOCX file (outputs editable Word .docx only)
                documentToOcr?.let { doc -> // Display OCR setup dialog when user taps OCR on a document card
                    val previewCleanBase = doc.file.nameWithoutExtension.removeSuffix("_OCR") // Compute target base filename without duplicate suffix
                    val previewOutputName = "${previewCleanBase}_OCR.docx" // Preview editable Word .docx output filename

                    AlertDialog( // Render Material 3 OCR setup dialog
                        onDismissRequest = { documentToOcr = null }, // Close dialog on outside tap
                        title = { // Render title with leading OCR icon
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align title icon and text
                                Icon( // Render document/OCR icon
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load document drawable
                                    contentDescription = null, // Decorative icon
                                    tint = MaterialTheme.colorScheme.primary, // Tint icon in primary color
                                    modifier = Modifier.size(24.dp) // Size icon to 24dp
                                ) // End of OCR Icon
                                Spacer(modifier = Modifier.width(8.dp)) // Space icon 8dp from title text
                                Text("Document OCR to Word") // Display dialog heading
                            } // End of title Row
                        }, // End of title slot
                        text = { // Render document details, engine notice, and Word-only export notice
                            Column( // Stack document name, engine summary, and output details vertically
                                modifier = Modifier // Fill dialog width with scroll support
                                    .fillMaxWidth() // Span full width
                                    .verticalScroll(rememberScrollState()), // Enable smooth scrolling
                                verticalArrangement = Arrangement.spacedBy(10.dp) // Space items 10dp apart
                            ) { // Begin OCR dialog Column
                                Text( // Display target file name
                                    text = "Target: ${doc.name}", // Show document name
                                    style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                                    fontWeight = FontWeight.SemiBold // Render in semi-bold
                                ) // End of target file Text

                                Surface( // Render engine routing explanation card
                                    shape = RoundedCornerShape(8.dp), // Round card corners to 8dp
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f), // Tint container lightly
                                    modifier = Modifier.fillMaxWidth() // Span full dialog width
                                ) { // Begin engine card Surface
                                    Column(modifier = Modifier.padding(10.dp)) { // Pad engine details by 10dp
                                        when { // Display active engine summary matching all 3 processing modes
                                            engineMode == ProcessingEngine.AI && aiModelManager.isModelReady -> { // AI VLM engine mode active
                                                Text( // Display active AI model engine header
                                                    text = "✦ AI Two-Stage Hybrid OCR Active (${aiModelManager.selectedModelType.value.displayName})", // Active AI VLM name
                                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                                    fontWeight = FontWeight.Bold, // Render in bold
                                                    color = CaramelAccent // Tint in caramel accent
                                                ) // End of AI engine header Text
                                                Spacer(modifier = Modifier.height(4.dp)) // Space header 4dp from details
                                                Text( // Explain AI OCR routing rules
                                                    text = "• Stage 1: Google ML Kit + Tesseract verification extracts printed lines.\n• Stage 2: ${aiModelManager.selectedLayoutModelType.value.displayName} segments layout, tables, and reading order.\n• Stage 3: On-device VLM rescues low-confidence and handwritten text.", // AI pipeline explanation
                                                    style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                                ) // End of AI routing explanation Text
                                            } // End AI engine branch
                                            engineMode == ProcessingEngine.TESSERACT -> { // Pure Tesseract + Leptonica + Neural Layout mode active
                                                Text( // Display Tesseract engine header
                                                    text = "◈ Tesseract + Leptonica + Neural Layout Active", // Tesseract engine name
                                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                                    fontWeight = FontWeight.Bold, // Render in bold
                                                    color = MaterialTheme.colorScheme.primary // Tint in primary color
                                                ) // End of Tesseract header Text
                                                Spacer(modifier = Modifier.height(4.dp)) // Space header 4dp from details
                                                Text( // Explain Tesseract pipeline
                                                    text = "• Pure Tesseract 4.9.0 + Leptonica OCR paired with ${aiModelManager.selectedLayoutModelType.value.displayName} layout analysis (zero ML Kit).", // Tesseract explanation
                                                    style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                                ) // End of Tesseract explanation Text
                                            } // End Tesseract engine branch
                                            else -> { // Hybrid ML Kit + Tesseract engine mode active
                                                Text( // Display Hybrid ML Kit + Tesseract engine header
                                                    text = "⚡ Hybrid ML Kit + Tesseract OCR Active", // Hybrid engine name
                                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                                    fontWeight = FontWeight.Bold, // Render in bold
                                                    color = MaterialTheme.colorScheme.primary // Tint in primary color
                                                ) // End of ML Kit header Text
                                                Spacer(modifier = Modifier.height(4.dp)) // Space header 4dp from details
                                                Text( // Explain Hybrid ML Kit + Tesseract capability
                                                    text = "• Fast offline ML Kit neural OCR (Devanagari + Latin) with targeted Tesseract verification and OpenCV image conditioning.", // Hybrid explanation
                                                    style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                                ) // End of ML Kit explanation Text
                                            } // End Hybrid engine branch
                                        } // End of engine conditional
                                    } // End of engine card Column
                                } // End of engine card Surface

                                Surface( // Render clear notice that OCR outputs editable Word .docx only (no duplicate PDF)
                                    shape = RoundedCornerShape(8.dp), // Round notice corners
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f), // Tint notice softly
                                    modifier = Modifier.fillMaxWidth() // Span full dialog width
                                ) { // Begin Word-only output Surface
                                    Column(modifier = Modifier.padding(10.dp)) { // Pad notice by 10dp
                                        Text( // Display output Word filename
                                            text = "Output: $previewOutputName", // Show exact Word filename
                                            style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                            fontWeight = FontWeight.Bold, // Render in bold
                                            color = MaterialTheme.colorScheme.onSecondaryContainer // Use readable contrast color
                                        ) // End output filename Text
                                        Spacer(modifier = Modifier.height(2.dp)) // Space title 2dp from caption
                                        Text( // Clarify editable Word-only output behavior
                                            text = "Creates an editable, selectable Word (.docx) file only — no duplicate PDF is generated.", // Clarify no duplicate PDF
                                            style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                            color = MaterialTheme.colorScheme.onSurfaceVariant // Use muted description color
                                        ) // End output description Text
                                    } // End Word-only output Column
                                } // End Word-only output Surface
                            } // End of OCR dialog Column
                        }, // End of text slot
                        confirmButton = { // Actions to run OCR in background or foreground
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { // Arrange buttons horizontally
                                OutlinedButton( // Render button to run OCR on screen in foreground
                                    onClick = { // Start foreground OCR
                                        val targetDoc = doc // Capture target document
                                        documentToOcr = null // Dismiss setup dialog

                                        activeForegroundJob?.cancel()
                                        val fgTaskId = "fg_ocr_${System.currentTimeMillis()}"
                                        activeForegroundTaskId = fgTaskId
                                        val job = coroutineScope.launch { // Launch cancellable foreground OCR coroutine with live telemetry
                                            val cleanBase = targetDoc.file.nameWithoutExtension.removeSuffix("_OCR")
                                            val outputBaseName = "${cleanBase}_OCR"
                                            val targetOutName = "${outputBaseName}.docx"
                                            try { // Guard OCR execution against errors
                                                isOcrProcessing = true // Show progress dialog
                                                ocrProgressText = "Reading pages from ${targetDoc.name}..." // Update initial status
                                                BackgroundProcessingManager.updateTask(
                                                    BackgroundProcessingTask(
                                                        id = fgTaskId,
                                                        type = BackgroundTaskType.OCR,
                                                        documentName = targetDoc.name,
                                                        targetFileName = targetOutName,
                                                        statusMessage = ocrProgressText
                                                    )
                                                )
                                                val isPdf = DocumentImportService.isPdfFile(targetDoc.file, targetDoc.name) // Detect PDF via extension OR %PDF- magic bytes
                                                val pages = if (isPdf) { // Render PDF pages and run OCR
                                                    importService.importPdfForOcr(targetDoc.file) { current, total -> // Receive per-page progress
                                                        ocrProgressText = "Running OCR on page $current of $total..." // Update progress text
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTaskId,
                                                                type = BackgroundTaskType.OCR,
                                                                documentName = targetDoc.name,
                                                                targetFileName = targetOutName,
                                                                currentPage = current,
                                                                totalPages = total,
                                                                statusMessage = ocrProgressText
                                                            )
                                                        )
                                                    } // End of importPdfForOcr call
                                                } else { // Extract DOCX pages and run OCR
                                                    importService.importDocxForOcr(targetDoc.file) { current, total -> // Receive per-page progress
                                                        ocrProgressText = "Running OCR on page $current of $total..." // Update progress text
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTaskId,
                                                                type = BackgroundTaskType.OCR,
                                                                documentName = targetDoc.name,
                                                                targetFileName = targetOutName,
                                                                currentPage = current,
                                                                totalPages = total,
                                                                statusMessage = ocrProgressText
                                                            )
                                                        )
                                                    } // End of importDocxForOcr call
                                                } // End of PDF vs DOCX branch

                                                if (pages.isEmpty()) { // Handle case where no pages could be rendered
                                                    val detail = importService.lastImportError?.let { ": $it" }.orEmpty()
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = fgTaskId,
                                                            type = BackgroundTaskType.OCR,
                                                            documentName = targetDoc.name,
                                                            statusMessage = "Could not extract pages from ${targetDoc.name}$detail",
                                                            isError = true,
                                                            errorMessage = importService.lastImportError ?: "Empty pages"
                                                        )
                                                    )
                                                    Toast.makeText(context, "Could not extract pages from ${targetDoc.name}$detail", Toast.LENGTH_LONG).show() // Show error Toast
                                                } else { // Save editable Word .docx ONLY (never create a duplicate PDF)
                                                    ocrProgressText = "Saving editable Word (.docx)..." // Update saving status
                                                    val savedDocx = pdfService.saveDocxToDocuments(pages, customName = outputBaseName) // Save editable Word .docx only
                                                    if (savedDocx == null || !savedDocx.exists() || savedDocx.length() == 0L) {
                                                        val saveErr = pdfService.lastSaveError?.let { ": $it" }.orEmpty()
                                                        val errMsg = "Could not save Word (.docx)$saveErr"
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTaskId,
                                                                type = BackgroundTaskType.OCR,
                                                                documentName = targetDoc.name,
                                                                statusMessage = errMsg,
                                                                isError = true,
                                                                errorMessage = errMsg
                                                            )
                                                        )
                                                        Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
                                                    } else {
                                                        val savedName = savedDocx.name // Verified written filename for Toast
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = fgTaskId,
                                                                type = BackgroundTaskType.OCR,
                                                                documentName = targetDoc.name,
                                                                targetFileName = savedName,
                                                                currentPage = pages.size,
                                                                totalPages = pages.size,
                                                                statusMessage = "Saved editable Word $savedName",
                                                                isCompleted = true
                                                            )
                                                        )
                                                        Toast.makeText(context, "OCR Complete! Saved $savedName", Toast.LENGTH_LONG).show() // Show success Toast
                                                        refreshDocuments() // Reload documents list asynchronously
                                                    }
                                                } // End pages empty check
                                            } catch (e: CancellationException) {
                                                BackgroundProcessingManager.markTaskCancelled(fgTaskId, "OCR cancelled by user")
                                                throw e
                                            } catch (e: Throwable) { // Handle Exception AND Error (e.g., OOM) cleanly
                                                e.printStackTrace() // Log stack trace
                                                val msg = e.localizedMessage ?: e.javaClass.simpleName
                                                BackgroundProcessingManager.updateTask(
                                                    BackgroundProcessingTask(
                                                        id = fgTaskId,
                                                        type = BackgroundTaskType.OCR,
                                                        documentName = targetDoc.name,
                                                        statusMessage = "OCR failed: $msg",
                                                        isError = true,
                                                        errorMessage = msg
                                                    )
                                                )
                                                Toast.makeText(context, "OCR failed: $msg", Toast.LENGTH_LONG).show() // Show failure Toast
                                            } finally { // Always dismiss progress dialog
                                                BackgroundProcessingManager.unregisterCancelHandler(fgTaskId)
                                                isOcrProcessing = false // Hide progress dialog
                                                if (activeForegroundTaskId == fgTaskId) {
                                                    activeForegroundTaskId = null
                                                    activeForegroundJob = null
                                                }
                                            } // End try-catch-finally
                                        } // End coroutine
                                        activeForegroundJob = job
                                        BackgroundProcessingManager.registerCancelHandler(fgTaskId) {
                                            job.cancel(CancellationException("Cancelled by user"))
                                        }
                                    } // End onClick
                                ) { // Begin OutlinedButton content
                                    Text("Run on Screen") // Screen action label
                                } // End OutlinedButton

                                Button( // Primary button launching background OCR service (outputs Word .docx only)
                                    onClick = { // Start background OCR task
                                        val targetDoc = doc // Capture target document
                                        documentToOcr = null // Dismiss dialog
                                        BackgroundProcessingManager.startBackgroundOcr(context, targetDoc.file, true) // Launch Foreground Service (Word .docx only)
                                        Toast.makeText(context, "Starting OCR to Word (.docx) on ${targetDoc.name} in background! Check notification bar.", Toast.LENGTH_LONG).show() // Show Toast
                                    } // End background onClick
                                ) { // Begin Button content
                                    Text("Run in Background") // Background CTA label
                                } // End Button
                            } // End Row
                        }, // End of confirmButton slot
                        dismissButton = { // Render Cancel button
                            TextButton(onClick = { documentToOcr = null }) { // Dismiss dialog
                                Text("Cancel") // Display Cancel label
                            } // End of TextButton
                        } // End of dismissButton slot
                    ) // End of OCR AlertDialog
                } // End of documentToOcr conditional

                // OCR Processing Progress Dialog
                if (isOcrProcessing) { // Display non-dismissible modal progress dialog during document OCR
                    AlertDialog( // Render Material 3 progress dialog
                        onDismissRequest = {}, // Prevent dismissing during active OCR
                        title = { Text("Processing Document OCR", fontWeight = FontWeight.Bold) }, // Show dialog title
                        text = { // Render spinner and live status caption
                            Row( // Align spinner and text horizontally
                                verticalAlignment = Alignment.CenterVertically, // Center vertically
                                horizontalArrangement = Arrangement.spacedBy(16.dp) // Space spinner and text 16dp apart
                            ) { // Begin progress Row
                                CircularProgressIndicator() // Render indeterminate progress spinner
                                Column { // Stack progress status and engine caption
                                    Text( // Display dynamic page progress
                                        text = ocrProgressText, // Show live OCR status
                                        style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                                        fontWeight = FontWeight.SemiBold // Emphasize text in semi-bold
                                    ) // End of status Text
                                    Text( // Show active engine caption
                                        text = when (engineMode) {
                                            ProcessingEngine.AI -> "✦ On-Device Two-Stage AI Hybrid OCR"
                                            ProcessingEngine.TESSERACT -> "◈ Tesseract 5 + Leptonica + DocLayout-YOLO OCR"
                                            ProcessingEngine.ML_KIT -> "⚡ Hybrid ML Kit + Tesseract Targeted OCR"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = when (engineMode) {
                                            ProcessingEngine.AI -> CaramelAccent
                                            ProcessingEngine.TESSERACT -> Color(0xFF00ACC1)
                                            ProcessingEngine.ML_KIT -> MaterialTheme.colorScheme.primary
                                        }
                                    )
                                } // End of Column
                            } // End of Row
                        }, // End of text slot
                        confirmButton = {}, // Omit confirm button
                        dismissButton = {
                            OutlinedButton(
                                onClick = { cancelActiveForegroundJob() },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
                            ) {
                                Text("Cancel OCR", fontWeight = FontWeight.Bold)
                            }
                        }
                    ) // End of OCR progress AlertDialog
                } // End of isOcrProcessing conditional

                // Notice AlertDialog shown when attempting to translate an already-English document into English
                englishAlertMessage?.let { msg -> // Display modal notice whenever englishAlertMessage is non-null
                    AlertDialog( // Render Material 3 Notice dialog
                        onDismissRequest = { englishAlertMessage = null }, // Clear message on dismiss
                        title = { // Render bold Notice heading
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align title row
                                Text("Notice", fontWeight = FontWeight.Bold) // Display Notice title
                            } // End of title Row
                        }, // End of title slot
                        text = { // Display already-English notice message body
                            Text(msg, style = MaterialTheme.typography.bodyLarge) // Render notice text
                        }, // End of text slot
                        confirmButton = { // Render OK acknowledgment button
                            Button(onClick = { englishAlertMessage = null }) { // Dismiss notice dialog on tap
                                Text("OK") // Display OK label
                            } // End of OK Button
                        } // End of confirmButton slot
                    ) // End of Notice AlertDialog
                } // End of englishAlertMessage dialog block

                // Modal progress dialog displayed while offline document translation is running
                if (isTranslating) { // Show progress dialog during active translation
                    AlertDialog( // Render non-dismissible progress dialog
                        onDismissRequest = { }, // Ignore outside taps while translation is in progress
                        title = { Text("Translating Document") }, // Display progress dialog title
                        text = { // Render spinner alongside target language and active AI/ML engine caption
                            Row( // Arrange CircularProgressIndicator beside status text column
                                modifier = Modifier // Fill dialog width with vertical padding
                                    .fillMaxWidth() // Span dialog width
                                    .padding(vertical = 12.dp), // Add 12dp top and bottom padding
                                verticalAlignment = Alignment.CenterVertically, // Center spinner and text vertically
                                horizontalArrangement = Arrangement.spacedBy(16.dp) // Space spinner 16dp from text column
                            ) { // Begin progress Row
                                CircularProgressIndicator(modifier = Modifier.size(32.dp)) // Render 32dp indeterminate spinner
                                Column { // Stack target language status above active engine caption
                                    Text( // Show target language in English and native script
                                        text = "Translating into ${translatingTargetLang.displayName} (${translatingTargetLang.nativeName})...", // Format active translation message
                                        fontWeight = FontWeight.SemiBold // Emphasize status text
                                    ) // End of target language status Text
                                    Text( // Confirm Google ML Kit engine is performing document translation
                                        text = "Powered by Google ML Kit Translation", // Explicitly state Google ML Kit handles all translation
                                        style = MaterialTheme.typography.bodySmall, // Use compact bodySmall style
                                        color = CaramelAccent // Style engine caption in warm caramel accent
                                    ) // End of engine caption Text
                                } // End of status text Column
                            } // End of progress Row
                        }, // End of text slot
                        confirmButton = {}, // Omit confirm button on progress dialog
                        dismissButton = {
                            OutlinedButton(
                                onClick = { cancelActiveForegroundJob() },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
                            ) {
                                Text("Cancel Translation", fontWeight = FontWeight.Bold)
                            }
                        }
                    ) // End of Translating progress AlertDialog
                } // End of isTranslating dialog conditional

                // 3-Option Import Action Dialog for externally selected PDF or Word documents (with guaranteed tempFile cleanup)
                pendingImport?.let { (tempFile, displayName) -> // Display import workflow options once tempFile is copied
                    AlertDialog( // Render Material 3 Import Document action chooser
                        onDismissRequest = { // Clean up cached tempFile whenever user dismisses dialog outside or via Back
                            pendingImport = null // Clear dialog state
                            deleteTempFileAsync(tempFile) // Delete cached temporary file to prevent cacheDir storage leak
                        }, // End of onDismissRequest handler
                        title = { // Render dialog title with leading document icon
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align icon and title horizontally
                                Icon( // Display PDF/document icon
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                    contentDescription = null, // Decorative title icon
                                    tint = MaterialTheme.colorScheme.primary, // Tint icon in primary color
                                    modifier = Modifier.size(24.dp) // Size icon to 24dp
                                ) // End of title Icon
                                Spacer(modifier = Modifier.width(8.dp)) // Space icon 8dp from title
                                Text("Import Document") // Display Import Document heading
                            } // End of title Row
                        }, // End of title slot
                        text = { // Render file summary and 3 offline action cards
                            Column( // Stack filename, file size, and clickable action cards vertically
                                modifier = Modifier // Fill dialog width with vertical scroll support
                                    .fillMaxWidth() // Span full dialog content width
                                    .verticalScroll(rememberScrollState()), // Enable scrolling on compact screens
                                verticalArrangement = Arrangement.spacedBy(10.dp) // Space elements 10dp apart
                            ) { // Begin Import dialog Column
                                Text( // Display original filename of selected document
                                    text = "File: $displayName", // Show selected filename
                                    style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                                    fontWeight = FontWeight.SemiBold // Render filename in semi-bold
                                ) // End of filename Text
                                Text( // Display formatted byte size of temporary imported file
                                    text = "Size: ${formatFileSize(tempFile.length())}", // Format file size safely
                                    style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                    color = MaterialTheme.colorScheme.onSurfaceVariant // Tint size in muted color
                                ) // End of file size Text
                                Text( // Display offline action prompt
                                    text = "Select an action (100% Offline):", // Prompt user to choose workflow
                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                    fontWeight = FontWeight.Bold, // Bolden prompt
                                    color = MaterialTheme.colorScheme.primary // Tint prompt in primary color
                                ) // End of action prompt Text

                                // Option 1: Direct Save to Documents/ScanOCR (deletes tempFile in finally block)
                                Card( // Render clickable card for direct archival copy into Documents/ScanOCR
                                    modifier = Modifier // Expand card across width and attach click action
                                        .fillMaxWidth() // Span full dialog width
                                        .clickable { // Copy tempFile into Documents/ScanOCR and delete tempFile in finally
                                            val cleanName = displayName.replace(SANITIZE_IMPORT_REGEX, "_") // Sanitize filename with pre-compiled regex
                                            val finalName = if (cleanName.startsWith("Imported_", ignoreCase = true)) cleanName else "Imported_$cleanName" // Prefix with Imported_
                                            val targetFile = File(pdfService.getDocumentsDirectory(), finalName) // Resolve destination File in Documents/ScanOCR
                                            pendingImport = null // Dismiss Import dialog immediately
                                            coroutineScope.launch { // Launch coroutine for non-blocking file copy and cleanup
                                                try { // Guard stream copy against disk I/O exceptions
                                                    withContext(Dispatchers.IO) { // Copy file bytes on background IO thread
                                                        FileInputStream(tempFile).use { input -> // Open input stream from tempFile
                                                            FileOutputStream(targetFile).use { output -> // Open output stream to targetFile
                                                                input.copyTo(output) // Stream bytes into Documents/ScanOCR
                                                            } // End of FileOutputStream use block
                                                        } // End of FileInputStream use block
                                                    } // End of IO copy block
                                                    val mime = if (targetFile.extension.equals("docx", ignoreCase = true)) { // Determine MediaStore MIME type
                                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" // OOXML DOCX MIME type
                                                    } else { // Default to PDF MIME type
                                                        "application/pdf" // Standard PDF MIME type
                                                    } // End of MIME check
                                                    MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), arrayOf(mime), null) // Index file in MediaStore
                                                    Toast.makeText(context, "Imported ${targetFile.name}", Toast.LENGTH_SHORT).show() // Confirm import via Toast
                                                    refreshDocuments() // Reload gallery list asynchronously
                                                } catch (e: Exception) { // Report unexpected disk copy failures
                                                    e.printStackTrace() // Log stack trace
                                                    Toast.makeText(context, "Import failed: ${e.localizedMessage}", Toast.LENGTH_LONG).show() // Show error Toast
                                                } finally { // Always delete temporary cache file after Option 1 finishes
                                                    withContext(Dispatchers.IO) { // Delete tempFile on IO thread
                                                        if (tempFile.exists()) tempFile.delete() // Remove temporary cached copy
                                                    } // End of IO cleanup block
                                                } // End of try-catch-finally block
                                            } // End of Option 1 coroutine
                                        }, // End of Option 1 clickable lambda
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)) // Style card background
                                ) { // Begin Option 1 Card content
                                    Column(modifier = Modifier.padding(12.dp)) { // Pad Option 1 description by 12dp
                                        Text("1. Save to Documents", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium) // Render Option 1 title
                                        Text("Keep original file in Documents/ScanOCR to view or share anytime.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) // Render Option 1 subtitle
                                    } // End of Option 1 Column
                                } // End of Option 1 Card

                                // Option 2: Perform Offline OCR & Generate Searchable PDF + Word .docx (deletes tempFile in finally block)
                                Card( // Render highlighted card for full offline OCR extraction and dual PDF/DOCX generation
                                    modifier = Modifier // Expand card across width and attach click action
                                        .fillMaxWidth() // Span full dialog width
                                        .clickable { // Run offline OCR on imported PDF/DOCX and delete tempFile in finally
                                            pendingImport = null // Dismiss Import dialog before showing progress dialog
                                            activeForegroundJob?.cancel()
                                            val impTaskId = "imp_ocr_${System.currentTimeMillis()}"
                                            activeForegroundTaskId = impTaskId
                                            val job = coroutineScope.launch { // Launch cancellable coroutine for multi-page OCR and Word-only generation
                                                val cleanBase = displayName.substringBeforeLast(".").replace(SANITIZE_IMPORT_REGEX, "_")
                                                val baseName = "Imported_OCR_$cleanBase"
                                                try { // Guard OCR extraction and document generation
                                                    isImportProcessing = true // Show modal processing dialog
                                                    importStatusText = "Reading document pages..." // Set initial status text
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = impTaskId,
                                                            type = BackgroundTaskType.IMPORT_OCR,
                                                            documentName = displayName,
                                                            targetFileName = "${baseName}.docx",
                                                            statusMessage = importStatusText
                                                        )
                                                    )
                                                    val isPdf = DocumentImportService.isPdfFile(tempFile, displayName) // Detect PDF via extension OR %PDF- magic bytes
                                                    val pages = if (isPdf) { // Render PDF pages and run offline OCR
                                                        importService.importPdfForOcr(tempFile) { current, total -> // Receive per-page OCR progress updates
                                                            importStatusText = "Running Offline OCR on page $current of $total..." // Update live progress caption
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = impTaskId,
                                                                    type = BackgroundTaskType.IMPORT_OCR,
                                                                    documentName = displayName,
                                                                    targetFileName = "${baseName}.docx",
                                                                    currentPage = current,
                                                                    totalPages = total,
                                                                    statusMessage = importStatusText
                                                                )
                                                            )
                                                        } // End of importPdfForOcr call
                                                    } else { // Extract DOCX content/images and run offline OCR
                                                        importService.importDocxForOcr(tempFile) { current, total -> // Receive per-page DOCX progress updates
                                                            importStatusText = "Extracting & OCRing page $current of $total..." // Update live progress caption
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = impTaskId,
                                                                    type = BackgroundTaskType.IMPORT_OCR,
                                                                    documentName = displayName,
                                                                    targetFileName = "${baseName}.docx",
                                                                    currentPage = current,
                                                                    totalPages = total,
                                                                    statusMessage = importStatusText
                                                                )
                                                            )
                                                        } // End of importDocxForOcr call
                                                    } // End of PDF vs DOCX import branch

                                                    if (pages.isEmpty()) { // Alert user when document contained no extractable pages or text
                                                        val detail = importService.lastImportError?.let { ": $it" }.orEmpty()
                                                        BackgroundProcessingManager.updateTask(
                                                            BackgroundProcessingTask(
                                                                id = impTaskId,
                                                                type = BackgroundTaskType.IMPORT_OCR,
                                                                documentName = displayName,
                                                                statusMessage = "Could not extract pages$detail",
                                                                isError = true,
                                                                errorMessage = importService.lastImportError ?: "Empty document"
                                                            )
                                                        )
                                                        Toast.makeText(context, "Could not extract pages$detail", Toast.LENGTH_LONG).show() // Show diagnostic error Toast
                                                    } else { // Generate editable Word .docx ONLY in Documents/ScanOCR (no duplicate PDF)
                                                        importStatusText = "Generating editable Word .docx..." // Update progress status
                                                        val savedDocx = pdfService.saveDocxToDocuments(pages, baseName) // Save editable Word .docx only
                                                        if (savedDocx == null || !savedDocx.exists() || savedDocx.length() == 0L) {
                                                            val saveErr = pdfService.lastSaveError?.let { ": $it" }.orEmpty()
                                                            val errMsg = "Could not save Word (.docx)$saveErr"
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = impTaskId,
                                                                    type = BackgroundTaskType.IMPORT_OCR,
                                                                    documentName = displayName,
                                                                    statusMessage = errMsg,
                                                                    isError = true,
                                                                    errorMessage = errMsg
                                                                )
                                                            )
                                                            Toast.makeText(context, errMsg, Toast.LENGTH_LONG).show()
                                                        } else {
                                                            val savedName = savedDocx.name // Verified written Word filename for Toast
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = impTaskId,
                                                                    type = BackgroundTaskType.IMPORT_OCR,
                                                                    documentName = displayName,
                                                                    targetFileName = savedName,
                                                                    currentPage = pages.size,
                                                                    totalPages = pages.size,
                                                                    statusMessage = "Saved editable Word $savedName",
                                                                    isCompleted = true
                                                                )
                                                            )
                                                            Toast.makeText(context, "OCR Complete! Saved $savedName", Toast.LENGTH_LONG).show() // Confirm OCR completion
                                                            refreshDocuments() // Reload gallery asynchronously
                                                        }
                                                    } // End of pages empty check
                                                } catch (e: CancellationException) {
                                                    BackgroundProcessingManager.markTaskCancelled(impTaskId, "Import OCR cancelled by user")
                                                    throw e
                                                } catch (e: Throwable) { // Handle Exception AND Error (e.g., OOM) cleanly
                                                    e.printStackTrace() // Log stack trace
                                                    val msg = e.localizedMessage ?: e.javaClass.simpleName
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = impTaskId,
                                                            type = BackgroundTaskType.IMPORT_OCR,
                                                            documentName = displayName,
                                                            statusMessage = "OCR failed: $msg",
                                                            isError = true,
                                                            errorMessage = msg
                                                        )
                                                    )
                                                    Toast.makeText(context, "OCR processing failed: $msg", Toast.LENGTH_LONG).show() // Show error Toast
                                                } finally { // Always hide progress dialog and delete temporary cache file
                                                    BackgroundProcessingManager.unregisterCancelHandler(impTaskId)
                                                    withContext(Dispatchers.IO) { // Delete tempFile on background IO thread
                                                        if (tempFile.exists()) tempFile.delete() // Remove temporary cached file
                                                    } // End of IO cleanup block
                                                    isImportProcessing = false // Dismiss processing progress dialog
                                                    if (activeForegroundTaskId == impTaskId) {
                                                        activeForegroundTaskId = null
                                                        activeForegroundJob = null
                                                    }
                                                } // End of try-catch-finally block
                                            } // End of Option 2 coroutine
                                            activeForegroundJob = job
                                            BackgroundProcessingManager.registerCancelHandler(impTaskId) {
                                                job.cancel(CancellationException("Cancelled by user"))
                                            }
                                        }, // End of Option 2 clickable lambda
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)) // Highlight Option 2 card
                                ) { // Begin Option 2 Card content
                                    Column(modifier = Modifier.padding(12.dp)) { // Pad Option 2 description by 12dp
                                        Text("2. Perform Offline OCR", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) // Render Option 2 title
                                        Text("Extracts text with Hindi/Devanagari/Latin models and creates an editable Word .docx file only.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) // Render Option 2 subtitle
                                    } // End of Option 2 Column
                                } // End of Option 2 Card

                                // Option 3: Translate Imported Document directly into selectedOutputLanguage (deletes tempFile in finally block)
                                Card( // Render clickable card for direct offline translation of imported document
                                    modifier = Modifier // Expand card across width and attach click action
                                        .fillMaxWidth() // Span full dialog width
                                        .clickable { // Inspect/translate imported tempFile and delete tempFile in finally
                                            pendingImport = null // Dismiss Import dialog immediately
                                            activeForegroundJob?.cancel()
                                            activeForegroundTaskId = null
                                            activeForegroundJob = coroutineScope.launch { // Launch cancellable coroutine for offline translation and tempFile cleanup
                                                try { // Wrap entire Option 3 workflow so early return still deletes tempFile in finally
                                                    isImportProcessing = true // Show modal processing dialog
                                                    translatingTargetLang = selectedOutputLanguage // Record active target language
                                                    importStatusText = "Translating document into ${selectedOutputLanguage.displayName} (Offline)..." // Update status text
                                                    val outcome = translationService.translateDocument(tempFile, selectedOutputLanguage) // Run offline translation
                                                    when (outcome) { // Handle translation result
                                                        is TranslationOutcome.Success -> { // Announce saved translated DOCX and reload gallery
                                                            Toast.makeText(context, "Translated to ${outcome.targetLanguage.displayName} and saved:\n${outcome.file.name}", Toast.LENGTH_LONG).show() // Show success Toast
                                                            refreshDocuments() // Reload gallery asynchronously
                                                        } // End of Success branch
                                                        is TranslationOutcome.AlreadyEnglish -> { // Display already-English notice dialog
                                                            englishAlertMessage = outcome.message // Store notice message
                                                        } // End of AlreadyEnglish branch
                                                        is TranslationOutcome.Error -> { // Display error Toast
                                                            Toast.makeText(context, outcome.message, Toast.LENGTH_LONG).show() // Show error Toast
                                                        } // End of Error branch
                                                    } // End of outcome when block
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) { // Handle unexpected translation exceptions
                                                    e.printStackTrace() // Log stack trace
                                                    Toast.makeText(context, "Translation failed: ${e.localizedMessage}", Toast.LENGTH_LONG).show() // Show error Toast
                                                } finally { // Always hide progress dialog and delete temporary cache file
                                                    withContext(Dispatchers.IO) { // Delete tempFile on background IO thread
                                                        if (tempFile.exists()) tempFile.delete() // Remove temporary cached file
                                                    } // End of IO cleanup block
                                                    isImportProcessing = false // Dismiss processing progress dialog
                                                    activeForegroundJob = null
                                                } // End of try-catch-finally block
                                            } // End of Option 3 coroutine
                                        }, // End of Option 3 clickable lambda
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)) // Style Option 3 card
                                ) { // Begin Option 3 Card content
                                    Column(modifier = Modifier.padding(12.dp)) { // Pad Option 3 description by 12dp
                                        Text("3. Translate to ${selectedOutputLanguage.displayName}", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium) // Render Option 3 title
                                        Text("Contextual paragraph translation saved as formatted Word .docx.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) // Render Option 3 subtitle
                                    } // End of Option 3 Column
                                } // End of Option 3 Card
                            } // End of Import dialog Column
                        }, // End of text slot
                        confirmButton = {}, // Actions are triggered directly by tapping one of the 3 option cards
                        dismissButton = { // Render Cancel button that also deletes tempFile from cacheDir
                            TextButton( // Cancel pending import and clean up temporary file
                                onClick = { // Handle Cancel button tap
                                    pendingImport = null // Dismiss Import dialog
                                    deleteTempFileAsync(tempFile) // Delete temporary cached file asynchronously on IO thread
                                } // End of Cancel click handler
                            ) { // Begin Cancel button content
                                Text("Cancel") // Display Cancel label
                            } // End of Cancel TextButton
                        } // End of dismissButton slot
                    ) // End of Import Document AlertDialog
                } // End of pendingImport dialog block

                // Create PDF (and optional OCR Word .docx) from Multiple Selected Images Dialog
                pendingImageUris?.let { uris -> // Show configuration dialog when user selects one or more images
                    val defaultName = remember(uris) { // Generate timestamped default PDF base name once per selection
                        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date()) // Format current timestamp
                        "Images_Scan_$timeStamp" // Construct default document name
                    } // End of defaultName remember block
                    var documentName by remember(uris) { mutableStateOf(defaultName) } // Hold editable PDF document name
                    var selectedFormat by remember { mutableStateOf(PdfGenerationService.DocumentFormat.A4) } // Track chosen A4 vs US Legal page size
                    var saveBothDocx by remember { mutableStateOf(false) } // Track checkbox for also generating OCR Word .docx

                    AlertDialog( // Render Make PDF from Images configuration dialog
                        onDismissRequest = { pendingImageUris = null }, // Close dialog on outside tap
                        title = { // Render dialog title with PDF icon
                            Row(verticalAlignment = Alignment.CenterVertically) { // Align icon and heading
                                Icon( // Display PDF icon
                                    painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                                    contentDescription = null, // Decorative dialog title icon
                                    tint = MaterialTheme.colorScheme.primary, // Tint icon in primary color
                                    modifier = Modifier.size(24.dp) // Size icon to 24dp
                                ) // End of PDF Icon
                                Spacer(modifier = Modifier.width(8.dp)) // Space icon 8dp from title
                                Text("Make PDF from Images") // Display dialog title
                            } // End of title Row
                        }, // End of title slot
                        text = { // Render image count banner, filename input, page format selector, and DOCX checkbox
                            Column( // Stack configuration controls vertically
                                modifier = Modifier // Fill dialog width with vertical scrolling
                                    .fillMaxWidth() // Span dialog content width
                                    .verticalScroll(rememberScrollState()), // Scroll smoothly if keyboard appears
                                verticalArrangement = Arrangement.spacedBy(12.dp) // Space sections 12dp apart
                            ) { // Begin Make PDF dialog Column
                                Surface( // Render summary banner showing count of selected images
                                    shape = RoundedCornerShape(8.dp), // Round banner corners to 8dp
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f), // Tint banner with primaryContainer
                                    modifier = Modifier.fillMaxWidth() // Span full dialog width
                                ) { // Begin image count banner Surface
                                    Row( // Center summary label vertically inside padded row
                                        modifier = Modifier.padding(10.dp), // Apply 10dp banner padding
                                        verticalAlignment = Alignment.CenterVertically // Align text vertically
                                    ) { // Begin banner Row
                                        Text( // Display count of selected PNG/JPEG images
                                            text = "\uD83D\uDDBC ${uris.size} image(s) selected (PNG/JPEG)", // Show count with framed picture emoji
                                            style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                                            fontWeight = FontWeight.SemiBold, // Render in semi-bold
                                            color = MaterialTheme.colorScheme.onSurface // Use onSurface text color
                                        ) // End of image count Text
                                    } // End of banner Row
                                } // End of image count banner Surface

                                OutlinedTextField( // Provide single-line text field for customizing output PDF filename
                                    value = documentName, // Bind editable documentName state
                                    onValueChange = { documentName = it }, // Update documentName as user types
                                    label = { Text("PDF Document Name") }, // Show input field label
                                    singleLine = true, // Restrict input to one line
                                    modifier = Modifier.fillMaxWidth() // Expand field across dialog width
                                ) // End of document name OutlinedTextField

                                Text( // Render section label for page size radio cards
                                    text = "Page Format:", // Display Page Format label
                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                    fontWeight = FontWeight.Bold, // Render in bold
                                    color = MaterialTheme.colorScheme.primary // Tint label in primary color
                                ) // End of Page Format label Text

                                Row( // Place A4 and US Legal radio selector cards side by side
                                    modifier = Modifier.fillMaxWidth(), // Span full dialog width
                                    horizontalArrangement = Arrangement.spacedBy(8.dp) // Space cards 8dp apart
                                ) { // Begin page format cards Row
                                    Surface( // Render A4 page format option card
                                        modifier = Modifier // Share 50% width and select A4 on tap
                                            .weight(1f) // Occupy half of row width
                                            .clip(RoundedCornerShape(8.dp)) // Clip ripple to 8dp rounded card
                                            .clickable { selectedFormat = PdfGenerationService.DocumentFormat.A4 }, // Select A4 format
                                        color = if (selectedFormat == PdfGenerationService.DocumentFormat.A4) { // Highlight background when A4 is active
                                            MaterialTheme.colorScheme.primaryContainer // Active primaryContainer fill
                                        } else { // Muted fill when unselected
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f) // Translucent surfaceVariant fill
                                        }, // End of A4 card color conditional
                                        shape = RoundedCornerShape(8.dp), // Shape card corners to 8dp
                                        border = BorderStroke( // Configure border thickness and color for A4 card
                                            width = if (selectedFormat == PdfGenerationService.DocumentFormat.A4) 2.dp else 1.dp, // Thicken border when selected
                                            color = if (selectedFormat == PdfGenerationService.DocumentFormat.A4) { // Highlight border in primary color
                                                MaterialTheme.colorScheme.primary // Primary border color
                                            } else { // Muted outline when unselected
                                                MaterialTheme.colorScheme.outlineVariant // OutlineVariant border color
                                            } // End of A4 border color conditional
                                        ) // End of A4 BorderStroke
                                    ) { // Begin A4 card content
                                        Row( // Center RadioButton beside "A4" label
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp), // Pad card contents
                                            verticalAlignment = Alignment.CenterVertically, // Center vertically
                                            horizontalArrangement = Arrangement.Center // Center horizontally
                                        ) { // Begin A4 inner Row
                                            RadioButton( // Render A4 radio button
                                                selected = selectedFormat == PdfGenerationService.DocumentFormat.A4, // Checked when A4 is selected
                                                onClick = { selectedFormat = PdfGenerationService.DocumentFormat.A4 }, // Select A4 on radio tap
                                                modifier = Modifier.size(18.dp) // Compact 18dp radio button size
                                            ) // End of A4 RadioButton
                                            Spacer(modifier = Modifier.width(6.dp)) // Space radio 6dp from A4 text
                                            Text("A4", fontWeight = FontWeight.Bold) // Display bold A4 label
                                        } // End of A4 inner Row
                                    } // End of A4 Surface card

                                    Surface( // Render US Legal page format option card
                                        modifier = Modifier // Share 50% width and select USLEGAL on tap
                                            .weight(1f) // Occupy half of row width
                                            .clip(RoundedCornerShape(8.dp)) // Clip ripple to 8dp rounded card
                                            .clickable { selectedFormat = PdfGenerationService.DocumentFormat.USLEGAL }, // Select US Legal format
                                        color = if (selectedFormat == PdfGenerationService.DocumentFormat.USLEGAL) { // Highlight background when Legal is active
                                            MaterialTheme.colorScheme.primaryContainer // Active primaryContainer fill
                                        } else { // Muted fill when unselected
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f) // Translucent surfaceVariant fill
                                        }, // End of Legal card color conditional
                                        shape = RoundedCornerShape(8.dp), // Shape card corners to 8dp
                                        border = BorderStroke( // Configure border thickness and color for Legal card
                                            width = if (selectedFormat == PdfGenerationService.DocumentFormat.USLEGAL) 2.dp else 1.dp, // Thicken border when selected
                                            color = if (selectedFormat == PdfGenerationService.DocumentFormat.USLEGAL) { // Highlight border in primary color
                                                MaterialTheme.colorScheme.primary // Primary border color
                                            } else { // Muted outline when unselected
                                                MaterialTheme.colorScheme.outlineVariant // OutlineVariant border color
                                            } // End of Legal border color conditional
                                        ) // End of Legal BorderStroke
                                    ) { // Begin Legal card content
                                        Row( // Center RadioButton beside "Legal" label
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp), // Pad card contents
                                            verticalAlignment = Alignment.CenterVertically, // Center vertically
                                            horizontalArrangement = Arrangement.Center // Center horizontally
                                        ) { // Begin Legal inner Row
                                            RadioButton( // Render Legal radio button
                                                selected = selectedFormat == PdfGenerationService.DocumentFormat.USLEGAL, // Checked when USLEGAL is selected
                                                onClick = { selectedFormat = PdfGenerationService.DocumentFormat.USLEGAL }, // Select USLEGAL on radio tap
                                                modifier = Modifier.size(18.dp) // Compact 18dp radio button size
                                            ) // End of Legal RadioButton
                                            Spacer(modifier = Modifier.width(6.dp)) // Space radio 6dp from Legal text
                                            Text("Legal", fontWeight = FontWeight.Bold) // Display bold Legal label
                                        } // End of Legal inner Row
                                    } // End of Legal Surface card
                                } // End of page format cards Row

                                Row( // Render clickable checkbox row to optionally generate Word .docx alongside PDF
                                    modifier = Modifier // Expand across dialog width and toggle checkbox on row tap
                                        .fillMaxWidth() // Span full width
                                        .clickable { saveBothDocx = !saveBothDocx }, // Toggle saveBothDocx flag
                                    verticalAlignment = Alignment.CenterVertically // Center checkbox and label vertically
                                ) { // Begin DOCX checkbox Row
                                    Checkbox( // Render Material 3 Checkbox
                                        checked = saveBothDocx, // Bind saveBothDocx boolean state
                                        onCheckedChange = { saveBothDocx = it } // Update saveBothDocx when toggled
                                    ) // End of DOCX Checkbox
                                    Spacer(modifier = Modifier.width(4.dp)) // Space checkbox 4dp from label
                                    Text( // Display dual-output option description
                                        text = "Also generate Word .docx with OCR", // Explain checkbox option
                                        style = MaterialTheme.typography.bodyMedium // Use bodyMedium typography
                                    ) // End of checkbox label Text
                                } // End of DOCX checkbox Row
                            } // End of Make PDF dialog Column
                        }, // End of text slot
                        confirmButton = { // Render Make PDF confirmation button
                            Button( // Decode images, run offline OCR, and build multi-page PDF/DOCX
                                onClick = { // Start asynchronous multi-image PDF generation
                                    val finalUris = uris // Capture chosen image URI list
                                    val finalName = documentName.ifBlank { defaultName } // Fall back to timestamped default name if blank
                                    val format = selectedFormat // Capture chosen A4 or US Legal format
                                    val both = saveBothDocx // Capture whether DOCX should also be generated
                                    pendingImageUris = null // Dismiss configuration dialog

                                    activeForegroundJob?.cancel()
                                    val imgPdfTaskId = "img_pdf_${System.currentTimeMillis()}"
                                    activeForegroundTaskId = imgPdfTaskId
                                    val job = coroutineScope.launch { // Launch cancellable background image decoding & fast PDF creation
                                        try { // Guard image import and PDF generation
                                            isImportProcessing = true // Show modal processing dialog
                                            importStatusText = "Reading ${finalUris.size} images..." // Set initial status text
                                            BackgroundProcessingManager.updateTask(
                                                BackgroundProcessingTask(
                                                    id = imgPdfTaskId,
                                                    type = BackgroundTaskType.DOCUMENT_SAVE,
                                                    documentName = finalName,
                                                    totalPages = finalUris.size,
                                                    statusMessage = importStatusText
                                                )
                                            )
                                            val pages = withContext(Dispatchers.IO) { // Skip heavy OCR when user only wants a fast image PDF!
                                                importService.importImagesForPdf(finalUris, runOcr = both) { current, total ->
                                                    importStatusText = if (both) {
                                                        "OCRing image $current of $total..."
                                                    } else {
                                                        "Preparing image $current of $total..."
                                                    }
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = imgPdfTaskId,
                                                            type = BackgroundTaskType.DOCUMENT_SAVE,
                                                            documentName = finalName,
                                                            currentPage = current,
                                                            totalPages = total,
                                                            statusMessage = importStatusText
                                                        )
                                                    )
                                                }
                                            }

                                            if (pages.isEmpty()) {
                                                BackgroundProcessingManager.updateTask(
                                                    BackgroundProcessingTask(
                                                        id = imgPdfTaskId,
                                                        type = BackgroundTaskType.DOCUMENT_SAVE,
                                                        documentName = finalName,
                                                        statusMessage = "Could not load selected images",
                                                        isError = true,
                                                        errorMessage = "No valid images decoded"
                                                    )
                                                )
                                                Toast.makeText(context, "Could not load selected images", Toast.LENGTH_SHORT).show()
                                            } else {
                                                importStatusText = "Creating PDF with ${pages.size} pages..."
                                                val savedFile = withContext(Dispatchers.IO) {
                                                    if (both) {
                                                        val (pdf, _) = pdfService.saveBothPdfAndDocxToDocuments(pages, finalName, format) { cur, tot, stg ->
                                                            importStatusText = stg
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = imgPdfTaskId,
                                                                    type = BackgroundTaskType.DOCUMENT_SAVE,
                                                                    documentName = finalName,
                                                                    currentPage = cur,
                                                                    totalPages = tot,
                                                                    statusMessage = stg
                                                                )
                                                            )
                                                        }
                                                        pdf
                                                    } else {
                                                        pdfService.savePdfToDocuments(
                                                            pages = pages,
                                                            customName = finalName,
                                                            format = format,
                                                            includeOcrTextLayer = false
                                                        ) { cur, tot, stg ->
                                                            importStatusText = stg
                                                            BackgroundProcessingManager.updateTask(
                                                                BackgroundProcessingTask(
                                                                    id = imgPdfTaskId,
                                                                    type = BackgroundTaskType.DOCUMENT_SAVE,
                                                                    documentName = finalName,
                                                                    currentPage = cur,
                                                                    totalPages = tot,
                                                                    statusMessage = stg
                                                                )
                                                            )
                                                        }
                                                    }
                                                }

                                                if (savedFile != null) {
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = imgPdfTaskId,
                                                            type = BackgroundTaskType.DOCUMENT_SAVE,
                                                            documentName = finalName,
                                                            targetFileName = savedFile.name,
                                                            currentPage = pages.size,
                                                            totalPages = pages.size,
                                                            statusMessage = "Created PDF (${pages.size} pages): ${savedFile.name}",
                                                            isCompleted = true
                                                        )
                                                    )
                                                    Toast.makeText(
                                                        context,
                                                        "Created PDF (${pages.size} pages):\n${savedFile.name}",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                    refreshDocuments()
                                                } else {
                                                    val err = pdfService.lastSaveError ?: "Failed to create PDF"
                                                    BackgroundProcessingManager.updateTask(
                                                        BackgroundProcessingTask(
                                                            id = imgPdfTaskId,
                                                            type = BackgroundTaskType.DOCUMENT_SAVE,
                                                            documentName = finalName,
                                                            statusMessage = err,
                                                            isError = true,
                                                            errorMessage = err
                                                        )
                                                    )
                                                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        } catch (e: CancellationException) {
                                            BackgroundProcessingManager.markTaskCancelled(imgPdfTaskId, "PDF creation cancelled by user")
                                            throw e
                                        } catch (e: Exception) {
                                            e.printStackTrace()
                                            val err = e.localizedMessage ?: e.javaClass.simpleName
                                            BackgroundProcessingManager.updateTask(
                                                BackgroundProcessingTask(
                                                    id = imgPdfTaskId,
                                                    type = BackgroundTaskType.DOCUMENT_SAVE,
                                                    documentName = finalName,
                                                    statusMessage = "Error: $err",
                                                    isError = true,
                                                    errorMessage = err
                                                )
                                            )
                                            Toast.makeText(context, "Error: $err", Toast.LENGTH_LONG).show()
                                        } finally {
                                            BackgroundProcessingManager.unregisterCancelHandler(imgPdfTaskId)
                                            isImportProcessing = false
                                            if (activeForegroundTaskId == imgPdfTaskId) {
                                                activeForegroundTaskId = null
                                                activeForegroundJob = null
                                            }
                                        }
                                    }
                                    activeForegroundJob = job
                                    BackgroundProcessingManager.registerCancelHandler(imgPdfTaskId) {
                                        job.cancel(CancellationException("Cancelled by user"))
                                    }
                                } // End of Make PDF click handler
                            ) { // Begin Make PDF button content
                                Text("Make PDF") // Display Make PDF CTA label
                            } // End of Make PDF Button
                        }, // End of confirmButton slot
                        dismissButton = { // Render Cancel button discarding selected image list
                            TextButton(onClick = { pendingImageUris = null }) { // Clear pendingImageUris state
                                Text("Cancel") // Display Cancel label
                            } // End of Cancel TextButton
                        } // End of dismissButton slot
                    ) // End of Make PDF AlertDialog
                } // End of pendingImageUris dialog block

                // Non-dismissible Progress Dialog shown during file copying, multi-page OCR, or image-to-PDF building
                if (isImportProcessing) { // Display progress dialog whenever isImportProcessing is true
                    AlertDialog( // Render Material 3 progress dialog
                        onDismissRequest = { }, // Prevent dismissal while background import/OCR job is active
                        title = { Text("Processing Document") }, // Display progress dialog title
                        text = { // Render indeterminate spinner beside live step description
                            Row( // Arrange spinner and two-line status text horizontally
                                modifier = Modifier // Fill dialog width with vertical padding
                                    .fillMaxWidth() // Span dialog width
                                    .padding(vertical = 12.dp), // Pad vertically by 12dp
                                verticalAlignment = Alignment.CenterVertically, // Center spinner and text vertically
                                horizontalArrangement = Arrangement.spacedBy(16.dp) // Space spinner 16dp from text column
                            ) { // Begin progress Row
                                CircularProgressIndicator(modifier = Modifier.size(32.dp)) // Render 32dp indeterminate spinner
                                Column { // Stack live progress caption above offline assurance subtitle
                                    Text( // Display live page-by-page status text
                                        text = importStatusText, // Bind current importStatusText state
                                        fontWeight = FontWeight.SemiBold // Emphasize active step
                                    ) // End of live status Text
                                    Text( // Reassure user all processing executes locally on-device
                                        text = "100% Offline Processing", // Show offline privacy badge caption
                                        style = MaterialTheme.typography.bodySmall, // Use compact bodySmall typography
                                        color = MaterialTheme.colorScheme.onSurfaceVariant // Tint subtitle in muted color
                                    ) // End of offline subtitle Text
                                } // End of status text Column
                            } // End of progress Row
                        }, // End of text slot
                        confirmButton = {}, // Omit confirm button on modal progress dialog
                        dismissButton = {
                            OutlinedButton(
                                onClick = { cancelActiveForegroundJob() },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
                            ) {
                                Text("Cancel", fontWeight = FontWeight.Bold)
                            }
                        }
                    ) // End of Processing Document AlertDialog
                } // End of isImportProcessing dialog conditional
            } // End of main content Box
        } // End of main GalleryScreen Column

        // AI Model Hub Setup & Download Dialog triggered from top-bar EngineToggleIcon
        if (showAiSetupDialog) { // Render AI Hub dialog when toggled open
            AiModelSetupDialog( // Show model selector and downloader dialog
                modelManager = aiModelManager, // Pass singleton AiModelManager
                onDismiss = { showAiSetupDialog = false } // Hide dialog when closed
            ) // End of AiModelSetupDialog
        } // End of showAiSetupDialog conditional
    } // End of Scaffold
} // End of GalleryScreen composable

@Composable // Mark card item as a Jetpack Compose UI component
fun DocumentCard( // Render saved PDF or Word .docx list card with badges and quick actions
    document: PdfGenerationService.SavedDocument, // SavedDocument metadata (name, File, size, date, isDocx)
    onOpen: () -> Unit, // Callback invoked when tapping card body to view document
    onViewFormatAccurate: () -> Unit, // Callback invoked when tapping Format View button to open in-app sheet
    onOcr: () -> Unit, // Callback invoked when tapping OCR action button
    onConvertToDocx: (() -> Unit)? = null, // Callback invoked when tapping PDF to DOCX conversion button
    onShare: () -> Unit, // Callback invoked when tapping Share action button
    onTranslate: () -> Unit, // Callback invoked when tapping Translate action button
    onDelete: () -> Unit // Callback invoked when tapping Delete action button
) { // Begin DocumentCard composable body
    val translatedLang = remember(document.name) { // Memoize detection of _Translated_<LANG> filename tag
        SupportedTranslationLanguage.entries.firstOrNull { lang -> // Search supported languages for matching suffix
            document.name.contains("_Translated_${lang.fileSuffix}", ignoreCase = true) // Match language file suffix
        } // End of firstOrNull search
    } // End of translatedLang remember block
    val isImported = remember(document) { // Memoize whether this document was imported externally
        isImportedDocument(document) // Check Imported_ prefix or _Imported tag
    } // End of isImported remember block
    val formattedSize = remember(document.sizeBytes) { // Memoize human-readable byte size formatting
        formatFileSize(document.sizeBytes) // Format byte count safely into B/KB/MB/GB
    } // End of formattedSize remember block

    Card( // Render clickable rounded card representing one saved document
        modifier = Modifier // Expand across LazyColumn width and open document on tap
            .fillMaxWidth() // Span full list width
            .clickable(onClick = onOpen), // Open document in external viewer when tapped
        shape = RoundedCornerShape(12.dp), // Round card corners to 12dp
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) // Apply subtle tonal card fill
    ) { // Begin DocumentCard content
        Column( // Stack document info row above dedicated action buttons row
            modifier = Modifier // Fill card width with 12dp padding
                .fillMaxWidth() // Span full card width
                .padding(12.dp) // Pad card contents 12dp
        ) { // Begin DocumentCard Column
            Row( // Top Row: file type icon tile beside metadata column
                modifier = Modifier.fillMaxWidth(), // Span full width
                verticalAlignment = Alignment.CenterVertically // Center tile and text vertically
            ) { // Begin file info Row
                // Visual File Type Icon Tile (Adobe PDF Red vs Microsoft Word Blue)
                Box( // Render 44dp colored square icon tile
                    modifier = Modifier // Configure dimensions, rounded clip, and brand background color
                        .size(44.dp) // Size icon tile to 44x44 dp
                        .clip(RoundedCornerShape(8.dp)) // Round tile corners to 8dp
                        .background( // Select Word blue for .docx or PDF red for .pdf
                            if (document.isDocx) Color(0xFF2B579A) else Color(0xFFE53935) // Apply format brand color
                        ), // End of background modifier
                    contentAlignment = Alignment.Center // Center label or vector icon inside tile
                ) { // Begin file type tile Box
                    if (document.isDocx) { // Display bold white "DOCX" monogram on Word files
                        Text( // Render DOCX text badge
                            text = "DOCX", // Display DOCX format label
                            color = Color.White, // Contrast in pure white
                            fontWeight = FontWeight.Bold, // Bolden format monogram
                            fontSize = 11.sp // Set 11sp font size
                        ) // End of DOCX tile Text
                    } else { // Display white PDF vector icon on PDF files
                        Icon( // Render PDF vector drawable
                            painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF icon
                            contentDescription = null, // Decorative file type icon
                            tint = Color.White, // Tint icon pure white
                            modifier = Modifier.size(24.dp) // Size icon to 24dp
                        ) // End of PDF tile Icon
                    } // End of DOCX vs PDF icon branch
                } // End of file type tile Box

                Spacer(modifier = Modifier.width(12.dp)) // Insert 12dp gap between file tile and metadata column

                // File Info Column (Filename + Format/Imported/Translated Chips + Date & Size)
                Column(modifier = Modifier.weight(1f)) { // Occupy remaining width between icon tile and action buttons
                    Row(verticalAlignment = Alignment.CenterVertically) { // Align truncated filename beside status chips
                        Text( // Display document filename truncated to a single line
                            text = document.name, // Show saved filename
                            style = MaterialTheme.typography.titleMedium, // Use titleMedium typography
                            fontWeight = FontWeight.SemiBold, // Render filename in semi-bold
                            maxLines = 1, // Restrict filename to a single line
                            overflow = TextOverflow.Ellipsis, // Ellipsize overflowing filenames
                            modifier = Modifier.weight(1f, fill = false) // Allow badges to sit snugly right after short names
                        ) // End of filename Text
                        Spacer(modifier = Modifier.width(6.dp)) // Space filename 6dp from format chip
                        Surface( // Render compact DOCX or PDF pill chip
                            shape = RoundedCornerShape(4.dp), // Round chip corners to 4dp
                            color = if (document.isDocx) Color(0xFF2B579A).copy(alpha = 0.15f) else Color(0xFFE53935).copy(alpha = 0.15f) // Tint chip background
                        ) { // Begin format chip Surface
                            Text( // Render format chip text
                                text = if (document.isDocx) "DOCX" else "PDF", // Show DOCX or PDF tag
                                color = if (document.isDocx) Color(0xFF2B579A) else Color(0xFFE53935), // Match text color to format brand
                                fontSize = 10.sp, // Use compact 10sp chip text
                                fontWeight = FontWeight.Bold, // Bolden format tag
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp) // Apply tight chip padding
                            ) // End of format chip Text
                        } // End of format chip Surface

                        if (isImported) { // Show purple "Imported" badge on externally imported files
                            Spacer(modifier = Modifier.width(4.dp)) // Space 4dp from preceding chip
                            Surface( // Render translucent purple Imported chip
                                shape = RoundedCornerShape(4.dp), // Round chip corners to 4dp
                                color = Color(0xFF6750A4).copy(alpha = 0.15f) // Tint background soft purple
                            ) { // Begin Imported chip Surface
                                Text( // Render Imported badge label
                                    text = "Imported", // Show Imported tag
                                    color = Color(0xFF6750A4), // Tint text deep purple
                                    fontSize = 9.sp, // Use compact 9sp font size
                                    fontWeight = FontWeight.Bold, // Bolden badge text
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp) // Apply tight chip padding
                                ) // End of Imported chip Text
                            } // End of Imported chip Surface
                        } // End of isImported badge conditional

                        if (translatedLang != null) { // Show green "<LANG> Translated" badge on translated output files
                            Spacer(modifier = Modifier.width(4.dp)) // Space 4dp from preceding chip
                            Surface( // Render translucent green Translated chip
                                shape = RoundedCornerShape(4.dp), // Round chip corners to 4dp
                                color = Color(0xFF2E7D32).copy(alpha = 0.15f) // Tint background soft forest green
                            ) { // Begin Translated chip Surface
                                Text( // Render language suffix and Translated label
                                    text = "${translatedLang.fileSuffix} Translated", // Show target language code (e.g., MR Translated)
                                    color = Color(0xFF2E7D32), // Tint text forest green
                                    fontSize = 9.sp, // Use compact 9sp font size
                                    fontWeight = FontWeight.Bold, // Bolden badge text
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp) // Apply tight chip padding
                                ) // End of Translated chip Text
                            } // End of Translated chip Surface
                        } // End of translatedLang badge conditional
                    } // End of title and badges Row
                    Spacer(modifier = Modifier.height(4.dp)) // Insert 4dp vertical gap above date and size caption
                    Text( // Display formatted modification timestamp and memoized file size
                        text = "${document.formattedDate} \u2022 $formattedSize", // Join date and file size with bullet separator
                        style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                        color = MaterialTheme.colorScheme.onSurfaceVariant // Tint metadata in muted surface variant color
                    ) // End of date and size Text
                } // End of file info Column
            } // End of top info Row

            Spacer(modifier = Modifier.height(10.dp)) // Space info row from action buttons row

            // Bottom Action Row (Horizontally slidable for OCR, Translate, Share, Delete)
            Row( // Arrange dedicated action buttons horizontally with horizontal scrolling if needed
                modifier = Modifier // Fill width with horizontal scrolling
                    .fillMaxWidth() // Span full card width
                    .horizontalScroll(rememberScrollState()), // Allow scrolling on compact screens
                horizontalArrangement = Arrangement.spacedBy(8.dp), // Separate action buttons by 8dp
                verticalAlignment = Alignment.CenterVertically // Center action buttons vertically
            ) { // Begin action buttons Row
                // In-App Format-Accurate Document Viewer Action Button
                FilledTonalButton( // Render tonal button to preview document in Format-Accurate Viewer
                    onClick = onViewFormatAccurate, // Open Format-Accurate Document Viewer
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                    shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                ) { // Begin Format-Accurate View button content
                    Text("👁 Format View", fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render button label
                } // End of Format-Accurate View FilledTonalButton

                // OCR Action Button
                FilledTonalButton( // Render tonal button for running OCR on this document
                    onClick = onOcr, // Trigger OCR dialog
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                    shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                ) { // Begin OCR button content
                    Text("🔍 OCR", fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render OCR label
                } // End of OCR FilledTonalButton

                // PDF to Word .docx Conversion Action Button (available for PDF documents)
                if (!document.isDocx && onConvertToDocx != null) { // Render conversion button for PDF files
                    FilledTonalButton( // Render tonal button to convert PDF to Word .docx in background
                        onClick = onConvertToDocx, // Trigger PDF to DOCX conversion dialog
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                        shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                    ) { // Begin PDF to DOCX button content
                        Text("📄 PDF to DOCX", fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render button label
                    } // End of PDF to DOCX FilledTonalButton
                } // End of PDF conversion button conditional

                // Translate Action Button
                FilledTonalButton( // Render tonal button for translating this document
                    onClick = onTranslate, // Trigger translation dialog
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                    shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                ) { // Begin Translate button content
                    Icon( // Render translate vector icon
                        painter = painterResource(R.drawable.ic_translate), // Load translate drawable
                        contentDescription = null, // Decorative icon
                        modifier = Modifier.size(13.dp) // Size icon to 13dp
                    ) // End of Translate Icon
                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                    Text("Translate", fontSize = 11.sp, fontWeight = FontWeight.Bold) // Render Translate label
                } // End of Translate FilledTonalButton

                // Share Action Button
                OutlinedButton( // Render outlined button for sharing this document
                    onClick = onShare, // Launch system share sheet
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                    shape = RoundedCornerShape(6.dp) // Round button corners to 6dp
                ) { // Begin Share button content
                    Icon( // Render share vector icon
                        painter = painterResource(R.drawable.ic_share), // Load share drawable
                        contentDescription = null, // Decorative icon
                        modifier = Modifier.size(13.dp) // Size icon to 13dp
                    ) // End of Share Icon
                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                    Text("Share", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render Share label
                } // End of Share OutlinedButton

                // Delete Action Button
                OutlinedButton( // Render outlined button for deleting this document
                    onClick = onDelete, // Open delete confirmation dialog
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp), // Compact padding
                    shape = RoundedCornerShape(6.dp), // Round button corners to 6dp
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error) // Tint text in error red
                ) { // Begin Delete button content
                    Icon( // Render delete vector icon
                        painter = painterResource(R.drawable.ic_delete), // Load delete drawable
                        contentDescription = null, // Decorative icon
                        tint = MaterialTheme.colorScheme.error, // Tint icon in error red
                        modifier = Modifier.size(13.dp) // Size icon to 13dp
                    ) // End of Delete Icon
                    Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from text
                    Text("Delete", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) // Render Delete label
                } // End of Delete OutlinedButton
            } // End of action buttons Row
        } // End of DocumentCard Column
    } // End of DocumentCard Card
} // End of DocumentCard composable

private fun formatFileSize(size: Long): String { // Format raw byte count into human-readable B, KB, MB, or GB string safely
    if (size <= 0L) return "0 B" // Return "0 B" immediately for empty or non-positive file sizes
    val units = arrayOf("B", "KB", "MB", "GB") // Define storage unit suffixes up to gigabytes
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.lastIndex) // Clamp index safely within units bounds
    val formatted = String.format("%.1f", size / Math.pow(1024.0, digitGroups.toDouble())) // Format scaled size to 1 decimal place
    return "$formatted ${units[digitGroups]}" // Concatenate formatted numeric value and clamped unit suffix
} // End of formatFileSize helper

/**
 * Open PDF or DOCX using device default viewer application via FileProvider.
 */
private fun openDocument(context: Context, file: File) { // Launch external PDF or Word viewer for a saved document File
    try { // Guard FileProvider URI generation and viewer Activity launch
        val uri = FileProvider.getUriForFile( // Generate secure content:// URI backed by app FileProvider
            context, // Pass Android Context
            "${context.packageName}.provider", // Match FileProvider authority declared in AndroidManifest
            file // Pass saved PDF or DOCX File
        ) // End of FileProvider.getUriForFile call

        val mimeType = if (file.extension.equals("docx", ignoreCase = true)) { // Resolve MIME type from file extension
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" // Official Word .docx MIME type
        } else { // Default to PDF MIME type
            "application/pdf" // Standard PDF MIME type
        } // End of MIME type resolution

        val intent = Intent(Intent.ACTION_VIEW).apply { // Build primary ACTION_VIEW intent with exact MIME type
            setDataAndType(uri, mimeType) // Attach content URI and resolved MIME type
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read permission to viewer app
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) // Start external viewer in a new task
        } // End of primary intent configuration

        try { // Attempt launching viewer registered for exact PDF or DOCX MIME type
            context.startActivity(intent) // Start exact-MIME viewer activity
        } catch (_: Exception) { // Fall back to wildcard MIME chooser if no exact-MIME handler matched
            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply { // Build fallback ACTION_VIEW intent with "*/*" MIME
                setDataAndType(uri, "*/*") // Allow generic file viewers to handle URI
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read permission
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) // Start fallback viewer in a new task
            } // End of fallback intent configuration
            context.startActivity(fallbackIntent) // Start fallback viewer activity
        } // End of inner viewer launch try-catch
    } catch (_: Exception) { // Alert user when no compatible viewer app exists on device
        val ext = file.extension.uppercase() // Format uppercase extension name for Toast
        Toast.makeText(context, "No app found to open $ext file", Toast.LENGTH_SHORT).show() // Show missing-app Toast
    } // End of outer openDocument try-catch
} // End of openDocument helper

/**
 * Share PDF or DOCX file through the Android system share chooser.
 */
private fun shareDocument(context: Context, file: File) { // Launch system share chooser for a saved PDF or DOCX File
    try { // Guard FileProvider URI creation and chooser launch
        val uri = FileProvider.getUriForFile( // Generate secure content:// URI via FileProvider
            context, // Pass Android Context
            "${context.packageName}.provider", // Match FileProvider authority
            file // Pass target File to share
        ) // End of FileProvider.getUriForFile call

        val mimeType = if (file.extension.equals("docx", ignoreCase = true)) { // Resolve attachment MIME type from extension
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" // Official Word .docx MIME type
        } else { // Default to PDF MIME type
            "application/pdf" // Standard PDF MIME type
        } // End of MIME type check

        val label = if (file.extension.equals("docx", ignoreCase = true)) "DOCX" else "PDF" // Pick human-readable format label for chooser title

        val intent = Intent(Intent.ACTION_SEND).apply { // Build ACTION_SEND share intent
            type = mimeType // Set attachment MIME type
            putExtra(Intent.EXTRA_STREAM, uri) // Attach FileProvider content URI stream
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read access to receiving app
        } // End of share intent configuration
        context.startActivity(Intent.createChooser(intent, "Share Scanned $label")) // Launch Android system share sheet
    } catch (_: Exception) { // Handle unexpected share failures cleanly
        Toast.makeText(context, "Failed to share document", Toast.LENGTH_SHORT).show() // Show failure Toast
    } // End of shareDocument try-catch
} // End of shareDocument helper
