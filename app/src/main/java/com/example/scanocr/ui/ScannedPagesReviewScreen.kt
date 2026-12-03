package com.example.scanocr.ui // Declare UI package for ScanOCR scanned page review, filtering, and perspective crop

import android.graphics.Bitmap // Represent full-resolution, cropped, and filter-enhanced page images
import android.graphics.Matrix // Construct 90-degree clockwise rotation matrices for bitmap transforms
import android.graphics.PointF // Represent normalized (0..1) 2D corner coordinates for perspective cropping
import android.widget.Toast // Display brief engine switch feedback messages
import androidx.compose.foundation.BorderStroke // Draw glass and caramel borders around cards, chips, and buttons
import androidx.compose.foundation.Canvas // Render 120Hz interactive quadrilateral crop overlay and handles
import androidx.compose.foundation.Image // Display memoized page preview and raw crop ImageBitmaps
import androidx.compose.foundation.background // Fill dark brown screen backgrounds
import androidx.compose.foundation.border // Outline page strip chips with glass borders
import androidx.compose.foundation.lazy.LazyRow // Horizontally virtualized quick-jump page strip
import androidx.compose.foundation.lazy.itemsIndexed // Bind page chips by index
import androidx.compose.foundation.lazy.rememberLazyListState // Persist page strip scroll offset
import androidx.compose.ui.semantics.Role // Mark page chips as buttons for accessibility
import androidx.compose.ui.semantics.contentDescription // Provide TalkBack labels for glyph-only controls
import androidx.compose.ui.semantics.role // Expose semantic role
import androidx.compose.ui.semantics.semantics // Attach semantics to custom clickable boxes
import androidx.compose.foundation.clickable // Enable tap interactions on format selector cards
import androidx.compose.foundation.horizontalScroll // Allow horizontal scrolling across Adobe Scan style filter chips
import androidx.compose.foundation.layout.* // Provide Column, Row, Box, Spacer, weight, padding, and size modifiers
import androidx.compose.foundation.rememberScrollState // Persist horizontal scroll offset of filter preset chips
import androidx.compose.foundation.shape.RoundedCornerShape // Shape glass cards, buttons, and badges with rounded corners
import androidx.compose.material3.* // Provide Material 3 Scaffold, TopAppBar, Card, FilterChip, Slider, and Dialogs
import androidx.compose.runtime.* // Provide Composable state, remember memoization, Job tracking, and coroutines
import androidx.compose.ui.Alignment // Align toolbar badges, preview cards, and bottom control rows
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip format selector cards to rounded corners
import androidx.compose.ui.geometry.Offset // Represent 2D canvas pixel coordinates for crop lines and handles
import androidx.compose.ui.geometry.Rect // Represent fitted image display bounds inside crop editor canvas
import androidx.compose.ui.geometry.Size // Specify mask rectangle dimensions inside crop Canvas
import androidx.compose.ui.graphics.Color // Specify mask, grid, error red, and translucent highlight colors
import androidx.compose.ui.graphics.Path // Construct reusable 4-corner quadrilateral path without per-frame allocation
import androidx.compose.ui.graphics.asImageBitmap // Convert Android Bitmap into memoized Compose ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke // Draw stroked rings around draggable crop handles
import androidx.compose.ui.input.pointer.PointerEventType // Distinguish Press, Move, and Release touch events in crop editor
import androidx.compose.ui.input.pointer.pointerInput // Capture low-latency multi-handle drag gestures on crop canvas
import androidx.compose.ui.layout.ContentScale // Fit page and raw bitmaps proportionally inside preview containers
import androidx.compose.ui.layout.onSizeChanged // Measure exact pixel dimensions of perspective crop editor container
import androidx.compose.ui.platform.LocalContext // Retrieve Android Context for AI manager and Toasts
import androidx.compose.ui.res.painterResource // Load vector drawable icons for back, rotate, and delete actions
import androidx.compose.ui.text.font.FontWeight // Configure Bold, SemiBold, Medium, and Normal typography weights
import androidx.compose.ui.unit.IntSize // Store measured integer pixel width and height of crop canvas
import androidx.compose.ui.unit.dp // Define density-independent pixel dimensions
import androidx.compose.ui.unit.sp // Define scale-independent pixel font sizes
import androidx.compose.ui.window.Dialog // Host full-screen modal perspective crop editor window
import androidx.compose.ui.window.DialogProperties // Disable platform default dialog width for edge-to-edge crop UI
import com.example.scanocr.ImageProcessor // OpenCV-powered document filter, corner detection, and perspective warp engine
import com.example.scanocr.PdfGenerationService // Service defining DocumentFormat and OutputType save configurations
import com.example.scanocr.R // Reference app vector drawable resource IDs
import com.example.scanocr.ai.AiModelManager // Manager coordinating AI vs ML Kit processing mode
import com.example.scanocr.ai.ProcessingEngine // Enum distinguishing on-device AI vs Google ML Kit engine modes
import com.example.scanocr.data.ScannedPageData // Per-page scan state holding bitmaps, corners, filter, and OCR fields
import com.example.scanocr.ui.theme.* // Import dark brown, caramel accent, and frosted glass theme palette
import kotlinx.coroutines.Dispatchers // Offload heavy 12MP bitmap filters, warps, and rotations to CPU thread pool
import kotlinx.coroutines.Job // Track and cancel debounced filter intensity slider jobs
import kotlinx.coroutines.delay // Debounce rapid slider drags by 40ms for smooth UI responsiveness
import kotlinx.coroutines.launch // Launch asynchronous coroutines for non-blocking image processing
import kotlinx.coroutines.withContext // Switch execution onto Dispatchers.Default for CPU-bound bitmap work

private data class RotatedPageAssets( // Bundle off-thread 90-degree rotated bitmaps and transformed crop corners
    val bitmap: Bitmap, // Rotated display bitmap with active filter applied
    val originalBitmap: Bitmap, // Rotated unenhanced cropped base bitmap
    val rawBitmap: Bitmap?, // Rotated full uncropped camera frame (if available)
    val corners: List<PointF>? // Normalized crop corners rotated 90 degrees clockwise and re-ordered [TL, TR, BR, BL]
) // End of RotatedPageAssets data class

/**
 * Resolves the best unenhanced base bitmap of a page for non-destructive editing.
 * Disk-streamed pages (PDF imports with more than 12 pages) carry `bitmap == null` and only an
 * `imagePath`, so this decodes the cached JPEG on `Dispatchers.IO` instead of silently disabling edits.
 */
private suspend fun resolvePageBaseBitmap(page: ScannedPageData): Bitmap? {
    page.originalBitmap?.let { return it } // Prefer clean unenhanced cropped base
    page.bitmap?.let { return it } // Otherwise use the in-memory display bitmap
    val path = page.imagePath?.takeIf { it.isNotBlank() } ?: return null // Disk-streamed page: decode cached JPEG
    return withContext(Dispatchers.IO) {
        try { android.graphics.BitmapFactory.decodeFile(path) } catch (_: Throwable) { null }
    }
}

/**
 * ScannedPagesReviewScreen provides an Adobe Scan style review interface
 * with rich Dark Brown and Glass Accent finish.
 *
 * Features:
 * - Adobe Scan style filters: Original, Auto Color (Magic Color), Enhanced, Grayscale, B&W, Full Color.
 * - Dynamic Filter Intensity Slider: Smoothly blend filter enhancement strength from 0% to 100%.
 * - 4-Corner OpenCV Perspective Crop adjustment: freely drag any corner handle on the full raw camera image.
 * - Non-destructive filter processing on the uncropped/cropped originals with automatic stale OCR invalidation.
 * - Dark theme with dark brown surfaces and warm caramel glass accents.
 */
@OptIn(ExperimentalMaterial3Api::class) // Opt into ExperimentalMaterial3Api for TopAppBar and FilterChip
@Composable // Mark function as a Jetpack Compose UI screen component
fun ScannedPagesReviewScreen( // Define multi-page scan review, enhancement, rotation, crop, and save screen
    pages: MutableState<List<ScannedPageData>>, // Mutable list state holding all scanned pages in current session
    currentFormat: PdfGenerationService.DocumentFormat, // Selected A4 or US Legal target page format
    pdfService: PdfGenerationService, // PDF/DOCX generation service reference
    onBackToCamera: () -> Unit, // Callback returning to live camera viewfinder to add or rescan pages
    onSaveDocument: (PdfGenerationService.OutputType, PdfGenerationService.DocumentFormat, String?, Boolean) -> Unit, // Callback saving final output (+ optional searchable OCR layer)
    isSavingDocument: Boolean = false, // True while async PDF/DOCX save is running
    saveProgressText: String = "", // Live page/stage progress caption during export
    onCancelSaveDocument: () -> Unit = {} // Cancels active PDF/DOCX export cleanly
) { // Begin ScannedPagesReviewScreen composable body
    val coroutineScope = rememberCoroutineScope() // Create coroutine scope for background filter, crop, and rotation jobs
    val context = LocalContext.current // Obtain current Android Context
    val imageProcessor = remember { ImageProcessor() } // Instantiate OpenCV ImageProcessor once per review session
    val aiModelManager = remember { AiModelManager.getInstance(context) } // Obtain singleton AiModelManager
    val engineMode by aiModelManager.engineMode.collectAsState() // Observe active AI vs ML Kit processing engine
    var showAiSetupDialog by remember { mutableStateOf(false) } // Track visibility of AI Model Hub setup dialog

    var currentPageIndex by remember { mutableIntStateOf(0) } // Track 0-based index of currently previewed page
    var showSaveDialog by remember { mutableStateOf(false) } // Track visibility of document filename Save dialog
    var showCropDialog by remember { mutableStateOf(false) } // Track visibility of 4-corner PerspectiveCropDialog
    var isApplyingFilter by remember { mutableStateOf(false) } // Track whether a background image transform is running

    val validIndex = if (pages.value.isEmpty()) 0 else currentPageIndex.coerceIn(0, pages.value.size - 1) // Clamp page index within valid range
    val currentPage = pages.value.getOrNull(validIndex) // Retrieve active ScannedPageData or null when empty
    val lazyDiskBitmap by produceState<Bitmap?>(initialValue = null, key1 = currentPage?.bitmap, key2 = currentPage?.imagePath) {
        val path = currentPage?.imagePath
        value = if (currentPage?.bitmap == null && !path.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                try { android.graphics.BitmapFactory.decodeFile(path) } catch (_: Throwable) { null }
            }
        } else {
            null
        }
    }
    val cropSourceBitmap by produceState<Bitmap?>(initialValue = null, showCropDialog, currentPage?.bitmap, currentPage?.imagePath) { // Resolve crop source (decodes disk-streamed pages on IO)
        val page = currentPage
        value = if (showCropDialog && page != null) {
            val resolved = page.rawOriginalBitmap ?: resolvePageBaseBitmap(page)
            if (resolved == null) showCropDialog = false // Could not load source image: close instead of leaving the Crop button dead
            resolved
        } else {
            null
        }
    }
    val activePageBitmap = currentPage?.bitmap ?: lazyDiskBitmap
    val canEditCurrentPage = currentPage != null && (currentPage.bitmap != null || !currentPage.imagePath.isNullOrBlank()) // Disk-streamed pages are editable too
    val isPageImageLoading = currentPage != null && activePageBitmap == null && !currentPage.imagePath.isNullOrBlank() // Show a spinner while the disk page decodes
    val displayBitmap = remember(activePageBitmap) { // Memoize Compose ImageBitmap wrapper (supports disk-streamed >12 page PDFs!)
        activePageBitmap?.asImageBitmap() // Convert active Android Bitmap to Compose ImageBitmap
    } // End of displayBitmap remember block

    var currentFilterIntensity by remember(validIndex, currentPage?.filterIntensity) { // Sync slider state with active page intensity
        mutableFloatStateOf(currentPage?.filterIntensity ?: 1.0f) // Default filter intensity to 100% (1.0f)
    } // End of currentFilterIntensity state

    var intensityDebounceJob by remember { mutableStateOf<Job?>(null) } // Hold active slider debounce coroutine Job
    // Cache the 100%-strength filtered bitmap per (baseBitmap identity, filter) so dragging the intensity slider
    // runs ONLY a ~4ms OpenCV addWeighted blend instead of re-running full Lab CLAHE + 3x3 sharpening every tick!
    var cachedFullStrengthKey by remember { mutableStateOf<Pair<Int, ImageProcessor.EnhancementFilter>?>(null) }
    var cachedFullStrengthBitmap by remember { mutableStateOf<Bitmap?>(null) }

    fun changeFilterForCurrentPage(newFilter: ImageProcessor.EnhancementFilter) { // Apply selected filter preset asynchronously and invalidate stale OCR
        val page = currentPage ?: return // Abort if no active page exists
        val targetIndex = validIndex // Capture page index before suspending
        coroutineScope.launch { // Launch filter processing off the main UI thread
            isApplyingFilter = true // Display "Applying..." spinner in filter card header
            try { // Guard background OpenCV/ColorMatrix processing
                val baseBitmap = resolvePageBaseBitmap(page) // Always filter from unenhanced cropped base bitmap (decodes imagePath for disk-streamed > 12-page PDFs)
                if (baseBitmap != null) { // Proceed only when source bitmap is available
                    val (fullStrength, enhanced) = withContext(Dispatchers.Default) { // Process filter on CPU background thread pool
                        if (newFilter == ImageProcessor.EnhancementFilter.ORIGINAL) {
                            Pair(baseBitmap, baseBitmap)
                        } else {
                            val full = imageProcessor.process(baseBitmap, newFilter, 1.0f)
                            val blended = if (currentFilterIntensity < 0.99f) {
                                imageProcessor.blendBitmaps(baseBitmap, full, currentFilterIntensity)
                            } else {
                                full
                            }
                            Pair(full, blended)
                        }
                    } // End of background filter processing
                    cachedFullStrengthKey = Pair(System.identityHashCode(baseBitmap), newFilter)
                    cachedFullStrengthBitmap = fullStrength
                    if (targetIndex in pages.value.indices) { // Verify page still exists at targetIndex after suspension
                        val updatedList = pages.value.toMutableList() // Copy current page list for immutable state update
                        updatedList[targetIndex] = page.copy(
                            bitmap = enhanced,
                            originalBitmap = page.originalBitmap ?: baseBitmap,
                            ocrText = null,
                            ocrBlocks = null,
                            precomputedLayout = null,
                            appliedFilter = newFilter,
                            filterIntensity = currentFilterIntensity
                        )
                        pages.value = updatedList // Commit updated pages list to Compose state
                    } // End of index bounds check
                } // End of non-null baseBitmap check
            } finally { // Guarantee spinner state resets even on cancellation or error
                isApplyingFilter = false // Hide "Applying..." indicator
            } // End of try-finally block
        } // End of filter coroutine
    } // End of changeFilterForCurrentPage helper

    fun changeIntensityForCurrentPage(newIntensity: Float) { // Blend filter strength smoothly via 25ms debounced fast OpenCV addWeighted
        currentFilterIntensity = newIntensity // Update slider thumb position immediately for 60fps responsiveness
        val targetIndex = validIndex // Capture target page index
        intensityDebounceJob?.cancel() // Cancel any superseded in-flight slider blend job
        intensityDebounceJob = coroutineScope.launch { // Start debounced background blend coroutine
            delay(25) // Short 25ms settle window (fast cached blend makes slider feel instant!)
            val page = pages.value.getOrNull(targetIndex) ?: return@launch // Read latest page data at targetIndex
            val baseBitmap = resolvePageBaseBitmap(page) ?: return@launch // Require valid base bitmap (supports disk-streamed pages)
            val cacheKey = Pair(System.identityHashCode(baseBitmap), page.appliedFilter)
            val cachedFull = if (cachedFullStrengthKey == cacheKey) cachedFullStrengthBitmap?.takeIf { !it.isRecycled } else null
            val fullStrength = cachedFull ?: withContext(Dispatchers.Default) {
                imageProcessor.process(baseBitmap, page.appliedFilter, 1.0f)
            }.also {
                cachedFullStrengthKey = cacheKey
                cachedFullStrengthBitmap = it
            }
            val enhanced = withContext(Dispatchers.Default) { // Fast ~4ms SIMD blend instead of full CLAHE + Laplacian recompute
                imageProcessor.blendBitmaps(baseBitmap, fullStrength, newIntensity)
            } // End of background blend block
            if (targetIndex in pages.value.indices) { // Ensure target page was not deleted during blend
                val updatedList = pages.value.toMutableList() // Copy page list for state update
                updatedList[targetIndex] = page.copy(
                    bitmap = enhanced,
                    originalBitmap = page.originalBitmap ?: baseBitmap,
                    ocrText = null,
                    ocrBlocks = null,
                    precomputedLayout = null,
                    filterIntensity = newIntensity
                )
                pages.value = updatedList // Commit updated list to Compose state
            } // End of index bounds check
        } // End of debounced intensity coroutine
    } // End of changeIntensityForCurrentPage helper

    fun rotateCurrentPage() { // Rotate active page bitmaps and crop corners 90 degrees clockwise off the UI thread
        val page = currentPage ?: return // Abort if there is no active page
        if (page.bitmap == null && page.imagePath.isNullOrBlank()) return // Abort if active page has neither a display bitmap nor a disk image
        if (isApplyingFilter) return // Ignore duplicate taps while another image transform is running
        val targetIndex = validIndex // Capture active page index before suspending
        coroutineScope.launch { // Launch coroutine so rotating three 12MP bitmaps never freezes the main thread
            isApplyingFilter = true // Display processing indicator during background rotation
            try { // Guard 12MP bitmap allocations and matrix transforms
                val oldBitmap = page.bitmap ?: resolvePageBaseBitmap(page) ?: return@launch // Decode disk-streamed page on demand
                val rotatedAssets = withContext(Dispatchers.Default) { // Offload pixel rotation and corner math to Default CPU pool
                    val matrix = Matrix().apply { postRotate(90f) } // Create 90-degree clockwise rotation Matrix
                    val rotatedBitmap = Bitmap.createBitmap(oldBitmap, 0, 0, oldBitmap.width, oldBitmap.height, matrix, true) // Rotate display bitmap
                    val rotatedOriginal = page.originalBitmap?.let { orig -> // Rotate unenhanced cropped bitmap if distinct
                        if (orig === oldBitmap) rotatedBitmap else Bitmap.createBitmap(orig, 0, 0, orig.width, orig.height, matrix, true) // Avoid duplicate rotation if identical
                    } ?: rotatedBitmap // Fall back to rotatedBitmap if originalBitmap was null
                    val rotatedRaw = page.rawOriginalBitmap?.let { raw -> // Rotate full uncropped camera bitmap if present
                        when { // Reuse already-rotated bitmaps when references match
                            raw === oldBitmap -> rotatedBitmap // Reuse rotated display bitmap
                            raw === page.originalBitmap -> rotatedOriginal // Reuse rotated original bitmap
                            else -> Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true) // Rotate full raw camera frame
                        } // End of raw reference deduplication
                    } // End of raw bitmap rotation
                    val rotatedCorners = page.detectedCorners?.let { corners -> // Rotate normalized (0..1) corners 90 degrees clockwise: (x, y) -> (1 - y, x)
                        imageProcessor.orderCorners(corners.map { pt -> PointF(1f - pt.y, pt.x) }) // Re-order rotated points into [TL, TR, BR, BL]
                    } // End of crop corner rotation
                    RotatedPageAssets( // Package rotated bitmaps and aligned corners
                        bitmap = rotatedBitmap, // Pass rotated display bitmap
                        originalBitmap = rotatedOriginal, // Pass rotated unenhanced base bitmap
                        rawBitmap = rotatedRaw, // Pass rotated raw camera frame
                        corners = rotatedCorners // Pass rotated and ordered crop corners
                    ) // End of RotatedPageAssets construction
                } // End of background Default dispatcher block
                if (targetIndex in pages.value.indices) { // Confirm target page still exists after background rotation
                    cachedFullStrengthKey = null
                    cachedFullStrengthBitmap = null
                    val updatedList = pages.value.toMutableList() // Copy page list for state update
                    updatedList[targetIndex] = page.copy(
                        bitmap = rotatedAssets.bitmap,
                        originalBitmap = rotatedAssets.originalBitmap,
                        rawOriginalBitmap = rotatedAssets.rawBitmap ?: page.rawOriginalBitmap,
                        detectedCorners = rotatedAssets.corners,
                        ocrText = null,
                        ocrBlocks = null,
                        precomputedLayout = null
                    )
                    pages.value = updatedList // Commit rotated page state to trigger UI preview update
                } // End of index bounds check
            } finally { // Always clear processing indicator
                isApplyingFilter = false // Hide processing indicator
            } // End of try-finally block
        } // End of rotation coroutine
    } // End of rotateCurrentPage helper

    fun deleteCurrentPage() { // Remove active page, renumber remaining pages sequentially, or return to camera if empty
        if (pages.value.isNotEmpty()) { // Proceed only when at least one page exists
            val updatedList = pages.value.toMutableList() // Copy current page list
            updatedList.removeAt(validIndex) // Remove currently viewed page
            val renumbered = updatedList.mapIndexed { index, page -> // Renumber remaining pages 1..N preserving all metadata & OCR
                page.copy(pageNumber = index + 1)
            } // End of mapIndexed renumbering
            pages.value = renumbered // Commit renumbered list to Compose state
            if (pages.value.isEmpty()) { // Return automatically to camera when final page was deleted
                onBackToCamera() // Navigate back to camera scanner
            } else { // Step back to preceding valid page index
                currentPageIndex = (validIndex - 1).coerceAtLeast(0) // Clamp new active index to >= 0
            } // End of empty list check
        } // End of non-empty pages check
    } // End of deleteCurrentPage helper

    /**
     * Applies adjusted perspective quadrilateral crop to the page's raw camera image via OpenCV
     * and invalidates stale pre-crop OCR data.
     */
    fun cropCurrentPageWithCorners(corners: List<PointF>) { // Warp perspective from raw camera image using adjusted 4 corners
        val page = currentPage ?: return // Abort if no active page exists
        val targetIndex = validIndex // Capture target page index before suspending
        coroutineScope.launch { // Launch perspective warp and re-filtering off the main thread
            isApplyingFilter = true // Show processing indicator while warping and enhancing
            try { // Guard OpenCV warpPerspective and filter enhancement
                val rawSrc = page.rawOriginalBitmap ?: resolvePageBaseBitmap(page) ?: return@launch // Select highest-fidelity uncropped source (decodes disk-streamed pages)
                val (unenhancedCropped, enhanced) = withContext(Dispatchers.Default) { // Execute perspective warp and filter on CPU pool
                    val croppedBitmap = imageProcessor.cropAndWarpPerspective(rawSrc, corners) // Rectify quadrilateral into rectangular page
                    val cleanCopy = try { // Duplicate unenhanced warped bitmap so future filter switches remain non-destructive
                        croppedBitmap.copy(croppedBitmap.config ?: Bitmap.Config.ARGB_8888, false) // Copy clean warped bitmap
                    } catch (_: Exception) { // Fall back to croppedBitmap reference if memory is tight
                        croppedBitmap // Use warped bitmap directly
                    } // End of defensive bitmap copy
                    val filteredBitmap = imageProcessor.process(croppedBitmap, page.appliedFilter, currentFilterIntensity) // Re-apply active filter
                    Pair(cleanCopy, filteredBitmap) // Return both clean base and filtered display bitmaps
                } // End of background warp and filter block
                if (targetIndex in pages.value.indices) { // Ensure target page still exists after warp completes
                    cachedFullStrengthKey = null
                    cachedFullStrengthBitmap = null
                    val updatedList = pages.value.toMutableList() // Copy page list for state update
                    updatedList[targetIndex] = page.copy(
                        bitmap = enhanced,
                        originalBitmap = unenhancedCropped,
                        rawOriginalBitmap = rawSrc,
                        detectedCorners = corners,
                        isAutoCropped = true,
                        ocrText = null,
                        ocrBlocks = null,
                        precomputedLayout = null,
                        filterIntensity = currentFilterIntensity
                    )
                    pages.value = updatedList // Commit cropped page update to Compose state
                } // End of index bounds check
            } finally { // Always clear processing indicator
                isApplyingFilter = false // Hide processing indicator
            } // End of try-finally block
        } // End of perspective crop coroutine
    } // End of cropCurrentPageWithCorners helper

    Scaffold( // Provide DarkBrown900 review layout with TopAppBar, BottomBar, and central page workspace
        containerColor = DarkBrown900, // Set Scaffold background to deep DarkBrown900
        topBar = { // Render dark brown TopAppBar with page counter subtitle and AI/ML EngineToggleIcon
            TopAppBar( // Build Material 3 TopAppBar
                title = { // Stack review heading above active page counter
                    Column { // Arrange title and page indicator vertically
                        Text( // Render primary review heading
                            text = "Review Scanned Document", // Display screen title
                            fontWeight = FontWeight.Bold, // Render title in bold
                            color = WarmOffWhite // Tint title warm off-white
                        ) // End of title Text
                        if (pages.value.isNotEmpty()) { // Show "Page X of N" subtitle when pages exist
                            Text( // Render 1-based page progress label
                                text = "Page ${validIndex + 1} of ${pages.value.size}", // Format current page over total pages
                                style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                color = CaramelAccent // Highlight page indicator in caramel accent
                            ) // End of page counter Text
                        } // End of non-empty pages subtitle check
                    } // End of title Column
                }, // End of TopAppBar title slot
                navigationIcon = { // Render back arrow returning to live camera
                    IconButton(onClick = onBackToCamera) { // Navigate back to camera on tap
                        Icon( // Display back arrow vector icon
                            painter = painterResource(R.drawable.ic_arrow_back), // Load back arrow drawable
                            contentDescription = "Back to Camera", // Provide accessibility label
                            tint = CaramelAccent // Tint back arrow in caramel accent
                        ) // End of back arrow Icon
                    } // End of navigation IconButton
                }, // End of navigationIcon slot
                actions = { // Render AI / ML Engine Toggle pill in top-right bar
                    EngineToggleIcon( // Display animated AI vs ML Kit toggle pill
                        engineMode = engineMode, // Bind current processing engine mode
                        onToggle = { // Toggle active OCR engine when tapped
                            val newMode = aiModelManager.toggleEngineMode() // Switch between AI and ML_KIT
                            if (newMode == ProcessingEngine.AI && !aiModelManager.isModelReady) { // Open AI Hub if model is not yet installed
                                showAiSetupDialog = true // Show AI Model Hub setup dialog
                            } else { // Confirm engine switch via Toast
                                val activeModel = aiModelManager.selectedModelType.value.displayName
                                val msg = when (newMode) {
                                    ProcessingEngine.AI -> "Switched to AI ($activeModel)"
                                    ProcessingEngine.TESSERACT -> "Switched to Tesseract + Leptonica + YOLO"
                                    ProcessingEngine.ML_KIT -> "Switched to Hybrid ML Kit + Tesseract"
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            } // End of model readiness check
                        }, // End of onToggle callback
                        onOpenModelSettings = { showAiSetupDialog = true }, // Open AI Model Hub on long-press
                        modifier = Modifier.padding(end = 12.dp) // Add 12dp trailing margin
                    ) // End of EngineToggleIcon
                }, // End of actions slot
                colors = TopAppBarDefaults.topAppBarColors(containerColor = DarkBrown850) // Style TopAppBar in DarkBrown850
            ) // End of TopAppBar
        }, // End of Scaffold topBar slot
        bottomBar = { // Render dark brown glass bottom control deck (Rotate/Crop/Delete, Page Stepper, Add Pages/Save)
            Surface( // Draw elevated bottom control surface
                modifier = Modifier.fillMaxWidth(), // Stretch across full screen width
                tonalElevation = 8.dp, // Apply tonal elevation
                color = DarkBrown850, // Fill surface with DarkBrown850
                border = BorderStroke(1.dp, GlassBorder) // Frame top/outer border with translucent glass stroke
            ) { // Begin bottom bar Surface
                Column( // Stack page edit tools, page stepper, and primary Add/Save buttons
                    modifier = Modifier.fillMaxWidth(), // Span full bottom bar width
                    horizontalAlignment = Alignment.CenterHorizontally, // Center rows horizontally
                    verticalArrangement = Arrangement.spacedBy(8.dp) // Separate control rows by 8dp
                ) { // Begin bottom deck Column
                    if (pages.value.isNotEmpty()) { // Render edit tools and page stepper when at least one page exists
                        // Row 1: Rotate | Crop | Delete action buttons in Dark Brown Glass finish
                        Row( // Arrange Rotate, Crop, and Delete equally across row
                            modifier = Modifier // Fill width with compact margins
                                .fillMaxWidth() // Span full width
                                .padding(horizontal = 8.dp, vertical = 4.dp), // Pad row 8dp horizontally and 4dp vertically
                            horizontalArrangement = Arrangement.spacedBy(8.dp), // Space buttons 8dp apart
                            verticalAlignment = Alignment.CenterVertically // Align buttons vertically
                        ) { // Begin edit tools Row
                            Button( // Render off-thread 90-degree clockwise Rotate button
                                onClick = { rotateCurrentPage() }, // Trigger asynchronous bitmap & corner rotation
                                enabled = !isApplyingFilter && canEditCurrentPage, // Disable while another transform is running
                                colors = ButtonDefaults.buttonColors( // Style button in DarkBrown800 with warm off-white text
                                    containerColor = DarkBrown800, // Set dark brown button surface
                                    contentColor = WarmOffWhite // Set warm off-white label color
                                ), // End of Rotate button colors
                                border = BorderStroke(1.dp, GlassBorder), // Outline button with 1dp glass border
                                modifier = Modifier.weight(1f) // Occupy one-third of row width
                            ) { // Begin Rotate button content
                                Icon( // Display rotate-right vector icon
                                    painter = painterResource(R.drawable.ic_rotate_right), // Load rotate drawable
                                    contentDescription = "Rotate", // Provide accessibility label
                                    tint = CaramelAccent, // Tint icon in caramel accent
                                    modifier = Modifier.size(18.dp) // Size icon to 18dp
                                ) // End of Rotate Icon
                                Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from label
                                Text("Rotate", fontSize = 12.sp) // Render Rotate button text
                            } // End of Rotate Button

                            Button( // Render 4-corner Perspective Crop button
                                onClick = { if (canEditCurrentPage) showCropDialog = true }, // Open PerspectiveCropDialog on tap
                                enabled = !isApplyingFilter && canEditCurrentPage, // Enable when page image is available
                                colors = ButtonDefaults.buttonColors( // Style button in DarkBrown800 with warm off-white text
                                    containerColor = DarkBrown800, // Set dark brown button surface
                                    contentColor = WarmOffWhite // Set warm off-white label color
                                ), // End of Crop button colors
                                border = BorderStroke(1.dp, GlassBorder), // Outline button with 1dp glass border
                                modifier = Modifier.weight(1f) // Occupy one-third of row width
                            ) { // Begin Crop button content
                                Text("✂", fontSize = 15.sp, color = CaramelAccent) // Render caramel scissors glyph
                                Spacer(modifier = Modifier.width(4.dp)) // Space glyph 4dp from label
                                Text("Crop", fontSize = 12.sp) // Render Crop button text
                            } // End of Crop Button

                            OutlinedButton( // Render red-accented Delete Page button
                                onClick = { deleteCurrentPage() }, // Remove current page on tap
                                enabled = !isApplyingFilter, // Prevent deletion mid-transform
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE57373)), // Tint label soft red
                                border = BorderStroke(1.dp, Color(0xFFE57373).copy(alpha = 0.5f)), // Outline with translucent red stroke
                                modifier = Modifier.weight(1f) // Occupy one-third of row width
                            ) { // Begin Delete button content
                                Icon( // Display delete trash vector icon
                                    painter = painterResource(R.drawable.ic_delete), // Load delete drawable
                                    contentDescription = "Delete Page", // Provide accessibility label
                                    tint = Color(0xFFE57373), // Tint icon soft red
                                    modifier = Modifier.size(18.dp) // Size icon to 18dp
                                ) // End of Delete Icon
                                Spacer(modifier = Modifier.width(4.dp)) // Space icon 4dp from label
                                Text("Delete", fontSize = 12.sp) // Render Delete button text
                            } // End of Delete OutlinedButton
                        } // End of edit tools Row

                        // Row 2a: Quick-jump page strip (essential for 13+ page PDFs); auto-scrolls to the active page
                        if (pages.value.size > 1) { // Only multi-page documents need a jump strip
                            val pageStripState = rememberLazyListState() // Persist strip scroll position
                            LaunchedEffect(validIndex) { pageStripState.animateScrollToItem(validIndex) } // Keep active chip visible
                            LazyRow( // Horizontally scrollable numbered page chips
                                state = pageStripState, // Bind scroll state
                                modifier = Modifier.fillMaxWidth(), // Span width
                                contentPadding = PaddingValues(horizontal = 16.dp), // Inset first/last chip
                                horizontalArrangement = Arrangement.spacedBy(6.dp), // Space chips 6dp apart
                                verticalAlignment = Alignment.CenterVertically // Center chips vertically
                            ) { // Begin page strip content
                                itemsIndexed(pages.value, key = { index, _ -> index }) { index, _ -> // One chip per page
                                    val selected = index == validIndex // Active page flag
                                    Box( // Numbered circular chip
                                        modifier = Modifier
                                            .size(36.dp) // 36dp touch target
                                            .clip(RoundedCornerShape(10.dp)) // Round corners
                                            .background(if (selected) CaramelAccent else DarkBrown800) // Caramel when active
                                            .border(BorderStroke(1.dp, if (selected) CaramelAccent else GlassBorder), RoundedCornerShape(10.dp)) // Glass border
                                            .clickable(enabled = !isApplyingFilter) { currentPageIndex = index } // Jump to page
                                            .semantics { contentDescription = "Go to page ${index + 1}"; role = Role.Button }, // Accessibility label
                                        contentAlignment = Alignment.Center // Center the number
                                    ) { // Begin chip content
                                        Text( // Page number
                                            text = "${index + 1}", // 1-based page number
                                            color = if (selected) DarkBrown900 else WarmMutedWhite, // Contrast ink
                                            fontSize = 12.sp, // Compact number
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium // Bold when active
                                        ) // End number Text
                                    } // End chip Box
                                } // End itemsIndexed
                            } // End page strip LazyRow
                        } // End multi-page strip conditional

                        // Row 2: Multi-page navigation stepper (< Page X of N >)
                        Row( // Place previous arrow, page indicator, and next arrow across bar
                            modifier = Modifier // Span width with 16dp horizontal padding
                                .fillMaxWidth() // Fill row width
                                .padding(horizontal = 16.dp), // Inset arrows 16dp from edges
                            horizontalArrangement = Arrangement.SpaceBetween, // Push arrows to left and right edges
                            verticalAlignment = Alignment.CenterVertically // Center arrows and text vertically
                        ) { // Begin page stepper Row
                            IconButton( // Render previous page button ("<")
                                onClick = { if (validIndex > 0) currentPageIndex = validIndex - 1 }, // Step to previous page
                                enabled = validIndex > 0, // Disable on page 1
                                modifier = Modifier.size(42.dp).semantics { contentDescription = "Previous page" } // Provide 42dp touch target + TalkBack label
                            ) { // Begin previous IconButton content
                                Text("<", style = MaterialTheme.typography.titleLarge, color = if (validIndex > 0) CaramelAccent else WarmSubtle) // Render "<" chevron
                            } // End of previous IconButton

                            Text( // Display current 1-based page index and total page count
                                text = "Page ${validIndex + 1} of ${pages.value.size}", // Format page readout
                                color = WarmMutedWhite, // Tint text in warm muted white
                                fontSize = 12.sp, // Set 12sp font size
                                fontWeight = FontWeight.Medium // Render in medium weight
                            ) // End of page readout Text

                            IconButton( // Render next page button (">")
                                onClick = { if (validIndex < pages.value.size - 1) currentPageIndex = validIndex + 1 }, // Step to next page
                                enabled = validIndex < pages.value.size - 1, // Disable on last page
                                modifier = Modifier.size(42.dp).semantics { contentDescription = "Next page" } // Provide 42dp touch target + TalkBack label
                            ) { // Begin next IconButton content
                                Text(">", style = MaterialTheme.typography.titleLarge, color = if (validIndex < pages.value.size - 1) CaramelAccent else WarmSubtle) // Render ">" chevron
                            } // End of next IconButton
                        } // End of page stepper Row
                    } // End of non-empty pages bottom controls conditional

                    // Row 3: "+ Add Pages" camera return button and primary caramel "Save" CTA button
                    Row( // Place Add Pages and Save buttons side by side
                        modifier = Modifier // Fill width with outer margins
                            .fillMaxWidth() // Span full width
                            .padding(horizontal = 12.dp, vertical = 6.dp), // Pad horizontally 12dp and vertically 6dp
                        horizontalArrangement = Arrangement.spacedBy(12.dp), // Separate buttons by 12dp
                        verticalAlignment = Alignment.CenterVertically // Align buttons vertically
                    ) { // Begin Add/Save Row
                        OutlinedButton( // Render glass-outlined "+ Add Pages" button returning to camera
                            onClick = onBackToCamera, // Return to camera viewfinder to capture additional pages
                            modifier = Modifier.weight(1f), // Share 50% width
                            border = BorderStroke(1.dp, GlassBorderSpecular), // Draw specular glass border
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite) // Tint label warm off-white
                        ) { // Begin Add Pages button content
                            Text("+ Add Pages", fontWeight = FontWeight.SemiBold) // Display + Add Pages label
                        } // End of Add Pages OutlinedButton

                        Button( // Render primary caramel Save button opening filename confirmation dialog
                            onClick = { showSaveDialog = true }, // Open Save confirmation dialog on tap
                            modifier = Modifier.weight(1f), // Share 50% width
                            enabled = pages.value.isNotEmpty() && !isApplyingFilter, // Require at least one ready page
                            colors = ButtonDefaults.buttonColors( // Style CTA with caramel container and dark brown ink
                                containerColor = CaramelAccent, // Fill with caramel accent
                                contentColor = DarkBrown900 // Contrast text in DarkBrown900
                            ) // End of Save button colors
                        ) { // Begin Save button content
                            Text( // Display Save PDF CTA label with page count
                                text = "Save PDF (${pages.value.size})", // Display Save PDF CTA label with page count
                                fontWeight = FontWeight.Bold // Render CTA text in bold
                            ) // End of Save button Text
                        } // End of Save Button
                    } // End of Add/Save Row
                } // End of bottom deck Column
            } // End of bottom bar Surface
        } // End of Scaffold bottomBar slot
    ) { padding -> // Receive Scaffold inner padding insets
        Column( // Stack filter presets + intensity card and page preview area
            modifier = Modifier // Fill viewport within Scaffold insets on DarkBrown900 backdrop
                .fillMaxSize() // Occupy full screen dimensions
                .padding(padding) // Respect top and bottom bar insets
                .background(DarkBrown900) // Fill background with DarkBrown900
        ) { // Begin main review Column
            if (pages.value.isNotEmpty()) { // Render filter presets and intensity controls when pages exist
                // Document Filter Presets Card (Adobe Scan Style) + Continuous Filter Intensity Slider
                Surface( // Render frosted dark-brown glass card containing filter chips and intensity slider
                    modifier = Modifier // Span width with horizontal and vertical margins
                        .fillMaxWidth() // Fill parent width
                        .padding(horizontal = 16.dp, vertical = 4.dp), // Pad card 16dp horizontally and 4dp vertically
                    shape = RoundedCornerShape(14.dp), // Round card corners to 14dp
                    color = DarkGlassCardBg, // Fill card with translucent dark glass background
                    border = BorderStroke(1.dp, GlassBorder), // Outline card with 1dp glass border
                    tonalElevation = 4.dp // Apply subtle tonal elevation
                ) { // Begin filter presets Surface
                    Column( // Stack filter header, horizontal chip row, and optional intensity slider
                        modifier = Modifier // Fill card width with inner padding
                            .fillMaxWidth() // Span card width
                            .padding(horizontal = 12.dp, vertical = 8.dp) // Pad horizontally 12dp and vertically 8dp
                    ) { // Begin filter presets Column
                        Row( // Display page filter label, optional language badge, and active "Applying..." spinner
                            modifier = Modifier.fillMaxWidth(), // Span full card width
                            horizontalArrangement = Arrangement.SpaceBetween, // Push left title group and right spinner apart
                            verticalAlignment = Alignment.CenterVertically // Align elements vertically
                        ) { // Begin filter header Row
                            Row( // Group "Page X Filter:" heading with detected language chip
                                verticalAlignment = Alignment.CenterVertically, // Center heading and language chip vertically
                                horizontalArrangement = Arrangement.spacedBy(6.dp) // Space heading and chip 6dp apart
                            ) { // Begin filter title group Row
                                Text( // Render page-specific filter heading
                                    text = "Page ${validIndex + 1} Filter:", // Show active 1-based page filter title
                                    style = MaterialTheme.typography.labelMedium, // Use labelMedium typography
                                    fontWeight = FontWeight.Bold, // Bolden heading
                                    color = CaramelAccent // Tint heading in caramel accent
                                ) // End of filter heading Text
                                currentPage?.detectedLanguage?.let { lang -> // Show language chip when page has a detected language
                                    Surface( // Render compact dark-brown language badge
                                        shape = RoundedCornerShape(6.dp), // Round badge corners to 6dp
                                        color = DarkBrown800, // Fill badge with DarkBrown800
                                        border = BorderStroke(0.5.dp, CaramelAccent.copy(alpha = 0.6f)) // Outline badge with thin caramel border
                                    ) { // Begin language badge Surface
                                        Text( // Render detected language label
                                            text = "Lang: $lang", // Format language string
                                            fontSize = 10.sp, // Set compact 10sp font size
                                            color = CaramelLight, // Tint text in light caramel
                                            fontWeight = FontWeight.SemiBold, // Render in semi-bold
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp) // Apply tight badge padding
                                        ) // End of language badge Text
                                    } // End of language badge Surface
                                } // End of optional detectedLanguage badge
                            } // End of filter title group Row

                            if (isApplyingFilter) { // Display inline progress indicator during background filter/rotate/crop jobs
                                Row( // Align tiny spinner beside "Applying..." caption
                                    verticalAlignment = Alignment.CenterVertically, // Center spinner and text vertically
                                    horizontalArrangement = Arrangement.spacedBy(4.dp) // Space spinner 4dp from caption
                                ) { // Begin applying indicator Row
                                    CircularProgressIndicator( // Render 12dp caramel progress ring
                                        modifier = Modifier.size(12.dp), // Size spinner to 12dp
                                        strokeWidth = 1.5.dp, // Use delicate 1.5dp stroke
                                        color = CaramelAccent // Tint spinner in caramel accent
                                    ) // End of applying CircularProgressIndicator
                                    Text( // Render "Applying..." status caption
                                        text = "Applying...", // Show active transform feedback
                                        style = MaterialTheme.typography.labelSmall, // Use compact labelSmall typography
                                        color = CaramelAccent // Tint caption in caramel accent
                                    ) // End of applying caption Text
                                } // End of applying indicator Row
                            } // End of isApplyingFilter conditional
                        } // End of filter header Row

                        Spacer(modifier = Modifier.height(6.dp)) // Insert 6dp gap above filter chip strip

                        val currentFilter = currentPage?.appliedFilter ?: ImageProcessor.EnhancementFilter.MAGIC_COLOR // Read active filter preset

                        // Adobe Scan Style Filter Chips using zero-allocation EnhancementFilter.entries
                        Row( // Arrange all 6 EnhancementFilter chips in a horizontally scrollable row
                            modifier = Modifier // Span width and enable horizontal scrolling
                                .fillMaxWidth() // Fill card width
                                .horizontalScroll(rememberScrollState()), // Scroll smoothly across filter presets
                            horizontalArrangement = Arrangement.spacedBy(8.dp), // Space chips 8dp apart
                            verticalAlignment = Alignment.CenterVertically // Align chips vertically
                        ) { // Begin filter chips Row
                            ImageProcessor.EnhancementFilter.entries.forEach { filter -> // Iterate pre-allocated enum entries list
                                val isSelected = currentFilter == filter // Check whether this filter chip is active
                                FilterChip( // Render selectable Adobe Scan style enhancement preset chip
                                    selected = isSelected, // Bind selection state
                                    onClick = { // Apply tapped filter preset when distinct and idle
                                        if (!isSelected && !isApplyingFilter) { // Avoid redundant work if already selected or busy
                                            changeFilterForCurrentPage(filter) // Run background filter enhancement
                                        } // End of idle distinct filter check
                                    }, // End of FilterChip onClick lambda
                                    label = { // Render human-friendly filter preset name
                                        Text( // Display preset title
                                            text = when (filter) { // Map enum constant to concise UI label
                                                ImageProcessor.EnhancementFilter.ORIGINAL -> "Original" // Raw unenhanced colors
                                                ImageProcessor.EnhancementFilter.MAGIC_COLOR -> "Auto Color" // Whitened paper + vibrant ink
                                                ImageProcessor.EnhancementFilter.ENHANCED -> "Enhanced" // High-contrast clear text
                                                ImageProcessor.EnhancementFilter.BLACK_AND_WHITE -> "B&W Document" // Adaptive binary threshold
                                                ImageProcessor.EnhancementFilter.GRAYSCALE -> "Grayscale" // CLAHE contrast grayscale
                                                ImageProcessor.EnhancementFilter.COLOR -> "Full Color" // Saturated natural color boost
                                            }, // End of filter label mapping
                                            fontSize = 11.sp, // Set 11sp chip font size
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal, // Bolden active chip
                                            color = if (isSelected) DarkBrown900 else WarmOffWhite // Contrast dark brown ink on caramel
                                        ) // End of chip label Text
                                    }, // End of FilterChip label slot
                                    colors = FilterChipDefaults.filterChipColors( // Configure selected and unselected chip fills
                                        selectedContainerColor = CaramelAccent, // Fill active chip with caramel accent
                                        containerColor = DarkBrown800 // Fill inactive chips with DarkBrown800
                                    ), // End of FilterChip colors
                                    border = FilterChipDefaults.filterChipBorder( // Configure chip border stroke
                                        enabled = true, // Keep chip border enabled
                                        selected = isSelected, // Pass active selection flag
                                        borderColor = if (isSelected) CaramelAccent else DarkBrown600 // Highlight active border caramel
                                    ) // End of FilterChip border
                                ) // End of preset FilterChip
                            } // End of EnhancementFilter.entries loop
                        } // End of filter chips Row

                        // Filter Intensity Slider (shown for every enhancement preset except raw ORIGINAL)
                        if (currentFilter != ImageProcessor.EnhancementFilter.ORIGINAL) { // Hide intensity slider when raw Original is active
                            Spacer(modifier = Modifier.height(8.dp)) // Insert 8dp gap above intensity header
                            Row( // Place "Filter Intensity" label on left and integer percentage on right
                                modifier = Modifier // Fill width with slight horizontal inset
                                    .fillMaxWidth() // Span full card width
                                    .padding(horizontal = 4.dp), // Inset labels 4dp from slider track ends
                                verticalAlignment = Alignment.CenterVertically, // Align labels vertically
                                horizontalArrangement = Arrangement.SpaceBetween // Push title and percentage apart
                            ) { // Begin intensity caption Row
                                Text( // Render slider title
                                    text = "Filter Intensity", // Display slider caption
                                    fontSize = 11.sp, // Set 11sp font size
                                    fontWeight = FontWeight.SemiBold, // Render in semi-bold
                                    color = WarmMutedWhite // Tint caption in warm muted white
                                ) // End of slider title Text
                                Text( // Render live integer percentage readout (0%..100%)
                                    text = "${(currentFilterIntensity * 100).toInt()}%", // Format 0..1 float as percentage
                                    fontSize = 11.sp, // Set 11sp font size
                                    fontWeight = FontWeight.Bold, // Bolden percentage readout
                                    color = CaramelAccent // Highlight percentage in caramel accent
                                ) // End of intensity percentage Text
                            } // End of intensity caption Row

                            Slider( // Render continuous 0.0..1.0 filter intensity slider
                                value = currentFilterIntensity, // Bind current slider float value
                                onValueChange = { newVal -> // Trigger 40ms debounced OpenCV filter blend on drag
                                    changeIntensityForCurrentPage(newVal) // Update intensity and re-blend page asynchronously
                                }, // End of Slider onValueChange lambda
                                valueRange = 0.0f..1.0f, // Allow blending smoothly from 0% original to 100% enhanced
                                colors = SliderDefaults.colors( // Style thumb and tracks in caramel and dark brown
                                    thumbColor = CaramelAccent, // Color slider thumb caramel
                                    activeTrackColor = CaramelAccent, // Color active left track caramel
                                    inactiveTrackColor = DarkBrown600 // Color inactive right track DarkBrown600
                                ), // End of Slider colors
                                modifier = Modifier // Stretch slider across card width at compact 28dp height
                                    .fillMaxWidth() // Span full width
                                    .height(28.dp) // Set compact 28dp vertical footprint
                            ) // End of Filter Intensity Slider
                        } // End of non-ORIGINAL intensity slider conditional
                    } // End of filter presets Column
                } // End of filter presets Surface
            } // End of non-empty pages controls conditional

            // Central Page Preview Area (Dark Brown Glass Framed Card rendering memoized displayBitmap)
            Box( // Center scanned page preview card in remaining vertical space
                modifier = Modifier // Expand across width and take remaining vertical weight
                    .fillMaxWidth() // Span full width
                    .weight(1f), // Consume remaining height between top cards and bottom deck
                contentAlignment = Alignment.Center // Center preview card or empty-state column
            ) { // Begin preview area Box
                if (displayBitmap != null) { // Render memoized page ImageBitmap when available
                    Card( // Frame scanned page inside elevated DarkBrown850 glass-bordered card
                        modifier = Modifier // Fill available preview area with outer margin
                            .fillMaxSize() // Expand card to fill preview box
                            .padding(horizontal = 16.dp, vertical = 8.dp), // Leave clean margin around card
                        shape = RoundedCornerShape(14.dp), // Round card corners to 14dp
                        colors = CardDefaults.cardColors(containerColor = DarkBrown850), // Fill card backdrop with DarkBrown850
                        border = BorderStroke(1.dp, GlassBorder), // Outline card with 1dp glass border
                        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp) // Apply 8dp card shadow elevation
                    ) { // Begin preview Card content
                        Image( // Render memoized Compose ImageBitmap fitted proportionally inside card
                            bitmap = displayBitmap, // Bind memoized ImageBitmap
                            contentDescription = "Scanned Page ${validIndex + 1}", // Provide 1-based page accessibility description
                            modifier = Modifier.fillMaxSize(), // Fill card interior
                            contentScale = ContentScale.Fit // Fit entire page aspect ratio without cropping edges
                        ) // End of preview Image
                    } // End of preview Card
                } else if (isPageImageLoading) { // Disk-streamed page (> 12-page PDF) is decoding in the background
                    Column( // Center loading spinner and caption
                        horizontalAlignment = Alignment.CenterHorizontally, // Center horizontally
                        verticalArrangement = Arrangement.spacedBy(12.dp) // Space spinner and caption
                    ) { // Begin loading Column
                        CircularProgressIndicator(color = CaramelAccent, strokeWidth = 3.dp) // Caramel progress ring
                        Text( // Loading caption
                            text = "Loading page ${validIndex + 1}...", // Page-specific loading text
                            color = WarmMutedWhite, // Muted warm white
                            style = MaterialTheme.typography.bodyMedium // Body typography
                        ) // End loading caption
                    } // End loading Column
                } else { // Render empty fallback state with button returning to camera
                    Column( // Center empty message and Open Camera button
                        modifier = Modifier // Fill preview box with 32dp padding
                            .fillMaxSize() // Occupy full preview area
                            .padding(32.dp), // Pad empty state by 32dp
                        horizontalAlignment = Alignment.CenterHorizontally, // Center horizontally
                        verticalArrangement = Arrangement.Center // Center vertically
                    ) { // Begin empty preview Column
                        Text( // Display no-pages placeholder message
                            text = "No pages to display", // Inform user session has no pages
                            color = WarmOffWhite // Tint message warm off-white
                        ) // End of empty message Text
                        Spacer(modifier = Modifier.height(16.dp)) // Insert 16dp vertical gap
                        Button( // Render caramel Open Camera button
                            onClick = onBackToCamera, // Navigate back to camera scanner
                            colors = ButtonDefaults.buttonColors(containerColor = CaramelAccent, contentColor = DarkBrown900) // Style caramel CTA
                        ) { // Begin Open Camera button content
                            Text("Open Camera", fontWeight = FontWeight.Bold) // Display Open Camera label
                        } // End of Open Camera Button
                    } // End of empty preview Column
                } // End of displayBitmap null check
            } // End of preview area Box

            // Save Confirmation & Custom Filename Dialog
            if (showSaveDialog) { // Display modal Save dialog when user taps bottom Save button
                var documentName by remember { mutableStateOf("") } // Hold optional user-entered custom filename
                var makeSearchableOcr by remember { mutableStateOf(false) } // Fast instant image PDF by default; opt-in searchable OCR text layer

                AlertDialog( // Render dark-brown styled Material 3 Save dialog
                    onDismissRequest = { showSaveDialog = false }, // Close dialog on outside tap
                    containerColor = DarkBrown850, // Fill dialog surface with DarkBrown850
                    title = { // Render PDF Save dialog heading
                        Text( // Display "Save Document as PDF"
                            text = "Save Document as PDF", // PDF-only dialog title
                            color = WarmOffWhite, // Tint heading warm off-white
                            fontWeight = FontWeight.Bold // Render heading in bold
                        ) // End of Save dialog title Text
                    }, // End of title slot
                    text = { // Render optional document name text field, fast/searchable toggle, and output destination summary card
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { // Stack input field above options
                            OutlinedTextField( // Provide single-line optional filename field
                                value = documentName, // Bind editable documentName string
                                onValueChange = { documentName = it }, // Update documentName as user types
                                label = { Text("Document Name (optional)", color = WarmMutedWhite) }, // Show field label
                                placeholder = { Text("e.g. Scan_Invoice", color = WarmSubtle) }, // Show example filename hint
                                singleLine = true, // Restrict filename to a single line
                                modifier = Modifier.fillMaxWidth(), // Span full dialog width
                                colors = OutlinedTextFieldDefaults.colors( // Style borders and text for dark brown theme
                                    focusedBorderColor = CaramelAccent, // Highlight focused border in caramel
                                    unfocusedBorderColor = DarkBrown600, // Use subtle dark brown unfocused border
                                    focusedTextColor = WarmOffWhite, // Render typed filename in warm off-white
                                    unfocusedTextColor = WarmOffWhite // Keep typed filename warm off-white when unfocused
                                ) // End of OutlinedTextField colors
                            ) // End of filename OutlinedTextField

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { makeSearchableOcr = !makeSearchableOcr }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = makeSearchableOcr,
                                    onCheckedChange = { makeSearchableOcr = it },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = CaramelAccent,
                                        uncheckedColor = WarmMutedWhite,
                                        checkmarkColor = DarkBrown900
                                    )
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Embed searchable OCR text layer",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = WarmOffWhite
                                    )
                                    Text(
                                        text = if (makeSearchableOcr) {
                                            "Runs offline OCR before saving (slower, searchable PDF)"
                                        } else {
                                            "Off = instant fast PDF save (you can run OCR anytime in Saved Documents)"
                                        },
                                        fontSize = 10.5.sp,
                                        color = WarmMutedWhite
                                    )
                                }
                            }

                            Surface( // Render informational card explaining generated PDF in Documents/ScanOCR
                                shape = RoundedCornerShape(8.dp), // Round summary card corners to 8dp
                                color = DarkBrown800, // Fill summary card with DarkBrown800
                                border = BorderStroke(1.dp, GlassBorder), // Outline card with 1dp glass border
                                modifier = Modifier.fillMaxWidth() // Span full dialog width
                            ) { // Begin summary card Surface
                                Column(modifier = Modifier.padding(12.dp)) { // Pad summary text by 12dp
                                    Text( // Explain single PDF output with image enhancements
                                        text = "\uD83D\uDCC4 Scanned pages will be saved as an enhanced PDF in Documents/ScanOCR.", // PDF output description
                                        style = MaterialTheme.typography.bodySmall, // Use bodySmall typography
                                        fontWeight = FontWeight.Medium, // Render in medium weight
                                        color = WarmOffWhite // Tint text warm off-white
                                    ) // End of PDF output description Text
                                } // End of summary card Column
                            } // End of summary card Surface
                        } // End of Save dialog body Column
                    }, // End of text slot
                    confirmButton = { // Render primary caramel Save confirmation button
                        Button( // Trigger onSaveDocument callback strictly with OutputType.PDF, format, name, and OCR option
                            onClick = { // Finalize save options and invoke parent save handler
                                showSaveDialog = false // Close Save dialog
                                onSaveDocument( // Invoke save callback supplied by ScanScreen / MainActivity
                                    PdfGenerationService.OutputType.PDF, // Strictly save as PDF output
                                    currentFormat, // Pass A4 or USLEGAL page format
                                    documentName.takeIf { it.isNotBlank() }, // Pass trimmed custom name or null for auto timestamp
                                    makeSearchableOcr // Fast image PDF unless user explicitly opted into searchable OCR
                                ) // End of onSaveDocument call
                            }, // End of confirm Save click handler
                            colors = ButtonDefaults.buttonColors(containerColor = CaramelAccent, contentColor = DarkBrown900) // Style caramel CTA
                        ) { // Begin confirm Save button content
                            Text( // Display "Save PDF" label
                                text = "Save PDF", // CTA button text
                                fontWeight = FontWeight.Bold // Render CTA label in bold
                            ) // End of confirm Save Text
                        } // End of confirm Save Button
                    }, // End of confirmButton slot
                    dismissButton = { // Render Cancel button closing Save dialog
                        TextButton(onClick = { showSaveDialog = false }) { // Dismiss Save dialog on tap
                            Text("Cancel", color = WarmMutedWhite) // Display muted Cancel label
                        } // End of Cancel TextButton
                    } // End of dismissButton slot
                ) // End of Save AlertDialog
            } // End of showSaveDialog conditional

            // Cancellable Saving Progress Dialog shown while multi-page PDF/DOCX export runs
            if (isSavingDocument) {
                AlertDialog(
                    onDismissRequest = {},
                    containerColor = DarkBrown850,
                    title = {
                        Text(
                            text = "Saving Document",
                            color = WarmOffWhite,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    text = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(28.dp),
                                color = CaramelAccent,
                                strokeWidth = 3.dp
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = saveProgressText.ifBlank { "Writing PDF to Documents/ScanOCR..." },
                                    color = WarmOffWhite,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "100% Offline Processing",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WarmMutedWhite
                                )
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        OutlinedButton(
                            onClick = onCancelSaveDocument,
                            border = BorderStroke(1.dp, Color(0xFFE57373).copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE57373))
                        ) {
                            Text("Cancel Save", fontWeight = FontWeight.Bold)
                        }
                    }
                )
            }

            // 4-Corner Perspective Crop Dialog operating on the full uncropped raw camera image
            if (showCropDialog && currentPage != null) { // Open crop editor when requested for a valid page
                val rawImageToCrop = cropSourceBitmap // Prefer full uncropped raw camera frame (decoded on demand for disk-streamed pages)

                if (rawImageToCrop != null) { // Launch PerspectiveCropDialog when source bitmap is non-null
                    PerspectiveCropDialog( // Render full-screen interactive 4-corner perspective cropper
                        rawBitmap = rawImageToCrop, // Pass full raw image to crop
                        initialCorners = currentPage.detectedCorners ?: listOf( // Seed handles with detected/rotated corners or 5% inset quad
                            PointF(0.05f, 0.05f), // Default top-left normalized corner
                            PointF(0.95f, 0.05f), // Default top-right normalized corner
                            PointF(0.95f, 0.95f), // Default bottom-right normalized corner
                            PointF(0.05f, 0.95f) // Default bottom-left normalized corner
                        ), // End of initialCorners fallback list
                        imageProcessor = imageProcessor, // Pass OpenCV ImageProcessor for async Auto-Detect
                        onDismiss = { showCropDialog = false }, // Close crop dialog on Cancel
                        onCropConfirmed = { adjustedCorners -> // Apply perspective warp when user taps Apply Crop
                            showCropDialog = false // Close crop dialog
                            cropCurrentPageWithCorners(adjustedCorners) // Warp raw image off-thread and clear stale OCR
                        } // End of onCropConfirmed callback
                    ) // End of PerspectiveCropDialog
                } // End of non-null rawImageToCrop check
            } // End of showCropDialog conditional

            // AI Model Hub Setup Dialog triggered from top-bar EngineToggleIcon
            if (showAiSetupDialog) { // Render AI Hub dialog when requested
                AiModelSetupDialog( // Show model selector and downloader dialog
                    modelManager = aiModelManager, // Pass singleton AiModelManager
                    onDismiss = { showAiSetupDialog = false } // Dismiss dialog on close
                ) // End of AiModelSetupDialog
            } // End of showAiSetupDialog conditional
        } // End of main review Column
    } // End of Scaffold
} // End of ScannedPagesReviewScreen composable

/**
 * Full-screen perspective crop editor with independent 4-corner, 4-edge-midpoint, and whole-quad dragging.
 * Memoizes ImageBitmap and reuses a single Compose Path for zero-allocation 120Hz handle dragging,
 * and runs OpenCV Auto-Detect asynchronously on Dispatchers.Default.
 */
@Composable // Mark perspective crop dialog as a Jetpack Compose UI component
fun PerspectiveCropDialog( // Define full-screen interactive OpenCV 4-corner perspective crop editor
    rawBitmap: Bitmap, // Uncropped (and rotation-aligned) raw camera bitmap
    initialCorners: List<PointF>, // Initial 4 normalized corners in [TL, TR, BR, BL] order
    imageProcessor: ImageProcessor, // OpenCV processor used when user taps Auto-Detect
    onDismiss: () -> Unit, // Callback invoked when user cancels cropping
    onCropConfirmed: (List<PointF>) -> Unit // Callback invoked with adjusted [TL, TR, BR, BL] normalized corners
) { // Begin PerspectiveCropDialog composable body
    val dialogScope = rememberCoroutineScope() // Create coroutine scope for non-blocking OpenCV Auto-Detect
    var isDetectingCorners by remember { mutableStateOf(false) } // Track whether background Auto-Detect is running

    val rawImageBitmap = remember(rawBitmap) { // Memoize Compose ImageBitmap so 120Hz handle drags never re-wrap rawBitmap
        rawBitmap.asImageBitmap() // Convert raw Android Bitmap to Compose ImageBitmap once
    } // End of rawImageBitmap remember block

    val reusableQuadPath = remember { Path() } // Pre-allocate single reusable Compose Path for zero-allocation 120Hz drawing

    val orderedInit = remember(initialCorners) { // Validate initial 4-point corner list once per initialCorners change
        if (initialCorners.size == 4) { // Use caller-supplied corners when all 4 vertices exist
            initialCorners // Return valid 4-corner list
        } else { // Fall back to 5%-inset rectangle if malformed list was supplied
            listOf( // Construct default inset quadrilateral
                PointF(0.05f, 0.05f), // Default top-left corner
                PointF(0.95f, 0.05f), // Default top-right corner
                PointF(0.95f, 0.95f), // Default bottom-right corner
                PointF(0.05f, 0.95f) // Default bottom-left corner
            ) // End of default corners list
        } // End of 4-corner validation check
    } // End of orderedInit remember block

    var pTL by remember(rawBitmap) { mutableStateOf(orderedInit[0]) } // Track mutable normalized top-left handle position
    var pTR by remember(rawBitmap) { mutableStateOf(orderedInit[1]) } // Track mutable normalized top-right handle position
    var pBR by remember(rawBitmap) { mutableStateOf(orderedInit[2]) } // Track mutable normalized bottom-right handle position
    var pBL by remember(rawBitmap) { mutableStateOf(orderedInit[3]) } // Track mutable normalized bottom-left handle position

    var canvasSize by remember { mutableStateOf(IntSize.Zero) } // Store measured pixel size of crop workspace Box

    val imageRect: Rect = remember(canvasSize, rawBitmap) { // Compute exact ContentScale.Fit display rectangle of rawBitmap
        if (canvasSize.width == 0 || canvasSize.height == 0) { // Return unit fallback rect prior to first layout pass
            Rect(0f, 0f, 1f, 1f) // Placeholder 1x1 rectangle before onSizeChanged fires
        } else { // Fit bitmap aspect ratio centered inside measured canvas dimensions
            val canvasW = canvasSize.width.toFloat() // Convert measured canvas width to Float
            val canvasH = canvasSize.height.toFloat() // Convert measured canvas height to Float
            val bmpAspect = rawBitmap.width.toFloat() / rawBitmap.height.toFloat() // Compute raw bitmap width/height ratio
            val canvasAspect = canvasW / canvasH // Compute available canvas width/height ratio
            if (bmpAspect > canvasAspect) { // Letterbox vertically when bitmap is wider than canvas
                val displayH = canvasW / bmpAspect // Scale displayed height proportionally to full canvas width
                val top = (canvasH - displayH) / 2f // Center vertically inside canvas
                Rect(0f, top, canvasW, top + displayH) // Return vertically centered fitted image Rect
            } else { // Pillarbox horizontally when bitmap is taller/narrower than canvas
                val displayW = canvasH * bmpAspect // Scale displayed width proportionally to full canvas height
                val left = (canvasW - displayW) / 2f // Center horizontally inside canvas
                Rect(left, 0f, left + displayW, canvasH) // Return horizontally centered fitted image Rect
            } // End of aspect ratio fit branch
        } // End of non-zero canvas size branch
    } // End of imageRect remember block

    fun normToCanvas(pt: PointF, rect: Rect): Offset = // Map normalized (0..1) image point into canvas pixel coordinates
        Offset(rect.left + pt.x * rect.width, rect.top + pt.y * rect.height) // Linearly project into fitted imageRect

    val handleRadius = 18.dp // Define 18dp visual and touch base radius for corner handles

    // Active drag target index: 0=TL, 1=TR, 2=BR, 3=BL, 4=TopEdge, 5=RightEdge, 6=BottomEdge, 7=LeftEdge, 8=WholeQuad
    var activeHandle by remember { mutableStateOf<Int?>(null) } // Track which corner, edge, or quad interior is being dragged

    Dialog( // Open full-screen modal Dialog hosting perspective crop workspace
        onDismissRequest = onDismiss, // Invoke onDismiss if user presses system Back button
        properties = DialogProperties(usePlatformDefaultWidth = false) // Expand dialog edge-to-edge across full screen
    ) { // Begin full-screen Dialog content
        Box( // Root container layering raw image + Canvas overlay beneath floating top and bottom glass bars
            modifier = Modifier // Fill entire screen on DarkBrown900 background
                .fillMaxSize() // Occupy full screen viewport
                .background(DarkBrown900) // Paint DarkBrown900 backdrop
        ) { // Begin root crop Box
            Box( // Interactive touch and rendering container keyed on measured imageRect
                modifier = Modifier // Fill screen, observe size, and process low-latency pointer drag events
                    .fillMaxSize() // Expand across full screen
                    .onSizeChanged { canvasSize = it } // Update canvasSize whenever container layout dimensions change
                    .pointerInput(imageRect) { // Restart pointer gesture scope when fitted imageRect dimensions update
                        awaitPointerEventScope { // Enter low-level pointer event loop for 120Hz handle tracking
                            while (true) { // Continuously process touch press, move, and release events
                                val event = awaitPointerEvent() // Suspend until next touch pointer event arrives
                                if (canvasSize.width == 0 || imageRect.width <= 1f) continue // Ignore touches before layout measurement

                                val cW = imageRect.width // Read fitted image pixel width for normalizing drag deltas
                                val cH = imageRect.height // Read fitted image pixel height for normalizing drag deltas
                                val hr = handleRadius.toPx() // Convert 18dp handle radius into pixels
                                val hitTarget = hr * 1.6f // Expand touch hit radius by 1.6x for comfortable finger grabbing

                                val cTL = normToCanvas(pTL, imageRect) // Project current top-left corner onto canvas
                                val cTR = normToCanvas(pTR, imageRect) // Project current top-right corner onto canvas
                                val cBR = normToCanvas(pBR, imageRect) // Project current bottom-right corner onto canvas
                                val cBL = normToCanvas(pBL, imageRect) // Project current bottom-left corner onto canvas

                                val mTop = Offset((cTL.x + cTR.x) / 2f, (cTL.y + cTR.y) / 2f) // Compute top edge midpoint handle
                                val mRight = Offset((cTR.x + cBR.x) / 2f, (cTR.y + cBR.y) / 2f) // Compute right edge midpoint handle
                                val mBottom = Offset((cBR.x + cBL.x) / 2f, (cBR.y + cBL.y) / 2f) // Compute bottom edge midpoint handle
                                val mLeft = Offset((cBL.x + cTL.x) / 2f, (cBL.y + cTL.y) / 2f) // Compute left edge midpoint handle

                                fun hit(pos: Offset, target: Offset) = (pos - target).getDistance() < hitTarget // Check Euclidean hit distance

                                when (event.type) { // Dispatch touch action by pointer event type
                                    PointerEventType.Press -> { // Lock onto nearest corner, edge midpoint, or whole quad on touch down
                                        val pos = event.changes.first().position // Read initial finger press coordinates
                                        activeHandle = when { // Prioritize corner handles first, then edge midpoints, else whole quad
                                            hit(pos, cTL) -> 0 // Grab top-left corner handle
                                            hit(pos, cTR) -> 1 // Grab top-right corner handle
                                            hit(pos, cBR) -> 2 // Grab bottom-right corner handle
                                            hit(pos, cBL) -> 3 // Grab bottom-left corner handle
                                            hit(pos, mTop) -> 4 // Grab top edge midpoint handle
                                            hit(pos, mRight) -> 5 // Grab right edge midpoint handle
                                            hit(pos, mBottom) -> 6 // Grab bottom edge midpoint handle
                                            hit(pos, mLeft) -> 7 // Grab left edge midpoint handle
                                            else -> 8 // Pan entire quadrilateral together
                                        } // End of activeHandle hit-test selection
                                        event.changes.forEach { it.consume() } // Consume press event
                                    } // End of PointerEventType.Press branch
                                    PointerEventType.Move -> { // Translate active handle or edge by normalized finger delta
                                        val change = event.changes.firstOrNull() ?: continue // Read primary pointer change
                                        val delta = change.position - change.previousPosition // Compute pixel movement since previous frame
                                        val dnx = delta.x / cW // Convert horizontal pixel delta to normalized 0..1 image space
                                        val dny = delta.y / cH // Convert vertical pixel delta to normalized 0..1 image space

                                        when (activeHandle) { // Apply normalized delta to locked handle target
                                            0 -> pTL = PointF((pTL.x + dnx).coerceIn(0f, 1f), (pTL.y + dny).coerceIn(0f, 1f)) // Move TL corner
                                            1 -> pTR = PointF((pTR.x + dnx).coerceIn(0f, 1f), (pTR.y + dny).coerceIn(0f, 1f)) // Move TR corner
                                            2 -> pBR = PointF((pBR.x + dnx).coerceIn(0f, 1f), (pBR.y + dny).coerceIn(0f, 1f)) // Move BR corner
                                            3 -> pBL = PointF((pBL.x + dnx).coerceIn(0f, 1f), (pBL.y + dny).coerceIn(0f, 1f)) // Move BL corner
                                            4 -> { // Shift entire top edge vertically
                                                pTL = PointF(pTL.x, (pTL.y + dny).coerceIn(0f, 1f)) // Shift TL vertically
                                                pTR = PointF(pTR.x, (pTR.y + dny).coerceIn(0f, 1f)) // Shift TR vertically
                                            } // End of Top Edge drag
                                            5 -> { // Shift entire right edge horizontally
                                                pTR = PointF((pTR.x + dnx).coerceIn(0f, 1f), pTR.y) // Shift TR horizontally
                                                pBR = PointF((pBR.x + dnx).coerceIn(0f, 1f), pBR.y) // Shift BR horizontally
                                            } // End of Right Edge drag
                                            6 -> { // Shift entire bottom edge vertically
                                                pBL = PointF(pBL.x, (pBL.y + dny).coerceIn(0f, 1f)) // Shift BL vertically
                                                pBR = PointF(pBR.x, (pBR.y + dny).coerceIn(0f, 1f)) // Shift BR vertically
                                            } // End of Bottom Edge drag
                                            7 -> { // Shift entire left edge horizontally
                                                pTL = PointF((pTL.x + dnx).coerceIn(0f, 1f), pTL.y) // Shift TL horizontally
                                                pBL = PointF((pBL.x + dnx).coerceIn(0f, 1f), pBL.y) // Shift BL horizontally
                                            } // End of Left Edge drag
                                            8 -> { // Translate all 4 vertices together without deforming quad shape
                                                val shiftX = dnx.coerceIn(-minOf(pTL.x, pBL.x), minOf(1f - pTR.x, 1f - pBR.x)) // Clamp X translation inside image
                                                val shiftY = dny.coerceIn(-minOf(pTL.y, pTR.y), minOf(1f - pBL.y, 1f - pBR.y)) // Clamp Y translation inside image

                                                pTL = PointF((pTL.x + shiftX).coerceIn(0f, 1f), (pTL.y + shiftY).coerceIn(0f, 1f)) // Translate TL vertex
                                                pTR = PointF((pTR.x + shiftX).coerceIn(0f, 1f), (pTR.y + shiftY).coerceIn(0f, 1f)) // Translate TR vertex
                                                pBR = PointF((pBR.x + shiftX).coerceIn(0f, 1f), (pBR.y + shiftY).coerceIn(0f, 1f)) // Translate BR vertex
                                                pBL = PointF((pBL.x + shiftX).coerceIn(0f, 1f), (pBL.y + shiftY).coerceIn(0f, 1f)) // Translate BL vertex
                                            } // End of Whole Quad translation
                                        } // End of activeHandle movement branch
                                        change.consume() // Consume move event for smooth 120Hz redraws
                                    } // End of PointerEventType.Move branch
                                    PointerEventType.Release -> { // Release active handle lock when finger lifts
                                        activeHandle = null // Clear active handle index
                                        event.changes.forEach { it.consume() } // Consume release event
                                    } // End of PointerEventType.Release branch
                                    else -> {} // Ignore non-drag pointer events
                                } // End of event.type when block
                            } // End of pointer event loop
                        } // End of awaitPointerEventScope
                    } // End of pointerInput modifier
            ) { // Begin crop workspace Box content
                // Background uncropped raw camera image using memoized rawImageBitmap
                Image( // Render full raw camera image fitted inside workspace
                    bitmap = rawImageBitmap, // Bind memoized Compose ImageBitmap
                    contentDescription = "Raw Crop Image", // Provide accessibility description
                    modifier = Modifier.fillMaxSize(), // Fill crop container
                    contentScale = ContentScale.Fit // Match imageRect aspect-ratio fitting math exactly
                ) // End of background raw Image

                // Zero-allocation 120Hz crop handles, perspective rule-of-thirds grid, and quadrilateral overlay
                Canvas(modifier = Modifier.fillMaxSize()) { // Draw interactive quadrilateral overlay directly onto GPU Canvas
                    if (imageRect.width <= 1f) return@Canvas // Skip drawing prior to layout size measurement

                    val cTL = normToCanvas(pTL, imageRect) // Map current normalized TL to canvas Offset
                    val cTR = normToCanvas(pTR, imageRect) // Map current normalized TR to canvas Offset
                    val cBR = normToCanvas(pBR, imageRect) // Map current normalized BR to canvas Offset
                    val cBL = normToCanvas(pBL, imageRect) // Map current normalized BL to canvas Offset

                    // Rebuild quadrilateral border in pre-allocated reusableQuadPath (zero heap allocation per frame)
                    reusableQuadPath.reset() // Reset cached Path geometry before populating current vertices
                    reusableQuadPath.moveTo(cTL.x, cTL.y) // Move path cursor to top-left corner
                    reusableQuadPath.lineTo(cTR.x, cTR.y) // Add top edge segment to top-right corner
                    reusableQuadPath.lineTo(cBR.x, cBR.y) // Add right edge segment to bottom-right corner
                    reusableQuadPath.lineTo(cBL.x, cBL.y) // Add bottom edge segment to bottom-left corner
                    reusableQuadPath.close() // Close left edge segment back to top-left corner

                    // Draw semi-transparent dark scrim across fitted image bounds
                    drawRect( // Dim area outside and around document selection
                        color = Color.Black.copy(alpha = 0.55f), // Use 55% black scrim
                        topLeft = Offset(imageRect.left, imageRect.top), // Align scrim with top-left of fitted image
                        size = Size(imageRect.width, imageRect.height) // Match scrim dimensions to fitted image
                    ) // End of scrim drawRect

                    // Illuminate selected quadrilateral interior subtly
                    drawPath( // Brighten interior of selected document quad
                        path = reusableQuadPath, // Reuse zero-allocation quadrilateral path
                        color = Color.White.copy(alpha = 0.12f) // Fill with 12% luminous white tint
                    ) // End of interior highlight drawPath

                    // Draw crisp caramel quadrilateral border lines
                    val borderStrokePx = 2.5.dp.toPx() // Compute 2.5dp border thickness in pixels
                    drawLine(CaramelAccent, cTL, cTR, strokeWidth = borderStrokePx) // Draw top caramel border edge
                    drawLine(CaramelAccent, cTR, cBR, strokeWidth = borderStrokePx) // Draw right caramel border edge
                    drawLine(CaramelAccent, cBR, cBL, strokeWidth = borderStrokePx) // Draw bottom caramel border edge
                    drawLine(CaramelAccent, cBL, cTL, strokeWidth = borderStrokePx) // Draw left caramel border edge

                    // Draw perspective-interpolated rule-of-thirds alignment grid inside quadrilateral
                    val gridColor = Color.White.copy(alpha = 0.25f) // Tint grid lines 25% translucent white
                    val gridStroke = 1.dp.toPx() // Set 1dp hairline grid stroke width

                    for (i in 1..2) { // Draw 1/3 and 2/3 subdivision lines along both axes
                        val f = i / 3f // Compute fractional interpolation factor (0.333f and 0.667f)
                        val topPt = Offset(cTL.x + (cTR.x - cTL.x) * f, cTL.y + (cTR.y - cTL.y) * f) // Interpolate point on top edge
                        val botPt = Offset(cBL.x + (cBR.x - cBL.x) * f, cBL.y + (cBR.y - cBL.y) * f) // Interpolate point on bottom edge
                        drawLine(gridColor, topPt, botPt, strokeWidth = gridStroke) // Draw perspective vertical third line

                        val leftPt = Offset(cTL.x + (cBL.x - cTL.x) * f, cTL.y + (cBL.y - cTL.y) * f) // Interpolate point on left edge
                        val rightPt = Offset(cTR.x + (cBR.x - cTR.x) * f, cTR.y + (cBR.y - cTR.y) * f) // Interpolate point on right edge
                        drawLine(gridColor, leftPt, rightPt, strokeWidth = gridStroke) // Draw perspective horizontal third line
                    } // End of rule-of-thirds loop

                    // Draw 4 edge-midpoint handles without allocating temporary Lists
                    val mTop = Offset((cTL.x + cTR.x) / 2f, (cTL.y + cTR.y) / 2f) // Compute top midpoint Offset
                    val mRight = Offset((cTR.x + cBR.x) / 2f, (cTR.y + cBR.y) / 2f) // Compute right midpoint Offset
                    val mBottom = Offset((cBR.x + cBL.x) / 2f, (cBR.y + cBL.y) / 2f) // Compute bottom midpoint Offset
                    val mLeft = Offset((cBL.x + cTL.x) / 2f, (cBL.y + cTL.y) / 2f) // Compute left midpoint Offset
                    val edgeMidHr = handleRadius.toPx() * 0.6f // Size midpoint handles to 60% of corner handle radius
                    val midStroke = Stroke(width = 1.5.dp.toPx()) // Pre-compute 1.5dp white ring Stroke

                    fun drawMidpointHandle(mid: Offset) { // Helper drawing one edge-midpoint handle with zero list allocation
                        drawCircle(color = CaramelAccent, radius = edgeMidHr, center = mid) // Fill midpoint circle caramel
                        drawCircle(color = Color.White, radius = edgeMidHr, center = mid, style = midStroke) // Outline midpoint circle white
                    } // End of drawMidpointHandle helper

                    drawMidpointHandle(mTop) // Draw top edge midpoint handle
                    drawMidpointHandle(mRight) // Draw right edge midpoint handle
                    drawMidpointHandle(mBottom) // Draw bottom edge midpoint handle
                    drawMidpointHandle(mLeft) // Draw left edge midpoint handle

                    // Draw 4 draggable corner handles without allocating temporary Lists
                    val hr = handleRadius.toPx() // Compute full corner handle radius in pixels
                    val cornerRingStroke = Stroke(width = 2.5.dp.toPx()) // Pre-compute 2.5dp white outer ring Stroke
                    val innerCoreRadius = hr * 0.35f // Compute dark brown bullseye center dot radius

                    fun drawCornerHandle(corner: Offset) { // Helper drawing one 3-ring corner handle with zero list allocation
                        drawCircle(color = CaramelAccent, radius = hr, center = corner) // Draw caramel outer fill disc
                        drawCircle(color = Color.White, radius = hr, center = corner, style = cornerRingStroke) // Draw crisp white ring border
                        drawCircle(color = DarkBrown900, radius = innerCoreRadius, center = corner) // Draw precision dark center bullseye
                    } // End of drawCornerHandle helper

                    drawCornerHandle(cTL) // Draw top-left corner handle
                    drawCornerHandle(cTR) // Draw top-right corner handle
                    drawCornerHandle(cBR) // Draw bottom-right corner handle
                    drawCornerHandle(cBL) // Draw bottom-left corner handle
                } // End of zero-allocation crop Canvas
            } // End of interactive crop workspace Box

            // Floating Top Instructions Bar with Dark Brown Glass finish and async OpenCV Auto-Detect button
            Surface( // Render frosted dark-brown glass header bar at top of crop dialog
                modifier = Modifier // Align to top center with 16dp margins
                    .align(Alignment.TopCenter) // Pin bar to top center
                    .fillMaxWidth() // Span available width
                    .padding(top = 16.dp, start = 16.dp, end = 16.dp), // Inset bar 16dp from top and side edges
                shape = RoundedCornerShape(16.dp), // Round header bar corners to 16dp
                color = DarkGlassBarBg, // Fill bar with translucent dark glass color
                border = BorderStroke(1.dp, GlassBorder) // Frame bar with 1dp glass border
            ) { // Begin top header Surface
                Row( // Place crop instructions on left and asynchronous Auto-Detect button on right
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), // Pad header bar contents
                    horizontalArrangement = Arrangement.SpaceBetween, // Push instructions and button apart
                    verticalAlignment = Alignment.CenterVertically // Center vertically
                ) { // Begin top header Row
                    Column { // Stack crop dialog title above drag instruction caption
                        Text( // Render crop dialog title
                            text = "✂  Adjust Page Crop", // Display scissors icon and title
                            color = WarmOffWhite, // Tint title warm off-white
                            fontWeight = FontWeight.Bold, // Render title in bold
                            fontSize = 15.sp // Set 15sp title font size
                        ) // End of crop title Text
                        Text( // Render drag helper subtitle
                            text = "Drag corners or edges to align with paper", // Explain handle interaction
                            color = WarmMutedWhite, // Tint subtitle in warm muted white
                            fontSize = 11.sp // Set 11sp subtitle font size
                        ) // End of crop subtitle Text
                    } // End of instructions Column

                    // Asynchronous OpenCV Auto-Detect Edges Button running on Dispatchers.Default
                    TextButton( // Trigger background Canny + polygon document corner detection
                        enabled = !isDetectingCorners, // Disable button while background detection is running
                        onClick = { // Run OpenCV corner detection off the main UI thread
                            dialogScope.launch { // Launch coroutine tied to crop dialog composition
                                isDetectingCorners = true // Mark corner detection active
                                try { // Guard background OpenCV contour analysis
                                    val detected = withContext(Dispatchers.Default) { // Offload Canny/contour detection to CPU thread pool
                                        imageProcessor.detectDocumentCorners(rawBitmap) // Detect normalized [TL, TR, BR, BL] corners
                                    } // End of background detection block
                                    if (detected != null && detected.size == 4) { // Snap handles when a valid 4-corner document polygon is found
                                        pTL = detected[0] // Snap top-left corner handle
                                        pTR = detected[1] // Snap top-right corner handle
                                        pBR = detected[2] // Snap bottom-right corner handle
                                        pBL = detected[3] // Snap bottom-left corner handle
                                    } // End of valid detection check
                                } finally { // Always re-enable Auto-Detect button
                                    isDetectingCorners = false // Reset active detection flag
                                } // End of try-finally block
                            } // End of Auto-Detect coroutine
                        } // End of Auto-Detect onClick lambda
                    ) { // Begin Auto-Detect TextButton content
                        Text( // Display live button label
                            text = if (isDetectingCorners) "Detecting..." else "Auto-Detect", // Indicate active background detection
                            color = CaramelAccent, // Tint label in caramel accent
                            fontWeight = FontWeight.Bold, // Render label in bold
                            fontSize = 12.sp // Set 12sp font size
                        ) // End of Auto-Detect label Text
                    } // End of Auto-Detect TextButton
                } // End of top header Row
            } // End of top header Surface

            // Bottom Cancel and Apply Crop action buttons
            Row( // Place Cancel and Apply Crop buttons side by side along bottom edge
                modifier = Modifier // Align to bottom center with generous touch margins
                    .align(Alignment.BottomCenter) // Pin button row to bottom center
                    .fillMaxWidth() // Span full width
                    .padding(horizontal = 24.dp, vertical = 28.dp), // Inset buttons 24dp horizontally and 28dp vertically
                horizontalArrangement = Arrangement.spacedBy(16.dp) // Space Cancel and Apply Crop 16dp apart
            ) { // Begin bottom actions Row
                OutlinedButton( // Render glass-outlined Cancel button discarding handle changes
                    onClick = onDismiss, // Close dialog without modifying crop
                    modifier = Modifier.weight(1f), // Share 50% width
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite), // Tint label warm off-white
                    border = BorderStroke(1.dp, GlassBorderSpecular) // Draw specular glass border
                ) { // Begin Cancel button content
                    Text("Cancel") // Display Cancel label
                } // End of Cancel OutlinedButton

                Button( // Render primary caramel Apply Crop button confirming adjusted quadrilateral
                    onClick = { // Pass ordered normalized corners back to review screen
                        onCropConfirmed(listOf(pTL, pTR, pBR, pBL)) // Confirm adjusted [TL, TR, BR, BL] corners
                    }, // End of Apply Crop click handler
                    modifier = Modifier.weight(1f), // Share 50% width
                    colors = ButtonDefaults.buttonColors(containerColor = CaramelAccent, contentColor = DarkBrown900) // Style caramel CTA
                ) { // Begin Apply Crop button content
                    Text("Apply Crop", fontWeight = FontWeight.Bold) // Display bold Apply Crop label
                } // End of Apply Crop Button
            } // End of bottom actions Row
        } // End of root crop Box
    } // End of full-screen modal Dialog
} // End of PerspectiveCropDialog composable
