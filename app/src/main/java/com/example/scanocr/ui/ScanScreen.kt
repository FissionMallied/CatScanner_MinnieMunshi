package com.example.scanocr.ui // Declare UI package for ScanOCR live CameraX scanner and top-level navigation

import android.Manifest // Provide CAMERA runtime permission constant
import android.content.pm.PackageManager // Check PERMISSION_GRANTED status for camera access
import android.graphics.Bitmap // Represent captured full-resolution document images
import android.graphics.BitmapFactory // Decode captured JPEG byte arrays from CameraX ImageProxy
import android.graphics.Matrix // Rotate captured JPEG bitmaps upright according to sensor orientation
import android.graphics.PointF // Represent normalized (0..1) 2D document corner coordinates
import android.view.ScaleGestureDetector // Handle native 2-finger pinch-to-zoom gestures on PreviewView
import android.view.View // Generate unique runtime View IDs without unused XML layout resources
import android.view.ViewGroup // Configure MATCH_PARENT layout parameters on CameraX PreviewView
import android.widget.Toast // Display brief confirmation Toasts when switching AI vs ML Kit engines
import androidx.activity.compose.rememberLauncherForActivityResult // Register runtime permission launcher inside Compose
import androidx.activity.result.contract.ActivityResultContracts // Provide RequestPermission contract for CAMERA access
import androidx.camera.core.Camera // Hold bound CameraX instance for zoom state queries and zoom control
import androidx.camera.core.CameraSelector // Select rear (or fallback front) hardware camera lens
import androidx.camera.core.ImageAnalysis // Configure real-time YUV_420_888 frame analyzer for document edge tracking
import androidx.camera.core.ImageCapture // Configure low-latency high-resolution still image capture use case
import androidx.camera.core.ImageCaptureException // Handle hardware or pipeline errors during still capture
import androidx.camera.core.ImageProxy // Access raw Y-plane luminance buffers and captured JPEG planes
import androidx.camera.core.Preview // Configure live camera viewfinder stream use case
import androidx.camera.core.resolutionselector.AspectRatioStrategy // Specify non-deprecated 4:3 sensor aspect ratio strategy
import androidx.camera.core.resolutionselector.ResolutionSelector // Configure modern CameraX resolution and aspect selection
import androidx.camera.core.resolutionselector.ResolutionStrategy // Bound ImageAnalysis stream to 640x480 for 4x-9x faster live edge tracking
import androidx.camera.lifecycle.ProcessCameraProvider // Bind and unbind CameraX use cases to LifecycleOwner
import androidx.camera.view.PreviewView // Render live hardware-accelerated CameraX preview stream
import androidx.compose.animation.AnimatedVisibility // Animate appearance of capture spinner and zoom ratio badge
import androidx.compose.animation.core.FastOutSlowInEasing // Smoothly ease breathing corner arm extensions
import androidx.compose.animation.core.LinearEasing // Drive constant-velocity perimeter light beams and dashed borders
import androidx.compose.animation.core.RepeatMode // Configure Reverse and Restart loop modes for overlay animations
import androidx.compose.animation.core.animateFloat // Animate continuous Float progress values in infinite transitions
import androidx.compose.animation.core.infiniteRepeatable // Loop corner breathing, light pulse, and dash phase animations
import androidx.compose.animation.core.rememberInfiniteTransition // Maintain 60fps infinite animation clock for edge overlay
import androidx.compose.animation.core.tween // Configure millisecond durations and easings for overlay animations
import androidx.compose.animation.fadeIn // Fade in transient HUD badges smoothly
import androidx.compose.animation.fadeOut // Fade out transient HUD badges smoothly
import androidx.compose.foundation.BorderStroke // Draw caramel and specular frosted glass borders
import androidx.compose.foundation.Canvas // Render zero-allocation 60fps document guide grid and corner tracking overlay
import androidx.compose.foundation.Image // Render memoized thumbnail of latest scanned page in bottom bar
import androidx.compose.foundation.background // Fill dark brown backgrounds, pills, shutter core, and glass bars
import androidx.compose.foundation.border // Draw circular and rounded borders on shutter, zoom, and flash controls
import androidx.compose.foundation.clickable // Handle taps on shutter, pills, language bar, and review badge
import androidx.compose.foundation.gestures.detectTransformGestures // Support Compose-level pinch-to-zoom gestures on preview container
import androidx.compose.foundation.layout.* // Provide Box, Row, Column, padding, size, offset, and system bar insets
import androidx.compose.foundation.shape.CircleShape // Clip round shutter, flash, settings, and zoom pill buttons
import androidx.compose.foundation.shape.RoundedCornerShape // Shape frosted glass cards, badges, and thumbnails
import androidx.compose.material3.* // Provide Material 3 Surface, Text, Icon, IconButton, Button, and DropdownMenu
import androidx.compose.runtime.* // Provide Composable state, remember memoization, LaunchedEffect, and DisposableEffect
import androidx.compose.ui.Alignment // Position floating top bar, language pill, zoom pills, and bottom shutter bar
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip thumbnails, pills, and circular controls
import androidx.compose.ui.geometry.Offset // Represent 2D canvas coordinates and edge vectors on the stack
import androidx.compose.ui.geometry.Rect // Represent visible FIT_CENTER camera stream rectangle inside viewfinder
import androidx.compose.ui.geometry.Size // Represent Canvas viewport dimensions when computing document bounds
import androidx.compose.ui.graphics.Color // Specify white edge tracking lines and transparent fills
import androidx.compose.ui.graphics.Path // Reuse a single pre-allocated quadrilateral Path across 60fps Canvas frames
import androidx.compose.ui.graphics.PathEffect // Animate dashed perimeter stroke phase around tracked document
import androidx.compose.ui.graphics.asImageBitmap // Convert latest scanned page Bitmap into memoized Compose ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke // Configure thin stroked perimeter paths on Canvas
import androidx.compose.ui.input.pointer.pointerInput // Attach multi-touch pinch gesture detector to camera container
import androidx.compose.ui.layout.ContentScale // Crop thumbnail image cleanly inside 54dp page counter tile
import androidx.compose.ui.platform.LocalContext // Retrieve Android Context for CameraX, permissions, and Toasts
import androidx.compose.ui.res.painterResource // Load vector icons for flash, gallery, translation, and PDF badges
import androidx.compose.ui.text.font.FontWeight // Configure Bold and SemiBold HUD typography weights
import androidx.compose.ui.text.style.TextAlign // Center camera permission prompt text
import androidx.compose.ui.unit.dp // Specify density-independent pixel dimensions
import androidx.compose.ui.unit.sp // Specify scale-independent pixel font sizes
import androidx.compose.ui.viewinterop.AndroidView // Host native CameraX PreviewView inside Jetpack Compose
import androidx.core.content.ContextCompat // Check permissions and dispatch callbacks onto main thread executor
import androidx.lifecycle.compose.LocalLifecycleOwner // Retrieve active LifecycleOwner for one-time CameraX binding
import com.example.scanocr.DetectedLanguage // Enum listing supported auto-detected and selectable OCR languages
import com.example.scanocr.ImageProcessor // OpenCV engine providing zero-Bitmap Y-plane corner detection and filters
import com.example.scanocr.QuadPoint // Framework-free corner coordinate fed to the temporal quad smoother
import com.example.scanocr.QuadSmoother // Temporal stabiliser for live preview document corners
import com.example.scanocr.OcrMode // Enum representing OCR recognition mode state flow
import com.example.scanocr.OcrService // Service providing on-device ML Kit OCR recognition and preview language detection
import com.example.scanocr.PdfGenerationService // Service providing A4 / US Legal DocumentFormat and OutputType
import com.example.scanocr.R // Reference vector drawable resource identifiers
import com.example.scanocr.ai.AiModelManager // Singleton manager controlling AI vs ML Kit engine selection
import com.example.scanocr.ai.ProcessingEngine // Enum distinguishing on-device AI vs Google ML Kit engine mode
import com.example.scanocr.data.ScannedPageData // Model representing each captured and enhanced document page
import com.example.scanocr.ui.theme.* // Import DarkBrown900, CaramelAccent, DarkGlassBarBg, and GlassBorder tokens
import kotlinx.coroutines.Job // Track auto-hide timer coroutine for floating zoom ratio badge
import kotlinx.coroutines.delay // Auto-hide zoom indicator badge 2 seconds after pinch gesture ends
import kotlinx.coroutines.flow.MutableStateFlow // Provide default StateFlow parameter values for previews/tests
import kotlinx.coroutines.flow.StateFlow // Observe reactive camera capture state and detected OCR language
import kotlinx.coroutines.launch // Launch coroutine timers for zoom badge auto-hiding
import java.io.File // Represent saved PDF and DOCX files passed to FormatAccurateDocumentViewerScreen
import java.util.concurrent.Executors // Create dedicated single-thread executors for still capture and frame analysis
import java.util.concurrent.atomic.AtomicBoolean // Guard concurrent Y-plane frame analysis without Compose snapshot writes
import java.util.concurrent.atomic.AtomicLong // Throttle frame analysis timestamps atomically off the UI thread
import java.util.concurrent.atomic.AtomicReference // Share latest detected corners across analyzer and shutter threads safely
import kotlin.math.hypot // Compute Euclidean edge vector lengths for perimeter pulse animation

enum class AppScreen { // Define top-level navigation destinations managed by ScanScreen
    CAMERA, // Live CameraX document viewfinder with real-time OpenCV edge detection
    REVIEW_PAGES, // Multi-page filter, intensity, rotation, and 4-corner perspective crop screen
    GALLERY, // Saved PDF/DOCX gallery, offline document import, and translation screen
    DOCUMENT_VIEWER // Post-save spatially accurate digital copy and split-comparison viewer
} // End of AppScreen enum

enum class FlashMode { // Define camera flash modes cycled from the top glass control bar
    OFF, // Keep camera flash disabled
    ON, // Force flash illumination during capture
    AUTO // Fire flash automatically in low-light scenes
} // End of FlashMode enum

/**
 * Main ScanScreen composable — manages navigation between Camera, Review, Gallery,
 * and the Format-Accurate Document Viewer screens.
 */
@OptIn(ExperimentalMaterial3Api::class) // Opt into ExperimentalMaterial3Api for downstream Material 3 bars
@Composable // Mark top-level router as a Jetpack Compose UI component
fun ScanScreen( // Define root ScanOCR navigation host and state coordinator
    pdfService: PdfGenerationService, // Service handling PDF and Word .docx generation and saved file queries
    onScanned: (ScannedPageData?) -> Unit, // Callback invoked whenever a newly captured page finishes processing
    onSaveDocument: (PdfGenerationService.OutputType, PdfGenerationService.DocumentFormat, String?, Boolean, (File?, File?) -> Unit) -> Unit, // Save handler (+ optional searchable OCR)
    cameraState: StateFlow<String>, // Reactive state ("idle", "capturing", "processing") driving shutter HUD
    ocrMode: StateFlow<OcrMode> = MutableStateFlow(OcrMode.AUTO), // Reactive OCR mode flow (default AUTO)
    onOcrModeChange: ((OcrMode) -> Unit)? = null, // Optional callback when OCR mode changes
    detectedLanguage: StateFlow<DetectedLanguage> = MutableStateFlow(DetectedLanguage.UNKNOWN), // Reactive language selection flow
    onDetectedLanguageChange: (DetectedLanguage) -> Unit = {}, // Callback when user overrides document OCR language
    savedPages: MutableState<List<ScannedPageData>> = remember { mutableStateOf(emptyList()) }, // Session list of scanned pages
    onProcessImage: ((Bitmap, ImageProcessor.EnhancementFilter, List<PointF>?, (ScannedPageData?) -> Unit) -> Unit)? = null, // Capture pipeline hook
    onCaptureStarted: () -> Unit = {}, // Immediately transitions shutter HUD to "capturing" to block double-taps
    onCaptureFailed: () -> Unit = {}, // Restores shutter HUD if hardware capture fails before processing starts
    openGalleryRequest: State<Boolean>? = null, // Optional signal from phone notification tap to open Saved Documents view
    onConsumeOpenGalleryRequest: () -> Unit = {},
    isSavingDocument: Boolean = false, // True while saving PDF/DOCX from review screen
    saveProgressText: String = "", // Live saving stage/page progress caption
    onCancelSaveDocument: () -> Unit = {} // Cancels in-progress PDF/DOCX save cleanly
) { // Begin ScanScreen composable body
    var currentScreen by remember { mutableStateOf(AppScreen.CAMERA) } // Start app on live camera scanner screen
    LaunchedEffect(openGalleryRequest?.value) {
        if (openGalleryRequest?.value == true) {
            currentScreen = AppScreen.GALLERY
            onConsumeOpenGalleryRequest()
        }
    }
    var pdfFormat by remember { mutableStateOf(PdfGenerationService.DocumentFormat.A4) } // Default target page size to A4
    var flashMode by remember { mutableStateOf(FlashMode.OFF) } // Default camera flash mode to OFF
    var selectedFilter by remember { mutableStateOf(ImageProcessor.EnhancementFilter.MAGIC_COLOR) } // Default capture filter to Magic Color
    var isOptionsMenuExpanded by remember { mutableStateOf(false) } // Track expansion state of top-right filter preset gear menu

    var viewerDocName by remember { mutableStateOf("") } // Hold saved document name for post-save viewer screen
    var viewerPdfFile by remember { mutableStateOf<File?>(null) } // Hold saved PDF File reference for post-save viewer
    var viewerDocxFile by remember { mutableStateOf<File?>(null) } // Hold saved DOCX File reference for post-save viewer
    var viewerPages by remember { mutableStateOf<List<ScannedPageData>>(emptyList()) } // Hold snapshot of pages for post-save viewer

    when (currentScreen) { // Route UI composition to active AppScreen destination
        AppScreen.DOCUMENT_VIEWER -> { // Render post-save Format-Accurate Document Viewer when both PDF & DOCX were saved
            FormatAccurateDocumentViewerScreen( // Display reconstructed digital sheet alongside scanned page image
                documentName = viewerDocName, // Pass saved document title
                pdfFile = viewerPdfFile, // Pass saved PDF File
                docxFile = viewerDocxFile, // Pass saved Word .docx File
                pages = viewerPages, // Pass scanned pages with spatial OCR blocks
                onBackToCamera = { // Clear completed session pages and return to camera scanner
                    savedPages.value = emptyList() // Reset scanned session list
                    currentScreen = AppScreen.CAMERA // Navigate to live camera screen
                }, // End of onBackToCamera callback
                onOpenGallery = { // Clear completed session pages and open Saved Documents gallery
                    savedPages.value = emptyList() // Reset scanned session list
                    currentScreen = AppScreen.GALLERY // Navigate to gallery screen
                } // End of onOpenGallery callback
            ) // End of FormatAccurateDocumentViewerScreen
        } // End of DOCUMENT_VIEWER destination branch

        AppScreen.GALLERY -> { // Render Saved Documents gallery, import, and offline translation screen
            GalleryScreen( // Display saved files in Documents/ScanOCR
                pdfService = pdfService, // Pass PdfGenerationService instance
                onBackToCamera = { currentScreen = AppScreen.CAMERA }, // Return to live camera when back arrow is pressed
                onOpenFormatAccurateViewer = { docName, pdf, docx, pages -> // Open FormatAccurateDocumentViewerScreen from gallery
                    viewerDocName = docName // Set viewer document title
                    viewerPdfFile = pdf // Set PDF file reference
                    viewerDocxFile = docx // Set DOCX file reference
                    viewerPages = pages // Set rendered page list
                    currentScreen = AppScreen.DOCUMENT_VIEWER // Transition to format-accurate viewer screen
                } // End onOpenFormatAccurateViewer callback
            ) // End of GalleryScreen
        } // End of GALLERY destination branch

        AppScreen.REVIEW_PAGES -> { // Render Adobe Scan style multi-page filter, crop, rotation, and save screen
            ScannedPagesReviewScreen( // Display interactive page review workspace
                pages = savedPages, // Pass mutable session pages state
                currentFormat = pdfFormat, // Pass active A4 or US Legal format
                pdfService = pdfService, // Pass PdfGenerationService instance
                onBackToCamera = { currentScreen = AppScreen.CAMERA }, // Return to camera to add more pages
                isSavingDocument = isSavingDocument,
                saveProgressText = saveProgressText,
                onCancelSaveDocument = onCancelSaveDocument,
                onSaveDocument = { outputType, format, name, includeOcrTextLayer -> // Handle final document generation and post-save routing
                    val pagesToSave = savedPages.value // Snapshot pages prior to asynchronous save
                    onSaveDocument(outputType, format, name, includeOcrTextLayer) { savedPdf, savedDocx -> // Receive generated PDF and DOCX files
                        if (savedPdf != null && savedDocx != null) { // Open Format-Accurate Viewer when dual files were created
                            viewerDocName = name ?: savedPdf.nameWithoutExtension // Set viewer title from custom or generated name
                            viewerPdfFile = savedPdf // Store generated PDF File
                            viewerDocxFile = savedDocx // Store generated DOCX File
                            viewerPages = pagesToSave // Store OCR-enriched pages for digital reconstruction sheet
                            currentScreen = AppScreen.DOCUMENT_VIEWER // Transition to post-save document viewer
                        } else if (savedPdf != null || savedDocx != null) { // Return cleanly to camera only when a file was actually saved (stay on review if cancelled/failed!)
                            savedPages.value = emptyList() // Clear completed session pages
                            currentScreen = AppScreen.CAMERA // Navigate back to camera scanner
                        } // End of dual-output viewer routing check
                    } // End of onSaveDocument completion callback
                } // End of review onSaveDocument handler
            ) // End of ScannedPagesReviewScreen
        } // End of REVIEW_PAGES destination branch

        AppScreen.CAMERA -> { // Render live CameraX document scanner viewfinder and frosted glass HUD
            CameraScreenContent( // Display camera preview, real-time edge overlay, and scan controls
                savedPages = savedPages, // Pass session pages for bottom-right thumbnail counter badge
                pdfFormat = pdfFormat, // Pass active A4 or US Legal format for framing guide
                onFormatChange = { pdfFormat = it }, // Update target page format from top A4/LEGAL pill switcher
                flashMode = flashMode, // Pass active FlashMode
                onFlashToggle = { // Cycle flash mode OFF -> ON -> AUTO -> OFF on tap
                    flashMode = when (flashMode) { // Advance to next FlashMode state
                        FlashMode.OFF -> FlashMode.ON // Switch from OFF to ON
                        FlashMode.ON -> FlashMode.AUTO // Switch from ON to AUTO
                        FlashMode.AUTO -> FlashMode.OFF // Wrap from AUTO back to OFF
                    } // End of flashMode cycle
                }, // End of onFlashToggle callback
                selectedFilter = selectedFilter, // Pass active default capture enhancement filter
                onFilterChange = { selectedFilter = it }, // Update capture enhancement filter from gear dropdown
                isOptionsMenuExpanded = isOptionsMenuExpanded, // Pass gear menu open state
                onOptionsToggle = { isOptionsMenuExpanded = !isOptionsMenuExpanded }, // Toggle gear menu visibility
                onOpenGallery = { currentScreen = AppScreen.GALLERY }, // Open Saved Documents gallery from bottom-left icon
                onOpenReview = { currentScreen = AppScreen.REVIEW_PAGES }, // Open page review screen from bottom-right badge
                cameraState = cameraState, // Pass reactive capture/processing state flow
                detectedLanguage = detectedLanguage, // Pass reactive OCR language state flow
                onDetectedLanguageChange = onDetectedLanguageChange, // Forward manual OCR language selection
                onCaptureStarted = onCaptureStarted,
                onCaptureFailed = onCaptureFailed,
                onCaptureBitmap = { bitmap, corners -> // Process captured upright Bitmap with detected document corners
                    if (onProcessImage != null) { // Delegate perspective crop, filtering, and OCR to host pipeline when provided
                        onProcessImage(bitmap, selectedFilter, corners) { processedPage -> // Receive processed ScannedPageData
                            onScanned(processedPage) // Deliver processed page to host state
                        } // End of onProcessImage callback
                    } else { // Construct basic ScannedPageData fallback if no external processor was supplied
                        val page = ScannedPageData( // Wrap raw captured bitmap directly
                            bitmap = bitmap, // Store captured bitmap
                            imagePath = null, // No disk cache path in fallback mode
                            pageNumber = savedPages.value.size + 1 // Assign sequential 1-based page number
                        ) // End of fallback ScannedPageData
                        onScanned(page) // Deliver fallback page to host state
                    } // End of processor availability branch
                } // End of onCaptureBitmap callback
            ) // End of CameraScreenContent
        } // End of CAMERA destination branch
    } // End of currentScreen navigation router
} // End of ScanScreen composable

@Composable // Mark camera HUD container as a Jetpack Compose UI component
fun CameraScreenContent( // Assemble live camera stream, edge tracking overlays, and dark-brown glass HUD controls
    savedPages: MutableState<List<ScannedPageData>>, // Session scanned pages list for thumbnail counter
    pdfFormat: PdfGenerationService.DocumentFormat, // Selected A4 or US Legal page aspect guide format
    onFormatChange: (PdfGenerationService.DocumentFormat) -> Unit, // Callback updating A4 / US Legal format
    flashMode: FlashMode, // Current camera flash mode
    onFlashToggle: () -> Unit, // Callback cycling flash mode
    selectedFilter: ImageProcessor.EnhancementFilter, // Current default capture enhancement filter
    onFilterChange: (ImageProcessor.EnhancementFilter) -> Unit, // Callback changing default capture enhancement filter
    isOptionsMenuExpanded: Boolean, // Whether filter preset gear dropdown is expanded
    onOptionsToggle: () -> Unit, // Callback toggling filter preset gear dropdown
    onOpenGallery: () -> Unit, // Callback opening Saved Documents gallery
    onOpenReview: () -> Unit, // Callback opening ScannedPagesReviewScreen
    cameraState: StateFlow<String>, // Reactive capture/enhancement status flow
    detectedLanguage: StateFlow<DetectedLanguage> = MutableStateFlow(DetectedLanguage.UNKNOWN), // Active OCR language flow
    onDetectedLanguageChange: (DetectedLanguage) -> Unit = {}, // Callback updating OCR language override
    onCaptureStarted: () -> Unit = {}, // Immediate shutter capture lock callback
    onCaptureFailed: () -> Unit = {}, // Reset shutter state if capture fails before processImage
    onCaptureBitmap: (Bitmap, List<PointF>?) -> Unit // Callback receiving captured upright Bitmap and live corners
) { // Begin CameraScreenContent composable body
    val cameraStateValue by cameraState.collectAsState() // Observe current capture state ("idle", "capturing", "processing")
    val context = LocalContext.current // Obtain Android Context for AI manager and Toasts
    val aiManager = remember { AiModelManager.getInstance(context) } // Obtain singleton AiModelManager
    val engineMode by aiManager.engineMode.collectAsState() // Observe active AI vs ML Kit processing engine
    var showAiSetupDialog by remember { mutableStateOf(false) } // Track visibility of AI Model Hub setup dialog

    var captureAction by remember { mutableStateOf<(() -> Unit)?>(null) } // Hold bound still-capture trigger lambda from LiveCameraPreview
    var cameraPreviewRect by remember { mutableStateOf<Rect?>(null) } // Hold exact visible FIT_CENTER stream bounds inside PreviewView
    var currentZoomRatio by remember { mutableFloatStateOf(1f) } // Track live camera optical/digital zoom ratio
    var onSetZoomRatio by remember { mutableStateOf<((Float) -> Unit)?>(null) } // Hold bound zoom setter lambda for 1x/2x quick pills
    var dynamicDetectedCorners by remember { mutableStateOf<List<PointF>?>(null) } // Hold live Y-plane detected document corners

    Box( // Layer camera feed, framing grid, animated corner overlay, and floating glass controls
        modifier = Modifier // Fill entire viewport on DarkBrown900 background
            .fillMaxSize() // Occupy full screen dimensions
            .background(DarkBrown900) // Paint DarkBrown900 behind letterboxed 4:3 camera preview
    ) { // Begin root camera Box
        // 1. Live CameraX Feed + Still Capture + Pinch-to-Zoom + Zero-Bitmap Y-Plane Corner Detection
        LiveCameraPreview( // Host one-time-bound CameraX pipeline
            modifier = Modifier.fillMaxSize(), // Fill root camera container
            flashMode = flashMode, // Sync flash setting dynamically without rebinding camera
            onImageCaptured = onCaptureBitmap, // Deliver captured Bitmap and latest corners
            onCaptureStarted = onCaptureStarted, // Immediately show "Capturing & Cropping..." HUD and block double-taps
            onCaptureFailed = onCaptureFailed, // Reset shutter state if capture fails
            cameraStateValue = cameraStateValue, // Gate shutter trigger to "idle" state
            onPreviewRectChanged = { cameraPreviewRect = it }, // Receive exact visible stream rectangle
            onCaptureTriggerBound = { captureAction = it }, // Bind shutter click action
            onZoomRatioChanged = { currentZoomRatio = it }, // Sync live zoom ratio to QuickZoomControls
            onZoomControlBound = { onSetZoomRatio = it }, // Bind programmatic zoom setter for 1x/2x pills
            onCornersDetected = { dynamicDetectedCorners = it }, // Update 60fps EdgeDetectionOverlay with detected corners
            onLanguageDetected = onDetectedLanguageChange // Deliver live preview OCR language identification to UI banner
        ) // End of LiveCameraPreview

        // 2. Subtle Rule-of-Thirds Document Format Grid scaled inside visible camera preview
        DocumentFormatGrid( // Draw faint rule-of-thirds alignment guidelines
            modifier = Modifier.fillMaxSize(), // Span full viewport
            format = pdfFormat, // Scale guide to A4 or US Legal aspect ratio
            previewRect = cameraPreviewRect // Constrain guide strictly inside visible camera stream
        ) // End of DocumentFormatGrid

        // 3. Zero-Allocation 60fps Animated Edge Detection Overlay tracking live document corners
        EdgeDetectionOverlay( // Draw thin white corner arms, dashed border, and running perimeter light beams
            modifier = Modifier.fillMaxSize(), // Span full viewport
            format = pdfFormat, // Fall back to A4 or US Legal guide bounds when no document quad is detected
            previewRect = cameraPreviewRect, // Project normalized 0..1 corners into visible preview rectangle
            detectedCorners = dynamicDetectedCorners // Supply real-time Y-plane OpenCV corners
        ) // End of EdgeDetectionOverlay

        // 4. Floating Top Controls Bar (Flash | AI/ML Engine Toggle | A4/LEGAL Pill | Filter Gear)
        TopControlsBar( // Render frosted dark-brown glass top toolbar
            modifier = Modifier // Pin toolbar to top center below status bar
                .align(Alignment.TopCenter) // Align horizontally centered at top
                .fillMaxWidth() // Span screen width
                .statusBarsPadding() // Inset below Android system status bar
                .padding(horizontal = 16.dp, vertical = 8.dp), // Add 16dp horizontal and 8dp vertical margin
            flashMode = flashMode, // Pass active FlashMode
            onFlashToggle = onFlashToggle, // Pass flash toggle callback
            pdfFormat = pdfFormat, // Pass active DocumentFormat
            onFormatChange = onFormatChange, // Pass format switch callback
            selectedFilter = selectedFilter, // Pass active default EnhancementFilter
            onFilterChange = onFilterChange, // Pass filter selection callback
            isOptionsMenuExpanded = isOptionsMenuExpanded, // Pass gear menu open state
            onOptionsToggle = onOptionsToggle, // Pass gear menu toggle callback
            engineMode = engineMode, // Pass active AI vs ML Kit engine mode
            onToggleEngine = { // Toggle active processing engine when AI/ML pill is tapped
                val newMode = aiManager.toggleEngineMode() // Flip engine mode in AiModelManager
                if (newMode == ProcessingEngine.AI && !aiManager.isModelReady) { // Open AI Hub if selected AI model needs setup
                    showAiSetupDialog = true // Show AI Model Hub dialog
                } else { // Confirm newly active engine via Toast
                    val activeModel = aiManager.selectedModelType.value.displayName
                    val msg = when (newMode) {
                        ProcessingEngine.AI -> "Switched to AI ($activeModel)"
                        ProcessingEngine.TESSERACT -> "Switched to Tesseract + Leptonica + YOLO"
                        ProcessingEngine.ML_KIT -> "Switched to Hybrid ML Kit + Tesseract"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } // End of AI readiness check
            }, // End of onToggleEngine callback
            onOpenModelSettings = { showAiSetupDialog = true } // Open AI Model Hub dialog on long-press
        ) // End of TopControlsBar

        // 5. Quick Zoom Switcher Pills (1x, 2x) floating above shutter bar
        QuickZoomControls( // Render frosted glass 1x / 2x optical zoom switcher
            modifier = Modifier // Position centered above BottomScanControls
                .align(Alignment.BottomCenter) // Center horizontally near bottom
                .navigationBarsPadding() // Respect gesture/button navigation bar inset
                .padding(bottom = 112.dp), // Float 112dp above bottom edge
            currentZoom = currentZoomRatio, // Highlight 1x or 2x pill matching live zoom ratio
            onZoomSelected = { targetZoom -> // Apply tapped zoom ratio smoothly via CameraControl
                onSetZoomRatio?.invoke(targetZoom) // Invoke bound zoom controller
            } // End of onZoomSelected callback
        ) // End of QuickZoomControls

        // 6. Bottom Scan Controls (Gallery Shortcut | Caramel-Ringed Shutter | Memoized Page Thumbnail Badge)
        BottomScanControls( // Render primary bottom capture bar
            modifier = Modifier // Pin bar to bottom center above navigation bar
                .align(Alignment.BottomCenter) // Align at bottom center
                .fillMaxWidth() // Span full width
                .navigationBarsPadding() // Respect system navigation bar inset
                .padding(bottom = 24.dp), // Add 24dp bottom margin
            savedPages = savedPages, // Pass scanned session pages for thumbnail and count badge
            onOpenGallery = onOpenGallery, // Navigate to Saved Documents gallery
            onOpenReview = onOpenReview, // Navigate to ScannedPagesReviewScreen
            cameraStateValue = cameraStateValue, // Disable shutter while capturing/processing
            onShutterClick = { captureAction?.invoke() } // Trigger bound CameraX still image capture
        ) // End of BottomScanControls

        // 7. Center Frosted-Glass Processing / Capturing HUD Indicator
        AnimatedVisibility( // Fade HUD card in during active capture or OpenCV enhancement
            visible = cameraStateValue == "processing" || cameraStateValue == "capturing", // Show when camera is busy
            enter = fadeIn(), // Smoothly fade in
            exit = fadeOut(), // Smoothly fade out
            modifier = Modifier.align(Alignment.Center) // Center indicator in middle of viewfinder
        ) { // Begin AnimatedVisibility content
            Surface( // Render frosted dark-brown glass status card
                shape = RoundedCornerShape(20.dp), // Round HUD card corners to 20dp
                color = DarkGlassCardBg, // Fill with translucent dark glass background
                border = BorderStroke(1.dp, GlassBorder), // Frame with 1dp glass border
                tonalElevation = 12.dp // Apply 12dp tonal elevation
            ) { // Begin HUD Surface
                Row( // Align caramel spinner beside live stage caption
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp), // Pad HUD card contents
                    verticalAlignment = Alignment.CenterVertically, // Center spinner and text vertically
                    horizontalArrangement = Arrangement.spacedBy(16.dp) // Space spinner 16dp from text
                ) { // Begin HUD Row
                    CircularProgressIndicator( // Render 24dp caramel progress spinner
                        modifier = Modifier.size(24.dp), // Size spinner to 24dp
                        color = CaramelAccent, // Tint spinner caramel
                        strokeWidth = 3.dp // Set 3dp ring thickness
                    ) // End of HUD CircularProgressIndicator
                    Text( // Display stage-specific progress message
                        text = if (cameraStateValue == "capturing") "Capturing & Cropping..." else "Enhancing Page...", // Describe active stage
                        color = WarmOffWhite, // Tint label warm off-white
                        style = MaterialTheme.typography.bodyMedium, // Use bodyMedium typography
                        fontWeight = FontWeight.SemiBold // Render in semi-bold
                    ) // End of HUD status Text
                } // End of HUD Row
            } // End of HUD Surface
        } // End of capturing/processing AnimatedVisibility

        // 8. Floating OCR Language Detection & Override Pill below TopControlsBar
        var isLangMenuExpanded by remember { mutableStateOf(false) } // Track expansion state of OCR language dropdown
        val currentDetectedLanguage by detectedLanguage.collectAsState() // Observe active or auto-detected OCR language

        Box( // Position language selector pill centered beneath TopControlsBar
            modifier = Modifier // Align to top center below status bar and top controls
                .align(Alignment.TopCenter) // Center horizontally at top
                .statusBarsPadding() // Offset below system status bar
                .padding(top = 58.dp) // Position 58dp below status bar inset
        ) { // Begin language pill anchor Box
            Surface( // Render tappable frosted glass OCR language pill
                modifier = Modifier // Clip ripple to 16dp pill and expand language menu on tap
                    .clip(RoundedCornerShape(16.dp)) // Clip touch ripple to pill shape
                    .clickable { isLangMenuExpanded = true }, // Open OCR language dropdown on tap
                shape = RoundedCornerShape(16.dp), // Round pill corners to 16dp
                color = DarkGlassCardBg, // Fill pill with dark glass card tint
                border = BorderStroke(1.dp, GlassBorder), // Outline pill with 1dp glass border
                tonalElevation = 8.dp // Apply 8dp tonal elevation
            ) { // Begin language pill Surface
                Row( // Arrange translate icon, active OCR language label, and dropdown chevron
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), // Pad pill contents
                    verticalAlignment = Alignment.CenterVertically, // Center items vertically
                    horizontalArrangement = Arrangement.spacedBy(6.dp) // Space items 6dp apart
                ) { // Begin language pill Row
                    Icon( // Render small translate glyph icon
                        painter = painterResource(R.drawable.ic_translate), // Load translate drawable
                        contentDescription = "Detected Language", // Provide accessibility label
                        tint = CaramelAccent, // Tint icon caramel
                        modifier = Modifier.size(15.dp) // Size icon to 15dp
                    ) // End of translate Icon
                    Text( // Display Auto-Detect status or explicitly selected OCR script/language
                        text = when (currentDetectedLanguage) { // Format readout from active DetectedLanguage
                            DetectedLanguage.UNKNOWN -> "OCR Active \u2022 Language: Auto-Detect" // Show auto-detection active label
                            else -> "OCR: ${currentDetectedLanguage.displayName} (${currentDetectedLanguage.nativeName})" // Show bilingual script name
                        }, // End of language label when expression
                        color = WarmOffWhite, // Tint label warm off-white
                        fontSize = 11.sp, // Set 11sp compact font size
                        fontWeight = FontWeight.SemiBold // Render in semi-bold
                    ) // End of language readout Text
                    Text( // Render small downward chevron indicator
                        text = "\u25BC", // Downward triangle glyph
                        color = CaramelAccent.copy(alpha = 0.8f), // Tint chevron translucent caramel
                        fontSize = 8.sp // Set 8sp indicator size
                    ) // End of chevron Text
                } // End of language pill Row
            } // End of language pill Surface

            DropdownMenu( // Render dark-brown dropdown listing all supported OCR languages
                expanded = isLangMenuExpanded, // Control menu open state
                onDismissRequest = { isLangMenuExpanded = false }, // Collapse menu on outside tap
                modifier = Modifier.background(DarkBrown850) // Fill dropdown background with DarkBrown850
            ) { // Begin OCR language DropdownMenu
                Text( // Render dropdown section header
                    text = "Document Language (OCR Always ON)", // Confirm OCR is continuously active
                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), // Pad header
                    color = CaramelAccent, // Tint header in caramel accent
                    fontWeight = FontWeight.Bold // Render header in bold
                ) // End of dropdown header Text

                DetectedLanguage.entries.forEach { lang -> // Render menu item for each DetectedLanguage entry
                    DropdownMenuItem( // Render selectable language item with caramel checkmark
                        text = { // Build row with language display label and active checkmark
                            Row( // Space label and checkmark across menu width
                                modifier = Modifier.fillMaxWidth(), // Span full menu item width
                                horizontalArrangement = Arrangement.SpaceBetween, // Push label and checkmark apart
                                verticalAlignment = Alignment.CenterVertically // Align vertically
                            ) { // Begin language option Row
                                Text(lang.displayLabel, color = WarmOffWhite) // Display language option label
                                if (currentDetectedLanguage == lang) { // Show caramel checkmark on active selection
                                    Text("\u2713", color = CaramelAccent, fontWeight = FontWeight.Bold) // Render checkmark
                                } // End of active checkmark conditional
                            } // End of language option Row
                        }, // End of DropdownMenuItem text slot
                        onClick = { // Apply selected OCR language and close menu
                            onDetectedLanguageChange(lang) // Notify parent of language selection
                            isLangMenuExpanded = false // Close language dropdown
                        } // End of language option click handler
                    ) // End of language DropdownMenuItem
                } // End of DetectedLanguage.entries loop
            } // End of OCR language DropdownMenu
        } // End of language pill anchor Box

        // 9. AI Model Hub Setup & Download Dialog
        if (showAiSetupDialog) { // Render AI Hub modal dialog when opened via tap/long-press
            AiModelSetupDialog( // Show model selector, downloader, and local file importer
                modelManager = aiManager, // Pass singleton AiModelManager
                onDismiss = { showAiSetupDialog = false } // Close dialog on dismiss
            ) // End of AiModelSetupDialog
        } // End of showAiSetupDialog conditional
    } // End of root camera Box
} // End of CameraScreenContent composable

/**
 * Top floating controls bar with Dark Brown and Frosted Glass Accent finish.
 * Includes Flash toggle, AI/ML EngineToggleIcon, A4/LEGAL format switcher, and Filter preset menu.
 */
@Composable // Mark top controls bar as a Jetpack Compose UI component
fun TopControlsBar( // Render floating top camera control bar
    modifier: Modifier = Modifier, // External alignment and status bar inset modifier
    flashMode: FlashMode, // Current FlashMode state
    onFlashToggle: () -> Unit, // Callback cycling FlashMode
    pdfFormat: PdfGenerationService.DocumentFormat, // Current A4 or USLEGAL page format
    onFormatChange: (PdfGenerationService.DocumentFormat) -> Unit, // Callback updating DocumentFormat
    selectedFilter: ImageProcessor.EnhancementFilter, // Current default EnhancementFilter
    onFilterChange: (ImageProcessor.EnhancementFilter) -> Unit, // Callback updating default EnhancementFilter
    isOptionsMenuExpanded: Boolean, // Whether filter preset gear dropdown is open
    onOptionsToggle: () -> Unit, // Callback toggling filter preset gear dropdown
    engineMode: ProcessingEngine = ProcessingEngine.AI, // Active AI vs ML Kit processing engine
    onToggleEngine: () -> Unit = {}, // Callback toggling AI vs ML Kit engine
    onOpenModelSettings: () -> Unit = {} // Callback opening AI Model Hub on long-press
) { // Begin TopControlsBar composable body
    Row( // Space Flash, AI/ML Toggle, Page Size Switcher, and Filter Gear evenly across top bar
        modifier = modifier, // Apply caller positioning and padding modifier
        horizontalArrangement = Arrangement.SpaceBetween, // Distribute controls across full bar width
        verticalAlignment = Alignment.CenterVertically // Center controls vertically
    ) { // Begin TopControlsBar Row
        // Circular Frosted-Glass Flash Mode Toggle Button
        IconButton( // Cycle flash OFF / ON / AUTO when tapped
            onClick = onFlashToggle, // Invoke flash cycle callback
            modifier = Modifier // Style 44dp circular glass button
                .size(44.dp) // Set 44x44 dp touch target
                .background(DarkGlassBarBg, CircleShape) // Fill circle with translucent dark glass color
                .border(BorderStroke(1.dp, GlassBorderSpecular), CircleShape) // Outline circle with specular glass border
        ) { // Begin Flash IconButton content
            Icon( // Render flash-on or flash-off vector icon
                painter = painterResource( // Select icon resource matching active FlashMode
                    when (flashMode) { // Branch on FlashMode
                        FlashMode.ON -> R.drawable.ic_flash_on // Show active lightning icon for ON
                        FlashMode.OFF -> R.drawable.ic_flash_off // Show crossed-out lightning icon for OFF
                        FlashMode.AUTO -> R.drawable.ic_flash_on // Show lightning icon tinted caramel for AUTO
                    } // End of flash icon selection
                ), // End of painterResource call
                contentDescription = "Flash: $flashMode", // Provide current flash state for accessibility
                tint = if (flashMode == FlashMode.OFF) WarmMutedWhite else CaramelAccent, // Highlight caramel when ON or AUTO
                modifier = Modifier.size(20.dp) // Size icon to 20dp
            ) // End of Flash Icon
        } // End of Flash IconButton

        // AI / ML Engine Toggle Pill (tap switches AI <-> ML; long-press opens AI Hub)
        EngineToggleIcon( // Render animated AI/ML toggle pill
            engineMode = engineMode, // Bind current ProcessingEngine mode
            onToggle = onToggleEngine, // Toggle engine on single tap
            onOpenModelSettings = onOpenModelSettings // Open AI Hub dialog on long-press
        ) // End of EngineToggleIcon

        // Segmented Page Size Selector Pill (A4 | LEGAL)
        Surface( // Render frosted glass capsule containing A4 and LEGAL pills
            shape = RoundedCornerShape(22.dp), // Round capsule corners to 22dp
            color = DarkGlassBarBg, // Fill capsule with dark glass bar tint
            border = BorderStroke(1.dp, GlassBorder) // Outline capsule with 1dp glass border
        ) { // Begin Page Size capsule Surface
            Row( // Place A4 and LEGAL pills side by side with 2dp spacing
                modifier = Modifier.padding(3.dp), // Apply 3dp inner track inset
                horizontalArrangement = Arrangement.spacedBy(2.dp) // Space pills 2dp apart
            ) { // Begin Page Size Row
                PageSizePill( // Render A4 format pill
                    label = "A4", // Display A4 label
                    isSelected = pdfFormat == PdfGenerationService.DocumentFormat.A4, // Highlight when A4 is active
                    onClick = { onFormatChange(PdfGenerationService.DocumentFormat.A4) } // Switch format to A4 on tap
                ) // End of A4 PageSizePill
                PageSizePill( // Render US Legal format pill
                    label = "LEGAL", // Display LEGAL label
                    isSelected = pdfFormat == PdfGenerationService.DocumentFormat.USLEGAL, // Highlight when USLEGAL is active
                    onClick = { onFormatChange(PdfGenerationService.DocumentFormat.USLEGAL) } // Switch format to USLEGAL on tap
                ) // End of LEGAL PageSizePill
            } // End of Page Size Row
        } // End of Page Size capsule Surface

        // Circular Frosted-Glass Filter Preset Gear Menu Button
        Box { // Anchor filter presets DropdownMenu to gear IconButton
            IconButton( // Toggle filter presets menu on tap
                onClick = onOptionsToggle, // Invoke menu toggle callback
                modifier = Modifier // Style 44dp circular glass button
                    .size(44.dp) // Set 44x44 dp touch target
                    .background(DarkGlassBarBg, CircleShape) // Fill circle with dark glass background
                    .border(BorderStroke(1.dp, GlassBorderSpecular), CircleShape) // Outline circle with specular glass border
            ) { // Begin gear IconButton content
                Text( // Render gear symbol glyph
                    text = "\u2699", // Unicode gear character
                    color = CaramelAccent, // Tint gear icon in caramel accent
                    fontSize = 20.sp // Set 20sp glyph size
                ) // End of gear Text
            } // End of gear IconButton

            DropdownMenu( // Render dark-brown menu of default capture enhancement filters
                expanded = isOptionsMenuExpanded, // Control menu visibility
                onDismissRequest = onOptionsToggle, // Close menu on outside tap
                modifier = Modifier.background(DarkBrown850) // Style menu surface in DarkBrown850
            ) { // Begin Filter Preset DropdownMenu
                Text( // Render menu heading
                    text = "Document Filter Preset", // Display menu title
                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), // Pad menu heading
                    color = CaramelAccent, // Tint heading caramel
                    fontWeight = FontWeight.Bold // Bolden menu heading
                ) // End of menu heading Text

                ImageProcessor.EnhancementFilter.entries.forEach { filter -> // Iterate zero-allocation EnhancementFilter.entries
                    DropdownMenuItem( // Render selectable filter preset option
                        text = { // Build row displaying descriptive preset name and active checkmark
                            Row( // Space preset label and checkmark across item width
                                modifier = Modifier.fillMaxWidth(), // Span full item width
                                horizontalArrangement = Arrangement.SpaceBetween, // Push label and checkmark apart
                                verticalAlignment = Alignment.CenterVertically // Center vertically
                            ) { // Begin filter option Row
                                Text( // Render descriptive filter name
                                    when (filter) { // Map EnhancementFilter enum entry to descriptive menu label
                                        ImageProcessor.EnhancementFilter.ORIGINAL -> "Original (Natural Colors)" // Unenhanced raw capture
                                        ImageProcessor.EnhancementFilter.MAGIC_COLOR -> "Magic Color (Auto Color)" // Whitened paper + vibrant ink
                                        ImageProcessor.EnhancementFilter.ENHANCED -> "Enhanced Text (Clear)" // High-contrast grayscale text
                                        ImageProcessor.EnhancementFilter.BLACK_AND_WHITE -> "Black & White (B&W)" // Adaptive binary threshold
                                        ImageProcessor.EnhancementFilter.GRAYSCALE -> "Grayscale" // CLAHE contrast grayscale
                                        ImageProcessor.EnhancementFilter.COLOR -> "Full Color" // Vibrant color boost
                                    }, // End of filter description mapping
                                    color = WarmOffWhite // Tint option text warm off-white
                                ) // End of filter option Text
                                if (selectedFilter == filter) { // Display caramel checkmark on currently active preset
                                    Text("\u2713", color = CaramelAccent, fontWeight = FontWeight.Bold) // Render checkmark
                                } // End of active preset checkmark conditional
                            } // End of filter option Row
                        }, // End of DropdownMenuItem text slot
                        onClick = { // Select tapped filter preset and close menu
                            onFilterChange(filter) // Update active default capture filter
                            onOptionsToggle() // Collapse gear dropdown menu
                        } // End of filter option click handler
                    ) // End of filter DropdownMenuItem
                } // End of EnhancementFilter.entries loop
            } // End of Filter Preset DropdownMenu
        } // End of gear menu anchor Box
    } // End of TopControlsBar Row
} // End of TopControlsBar composable

@Composable // Mark page size pill as a Jetpack Compose UI component
fun PageSizePill( // Render individual A4 or LEGAL pill inside top format switcher
    label: String, // Short uppercase format label ("A4" or "LEGAL")
    isSelected: Boolean, // Whether this page format is currently active
    onClick: () -> Unit // Callback invoked when user taps this pill
) { // Begin PageSizePill composable body
    Box( // Draw rounded pill highlighted in caramel when selected
        modifier = Modifier // Clip, fill, attach click handler, and pad pill label
            .clip(RoundedCornerShape(18.dp)) // Clip pill and touch ripple to 18dp rounded capsule
            .background(if (isSelected) CaramelAccent else Color.Transparent) // Fill caramel when selected
            .clickable(onClick = onClick) // Trigger format change on tap
            .padding(horizontal = 14.dp, vertical = 5.dp) // Pad label horizontally 14dp and vertically 5dp
    ) { // Begin pill Box
        Text( // Render format pill text
            text = label, // Display format name
            color = if (isSelected) DarkBrown900 else WarmOffWhite, // Contrast dark brown ink on caramel fill
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium, // Bolden active format label
            fontSize = 11.sp // Set compact 11sp font size
        ) // End of pill Text
    } // End of pill Box
} // End of PageSizePill composable

/**
 * Quick Zoom Switchers (1x, 2x) in Frosted Glass finish.
 */
@Composable // Mark quick zoom switcher as a Jetpack Compose UI component
fun QuickZoomControls( // Render floating 1x / 2x camera zoom capsule above bottom shutter controls
    modifier: Modifier = Modifier, // External alignment and padding modifier
    currentZoom: Float, // Live camera zoom ratio
    onZoomSelected: (Float) -> Unit // Callback setting target camera zoom ratio
) { // Begin QuickZoomControls composable body
    Surface( // Render frosted dark-brown glass capsule
        modifier = modifier, // Apply caller alignment modifier
        shape = RoundedCornerShape(20.dp), // Round capsule corners to 20dp
        color = DarkGlassBarBg, // Fill capsule with dark glass bar background
        border = BorderStroke(1.dp, GlassBorderSpecular) // Outline capsule with specular glass border
    ) { // Begin zoom capsule Surface
        Row( // Arrange 1x and 2x zoom pills horizontally
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp), // Apply compact inner track padding
            horizontalArrangement = Arrangement.spacedBy(4.dp), // Space 1x and 2x pills 4dp apart
            verticalAlignment = Alignment.CenterVertically // Center pills vertically
        ) { // Begin zoom pills Row
            val is1x = currentZoom <= 1.2f // Highlight 1x pill when zoom is near 1.0x
            val is2x = currentZoom in 1.8f..2.2f // Highlight 2x pill when zoom is near 2.0x

            Box( // Render 1x zoom preset pill
                modifier = Modifier // Clip to circle/capsule, fill caramel if active, and jump to 1.0x on tap
                    .clip(CircleShape) // Clip pill to circular capsule
                    .background(if (is1x) CaramelAccent else Color.Transparent) // Highlight caramel when at ~1x
                    .clickable { onZoomSelected(1.0f) } // Reset camera zoom to 1.0x on tap
                    .padding(horizontal = 10.dp, vertical = 4.dp) // Apply compact pill padding
            ) { // Begin 1x pill Box
                Text( // Render "1x" label
                    text = "1x", // Display 1x zoom text
                    color = if (is1x) DarkBrown900 else WarmOffWhite, // Contrast dark brown ink when active
                    fontWeight = FontWeight.Bold, // Render in bold
                    fontSize = 12.sp // Set 12sp font size
                ) // End of 1x Text
            } // End of 1x pill Box

            Box( // Render 2x zoom preset pill
                modifier = Modifier // Clip to circle/capsule, fill caramel if active, and jump to 2.0x on tap
                    .clip(CircleShape) // Clip pill to circular capsule
                    .background(if (is2x) CaramelAccent else Color.Transparent) // Highlight caramel when at ~2x
                    .clickable { onZoomSelected(2.0f) } // Set camera zoom to 2.0x on tap
                    .padding(horizontal = 10.dp, vertical = 4.dp) // Apply compact pill padding
            ) { // Begin 2x pill Box
                Text( // Render "2x" label
                    text = "2x", // Display 2x zoom text
                    color = if (is2x) DarkBrown900 else WarmOffWhite, // Contrast dark brown ink when active
                    fontWeight = FontWeight.Bold, // Render in bold
                    fontSize = 12.sp // Set 12sp font size
                ) // End of 2x Text
            } // End of 2x pill Box
        } // End of zoom pills Row
    } // End of zoom capsule Surface
} // End of QuickZoomControls composable

/**
 * Bottom scan controls with Dark Brown & Glass Accent finish and memoized page thumbnail.
 */
@Composable // Mark bottom controls bar as a Jetpack Compose UI component
fun BottomScanControls( // Render Gallery button, Shutter button, and Memoized Page Counter Thumbnail
    modifier: Modifier = Modifier, // External alignment and inset modifier
    savedPages: MutableState<List<ScannedPageData>>, // Session scanned pages list
    onOpenGallery: () -> Unit, // Callback navigating to Saved Documents gallery
    onOpenReview: () -> Unit, // Callback navigating to ScannedPagesReviewScreen
    cameraStateValue: String, // Reactive camera state ("idle", "capturing", "processing")
    onShutterClick: () -> Unit = {} // Callback firing CameraX still image capture
) { // Begin BottomScanControls composable body
    val pagesList = savedPages.value // Read current session scanned pages list
    val lastBitmap = pagesList.lastOrNull()?.bitmap // Extract latest scanned page Bitmap for thumbnail preview
    val thumbnailBitmap = remember(lastBitmap) { // Memoize Compose ImageBitmap so animations/zooms never re-wrap thumbnail
        lastBitmap?.asImageBitmap() // Convert latest Bitmap to Compose ImageBitmap only when reference changes
    } // End of thumbnailBitmap remember block

    Row( // Arrange Gallery button on left, Shutter in center, and Page Thumbnail badge on right
        modifier = modifier // Start from caller alignment/padding modifier
            .fillMaxWidth() // Span full width
            .padding(horizontal = 32.dp), // Inset side controls 32dp from screen edges
        horizontalArrangement = Arrangement.SpaceBetween, // Distribute controls evenly across bottom bar
        verticalAlignment = Alignment.CenterVertically // Center all three controls vertically
    ) { // Begin BottomScanControls Row
        // Left: Saved Documents Gallery Shortcut Button (Frosted Glass circle)
        IconButton( // Navigate to GalleryScreen on tap
            onClick = onOpenGallery, // Invoke gallery navigation callback
            modifier = Modifier // Style 54dp circular frosted glass button
                .size(54.dp) // Set 54x54 dp dimensions
                .clip(CircleShape) // Clip background and ripple to circle
                .background(DarkGlassBarBg) // Fill with dark glass bar tint
                .border(BorderStroke(1.dp, GlassBorderSpecular), CircleShape) // Outline with specular glass border
        ) { // Begin Gallery IconButton content
            Icon( // Render gallery folder vector icon
                painter = painterResource(R.drawable.ic_gallery), // Load gallery drawable
                contentDescription = "Saved Documents", // Provide accessibility label
                tint = CaramelAccent, // Tint icon in caramel accent
                modifier = Modifier.size(26.dp) // Size icon to 26dp
            ) // End of Gallery Icon
        } // End of Gallery IconButton

        // Center: Primary Camera Shutter Button (Caramel-ringed frosted glass outer ring + warm off-white core)
        Box( // Render 82dp outer shutter ring enabled when cameraStateValue is "idle"
            modifier = Modifier // Configure circular dimensions, border, and shutter click handler
                .size(82.dp) // Set outer shutter ring diameter to 82dp
                .clip(CircleShape) // Clip shutter touch ripple to circle
                .background(DarkGlassBarBg) // Fill outer ring gap with dark glass tint
                .border(BorderStroke(3.dp, CaramelAccent), CircleShape) // Draw 3dp caramel outer ring border
                .clickable( // Trigger still capture when camera pipeline is idle
                    enabled = cameraStateValue == "idle", // Prevent overlapping captures while busy
                    onClick = onShutterClick // Fire still picture capture
                ), // End of shutter clickable modifier
            contentAlignment = Alignment.Center // Center inner shutter disc inside outer ring
        ) { // Begin outer shutter Box
            Box( // Render 66dp inner tactile shutter core disc
                modifier = Modifier // Configure inner circle size and idle/busy opacity
                    .size(66.dp) // Set inner shutter core diameter to 66dp
                    .clip(CircleShape) // Clip core to circle
                    .background( // Dim shutter core to 50% alpha while capturing or processing
                        if (cameraStateValue == "idle") WarmOffWhite else WarmOffWhite.copy(alpha = 0.5f) // Reflect readiness visually
                    ) // End of background modifier
            ) // End of inner shutter core Box
        } // End of outer shutter Box

        // Right: Scanned Pages Review Shortcut & Memoized Thumbnail Counter Badge
        Box( // Render 54dp review tile displaying latest page thumbnail and floating page count badge
            modifier = Modifier // Size to 54dp and navigate to ScannedPagesReviewScreen on tap
                .size(54.dp) // Match 54x54 dp footprint of left Gallery button for symmetry
                .clickable( // Open review screen when tapped
                    enabled = true, // Allow tapping anytime to inspect session pages
                    onClick = onOpenReview // Invoke review navigation callback
                ), // End of review clickable modifier
            contentAlignment = Alignment.Center // Center thumbnail or zero-count circle
        ) { // Begin review badge Box
            if (pagesList.isNotEmpty()) { // Show latest page thumbnail + caramel counter badge when pages exist
                if (thumbnailBitmap != null) { // Render memoized thumbnail ImageBitmap when available
                    Image( // Display cropped thumbnail of most recently scanned page
                        bitmap = thumbnailBitmap, // Bind memoized Compose ImageBitmap
                        contentDescription = "Scanned Pages Review", // Provide accessibility label
                        modifier = Modifier // Fill 54dp tile with rounded caramel border
                            .fillMaxSize() // Fill 54x54 dp box
                            .clip(RoundedCornerShape(10.dp)) // Clip thumbnail corners to 10dp
                            .border(BorderStroke(1.5.dp, CaramelAccent), RoundedCornerShape(10.dp)), // Outline thumbnail in caramel
                        contentScale = ContentScale.Crop // Center-crop page image neatly inside square tile
                    ) // End of thumbnail Image
                } else { // Show fallback PDF icon tile if latest page has no bitmap reference
                    Box( // Render dark glass fallback tile
                        modifier = Modifier // Fill 54dp tile with glass background and border
                            .fillMaxSize() // Fill 54x54 dp box
                            .clip(RoundedCornerShape(10.dp)) // Round corners to 10dp
                            .background(DarkGlassCardBg) // Fill with dark glass card color
                            .border(BorderStroke(1.dp, GlassBorder), RoundedCornerShape(10.dp)), // Frame with glass border
                        contentAlignment = Alignment.Center // Center fallback PDF icon
                    ) { // Begin fallback tile Box
                        Icon( // Display PDF vector icon
                            painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF drawable
                            contentDescription = null, // Decorative fallback icon
                            tint = CaramelAccent // Tint icon caramel
                        ) // End of fallback PDF Icon
                    } // End of fallback tile Box
                } // End of thumbnailBitmap availability check

                // Floating circular caramel badge displaying current session page count
                Box( // Position 22dp count badge at top-end corner of thumbnail tile
                    modifier = Modifier // Offset slightly outside top-right corner for crisp badge visibility
                        .align(Alignment.TopEnd) // Anchor to top-end corner
                        .offset(x = 6.dp, y = (-6).dp) // Nudge 6dp right and 6dp upward
                        .size(22.dp) // Size badge circle to 22dp
                        .background(CaramelAccent, CircleShape) // Fill badge circle with caramel accent
                        .border(1.dp, DarkBrown900, CircleShape), // Separate badge from thumbnail with 1dp dark border
                    contentAlignment = Alignment.Center // Center count digits inside badge
                ) { // Begin count badge Box
                    Text( // Render integer count of scanned pages
                        text = "${pagesList.size}", // Convert page count to string
                        color = DarkBrown900, // Contrast digits in DarkBrown900
                        fontSize = 11.sp, // Set 11sp badge font size
                        fontWeight = FontWeight.Bold // Render page count in bold
                    ) // End of page count Text
                } // End of count badge Box
            } else { // Show circular frosted glass "0" placeholder when no pages have been scanned yet
                Box( // Render 54dp circular glass badge
                    modifier = Modifier // Fill 54dp box with circular glass styling
                        .fillMaxSize() // Fill 54x54 dp footprint
                        .clip(CircleShape) // Clip to circle
                        .background(DarkGlassBarBg) // Fill with dark glass bar color
                        .border(BorderStroke(1.dp, GlassBorderSpecular), CircleShape), // Outline with specular glass border
                    contentAlignment = Alignment.Center // Center "0" label
                ) { // Begin zero-page Box
                    Text( // Render "0" page counter placeholder
                        text = "0", // Show zero scanned pages
                        color = WarmSubtle, // Tint zero counter in subtle warm gray
                        fontWeight = FontWeight.Bold // Render digit in bold
                    ) // End of zero-page Text
                } // End of zero-page Box
            } // End of non-empty vs empty pages badge conditional
        } // End of review badge Box
    } // End of BottomScanControls Row
} // End of BottomScanControls composable

/**
 * Document bounding rectangle coordinates inside the canvas.
 */
data class DocumentBounds( // Hold computed left, top, width, and height of target A4/Legal framing guide
    val left: Float, // Left X pixel coordinate of document guide rectangle
    val top: Float, // Top Y pixel coordinate of document guide rectangle
    val width: Float, // Pixel width of document guide rectangle
    val height: Float // Pixel height of document guide rectangle
) // End of DocumentBounds data class

/**
 * Calculates the exact visible preview rectangle of a FIT_CENTER camera stream inside a view.
 */
fun calculatePreviewRect(viewWidth: Float, viewHeight: Float, streamWidth: Int, streamHeight: Int): Rect { // Compute fitted camera stream Rect
    if (viewWidth <= 0f || viewHeight <= 0f) return Rect(0f, 0f, viewWidth, viewHeight) // Guard unmeasured zero-size view bounds
    val streamAspect = if (streamWidth > 0 && streamHeight > 0) { // Compute upright camera stream width/height aspect ratio
        streamWidth.toFloat() / streamHeight.toFloat() // Use actual resolved CameraX stream aspect ratio
    } else { // Default to portrait 3:4 aspect ratio before CameraX resolution info arrives
        3f / 4f // Standard portrait 4:3 sensor aspect ratio
    } // End of streamAspect calculation
    val viewAspect = viewWidth / viewHeight // Compute host PreviewView width/height aspect ratio
    return if (streamAspect < viewAspect) { // Pillarbox horizontally when stream is narrower than view
        val w = viewHeight * streamAspect // Scale stream width to full view height
        val l = (viewWidth - w) / 2f // Center stream horizontally inside view
        Rect(l, 0f, l + w, viewHeight) // Return horizontally centered preview Rect
    } else { // Letterbox vertically when stream is wider/shorter than view
        val h = viewWidth / streamAspect // Scale stream height to full view width
        val t = (viewHeight - h) / 2f // Center stream vertically inside view
        Rect(0f, t, viewWidth, t + h) // Return vertically centered preview Rect
    } // End of FIT_CENTER rectangle branch
} // End of calculatePreviewRect function

/**
 * Calculates the document framing guide bounds scaled strictly inside the visible camera preview.
 */
fun calculateDocumentBounds( // Fit A4 or US Legal aspect ratio with 5% margins inside visible camera preview
    previewRect: Rect?, // Measured visible camera stream Rect (or null prior to layout)
    canvasSize: Size, // Full Canvas size used as fallback when previewRect is null
    format: PdfGenerationService.DocumentFormat // Target A4 or USLEGAL page aspect ratio
): DocumentBounds { // Return centered DocumentBounds inside previewRect
    val pRect = previewRect ?: calculatePreviewRect(canvasSize.width, canvasSize.height, 3, 4) // Fall back to 3:4 centered rect

    val docAspectRatio = when (format) { // Select physical paper width-to-height ratio
        PdfGenerationService.DocumentFormat.A4 -> 210f / 297f // ISO A4 portrait ratio (210mm x 297mm)
        PdfGenerationService.DocumentFormat.USLEGAL -> 215.9f / 355.6f // US Legal portrait ratio (8.5in x 14in)
    } // End of docAspectRatio selection

    val marginX = pRect.width * 0.05f // Reserve 5% horizontal breathing margin inside preview stream
    val marginY = pRect.height * 0.05f // Reserve 5% vertical breathing margin inside preview stream
    val availableW = (pRect.width - marginX * 2f).coerceAtLeast(10f) // Compute usable guide width clamped >= 10px
    val availableH = (pRect.height - marginY * 2f).coerceAtLeast(10f) // Compute usable guide height clamped >= 10px

    val docWidth: Float // Declare fitted document guide width
    val docHeight: Float // Declare fitted document guide height
    if (availableW / availableH < docAspectRatio) { // Constrain by available width when viewport is narrower than paper ratio
        docWidth = availableW // Fill usable horizontal width
        docHeight = docWidth / docAspectRatio // Scale height from paper aspect ratio
    } else { // Constrain by available height when viewport is wider than paper ratio
        docHeight = availableH // Fill usable vertical height
        docWidth = docHeight * docAspectRatio // Scale width from paper aspect ratio
    } // End of paper aspect fitting branch

    val left = pRect.left + (pRect.width - docWidth) / 2f // Center document guide horizontally within previewRect
    val top = pRect.top + (pRect.height - docHeight) / 2f // Center document guide vertically within previewRect

    return DocumentBounds(left = left, top = top, width = docWidth, height = docHeight) // Return computed DocumentBounds
} // End of calculateDocumentBounds function

/**
 * Document format grid overlay with subtle rule-of-thirds framing guidelines.
 */
@Composable // Mark framing grid overlay as a Jetpack Compose UI component
fun DocumentFormatGrid( // Draw faint rule-of-thirds alignment lines inside document bounds
    modifier: Modifier = Modifier, // External Canvas sizing modifier
    format: PdfGenerationService.DocumentFormat, // Target A4 or US Legal format
    previewRect: Rect? = null // Visible camera preview rectangle
) { // Begin DocumentFormatGrid composable body
    Canvas(modifier = modifier) { // Render lightweight static alignment lines on GPU Canvas
        val bounds = calculateDocumentBounds(previewRect, size, format) // Compute centered A4/Legal framing bounds
        val left = bounds.left // Read left guide coordinate
        val top = bounds.top // Read top guide coordinate
        val docWidth = bounds.width // Read guide width
        val docHeight = bounds.height // Read guide height

        val gridLineColor = Color.White.copy(alpha = 0.08f) // Use subtle 8%-alpha white lines that do not obscure text
        val gridStrokeWidth = 1.dp.toPx() // Convert 1dp hairline thickness to pixels

        val thirdW = docWidth / 3f // Compute one-third horizontal column step
        val thirdH = docHeight / 3f // Compute one-third vertical row step

        drawLine(gridLineColor, Offset(left + thirdW, top), Offset(left + thirdW, top + docHeight), gridStrokeWidth) // Draw left vertical third
        drawLine(gridLineColor, Offset(left + thirdW * 2f, top), Offset(left + thirdW * 2f, top + docHeight), gridStrokeWidth) // Draw right vertical third
        drawLine(gridLineColor, Offset(left, top + thirdH), Offset(left + docWidth, top + thirdH), gridStrokeWidth) // Draw upper horizontal third
        drawLine(gridLineColor, Offset(left, top + thirdH * 2f), Offset(left + docWidth, top + thirdH * 2f), gridStrokeWidth) // Draw lower horizontal third
    } // End of DocumentFormatGrid Canvas
} // End of DocumentFormatGrid composable

/**
 * Zero-allocation 60fps animated edge detection overlay:
 * Forms dynamic, thin white lines around the corners of the document being scanned
 * and responds in real time to Y-plane OpenCV corner tracking without per-frame heap allocations.
 */
@Composable // Mark animated edge tracking overlay as a Jetpack Compose UI component
fun EdgeDetectionOverlay( // Render 60fps animated corner brackets, dashed perimeter, and traveling light pulses
    modifier: Modifier = Modifier, // External Canvas sizing modifier
    format: PdfGenerationService.DocumentFormat, // Fallback A4 or US Legal format when no document polygon is detected
    previewRect: Rect? = null, // Visible FIT_CENTER camera stream rectangle
    detectedCorners: List<PointF>? = null // Live normalized [TL, TR, BR, BL] corners from Y-plane analyzer
) { // Begin EdgeDetectionOverlay composable body
    val infiniteTransition = rememberInfiniteTransition(label = "edge_detection_corners") // Create continuous 60fps animation clock
    val perimeterPath = remember { Path() } // Pre-allocate single reusable Path across all 60fps draw frames

    // Dynamic arm extension/breathing animation for thin white corner brackets
    val cornerArmProgress by infiniteTransition.animateFloat( // Animate corner arm extension smoothly from 0f to 1f and back
        initialValue = 0f, // Minimum arm extension factor
        targetValue = 1f, // Maximum arm extension factor
        animationSpec = infiniteRepeatable( // Repeat breathing motion indefinitely
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing), // Breathe smoothly over 1.2 seconds
            repeatMode = RepeatMode.Reverse // Reverse smoothly at ends of cycle
        ), // End of corner arm infiniteRepeatable spec
        label = "corner_arm_ext" // Animation inspector label
    ) // End of cornerArmProgress state

    // Continuous running light pulse progress along quadrilateral perimeter (0f..1f)
    val runProgress by infiniteTransition.animateFloat( // Drive dual opposing light beams around perimeter
        initialValue = 0f, // Start at perimeter origin
        targetValue = 1f, // Complete full perimeter lap
        animationSpec = infiniteRepeatable( // Loop continuously without pause
            animation = tween(durationMillis = 2200, easing = LinearEasing), // Complete one lap every 2.2 seconds
            repeatMode = RepeatMode.Restart // Wrap seamlessly from 1f back to 0f
        ), // End of perimeter pulse infiniteRepeatable spec
        label = "perimeter_run" // Animation inspector label
    ) // End of runProgress state

    // Animated dashed line phase running along quadrilateral borders
    val dashPhase by infiniteTransition.animateFloat( // Shift dash phase continuously along border
        initialValue = 0f, // Start dash offset at 0px
        targetValue = 32f, // Advance dash offset by 32px per cycle
        animationSpec = infiniteRepeatable( // Loop dash motion continuously
            animation = tween(durationMillis = 800, easing = LinearEasing), // Cycle dash phase every 800ms
            repeatMode = RepeatMode.Restart // Restart seamlessly
        ), // End of dash phase infiniteRepeatable spec
        label = "dash_phase" // Animation inspector label
    ) // End of dashPhase state

    Canvas(modifier = modifier) { // Execute zero-allocation 60fps overlay rendering on GPU Canvas
        val cornersList = detectedCorners // Capture current detectedCorners snapshot for smart cast
        val pRect = previewRect // Capture current previewRect snapshot for smart cast
        val hasDetection = cornersList != null && cornersList.size == 4 // Check whether a valid 4-corner quad is tracked

        val cTL: Offset // Declare stack top-left corner Offset
        val cTR: Offset // Declare stack top-right corner Offset
        val cBR: Offset // Declare stack bottom-right corner Offset
        val cBL: Offset // Declare stack bottom-left corner Offset

        if (hasDetection && pRect != null) { // Project normalized detected corners into previewRect without .map allocation
            val pLeft = pRect.left // Read preview stream left coordinate
            val pTop = pRect.top // Read preview stream top coordinate
            val pWidth = pRect.width // Read preview stream pixel width
            val pHeight = pRect.height // Read preview stream pixel height
            val pRight = pLeft + pWidth // Compute preview stream right clamp bound
            val pBottom = pTop + pHeight // Compute preview stream bottom clamp bound
            val pt0 = cornersList[0] // Read normalized top-left PointF
            val pt1 = cornersList[1] // Read normalized top-right PointF
            val pt2 = cornersList[2] // Read normalized bottom-right PointF
            val pt3 = cornersList[3] // Read normalized bottom-left PointF
            cTL = Offset((pLeft + pt0.x * pWidth).coerceIn(pLeft, pRight), (pTop + pt0.y * pHeight).coerceIn(pTop, pBottom)) // Map TL to canvas
            cTR = Offset((pLeft + pt1.x * pWidth).coerceIn(pLeft, pRight), (pTop + pt1.y * pHeight).coerceIn(pTop, pBottom)) // Map TR to canvas
            cBR = Offset((pLeft + pt2.x * pWidth).coerceIn(pLeft, pRight), (pTop + pt2.y * pHeight).coerceIn(pTop, pBottom)) // Map BR to canvas
            cBL = Offset((pLeft + pt3.x * pWidth).coerceIn(pLeft, pRight), (pTop + pt3.y * pHeight).coerceIn(pTop, pBottom)) // Map BL to canvas
        } else { // Fall back to centered A4 / US Legal framing bounds without allocating a List
            val bounds = calculateDocumentBounds(pRect, size, format) // Compute default paper guide rectangle
            cTL = Offset(bounds.left, bounds.top) // Compute default top-left corner
            cTR = Offset(bounds.left + bounds.width, bounds.top) // Compute default top-right corner
            cBR = Offset(bounds.left + bounds.width, bounds.top + bounds.height) // Compute default bottom-right corner
            cBL = Offset(bounds.left, bounds.top + bounds.height) // Compute default bottom-left corner
        } // End of detected vs fallback corner coordinate computation

        // 1. Reuse pre-allocated perimeterPath for baseline and dashed borders (zero Path allocation per frame)
        perimeterPath.reset() // Clear previous frame's vertices from reusable Path
        perimeterPath.moveTo(cTL.x, cTL.y) // Move to top-left vertex
        perimeterPath.lineTo(cTR.x, cTR.y) // Line to top-right vertex
        perimeterPath.lineTo(cBR.x, cBR.y) // Line to bottom-right vertex
        perimeterPath.lineTo(cBL.x, cBL.y) // Line to bottom-left vertex
        perimeterPath.close() // Close path back to top-left vertex

        drawPath( // Draw subtle continuous baseline border connecting the 4 corners
            path = perimeterPath, // Pass reused perimeterPath
            color = Color.White.copy(alpha = if (hasDetection) 0.35f else 0.18f), // Brighten border when document edges lock on
            style = Stroke(width = 1.0.dp.toPx()) // Render crisp 1dp baseline stroke
        ) // End of baseline drawPath

        // 2. Animated thin dashed white guidelines running along the perimeter
        val dashEffect = PathEffect.dashPathEffect( // Create dashed stroke pattern shifted by animated dashPhase
            floatArrayOf(8.dp.toPx(), 6.dp.toPx()), // Alternate 8dp dash and 6dp gap
            dashPhase // Apply animated phase offset
        ) // End of dashPathEffect
        drawPath( // Draw animated dashed border along reusable perimeterPath
            path = perimeterPath, // Pass reused perimeterPath
            color = Color.White.copy(alpha = if (hasDetection) 0.55f else 0.30f), // Increase contrast on live detection lock
            style = Stroke(width = 1.2.dp.toPx(), pathEffect = dashEffect) // Render 1.2dp dashed stroke
        ) // End of dashed border drawPath

        // 3. Running white light pulses traveling along perimeter edges using stack Float/Offset primitives
        val v0 = cTR - cTL // Compute top edge vector (TL -> TR)
        val v1 = cBR - cTR // Compute right edge vector (TR -> BR)
        val v2 = cBL - cBR // Compute bottom edge vector (BR -> BL)
        val v3 = cTL - cBL // Compute left edge vector (BL -> TL)

        val len0 = hypot(v0.x, v0.y) // Compute pixel length of top edge
        val len1 = hypot(v1.x, v1.y) // Compute pixel length of right edge
        val len2 = hypot(v2.x, v2.y) // Compute pixel length of bottom edge
        val len3 = hypot(v3.x, v3.y) // Compute pixel length of left edge
        val totalPerimeter = (len0 + len1 + len2 + len3).coerceAtLeast(1f) // Sum total quadrilateral perimeter safely

        fun getPerimeterPoint(dist: Float): Offset { // Resolve wrapped perimeter distance to 2D Offset with zero List allocations
            var rem = (dist % totalPerimeter + totalPerimeter) % totalPerimeter // Normalize distance into [0, totalPerimeter)
            if (rem <= len0 && len0 > 0.001f) return cTL + v0 * (rem / len0) // Interpolate point on top edge
            rem -= len0 // Advance past top edge
            if (rem <= len1 && len1 > 0.001f) return cTR + v1 * (rem / len1) // Interpolate point on right edge
            rem -= len1 // Advance past right edge
            if (rem <= len2 && len2 > 0.001f) return cBR + v2 * (rem / len2) // Interpolate point on bottom edge
            rem -= len2 // Advance past bottom edge
            if (len3 > 0.001f) return cBL + v3 * (rem.coerceIn(0f, len3) / len3) // Interpolate point on left edge
            return cTL // Fallback to top-left vertex for zero-size degenerate quad
        } // End of zero-allocation getPerimeterPoint helper

        val beamLength = totalPerimeter * 0.16f // Span each comet tail across 16% of total perimeter
        val beamStrokePx = 2.0.dp.toPx() // Pre-compute 2dp comet tail stroke width
        val headRadiusPx = 2.5.dp.toPx() // Pre-compute 2.5dp glowing comet head radius

        fun drawPulseBeam(headDist: Float) { // Render 10-segment fading comet trail and head dot at headDist
            val steps = 10 // Divide comet tail into 10 smooth alpha-faded segments
            for (i in 0 until steps) { // Draw each trail segment from head backward toward tail
                val frac = i.toFloat() / steps // Compute normalized trail distance fraction
                val ptStart = getPerimeterPoint(headDist - frac * beamLength) // Compute segment start Offset
                val ptEnd = getPerimeterPoint(headDist - (frac + 1f / steps) * beamLength) // Compute segment end Offset
                val trailAlpha = (1f - frac) * 0.85f // Fade alpha smoothly from 0.85 at head to 0 at tail
                drawLine( // Draw individual comet trail segment
                    color = Color.White.copy(alpha = trailAlpha), // Apply faded white alpha
                    start = ptStart, // Pass segment start point
                    end = ptEnd, // Pass segment end point
                    strokeWidth = beamStrokePx // Apply 2dp trail thickness
                ) // End of trail segment drawLine
            } // End of comet segments loop
            drawCircle( // Draw bright white leading dot at comet head
                color = Color.White, // Pure white head color
                radius = headRadiusPx, // 2.5dp head radius
                center = getPerimeterPoint(headDist) // Position at leading edge of pulse
            ) // End of comet head drawCircle
        } // End of drawPulseBeam helper

        drawPulseBeam(runProgress * totalPerimeter) // Render primary traveling light pulse
        drawPulseBeam((runProgress + 0.5f) * totalPerimeter) // Render antipodal secondary light pulse 50% around perimeter

        // 4. Animated thin white corner bracket arms extending along adjacent document edges
        val baseArmPx = 22.dp.toPx() // Base corner bracket arm length (22dp)
        val dynArmPx = baseArmPx + 8.dp.toPx() * cornerArmProgress // Add up to 8dp breathing extension
        val cornerStrokePx = 1.8.dp.toPx() // Crisp thin 1.8dp white line stroke

        fun drawCornerArms(vertex: Offset, vec1: Offset, len1: Float, vec2: Offset, len2: Float) { // Draw two corner arms using pre-computed edge lengths
            if (len1 > 0.001f && len2 > 0.001f) { // Guard against zero-length degenerate edges
                val u1 = vec1 / len1 // Normalize first adjacent edge direction vector
                val u2 = vec2 / len2 // Normalize second adjacent edge direction vector
                val arm1 = dynArmPx.coerceAtMost(len1 * 0.42f) // Clamp arm 1 to at most 42% of edge 1 length
                val arm2 = dynArmPx.coerceAtMost(len2 * 0.42f) // Clamp arm 2 to at most 42% of edge 2 length

                drawLine( // Draw first corner bracket arm
                    color = Color.White, // Crisp white corner line
                    start = vertex, // Start at corner vertex
                    end = vertex + u1 * arm1, // Extend along first edge
                    strokeWidth = cornerStrokePx // 1.8dp stroke width
                ) // End of arm 1 drawLine
                drawLine( // Draw second corner bracket arm
                    color = Color.White, // Crisp white corner line
                    start = vertex, // Start at corner vertex
                    end = vertex + u2 * arm2, // Extend along second edge
                    strokeWidth = cornerStrokePx // 1.8dp stroke width
                ) // End of arm 2 drawLine
            } // End of non-zero edge length check
        } // End of drawCornerArms helper

        drawCornerArms(cTL, v0, len0, Offset(-v3.x, -v3.y), len3) // Draw Top-Left corner arms toward TR and BL
        drawCornerArms(cTR, Offset(-v0.x, -v0.y), len0, v1, len1) // Draw Top-Right corner arms toward TL and BR
        drawCornerArms(cBR, v2, len2, Offset(-v1.x, -v1.y), len1) // Draw Bottom-Right corner arms toward BL and TR
        drawCornerArms(cBL, Offset(-v2.x, -v2.y), len2, v3, len3) // Draw Bottom-Left corner arms toward BR and TL

        // 5. Delicate luminous corner vertex dots drawn directly without List allocation
        val innerDotRadius = 2.5.dp.toPx() // Pre-compute 2.5dp solid inner vertex dot radius
        val outerHaloRadius = 5.0.dp.toPx() // Pre-compute 5dp soft outer halo radius
        val haloColor = Color.White.copy(alpha = 0.35f) // Pre-compute 35%-alpha white halo color

        fun drawCornerVertex(cornerPt: Offset) { // Render crisp white vertex core and soft outer halo
            drawCircle(color = Color.White, radius = innerDotRadius, center = cornerPt) // Draw solid white vertex core
            drawCircle(color = haloColor, radius = outerHaloRadius, center = cornerPt) // Draw soft luminous vertex halo
        } // End of drawCornerVertex helper

        drawCornerVertex(cTL) // Draw Top-Left vertex dot and halo
        drawCornerVertex(cTR) // Draw Top-Right vertex dot and halo
        drawCornerVertex(cBR) // Draw Bottom-Right vertex dot and halo
        drawCornerVertex(cBL) // Draw Bottom-Left vertex dot and halo
    } // End of zero-allocation EdgeDetectionOverlay Canvas
} // End of EdgeDetectionOverlay composable

/**
 * Live CameraX feed preview with pinch-to-zoom support, one-time lifecycle binding (zero rebind stutter),
 * modern 4:3 ResolutionSelector, and zero-Bitmap YUV_420_888 Y-plane OpenCV document corner detection.
 */
@Composable // Mark live CameraX preview host as a Jetpack Compose UI component
fun LiveCameraPreview( // Host CameraX Preview, ImageCapture, and Y-plane ImageAnalysis pipeline
    modifier: Modifier = Modifier, // External layout sizing modifier
    flashMode: FlashMode, // Current FlashMode synced dynamically onto ImageCapture
    onImageCaptured: (Bitmap, List<PointF>?) -> Unit, // Callback receiving upright captured Bitmap and detected corners
    onCaptureStarted: () -> Unit = {}, // Fires immediately on shutter tap before CameraX JPEG arrives
    onCaptureFailed: () -> Unit = {}, // Fires if CameraX capture fails or decodes null
    cameraStateValue: String, // Current camera state ("idle", "capturing", "processing")
    onPreviewRectChanged: ((Rect) -> Unit)? = null, // Callback reporting visible FIT_CENTER stream rectangle
    onCaptureTriggerBound: (() -> Unit) -> Unit = {}, // Callback exposing shutter capture trigger to parent HUD
    onZoomRatioChanged: ((Float) -> Unit)? = null, // Callback reporting live zoom ratio changes
    onZoomControlBound: (((Float) -> Unit) -> Unit)? = null, // Callback exposing programmatic zoom setter to QuickZoomControls
    onCornersDetected: ((List<PointF>?) -> Unit)? = null, // Callback delivering real-time detected document corners
    onLanguageDetected: ((DetectedLanguage) -> Unit)? = null // Callback delivering real-time detected document OCR language
) { // Begin LiveCameraPreview composable body
    val context = LocalContext.current // Obtain current Android Context
    val lifecycleOwner = LocalLifecycleOwner.current // Obtain active LifecycleOwner for CameraX binding

    val currentOnPreviewRectChanged by rememberUpdatedState(onPreviewRectChanged) // Keep latest previewRect callback without rebinding
    val currentOnZoomRatioChanged by rememberUpdatedState(onZoomRatioChanged) // Keep latest zoom callback without rebinding
    val currentOnCornersDetected by rememberUpdatedState(onCornersDetected) // Keep latest corners callback without rebinding
    val currentOnLanguageDetected by rememberUpdatedState(onLanguageDetected) // Keep latest language detection callback without rebinding

    var hasCameraPermission by remember { // Check initial CAMERA permission state synchronously
        mutableStateOf( // Store permission boolean in Compose state
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED // Query OS permission
        ) // End of mutableStateOf
    } // End of hasCameraPermission state

    val permissionLauncher = rememberLauncherForActivityResult( // Register system CAMERA permission dialog launcher
        contract = ActivityResultContracts.RequestPermission() // Request single runtime permission
    ) { isGranted -> // Handle user permission response
        hasCameraPermission = isGranted // Update permission state to mount CameraX preview immediately when granted
    } // End of permissionLauncher registration

    LaunchedEffect(Unit) { // Prompt for CAMERA permission automatically on first launch if not yet granted
        if (!hasCameraPermission) { // Check if permission is currently missing
            permissionLauncher.launch(Manifest.permission.CAMERA) // Launch system permission dialog
        } // End of missing permission check
    } // End of initial permission LaunchedEffect

    if (!hasCameraPermission) { // Render styled permission request fallback screen when CAMERA access is denied
        Box( // Center permission explanation and Grant Permission CTA on DarkBrown900 backdrop
            modifier = modifier.background(DarkBrown900), // Fill container with DarkBrown900
            contentAlignment = Alignment.Center // Center prompt vertically and horizontally
        ) { // Begin permission fallback Box
            Column( // Stack explanation text above caramel Grant Permission button
                modifier = Modifier.padding(24.dp), // Pad prompt by 24dp
                horizontalAlignment = Alignment.CenterHorizontally, // Center elements horizontally
                verticalArrangement = Arrangement.spacedBy(16.dp) // Space text and button 16dp apart
            ) { // Begin permission fallback Column
                Text( // Explain why camera access is needed
                    text = "Camera permission is required to preview and scan documents.", // Display permission rationale
                    color = WarmOffWhite, // Tint text warm off-white
                    textAlign = TextAlign.Center // Center-align multi-line text
                ) // End of permission rationale Text
                Button( // Render primary caramel button re-launching permission request
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }, // Request CAMERA permission on tap
                    colors = ButtonDefaults.buttonColors(containerColor = CaramelAccent, contentColor = DarkBrown900) // Style caramel CTA
                ) { // Begin Grant Permission button content
                    Text("Grant Permission", fontWeight = FontWeight.Bold) // Display bold CTA label
                } // End of Grant Permission Button
            } // End of permission fallback Column
        } // End of permission fallback Box
        return // Exit early until camera permission is granted
    } // End of !hasCameraPermission guard

    val cameraRef = remember { mutableStateOf<Camera?>(null) } // Hold bound CameraX Camera instance for zoom control
    val cameraProviderRef = remember { mutableStateOf<ProcessCameraProvider?>(null) } // Hold ProcessCameraProvider for clean unbind on dispose
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) } // Store created PreviewView reference to trigger one-time binding
    val streamDimensions = remember { IntArray(2) } // Store upright [streamWidth, streamHeight] accessible to View layout listener
    var currentZoomRatio by remember { mutableFloatStateOf(1f) } // Track current zoom ratio for pinch gestures and zoom badge
    var showZoomBadge by remember { mutableStateOf(false) } // Control visibility of floating glass zoom multiplier badge

    val coroutineScope = rememberCoroutineScope() // Create coroutine scope for 2-second zoom badge auto-hide timer
    var badgeHideJob by remember { mutableStateOf<Job?>(null) } // Track active zoom badge auto-hide coroutine Job

    val cameraExecutor = remember { Executors.newSingleThreadExecutor() } // Dedicated background thread for JPEG still capture decoding
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() } // Dedicated background thread for real-time Y-plane edge detection
    val imageProcessor = remember { ImageProcessor() } // Instantiate OpenCV ImageProcessor once per camera session
    val quadSmoother = remember { QuadSmoother() } // Temporal stabiliser that removes outline jitter and flicker (analysis thread only)

    val latestDetectedCorners = remember { AtomicReference<List<PointF>?>(null) } // Thread-safe corner holder shared between analyzer and capture
    val lastAnalysisTimestamp = remember { AtomicLong(0L) } // Thread-safe atomic timestamp avoiding off-thread Compose Snapshot writes
    val lastLanguageCheckTimestamp = remember { AtomicLong(0L) } // Thread-safe atomic timestamp throttling live preview language recognition
    val isAnalyzingFrame = remember { AtomicBoolean(false) } // Thread-safe atomic re-entrancy guard avoiding unnecessary recompositions
    val isCaptureInFlight = remember { AtomicBoolean(false) } // Prevents overlapping double-tap CameraX still captures
    val previewOcrService = remember(context) { OcrService.getInstance(context) } // Shared app-scoped OcrService singleton for live preview script detection

    val resolutionSelector = remember { // Build modern non-deprecated 4:3 ResolutionSelector for high-res Preview & ImageCapture
        ResolutionSelector.Builder() // Initialize ResolutionSelector builder
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY) // Prefer full-sensor 4:3 document aspect ratio
            .build() // Build immutable ResolutionSelector
    } // End of resolutionSelector remember block

    val analysisResolutionSelector = remember { // Dedicated ~640x480 selector for live Y-plane edge tracking (4x-9x less memcpy/resize)
        ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()
    }

    DisposableEffect(Unit) { // Unbind CameraX use cases and shut down executors cleanly when leaving camera screen
        onDispose { // Execute cleanup when LiveCameraPreview leaves composition
            try { // Safely unbind active CameraX use cases before stopping background executors
                cameraProviderRef.value?.unbindAll() // Release camera sensor and stop analyzer callbacks immediately
            } catch (_: Exception) { // Ignore provider unbind errors during teardown
            } // End of defensive unbind try-catch
            previewOcrService.close() // Release ML Kit preview text recognizers cleanly
            cameraExecutor.shutdown() // Shut down still capture background executor
            analysisExecutor.shutdown() // Shut down Y-plane frame analysis background executor
        } // End of onDispose cleanup block
    } // End of DisposableEffect lifecycle hook

    // Programmatic zoom ratio setter exposed to parent QuickZoomControls (1x / 2x pills)
    val applyZoomRatio: (Float) -> Unit = remember(cameraRef) { // Memoize zoom setter closure
        { targetRatio -> // Clamp and apply requested zoom ratio to bound CameraControl
            val cam = cameraRef.value // Read active bound Camera instance
            if (cam != null) { // Proceed only when CameraX has finished binding
                val zState = cam.cameraInfo.zoomState.value // Read hardware min/max zoom bounds
                val minR = zState?.minZoomRatio ?: 1.0f // Default min zoom ratio to 1.0f
                val maxR = zState?.maxZoomRatio ?: 5.0f // Default max zoom ratio to 5.0f
                val clamped = targetRatio.coerceIn(minR, maxR) // Clamp requested zoom within lens limits
                cam.cameraControl.setZoomRatio(clamped) // Command CameraX hardware zoom smoothly
                currentZoomRatio = clamped // Update local zoom ratio state for HUD badge
                currentOnZoomRatioChanged?.invoke(clamped) // Notify parent QuickZoomControls
                showZoomBadge = true // Reveal floating glass zoom badge
                badgeHideJob?.cancel() // Reset any existing auto-hide countdown
                badgeHideJob = coroutineScope.launch { // Start fresh 2-second auto-hide countdown
                    delay(2000) // Keep zoom badge visible for 2 seconds
                    showZoomBadge = false // Fade out zoom badge
                } // End of badge auto-hide coroutine
            } // End of non-null camera check
        } // End of applyZoomRatio lambda
    } // End of applyZoomRatio remember block

    LaunchedEffect(applyZoomRatio) { // Publish zoom controller lambda to CameraScreenContent
        onZoomControlBound?.invoke(applyZoomRatio) // Bind programmatic zoom setter
    } // End of applyZoomRatio binding LaunchedEffect

    val imageCapture = remember(resolutionSelector) { // Build persistent ImageCapture use case once with 4:3 ResolutionSelector
        ImageCapture.Builder() // Initialize ImageCapture builder
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY) // Optimize shutter responsiveness for document scanning
            .setResolutionSelector(resolutionSelector) // Use modern 4:3 ResolutionSelector without deprecated AspectRatio warnings
            .setFlashMode( // Set initial flash mode
                when (flashMode) { // Map UI FlashMode enum to CameraX ImageCapture constant
                    FlashMode.ON -> ImageCapture.FLASH_MODE_ON // Enable flash
                    FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO // Auto low-light flash
                    FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF // Disable flash
                } // End of initial flash mapping
            ) // End of setFlashMode
            .build() // Build ImageCapture use case instance
    } // End of imageCapture remember block

    LaunchedEffect(flashMode, imageCapture) { // Dynamically update flashMode property without rebinding CameraX pipeline
        imageCapture.flashMode = when (flashMode) { // Map updated FlashMode enum to CameraX flash constant
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON // Force flash ON
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO // Automatic flash
            FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF // Turn flash OFF
        } // End of dynamic flash update
    } // End of flashMode sync LaunchedEffect

    val currentOnCaptureStarted by rememberUpdatedState(onCaptureStarted)
    val currentOnCaptureFailed by rememberUpdatedState(onCaptureFailed)
    val currentOnImageCaptured by rememberUpdatedState(onImageCaptured)

    // Still image capture trigger bound to center shutter button
    val takePictureAction: () -> Unit = remember(imageCapture, cameraExecutor, context, cameraStateValue) { // Memoize shutter lambda
        { // Execute high-resolution still capture when camera state is idle
            if (cameraStateValue == "idle" && isCaptureInFlight.compareAndSet(false, true)) { // Atomically block rapid double-taps
                currentOnCaptureStarted() // Immediately show "Capturing & Cropping..." HUD before hardware JPEG completes
                try { // Guard CameraX takePicture invocation
                    imageCapture.takePicture( // Capture full-resolution JPEG frame asynchronously
                        cameraExecutor, // Decode JPEG on background cameraExecutor thread
                        object : ImageCapture.OnImageCapturedCallback() { // Handle capture result or error
                            override fun onCaptureSuccess(image: ImageProxy) { // Decode and orient captured ImageProxy
                                val bitmap = imageProxyToBitmap(image) // Decode upright Bitmap and recycle unrotated intermediate
                                image.close() // Immediately close ImageProxy to release camera buffer
                                isCaptureInFlight.set(false) // Release hardware capture gate
                                if (bitmap != null) { // Deliver upright Bitmap and latest corners on main thread
                                    val capturedCorners = latestDetectedCorners.get() // Read latest atomic Y-plane corners
                                    ContextCompat.getMainExecutor(context).execute { // Switch to main thread for UI state callbacks
                                        currentOnImageCaptured(bitmap, capturedCorners) // Pass Bitmap and corners to capture pipeline
                                    } // End of main-thread capture delivery
                                } else {
                                    ContextCompat.getMainExecutor(context).execute {
                                        currentOnCaptureFailed()
                                        Toast.makeText(context, "Could not decode captured photo. Please try again.", Toast.LENGTH_SHORT).show()
                                    }
                                } // End of non-null decoded bitmap check
                            } // End of onCaptureSuccess callback

                            override fun onError(exception: ImageCaptureException) { // Handle rare hardware capture failures gracefully
                                isCaptureInFlight.set(false) // Release hardware capture gate
                                exception.printStackTrace() // Log capture exception details
                                ContextCompat.getMainExecutor(context).execute { // Notify on main executor — never inject a blank 1280x720 page into the user's document
                                    currentOnCaptureFailed()
                                    Toast.makeText(context, "Capture failed. Please try again.", Toast.LENGTH_SHORT).show() // Tell the user so they can retake the shot
                                } // End of main-thread error notification
                            } // End of onError callback
                        } // End of OnImageCapturedCallback anonymous object
                    ) // End of imageCapture.takePicture call
                } catch (e: Exception) { // Catch unexpected runtime exceptions when triggering shutter
                    isCaptureInFlight.set(false)
                    currentOnCaptureFailed()
                    e.printStackTrace() // Log exception stack trace
                } // End of takePicture try-catch
            } // End of idle state check
        } // End of takePictureAction lambda
    } // End of takePictureAction remember block

    LaunchedEffect(takePictureAction) { // Bind updated shutter trigger lambda to parent CameraScreenContent
        onCaptureTriggerBound(takePictureAction) // Publish shutter action
    } // End of takePictureAction binding LaunchedEffect

    // Bind CameraX ONCE per (lifecycleOwner, previewViewRef) — eliminates camera stutter/blackout on zoom or shutter state changes
    LaunchedEffect(lifecycleOwner, previewViewRef) { // Execute CameraX lifecycle binding only once when PreviewView is ready
        val previewView = previewViewRef ?: return@LaunchedEffect // Wait until AndroidView factory creates PreviewView
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context) // Request singleton ProcessCameraProvider asynchronously
        cameraProviderFuture.addListener({ // Run binding callback on main executor when provider resolves
            try { // Guard CameraX use-case configuration and lifecycle binding
                val cameraProvider = cameraProviderFuture.get() // Retrieve resolved ProcessCameraProvider
                cameraProviderRef.value = cameraProvider // Save reference for clean unbindAll() in DisposableEffect

                val preview = Preview.Builder() // Build live viewfinder Preview use case
                    .setResolutionSelector(resolutionSelector) // Apply 4:3 ResolutionSelector
                    .build() // Build Preview instance
                    .also { previewUseCase -> // Connect Preview surface output to PreviewView
                        previewUseCase.setSurfaceProvider(previewView.surfaceProvider) // Attach PreviewView surfaceProvider
                    } // End of Preview surface attachment

                val imageAnalysis = ImageAnalysis.Builder() // Build real-time document edge detection analyzer
                    .setResolutionSelector(analysisResolutionSelector) // Cap YUV analysis stream near 640x480 (keeps ImageCapture full-res!)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST) // Drop stale frames automatically if busy
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888) // Request native zero-copy YUV_420_888 planes
                    .build() // Build ImageAnalysis use case

                var yPlaneBuffer = ByteArray(0) // Reusable byte buffer across frames for zero-Bitmap Y-plane corner detection

                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy -> // Process live camera frames on background analysisExecutor
                    val now = System.currentTimeMillis() // Read current epoch time in milliseconds
                    if (now - lastAnalysisTimestamp.get() < 120L || !isAnalyzingFrame.compareAndSet(false, true)) { // Throttle to ~8 FPS atomically
                        imageProxy.close() // Release skipped frame immediately
                        return@setAnalyzer // Exit analyzer callback without blocking pipeline
                    } // End of atomic throttle and concurrency guard
                    lastAnalysisTimestamp.set(now) // Record timestamp of accepted frame atomically

                    var shouldCloseFrameInFinally = true // Track whether frame closure is deferred to async ML Kit callback
                    try { // Guard direct Y-plane buffer read and OpenCV contour detection
                        val plane = imageProxy.planes[0] // Access plane 0 (8-bit grayscale Y luminance channel of YUV_420_888)
                        val buffer = plane.buffer // Obtain direct ByteBuffer for Y plane
                        buffer.rewind() // Rewind buffer cursor to byte offset 0
                        val rem = buffer.remaining() // Read exact remaining byte count in Y plane buffer
                        if (yPlaneBuffer.size < rem) { // Allocate or grow yPlaneBuffer only when stream resolution increases
                            yPlaneBuffer = ByteArray(rem) // Resize reusable luminance array
                        } // End of reusable buffer capacity check
                        buffer.get(yPlaneBuffer, 0, rem) // Bulk-copy Y luminance bytes into reusable array (zero Bitmap allocation)

                        val rawCorners = imageProcessor.detectDocumentCornersFromYPlane( // Detect 4 normalized document corners directly from Y-plane
                            yPlaneBuffer, // Pass reusable Y luminance byte buffer
                            imageProxy.width, // Pass unrotated sensor frame width
                            imageProxy.height, // Pass unrotated sensor frame height
                            plane.rowStride, // Pass Y-plane row stride in bytes
                            plane.pixelStride, // Pass Y-plane pixel stride in bytes
                            imageProxy.imageInfo.rotationDegrees // Pass camera sensor rotation angle for upright coordinates
                        ) // End of zero-Bitmap Y-plane corner detection
                        val corners = quadSmoother.update(rawCorners?.map { QuadPoint(it.x, it.y) })?.map { PointF(it.x, it.y) } // Stabilise detections: ignore jitter, low-pass motion, hold through brief dropouts
                        latestDetectedCorners.set(corners) // Store latest corners atomically for instant shutter access
                        ContextCompat.getMainExecutor(context).execute { // Dispatch overlay update onto main UI thread
                            currentOnCornersDetected?.invoke(corners) // Push detected corners to 60fps EdgeDetectionOverlay
                        } // End of main-thread corners callback

                        val lastLangCheck = lastLanguageCheckTimestamp.get() // Read timestamp of last preview OCR language probe
                        val mediaImage = imageProxy.image // Extract raw hardware camera Image from ImageProxy
                        if (now - lastLangCheck > 1400L && currentOnLanguageDetected != null && mediaImage != null) { // Throttle live preview OCR to ~1.4s
                            lastLanguageCheckTimestamp.set(now) // Record latest preview OCR timestamp
                            shouldCloseFrameInFinally = false // Defer frame closure to onComplete callback so ML Kit can read image planes safely
                            previewOcrService.quickDetectLanguageFromPreview( // Run zero-Bitmap ML Kit OCR language recognition on preview frame
                                mediaImage = mediaImage, // Supply active hardware camera frame
                                rotationDegrees = imageProxy.imageInfo.rotationDegrees, // Supply camera sensor rotation degrees
                                onComplete = { // Completion callback releasing frame buffer safely after ML Kit finishes
                                    isAnalyzingFrame.set(false) // Release atomic frame analysis lock
                                    imageProxy.close() // Return ImageProxy buffer to CameraX hardware queue
                                } // End onComplete callback
                            ) { detectedLang -> // Receive identified language from preview OCR
                                ContextCompat.getMainExecutor(context).execute { // Dispatch result onto main UI thread
                                    currentOnLanguageDetected?.invoke(detectedLang) // Notify UI of real-time detected language
                                } // End main executor dispatch
                            } // End quickDetectLanguageFromPreview call
                        } // End language check throttle
                    } catch (_: Exception) { // Ignore transient frame errors safely
                    } finally { // Clean up frame if not handled by async ML Kit callback
                        if (shouldCloseFrameInFinally) { // Check whether frame closure is immediate
                            isAnalyzingFrame.set(false) // Release atomic frame analysis lock
                            imageProxy.close() // Return ImageProxy buffer to CameraX hardware queue
                        } // End shouldCloseFrameInFinally check
                    } // End of analyzer try-catch-finally
                } // End of imageAnalysis.setAnalyzer

                val cameraSelector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) { // Prefer rear document camera
                    CameraSelector.DEFAULT_BACK_CAMERA // Use primary back camera
                } else { // Fall back to front camera on devices without a rear sensor
                    CameraSelector.DEFAULT_FRONT_CAMERA // Use front camera fallback
                } // End of cameraSelector resolution

                cameraProvider.unbindAll() // Clear any prior bindings before attaching fresh use cases once
                val boundCamera = try { // Attempt binding Preview + ImageCapture + Y-plane ImageAnalysis simultaneously
                    cameraProvider.bindToLifecycle( // Bind all three use cases to lifecycleOwner
                        lifecycleOwner, // Host lifecycle owner
                        cameraSelector, // Selected camera lens
                        preview, // Live viewfinder stream
                        imageCapture, // High-resolution still capture
                        imageAnalysis // Real-time Y-plane document corner analyzer
                    ) // End of 3-use-case bindToLifecycle
                } catch (_: Exception) { // Gracefully fall back to Preview + ImageCapture on limited hardware levels
                    cameraProvider.bindToLifecycle( // Bind core Preview and ImageCapture use cases
                        lifecycleOwner, // Host lifecycle owner
                        cameraSelector, // Selected camera lens
                        preview, // Live viewfinder stream
                        imageCapture // High-resolution still capture
                    ) // End of fallback 2-use-case bindToLifecycle
                } // End of bindToLifecycle hardware fallback
                cameraRef.value = boundCamera // Publish bound Camera instance for pinch and pill zoom controls

                val resInfo = preview.resolutionInfo // Query actual negotiated preview stream dimensions and rotation
                if (resInfo != null) { // Compute visible FIT_CENTER stream rectangle when resolution info is available
                    val rot = resInfo.rotationDegrees // Read sensor-to-display rotation angle
                    val isRotated = rot == 90 || rot == 270 // Check if width and height swap in portrait orientation
                    val sw = if (isRotated) resInfo.resolution.height else resInfo.resolution.width // Upright stream width
                    val sh = if (isRotated) resInfo.resolution.width else resInfo.resolution.height // Upright stream height
                    streamDimensions[0] = sw // Save upright stream width for future PreviewView layout changes
                    streamDimensions[1] = sh // Save upright stream height for future PreviewView layout changes
                    if (previewView.width > 0 && previewView.height > 0) { // Report initial previewRect immediately if view is measured
                        val rect = calculatePreviewRect( // Calculate fitted stream rectangle inside PreviewView
                            previewView.width.toFloat(), // Measured PreviewView width
                            previewView.height.toFloat(), // Measured PreviewView height
                            sw, // Upright stream width
                            sh // Upright stream height
                        ) // End of calculatePreviewRect call
                        currentOnPreviewRectChanged?.invoke(rect) // Notify overlays of exact preview stream bounds
                    } // End of measured PreviewView check
                } // End of non-null resolutionInfo check
            } catch (e: Exception) { // Catch and log unexpected CameraProvider initialization failures
                e.printStackTrace() // Log stack trace
            } // End of camera setup try-catch
        }, ContextCompat.getMainExecutor(context)) // Execute listener on main thread executor
    } // End of one-time CameraX binding LaunchedEffect

    // Pinch-to-zoom container detecting 2-finger pinch gestures anywhere over the viewfinder
    Box( // Wrap AndroidView and floating glass zoom badge inside gesture-enabled container
        modifier = modifier // Start from caller sizing modifier
            .pointerInput(Unit) { // Attach Compose multi-touch transform gesture detector
                detectTransformGestures { _, _, zoom, _ -> // Respond to 2-finger pinch scale factor
                    val cam = cameraRef.value ?: return@detectTransformGestures // Require bound Camera instance
                    val zoomState = cam.cameraInfo.zoomState.value ?: return@detectTransformGestures // Read hardware zoom limits
                    val minRatio = zoomState.minZoomRatio // Minimum supported zoom ratio
                    val maxRatio = zoomState.maxZoomRatio // Maximum supported zoom ratio
                    val newRatio = (currentZoomRatio * zoom).coerceIn(minRatio, maxRatio) // Multiply and clamp zoom ratio
                    cam.cameraControl.setZoomRatio(newRatio) // Apply smooth hardware zoom
                    currentZoomRatio = newRatio // Update local zoom ratio state
                    currentOnZoomRatioChanged?.invoke(newRatio) // Notify QuickZoomControls pills
                    showZoomBadge = true // Display floating zoom multiplier badge
                    badgeHideJob?.cancel() // Cancel previous auto-hide timer
                    badgeHideJob = coroutineScope.launch { // Schedule zoom badge auto-hide after 2 seconds
                        delay(2000) // Wait 2 seconds after gesture update
                        showZoomBadge = false // Hide zoom badge
                    } // End of auto-hide timer coroutine
                } // End of detectTransformGestures callback
            } // End of pointerInput modifier
    ) { // Begin viewfinder Box content
        AndroidView( // Mount native CameraX PreviewView WITHOUT an update block so recompositions never rebind the camera
            factory = { ctx -> // Construct and configure PreviewView once
                PreviewView(ctx).apply { // Initialize CameraX PreviewView widget
                    id = View.generateViewId() // Assign dynamically generated Android View ID (zero XML layout bloat)
                    scaleType = PreviewView.ScaleType.FIT_CENTER // Display uncropped 4:3 sensor frame centered in viewfinder
                    layoutParams = ViewGroup.LayoutParams( // Expand PreviewView to fill parent container
                        ViewGroup.LayoutParams.MATCH_PARENT, // Match parent width
                        ViewGroup.LayoutParams.MATCH_PARENT // Match parent height
                    ) // End of ViewGroup.LayoutParams

                    val scaleListener = object : ScaleGestureDetector.SimpleOnScaleGestureListener() { // Native pinch listener on View
                        override fun onScale(detector: ScaleGestureDetector): Boolean { // Scale camera zoom from native View touch events
                            val cam = cameraRef.value ?: return true // Ignore gesture if camera is not yet bound
                            val zoomState = cam.cameraInfo.zoomState.value ?: return true // Read current hardware zoom state
                            val currentRatio = zoomState.zoomRatio // Read live hardware zoom ratio
                            val minRatio = zoomState.minZoomRatio // Read minimum hardware zoom ratio
                            val maxRatio = zoomState.maxZoomRatio // Read maximum hardware zoom ratio
                            val newRatio = (currentRatio * detector.scaleFactor).coerceIn(minRatio, maxRatio) // Compute clamped zoom
                            cam.cameraControl.setZoomRatio(newRatio) // Update CameraX zoom smoothly
                            currentZoomRatio = newRatio // Sync Compose HUD zoom readout
                            currentOnZoomRatioChanged?.invoke(newRatio) // Sync 1x/2x QuickZoomControls highlight
                            showZoomBadge = true // Show floating zoom multiplier badge
                            badgeHideJob?.cancel() // Reset 2-second auto-hide timer
                            badgeHideJob = coroutineScope.launch { // Start 2-second auto-hide timer
                                delay(2000) // Wait 2000ms
                                showZoomBadge = false // Fade out zoom badge
                            } // End of auto-hide coroutine
                            return true // Indicate scale event was handled
                        } // End of onScale callback
                    } // End of SimpleOnScaleGestureListener
                    val scaleGestureDetector = ScaleGestureDetector(ctx, scaleListener) // Instantiate native ScaleGestureDetector
                    setOnTouchListener { v, event -> // Forward View touch events to ScaleGestureDetector
                        scaleGestureDetector.onTouchEvent(event) // Process pinch-to-zoom touch stream
                        v.performClick() // Satisfy Android accessibility performClick contract
                        true // Consume touch event on PreviewView
                    } // End of setOnTouchListener

                    addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ -> // Recalculate visible stream Rect whenever View bounds change
                        val vw = (r - l).toFloat() // Compute measured PreviewView width
                        val vh = (b - t).toFloat() // Compute measured PreviewView height
                        if (vw > 0f && vh > 0f) { // Guard against zero-sized layout passes
                            val rect = calculatePreviewRect(vw, vh, streamDimensions[0], streamDimensions[1]) // Compute fitted stream Rect
                            currentOnPreviewRectChanged?.invoke(rect) // Deliver updated Rect to grid and edge overlays
                        } // End of positive View dimensions check
                    } // End of addOnLayoutChangeListener

                    previewViewRef = this // Publish initialized PreviewView to trigger one-time LaunchedEffect CameraX binding
                } // End of PreviewView apply block
            }, // End of AndroidView factory lambda
            modifier = Modifier.fillMaxSize() // Fill parent viewfinder container
        ) // End of AndroidView (omitting update block prevents camera rebind blackout on recomposition)

        // Floating Frosted-Glass Zoom Multiplier Badge — fades in on pinch/tap, auto-hides after 2 seconds
        AnimatedVisibility( // Animate zoom badge appearance and disappearance
            visible = showZoomBadge, // Show while actively zooming or within 2s cooldown
            enter = fadeIn(), // Fade in smoothly
            exit = fadeOut(), // Fade out smoothly
            modifier = Modifier // Position badge above lower controls near center of screen
                .align(Alignment.Center) // Center horizontally and vertically
                .padding(bottom = 140.dp) // Offset upward clear of quick zoom pills
        ) { // Begin zoom badge AnimatedVisibility
            Surface( // Render frosted dark-brown glass zoom pill
                shape = RoundedCornerShape(22.dp), // Round pill corners to 22dp
                color = DarkGlassBarBg, // Fill with translucent dark glass background
                border = BorderStroke(1.dp, GlassBorderSpecular), // Outline with specular glass border
                tonalElevation = 8.dp // Apply 8dp tonal elevation
            ) { // Begin zoom badge Surface
                Row( // Align magnifier glyph beside formatted zoom multiplier (e.g., "1.5x")
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), // Pad zoom pill contents
                    verticalAlignment = Alignment.CenterVertically, // Center vertically
                    horizontalArrangement = Arrangement.spacedBy(4.dp) // Space icon and multiplier 4dp apart
                ) { // Begin zoom badge Row
                    Text( // Render magnifying glass icon glyph
                        text = "\uD83D\uDD0D", // Magnifying glass emoji
                        fontSize = 12.sp // Set 12sp icon size
                    ) // End of magnifier Text
                    Text( // Render 1-decimal formatted zoom multiplier
                        text = "${"%.1f".format(currentZoomRatio)}x", // Format live zoom ratio (e.g., 1.0x, 2.0x)
                        color = CaramelAccent, // Highlight zoom readout in caramel accent
                        fontWeight = FontWeight.Bold, // Bolden zoom multiplier
                        fontSize = 15.sp // Set crisp 15sp font size
                    ) // End of zoom multiplier Text
                } // End of zoom badge Row
            } // End of zoom badge Surface
        } // End of zoom badge AnimatedVisibility
    } // End of viewfinder Box
} // End of LiveCameraPreview composable

private fun imageProxyToBitmap(image: ImageProxy): Bitmap? { // Decode captured JPEG ImageProxy into upright Bitmap without leaking 48MB
    return try { // Guard JPEG decoding and rotation against corrupt buffers or memory pressure
        val buffer = image.planes[0].buffer // Access encoded JPEG ByteBuffer from plane 0
        buffer.rewind() // Rewind buffer cursor to start before reading bytes
        val bytes = ByteArray(buffer.remaining()) // Allocate byte array sized to encoded JPEG payload
        buffer.get(bytes) // Copy JPEG payload from direct buffer into byte array
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null // Decode JPEG or return null if invalid
        val rotationDegrees = image.imageInfo.rotationDegrees // Read camera sensor rotation angle in degrees

        if (rotationDegrees != 0) { // Rotate bitmap upright when sensor orientation is non-zero
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) } // Configure clockwise rotation Matrix
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true) // Allocate upright rotated Bitmap
            if (rotated !== bitmap) { // Confirm createBitmap allocated a distinct Bitmap instance
                bitmap.recycle() // Immediately recycle unrotated 12MP source Bitmap to prevent 48MB native memory leak
            } // End of distinct bitmap recycle guard
            rotated // Return upright rotated Bitmap
        } else { // Return decoded Bitmap directly when sensor rotation is already 0 degrees
            bitmap // Return upright unrotated Bitmap
        } // End of rotationDegrees check
    } catch (e: Exception) { // Catch decoding or OutOfMemory exceptions safely
        e.printStackTrace() // Log stack trace
        null // Return null so caller handles capture failure cleanly
    } // End of imageProxyToBitmap try-catch
} // End of imageProxyToBitmap helper
