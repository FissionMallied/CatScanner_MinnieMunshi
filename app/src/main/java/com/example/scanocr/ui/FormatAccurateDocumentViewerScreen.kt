package com.example.scanocr.ui // Declare UI package for ScanOCR document viewing and review screens

import android.content.ClipData // Wrap copied OCR document text for the Android system clipboard
import android.content.ClipboardManager // Access Android system clipboard service for one-tap text copy
import android.content.Context // Provide system service constants and intent launching capabilities
import android.content.Intent // Construct VIEW and SEND intents for opening and sharing PDF/DOCX files
import android.graphics.Bitmap // Represent enhanced scanned page bitmaps in memory
import android.widget.Toast // Display brief user feedback messages for copy, open, share, and AI refine actions
import androidx.compose.foundation.BorderStroke // Draw borders around frosted glass bars, paper cards, and badges
import androidx.compose.foundation.Image // Render scanned page ImageBitmap inside comparison and image sheets
import androidx.compose.foundation.background // Fill dark brown backgrounds and rounded button containers
import androidx.compose.foundation.border // Outline share icon button with translucent glass border
import androidx.compose.foundation.clickable // Handle taps on view mode pills
import androidx.compose.foundation.layout.* // Provide Column, Row, Box, Spacer, weight, padding, and size modifiers
import androidx.compose.foundation.rememberScrollState // Persist vertical scroll state for reconstructed paper document sheets
import androidx.compose.foundation.shape.RoundedCornerShape // Shape paper sheets, bars, buttons, and pills with rounded corners
import androidx.compose.foundation.verticalScroll // Enable smooth vertical scrolling across multi-paragraph OCR pages
import androidx.compose.material3.* // Provide Material 3 Scaffold, TopAppBar, Card, Surface, Button, and Text components
import androidx.compose.runtime.* // Provide Composable state, remember memoization, and coroutine scope utilities
import androidx.compose.ui.Alignment // Align toolbar items, pills, and centered placeholders
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip view mode pills for bounded touch ripples
import androidx.compose.ui.draw.shadow // Cast realistic elevation shadow beneath reconstructed paper cards
import androidx.compose.ui.graphics.Color // Specify paper sheet, heading blue, PDF red, DOCX blue, and ink colors
import androidx.compose.ui.graphics.asImageBitmap // Wrap Android Bitmap as a Compose ImageBitmap
import androidx.compose.ui.layout.ContentScale // Fit scanned page aspect ratio cleanly inside viewer card
import androidx.compose.ui.platform.LocalContext // Retrieve current Android Context inside Compose
import androidx.compose.ui.res.painterResource // Load vector drawable icons from app resources
import androidx.compose.ui.semantics.contentDescription // Provide TalkBack labels for glyph-only stepper buttons
import androidx.compose.ui.semantics.semantics // Attach semantics to icon buttons
import androidx.compose.ui.text.font.FontWeight // Configure Bold, ExtraBold, SemiBold, Medium, and Normal font weights
import androidx.compose.ui.text.style.TextAlign // Align reconstructed headings and paragraphs (Start, Center, End, Justify)
import androidx.compose.ui.unit.Dp // Represent pre-computed vertical spacing gaps in density-independent pixels
import androidx.compose.ui.unit.dp // Construct Dp dimensions for padding, elevation, and gaps
import androidx.compose.ui.unit.sp // Construct Sp font sizes and line heights
import androidx.core.content.FileProvider // Generate secure content:// URIs for sharing and opening saved files
import com.example.scanocr.R // Reference vector icon drawable IDs packaged in ScanOCR
import com.example.scanocr.ai.AiModelManager // Access active AI engine mode and on-device text refinement service
import com.example.scanocr.ai.ProcessingEngine // Enum distinguishing AI vs ML Kit processing modes
import com.example.scanocr.data.OcrBlockData // Spatial OCR block model holding lines, bounding box, alignment, and font size
import com.example.scanocr.data.ScannedPageData // Per-page scan model containing bitmap, OCR text, blocks, and language
import com.example.scanocr.data.TextAlignmentType // Enum specifying LEFT, CENTER, RIGHT, or JUSTIFY block alignment
import com.example.scanocr.ui.theme.* // Import dark brown, caramel accent, and frosted glass theme palette
import kotlinx.coroutines.Dispatchers // Offload AI text refinement onto background Default CPU thread pool
import kotlinx.coroutines.launch // Launch asynchronous coroutine for on-device AI text refinement
import kotlinx.coroutines.withContext // Switch coroutine context during AI inference
import java.io.File // Reference saved PDF and DOCX files in Documents/ScanOCR
import java.text.Normalizer // Normalize Indic/Devanagari and Latin Unicode codepoints to canonical NFC form
import kotlin.math.abs // Compute horizontal center distance between candidate multi-column blocks

private val LANG_PAREN_REGEX = Regex("\\s*\\(.*\\)") // Pre-compiled regex stripping parenthetical engine suffix from language badge

enum class DocumentViewMode { // Define available visual inspection modes in the post-save document viewer
    FORMAT_ACCURATE, // Show reconstructed digital paper sheet with headings, columns, and alignments
    SCANNED_IMAGE, // Show full enhanced scanned page photograph
    SPLIT_COMPARE // Show top-and-bottom split comparison of scanned image and digital copy
} // End of DocumentViewMode enum

private sealed interface SegmentedLayoutItem { // Represent a memoized single-column or two-column row in the digital sheet
    val gapDp: Dp // Vertical spacing gap above this layout row in Dp

    data class Single( // Represent a standalone full-width or single-column OCR block row
        val block: OcrBlockData, // OCR block rendered across the row
        override val gapDp: Dp // Vertical spacing gap preceding this block
    ) : SegmentedLayoutItem // Implement SegmentedLayoutItem

    data class TwoColumn( // Represent two horizontally parallel OCR blocks rendered side-by-side
        val leftBlock: OcrBlockData, // OCR block positioned in the left column
        val rightBlock: OcrBlockData, // OCR block positioned in the right column
        override val gapDp: Dp // Vertical spacing gap preceding this two-column row
    ) : SegmentedLayoutItem // Implement SegmentedLayoutItem
} // End of SegmentedLayoutItem sealed interface

/**
 * FormatAccurateDocumentViewerScreen displays a spatially and format-accurate copy of the
 * scanned document after saving both PDF and DOCX files.
 *
 * It visualizes the reconstructed multi-column layout, headings, alignments, and vertical
 * spacing alongside the enhanced scanned image, and allows opening, copying, or sharing.
 */
@OptIn(ExperimentalMaterial3Api::class) // Opt into ExperimentalMaterial3Api for Material 3 TopAppBar
@Composable // Mark function as a Jetpack Compose UI screen component
fun FormatAccurateDocumentViewerScreen( // Define post-save format-accurate document viewer screen
    documentName: String, // Display name of the saved document
    pdfFile: File?, // Saved searchable PDF file reference in Documents/ScanOCR (if generated)
    docxFile: File?, // Saved formatted Word .docx file reference in Documents/ScanOCR (if generated)
    pages: List<ScannedPageData>, // List of scanned pages with bitmaps and spatial OCR blocks
    onBackToCamera: () -> Unit, // Callback navigating back to the live camera scanner
    onOpenGallery: () -> Unit // Callback navigating to the saved documents gallery screen
) { // Begin FormatAccurateDocumentViewerScreen composable body
    val context = LocalContext.current // Obtain Android Context for clipboard, intents, and Toasts
    val coroutineScope = rememberCoroutineScope() // Create coroutine scope for AI text refinement tasks
    val aiModelManager = remember { AiModelManager.getInstance(context) } // Obtain singleton AI model manager instance
    val engineMode by aiModelManager.engineMode.collectAsState() // Observe active AI vs ML Kit processing engine state

    var viewMode by remember { mutableStateOf(DocumentViewMode.FORMAT_ACCURATE) } // Track selected viewer tab mode
    var currentPageIndex by remember { mutableIntStateOf(0) } // Track 0-based index of currently displayed page
    val validPageIndex = if (pages.isEmpty()) 0 else currentPageIndex.coerceIn(0, pages.size - 1) // Clamp page index safely within bounds
    val currentPage = pages.getOrNull(validPageIndex) // Retrieve active ScannedPageData or null if list is empty
    val viewerBitmap by produceState<Bitmap?>(initialValue = currentPage?.bitmap, currentPage?.bitmap, currentPage?.imagePath) { // Lazily decode disk-streamed (> 12-page PDF) pages
        val inMemory = currentPage?.bitmap
        val path = currentPage?.imagePath
        value = when {
            inMemory != null -> inMemory
            !path.isNullOrBlank() -> withContext(Dispatchers.IO) { try { android.graphics.BitmapFactory.decodeFile(path) } catch (_: Throwable) { null } }
            else -> null
        }
    }

    var isAiRefining by remember { mutableStateOf(false) } // Track whether on-device AI refinement is running
    var aiRefinedText by remember(validPageIndex) { mutableStateOf<String?>(null) } // Store AI-refined text scoped per page index

    fun copyTextToClipboard(text: String) { // Copy extracted or AI-refined page text into system clipboard
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager // Obtain system ClipboardManager
        val clip = ClipData.newPlainText("Scanned Document Text", text) // Package plain-text ClipData payload
        clipboard.setPrimaryClip(clip) // Write ClipData onto primary clipboard
        Toast.makeText(context, "Text copied to clipboard!", Toast.LENGTH_SHORT).show() // Confirm copy action to user
    } // End of copyTextToClipboard helper

    fun openFile(file: File?) { // Open saved PDF or DOCX file in an external viewer application
        if (file == null || !file.exists()) { // Guard against missing or deleted output files
            Toast.makeText(context, "File not available", Toast.LENGTH_SHORT).show() // Alert user that file is unavailable
            return // Abort open action
        } // End of file existence check
        try { // Guard FileProvider URI generation and Activity launch
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file) // Generate content:// URI via FileProvider
            val mimeType = if (file.extension.equals("docx", ignoreCase = true)) { // Determine MIME type from file extension
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" // Use official OOXML Word MIME type
            } else { // Default to PDF MIME type
                "application/pdf" // Use standard PDF MIME type
            } // End of MIME type resolution
            val intent = Intent(Intent.ACTION_VIEW).apply { // Build ACTION_VIEW intent to launch external document viewer
                setDataAndType(uri, mimeType) // Attach FileProvider URI and resolved MIME type
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read permission to target viewer app
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) // Launch external viewer in a new task
            } // End of ACTION_VIEW intent configuration
            context.startActivity(intent) // Start external document viewer activity
        } catch (_: Exception) { // Handle missing PDF/DOCX viewer apps gracefully
            Toast.makeText(context, "No app found to open ${file.extension.uppercase()} file", Toast.LENGTH_SHORT).show() // Notify user no viewer app is installed
        } // End of try-catch block
    } // End of openFile helper

    fun shareFile(file: File?) { // Share saved PDF or DOCX file through the Android system share sheet
        if (file == null || !file.exists()) { // Guard against missing or deleted output files
            Toast.makeText(context, "File not available", Toast.LENGTH_SHORT).show() // Alert user that file is unavailable
            return // Abort share action
        } // End of file existence check
        try { // Guard FileProvider URI creation and chooser launch
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file) // Generate shareable content:// URI
            val mimeType = if (file.extension.equals("docx", ignoreCase = true)) { // Determine MIME type from file extension
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" // Use OOXML Word MIME type
            } else { // Default to PDF MIME type
                "application/pdf" // Use standard PDF MIME type
            } // End of MIME type resolution
            val intent = Intent(Intent.ACTION_SEND).apply { // Build ACTION_SEND share intent
                type = mimeType // Specify attachment MIME type
                putExtra(Intent.EXTRA_STREAM, uri) // Attach FileProvider URI stream
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) // Grant temporary read access to receiving app
            } // End of share intent configuration
            context.startActivity(Intent.createChooser(intent, "Share ${file.name}")) // Present Android share sheet chooser
        } catch (_: Exception) { // Handle unexpected share failures gracefully
            Toast.makeText(context, "Failed to share file", Toast.LENGTH_SHORT).show() // Notify user of share failure
        } // End of try-catch block
    } // End of shareFile helper

    Scaffold( // Provide top app bar, bottom action bar, and main viewer body layout
        topBar = { // Render dark brown TopAppBar showing document title, storage path, and navigation actions
            TopAppBar( // Build Material 3 top bar
                title = { // Render two-line title block with document name and format badge
                    Column { // Stack document title above save path row
                        Text( // Display saved document title
                            text = documentName.ifBlank { "Scanned Document" }, // Fall back to default title if blank
                            style = MaterialTheme.typography.titleMedium, // Apply medium title typography
                            fontWeight = FontWeight.Bold, // Render document name in bold
                            color = WarmOffWhite, // Tint title in high-contrast warm off-white
                            maxLines = 1 // Keep title on a single line
                        ) // End of document title Text
                        Row( // Display destination folder path alongside PDF & DOCX badge
                            horizontalArrangement = Arrangement.spacedBy(6.dp), // Separate path label and badge by 6dp
                            verticalAlignment = Alignment.CenterVertically // Align path text and badge vertically
                        ) { // Begin subtitle Row
                            Text( // Show public Documents subfolder location
                                text = "Saved in Documents/ScanOCR", // Indicate exact save folder
                                style = MaterialTheme.typography.labelSmall, // Use compact labelSmall typography
                                color = WarmMutedWhite // Tint path subtitle in muted warm white
                            ) // End of save folder Text
                            if (pdfFile != null && docxFile != null) { // Show dual-format pill when both PDF and DOCX exist
                                Surface( // Render caramel-accented "PDF & DOCX" badge
                                    shape = RoundedCornerShape(4.dp), // Round badge corners to 4dp
                                    color = CaramelAccent.copy(alpha = 0.2f), // Fill badge with translucent caramel tint
                                    border = BorderStroke(0.5.dp, CaramelAccent.copy(alpha = 0.6f)) // Outline badge with thin caramel border
                                ) { // Begin dual-format badge Surface
                                    Text( // Render "PDF & DOCX" badge text
                                        text = "PDF & DOCX", // Display dual-format indicator text
                                        color = CaramelAccent, // Tint badge text in caramel accent
                                        fontSize = 10.sp, // Use compact 10sp badge font size
                                        fontWeight = FontWeight.Bold, // Bolden badge text
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp) // Apply tight badge padding
                                    ) // End of badge Text
                                } // End of dual-format badge Surface
                            } // End of dual-format badge conditional
                        } // End of subtitle Row
                    } // End of title Column
                }, // End of TopAppBar title slot
                navigationIcon = { // Render back arrow button returning to camera scanner
                    IconButton(onClick = onBackToCamera) { // Invoke onBackToCamera when tapped
                        Icon( // Display back arrow vector drawable
                            painter = painterResource(R.drawable.ic_arrow_back), // Load back arrow icon
                            contentDescription = "Back to Camera", // Provide accessibility label
                            tint = WarmOffWhite // Tint icon warm off-white
                        ) // End of back arrow Icon
                    } // End of navigation IconButton
                }, // End of navigationIcon slot
                actions = { // Render trailing gallery shortcut button
                    IconButton(onClick = onOpenGallery) { // Navigate to saved documents gallery when tapped
                        Icon( // Display gallery folder vector drawable
                            painter = painterResource(R.drawable.ic_gallery), // Load gallery icon
                            contentDescription = "Saved Documents", // Provide accessibility label
                            tint = CaramelAccent // Highlight gallery shortcut in caramel accent
                        ) // End of gallery Icon
                    } // End of gallery IconButton
                }, // End of TopAppBar actions slot
                colors = TopAppBarDefaults.topAppBarColors( // Apply dark brown theme colors to TopAppBar
                    containerColor = DarkBrown900, // Match bar background to DarkBrown900
                    titleContentColor = WarmOffWhite // Set default title text color to WarmOffWhite
                ) // End of TopAppBar colors configuration
            ) // End of TopAppBar
        }, // End of Scaffold topBar slot
        bottomBar = { // Render frosted dark-brown glass bottom bar with Open PDF, Open DOCX, Copy, and Share actions
            Surface( // Draw bottom glass bar container
                modifier = Modifier.fillMaxWidth(), // Stretch bar across full screen width
                color = DarkGlassBarBg, // Fill bar with translucent dark glass background
                border = BorderStroke(1.dp, GlassBorder) // Frame bar with 1dp glass border
            ) { // Begin bottom bar Surface
                Row( // Arrange bottom action controls horizontally
                    modifier = Modifier // Apply full width and inner bar padding
                        .fillMaxWidth() // Span full bottom bar width
                        .padding(horizontal = 14.dp, vertical = 10.dp), // Pad bar horizontally by 14dp and vertically by 10dp
                    horizontalArrangement = Arrangement.spacedBy(8.dp), // Space action buttons 8dp apart
                    verticalAlignment = Alignment.CenterVertically // Center buttons vertically
                ) { // Begin bottom actions Row
                    if (pdfFile != null) { // Display red Open PDF button when PDF output file is present
                        Button( // Render primary button launching external PDF viewer
                            onClick = { openFile(pdfFile) }, // Open saved PDF file on tap
                            modifier = Modifier.weight(1f), // Share horizontal width evenly with sibling buttons
                            shape = RoundedCornerShape(10.dp), // Round button corners to 10dp
                            colors = ButtonDefaults.buttonColors( // Style button in Adobe PDF crimson red
                                containerColor = Color(0xFFC62828), // Set red container fill
                                contentColor = Color.White // Contrast icon and text in pure white
                            ), // End of PDF button colors
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp) // Apply compact button padding
                        ) { // Begin Open PDF button content
                            Icon( // Display PDF document icon
                                painter = painterResource(R.drawable.ic_picture_as_pdf), // Load PDF vector icon
                                contentDescription = null, // Decorative icon beside explicit button text
                                modifier = Modifier.size(16.dp) // Size icon to 16dp
                            ) // End of PDF Icon
                            Spacer(modifier = Modifier.width(4.dp)) // Insert 4dp gap between icon and label
                            Text("Open PDF", fontSize = 12.sp, fontWeight = FontWeight.Bold) // Render Open PDF label
                        } // End of Open PDF Button
                    } // End of pdfFile button conditional

                    if (docxFile != null) { // Display blue Open DOCX button when Word output file is present
                        Button( // Render primary button launching external Word .docx viewer
                            onClick = { openFile(docxFile) }, // Open saved DOCX file on tap
                            modifier = Modifier.weight(1f), // Share horizontal width evenly with sibling buttons
                            shape = RoundedCornerShape(10.dp), // Round button corners to 10dp
                            colors = ButtonDefaults.buttonColors( // Style button in Microsoft Word royal blue
                                containerColor = Color(0xFF1565C0), // Set Word blue container fill
                                contentColor = Color.White // Contrast label in pure white
                            ), // End of DOCX button colors
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp) // Apply compact button padding
                        ) { // Begin Open DOCX button content
                            Text("W", fontSize = 14.sp, fontWeight = FontWeight.ExtraBold) // Render bold Word "W" monogram
                            Spacer(modifier = Modifier.width(4.dp)) // Insert 4dp gap before label
                            Text("Open DOCX", fontSize = 12.sp, fontWeight = FontWeight.Bold) // Render Open DOCX label
                        } // End of Open DOCX Button
                    } // End of docxFile button conditional

                    OutlinedButton( // Render glass-bordered Copy button for copying active page OCR text
                        onClick = { // Copy AI-refined or raw OCR text of current page to clipboard
                            val fullText = aiRefinedText ?: currentPage?.ocrText ?: "" // Prefer refined text over raw OCR text
                            if (fullText.isNotBlank()) { // Copy only when non-blank text exists
                                copyTextToClipboard(fullText) // Write text to system clipboard
                            } else { // Inform user when current page contains no recognized text
                                Toast.makeText(context, "No text to copy", Toast.LENGTH_SHORT).show() // Show empty-text Toast
                            } // End of non-blank text check
                        }, // End of Copy click handler
                        modifier = Modifier.weight(0.9f), // Allocate slightly narrower proportional width to Copy button
                        shape = RoundedCornerShape(10.dp), // Round button corners to 10dp
                        border = BorderStroke(1.dp, GlassBorderSpecular), // Draw specular glass border
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite), // Tint text warm off-white
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp) // Apply compact button padding
                    ) { // Begin Copy button content
                        Text("⧉", fontSize = 14.sp, fontWeight = FontWeight.Bold) // Render copy glyph symbol
                        Spacer(modifier = Modifier.width(4.dp)) // Insert 4dp gap before Copy label
                        Text("Copy", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) // Render Copy button label
                    } // End of Copy OutlinedButton

                    IconButton( // Render compact square glass button to share DOCX or PDF file
                        onClick = { shareFile(docxFile ?: pdfFile) }, // Share DOCX if available, otherwise share PDF
                        modifier = Modifier // Size and style share button as a 40dp glass tile
                            .size(40.dp) // Set square 40x40 dp dimensions
                            .background(DarkGlassCardBg, RoundedCornerShape(10.dp)) // Fill with dark glass card background
                            .border(BorderStroke(1.dp, GlassBorder), RoundedCornerShape(10.dp)) // Outline with 1dp glass border
                    ) { // Begin Share IconButton content
                        Icon( // Render share vector icon
                            painter = painterResource(R.drawable.ic_share), // Load share drawable resource
                            contentDescription = "Share", // Provide accessibility description
                            tint = CaramelAccent, // Tint share icon in caramel accent
                            modifier = Modifier.size(18.dp) // Size share icon to 18dp
                        ) // End of Share Icon
                    } // End of Share IconButton
                } // End of bottom actions Row
            } // End of bottom bar Surface
        } // End of Scaffold bottomBar slot
    ) { padding -> // Receive inner Scaffold content padding values
        Column( // Stack view-mode segmented bar, metadata strip, and active viewer pane vertically
            modifier = Modifier // Fill screen within Scaffold insets on DarkBrown900 background
                .fillMaxSize() // Occupy entire available viewport
                .padding(padding) // Respect TopAppBar and bottomBar insets
                .background(DarkBrown900) // Paint deep DarkBrown900 backdrop
        ) { // Begin main body Column
            // 1. Segmented View Mode Switcher Pills (Format-Accurate Copy | Scanned Image | Compare)
            Surface( // Render frosted glass container housing the 3 view mode pills
                modifier = Modifier // Expand across width with horizontal and vertical margins
                    .fillMaxWidth() // Fill parent column width
                    .padding(horizontal = 14.dp, vertical = 6.dp), // Pad switcher 14dp horizontally and 6dp vertically
                shape = RoundedCornerShape(14.dp), // Round outer switcher corners to 14dp
                color = DarkGlassCardBg, // Fill switcher track with dark glass card color
                border = BorderStroke(1.dp, GlassBorder) // Outline switcher track with 1dp glass border
            ) { // Begin view mode switcher Surface
                Row( // Lay out the three selectable mode pills side by side
                    modifier = Modifier // Fill switcher width with 4dp inner track padding
                        .fillMaxWidth() // Span full switcher width
                        .padding(4.dp), // Leave 4dp inset around inner pills
                    horizontalArrangement = Arrangement.spacedBy(4.dp) // Separate adjacent pills by 4dp
                ) { // Begin view mode pills Row
                    ViewModePill( // Render pill for Format-Accurate Copy digital reconstruction view
                        label = "Format-Accurate Copy", // Display primary mode title
                        isSelected = viewMode == DocumentViewMode.FORMAT_ACCURATE, // Highlight when FORMAT_ACCURATE is active
                        modifier = Modifier.weight(1.2f), // Give slightly wider weight for longer label
                        onClick = { viewMode = DocumentViewMode.FORMAT_ACCURATE } // Activate FORMAT_ACCURATE view on tap
                    ) // End of Format-Accurate Copy ViewModePill
                    ViewModePill( // Render pill for original enhanced Scanned Image view
                        label = "Scanned Image", // Display scanned photo mode title
                        isSelected = viewMode == DocumentViewMode.SCANNED_IMAGE, // Highlight when SCANNED_IMAGE is active
                        modifier = Modifier.weight(1f), // Assign standard proportional width
                        onClick = { viewMode = DocumentViewMode.SCANNED_IMAGE } // Activate SCANNED_IMAGE view on tap
                    ) // End of Scanned Image ViewModePill
                    ViewModePill( // Render pill for simultaneous Split Compare view
                        label = "Compare", // Display split comparison mode title
                        isSelected = viewMode == DocumentViewMode.SPLIT_COMPARE, // Highlight when SPLIT_COMPARE is active
                        modifier = Modifier.weight(0.85f), // Assign compact proportional width for short label
                        onClick = { viewMode = DocumentViewMode.SPLIT_COMPARE } // Activate SPLIT_COMPARE view on tap
                    ) // End of Compare ViewModePill
                } // End of view mode pills Row
            } // End of view mode switcher Surface

            // 2. Metadata Strip showing active OCR Engine, Detected Language, Page Navigator, and AI Refine button
            Surface( // Render compact dark-brown metadata bar below view mode switcher
                modifier = Modifier // Span width with horizontal margin
                    .fillMaxWidth() // Fill parent width
                    .padding(horizontal = 14.dp, vertical = 4.dp), // Pad strip 14dp horizontally and 4dp vertically
                shape = RoundedCornerShape(10.dp), // Round metadata strip corners to 10dp
                color = DarkBrown850, // Fill strip with DarkBrown850 background
                border = BorderStroke(0.5.dp, GlassBorder) // Frame strip with hairline glass border
            ) { // Begin metadata strip Surface
                Row( // Arrange engine/language info, page arrows, and AI Refine trigger across strip
                    modifier = Modifier // Fill strip width with compact internal padding
                        .fillMaxWidth() // Span full strip width
                        .padding(horizontal = 10.dp, vertical = 6.dp), // Pad contents horizontally 10dp and vertically 6dp
                    horizontalArrangement = Arrangement.SpaceBetween, // Distribute groups across left, center, and right
                    verticalAlignment = Alignment.CenterVertically // Align badges and buttons vertically
                ) { // Begin metadata strip Row
                    Row( // Group engine badge and cleaned language label on left side
                        horizontalArrangement = Arrangement.spacedBy(6.dp), // Space engine badge and language text 6dp apart
                        verticalAlignment = Alignment.CenterVertically // Vertically align badge and language text
                    ) { // Begin left metadata group Row
                        val isAiActive = currentPage?.detectedLanguage?.contains("AI", ignoreCase = true) == true ||
                            engineMode == ProcessingEngine.AI
                        val isTessActive = !isAiActive && engineMode == ProcessingEngine.TESSERACT
                        val badgeTint = when {
                            isAiActive -> CaramelAccent
                            isTessActive -> Color(0xFF4DD0E1)
                            else -> WarmMutedWhite
                        }
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (isAiActive || isTessActive) badgeTint.copy(alpha = 0.2f) else DarkBrown800,
                            border = BorderStroke(0.5.dp, if (isAiActive || isTessActive) badgeTint else GlassBorder)
                        ) {
                            Text(
                                text = when {
                                    isAiActive -> "${aiModelManager.selectedModelType.value.displayName} AI"
                                    isTessActive -> "Tesseract + YOLO"
                                    else -> "ML Kit + Tesseract"
                                },
                                color = badgeTint,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }

                        val langLabel = remember(currentPage?.detectedLanguage) { // Memoize stripped language label using pre-compiled regex
                            currentPage?.detectedLanguage?.replace(LANG_PAREN_REGEX, "") ?: "Auto" // Strip parenthetical engine tag or default to Auto
                        } // End of langLabel remember block
                        Text( // Display detected script/language name
                            text = "Lang: $langLabel", // Format concise language readout
                            color = WarmMutedWhite, // Tint language label in warm muted white
                            fontSize = 11.sp, // Set 11sp font size
                            fontWeight = FontWeight.Medium // Render with medium weight
                        ) // End of language badge Text
                    } // End of left metadata group Row

                    // Multi-page prev/next stepper shown when document contains more than one page
                    if (pages.size > 1) { // Display page navigation controls only for multi-page documents
                        Row(verticalAlignment = Alignment.CenterVertically) { // Align previous button, page counter, and next button
                            IconButton( // Render previous page button ("<")
                                onClick = { if (validPageIndex > 0) currentPageIndex = validPageIndex - 1 }, // Decrement page index safely
                                enabled = validPageIndex > 0, // Disable on first page
                                modifier = Modifier.size(40.dp).semantics { contentDescription = "Previous page" } // 40dp touch target + TalkBack label
                            ) { // Begin previous page IconButton content
                                Text("<", color = if (validPageIndex > 0) CaramelAccent else WarmSubtle, fontSize = 14.sp) // Show "<" chevron
                            } // End of previous page IconButton
                            Text( // Display 1-based current page over total page count
                                text = "${validPageIndex + 1}/${pages.size}", // Format "current/total" indicator
                                color = WarmOffWhite, // Tint counter in warm off-white
                                fontSize = 11.sp, // Set 11sp counter font size
                                fontWeight = FontWeight.Bold, // Emphasize page counter in bold
                                modifier = Modifier.padding(horizontal = 4.dp) // Pad counter horizontally by 4dp
                            ) // End of page counter Text
                            IconButton( // Render next page button (">")
                                onClick = { if (validPageIndex < pages.size - 1) currentPageIndex = validPageIndex + 1 }, // Increment page index safely
                                enabled = validPageIndex < pages.size - 1, // Disable on final page
                                modifier = Modifier.size(40.dp).semantics { contentDescription = "Next page" } // 40dp touch target + TalkBack label
                            ) { // Begin next page IconButton content
                                Text(">", color = if (validPageIndex < pages.size - 1) CaramelAccent else WarmSubtle, fontSize = 14.sp) // Show ">" chevron
                            } // End of next page IconButton
                        } // End of multi-page stepper Row
                    } // End of multi-page navigation conditional

                    // On-device AI Layout & Text Refinement trigger button
                    TextButton( // Render "✨ AI Refine" action button on right edge of metadata strip
                        onClick = { // Run on-device AI model text refinement on current page's OCR text
                            if (!aiModelManager.isModelReady) { // Guard when local AI model is not yet loaded
                                Toast.makeText(context, "${aiModelManager.selectedModelType.value.displayName} AI model is initializing...", Toast.LENGTH_SHORT).show() // Inform user model is initializing
                                return@TextButton // Exit click handler early
                            } // End of model readiness check
                            coroutineScope.launch { // Launch coroutine for background AI text refinement
                                try { // Guard AI inference call against runtime errors
                                    isAiRefining = true // Show inline spinner and disable button during inference
                                    val candidate = currentPage?.ocrText ?: "" // Read raw OCR text from current page
                                    val lang = currentPage?.detectedLanguage // Read detected language hint for prompt conditioning
                                    val isCompatible = lang == null || // Allow refinement if unclassified
                                        lang.contains("English", ignoreCase = true) || // Allow English
                                        lang.contains("Hindi", ignoreCase = true) || // Allow Hindi
                                        lang.contains("Marathi", ignoreCase = true) || // Allow Marathi
                                        lang.contains("Sanskrit", ignoreCase = true) // Allow Sanskrit
                                    if (!isCompatible) { // Guard AI OCR for non-compatible languages
                                        Toast.makeText(context, "AI OCR is reserved for English and Devanagari. Google ML Kit text retained.", Toast.LENGTH_SHORT).show() // Notify user
                                        return@launch // Exit coroutine and retain ML Kit text
                                    } // End compatibility check
                                    val refined = withContext(Dispatchers.Default) { // Offload LLM/VLM text refinement to background CPU/GPU thread
                                        aiModelManager.inferenceService?.extractAndRefineText(candidate, lang) // Execute on-device text cleanup and structuring
                                    } // End of background inference block
                                    if (!refined.isNullOrBlank()) { // Apply result only when model returned non-empty refined text
                                        aiRefinedText = refined // Update viewer override text state
                                        currentPage?.ocrText = refined // Persist refined text back onto page model for Copy action
                                        Toast.makeText(context, "Document text refined with ${aiModelManager.selectedModelType.value.displayName} AI!", Toast.LENGTH_SHORT).show() // Confirm refinement success
                                    } // End of non-blank refined result check
                                } catch (e: Exception) { // Catch and report unexpected inference exceptions
                                    e.printStackTrace() // Log exception stack trace
                                    Toast.makeText(context, "AI refinement error: ${e.localizedMessage}", Toast.LENGTH_SHORT).show() // Show error Toast
                                } finally { // Always clear refining progress state
                                    isAiRefining = false // Hide spinner and re-enable AI Refine button
                                } // End of try-catch-finally block
                            } // End of AI refinement coroutine
                        }, // End of AI Refine onClick lambda
                        enabled = !isAiRefining, // Prevent duplicate clicks while refinement is running
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp) // Use compact button padding
                    ) { // Begin AI Refine TextButton content
                        if (isAiRefining) { // Show tiny circular spinner while AI inference is running
                            CircularProgressIndicator( // Render 12dp caramel progress indicator
                                modifier = Modifier.size(12.dp), // Size spinner to 12dp
                                strokeWidth = 1.5.dp, // Use delicate 1.5dp ring stroke
                                color = CaramelAccent // Tint spinner in caramel accent
                            ) // End of inline CircularProgressIndicator
                            Spacer(modifier = Modifier.width(4.dp)) // Space spinner 4dp from status label
                        } // End of refining spinner conditional
                        Text( // Render AI Refine button label
                            text = if (isAiRefining) "Refining..." else "✨ AI Refine", // Switch label during active inference
                            color = CaramelAccent, // Tint action label in caramel accent
                            fontSize = 11.sp, // Set 11sp label font size
                            fontWeight = FontWeight.Bold // Render button text in bold
                        ) // End of AI Refine label Text
                    } // End of AI Refine TextButton
                } // End of metadata strip Row
            } // End of metadata strip Surface

            // 3. Main Viewer Content Area switching between Format-Accurate Sheet, Scanned Image, and Split Compare
            Box( // Host active document sheet mode in remaining vertical space
                modifier = Modifier // Expand across width and fill remaining height
                    .fillMaxWidth() // Span full parent width
                    .weight(1f) // Consume all remaining vertical space between metadata strip and bottom bar
                    .padding(horizontal = 14.dp, vertical = 6.dp) // Apply outer margin around viewer card(s)
            ) { // Begin main viewer content Box
                when (viewMode) { // Render layout corresponding to active DocumentViewMode
                    DocumentViewMode.FORMAT_ACCURATE -> { // Display full-height reconstructed digital paper copy
                        FormatAccurateDocumentSheet( // Render spatial multi-column digital document card
                            pageData = currentPage, // Pass active page data containing OCR blocks
                            overrideText = aiRefinedText, // Pass optional AI-refined override text
                            modifier = Modifier.fillMaxSize() // Expand digital sheet across entire viewer box
                        ) // End of FormatAccurateDocumentSheet call
                    } // End of FORMAT_ACCURATE branch

                    DocumentViewMode.SCANNED_IMAGE -> { // Display full-height enhanced scanned photograph
                        ScannedImageSheet( // Render framed bitmap preview card
                            bitmap = viewerBitmap, // Pass enhanced bitmap of current page (disk-streamed pages decoded lazily)
                            pageNumber = validPageIndex + 1, // Pass 1-based page number for content description
                            modifier = Modifier.fillMaxSize() // Expand image card across entire viewer box
                        ) // End of ScannedImageSheet call
                    } // End of SCANNED_IMAGE branch

                    DocumentViewMode.SPLIT_COMPARE -> { // Display stacked split comparison of image above digital sheet
                        Column( // Stack scanned image card above reconstructed digital document card
                            modifier = Modifier.fillMaxSize(), // Fill entire viewer area
                            verticalArrangement = Arrangement.spacedBy(8.dp) // Separate top and bottom panes by 8dp
                        ) { // Begin split compare Column
                            Box( // Upper pane hosting scanned page image
                                modifier = Modifier // Allocate 48% of height to scanned image
                                    .fillMaxWidth() // Span full width
                                    .weight(0.48f) // Take 48% vertical weight
                            ) { // Begin upper split Box
                                ScannedImageSheet( // Render scanned page image in upper pane
                                    bitmap = viewerBitmap, // Pass active page bitmap (disk-streamed pages decoded lazily)
                                    pageNumber = validPageIndex + 1, // Pass 1-based page number
                                    modifier = Modifier.fillMaxSize() // Fill upper split pane
                                ) // End of upper ScannedImageSheet
                            } // End of upper split Box
                            Box( // Lower pane hosting format-accurate digital reconstruction
                                modifier = Modifier // Allocate 52% of height to scrollable text sheet
                                    .fillMaxWidth() // Span full width
                                    .weight(0.52f) // Take 52% vertical weight
                            ) { // Begin lower split Box
                                FormatAccurateDocumentSheet( // Render digital document reconstruction in lower pane
                                    pageData = currentPage, // Pass active page OCR data
                                    overrideText = aiRefinedText, // Pass optional AI-refined text
                                    modifier = Modifier.fillMaxSize() // Fill lower split pane
                                ) // End of lower FormatAccurateDocumentSheet
                            } // End of lower split Box
                        } // End of split compare Column
                    } // End of SPLIT_COMPARE branch
                } // End of viewMode when block
            } // End of main viewer content Box
        } // End of main body Column
    } // End of Scaffold
} // End of FormatAccurateDocumentViewerScreen composable

@Composable // Mark helper pill as a Jetpack Compose UI component
private fun ViewModePill( // Render individual selectable tab pill inside the view mode switcher
    label: String, // Text displayed inside the pill
    isSelected: Boolean, // Whether this view mode is currently active
    modifier: Modifier = Modifier, // External layout modifier (such as Row weight)
    onClick: () -> Unit // Callback fired when user taps this pill
) { // Begin ViewModePill composable body
    Surface( // Draw rounded pill background highlighted in caramel when selected
        modifier = modifier // Apply caller weight/sizing modifier
            .clip(RoundedCornerShape(10.dp)) // Clip ripple strictly to 10dp rounded pill
            .clickable(onClick = onClick), // Trigger mode switch callback on tap
        shape = RoundedCornerShape(10.dp), // Shape pill corners to 10dp
        color = if (isSelected) CaramelAccent else Color.Transparent // Fill caramel when active or transparent when inactive
    ) { // Begin pill Surface content
        Box( // Center pill label inside padded touch area
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp), // Pad pill text vertically 8dp and horizontally 4dp
            contentAlignment = Alignment.Center // Center text horizontally and vertically
        ) { // Begin pill Box
            Text( // Render single-line pill title
                text = label, // Display mode label
                fontSize = 12.sp, // Set 12sp pill font size
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium, // Bolden active tab label
                color = if (isSelected) DarkBrown900 else WarmMutedWhite, // Use dark brown ink on caramel or muted white when unselected
                maxLines = 1 // Keep tab label on one line
            ) // End of pill Text
        } // End of pill Box
    } // End of pill Surface
} // End of ViewModePill composable

/**
 * Renders a format-accurate, paper-styled digital representation of the scanned document.
 * Faithfully positions multi-column layouts, headings, paragraph alignments, vertical gaps,
 * and Devanagari/Indic script typography without rendering paired right-column blocks twice.
 */
@Composable // Mark digital sheet renderer as a Jetpack Compose UI component
fun FormatAccurateDocumentSheet( // Render scrollable warm-paper digital sheet reconstructing document layout
    pageData: ScannedPageData?, // Active scanned page containing spatial OCR blocks and fallback text
    overrideText: String?, // Optional AI-refined structured text overriding raw OCR blocks
    modifier: Modifier = Modifier // External sizing modifier
) { // Begin FormatAccurateDocumentSheet composable body
    val blocks = pageData?.ocrBlocks // Extract spatial OCR block list from current page
    // Page pixel dimensions: in-memory bitmap, else cached layout IR, else a cheap bounds-only decode of the disk-streamed JPEG (> 12-page PDFs)
    val pageDims by produceState( // Resolve coordinate-space dimensions without decoding full pixels
        initialValue = pageData?.bitmap?.let { it.width to it.height }
            ?: pageData?.precomputedLayout?.let { it.pageWidthPx to it.pageHeightPx },
        pageData?.bitmap, pageData?.imagePath, pageData?.precomputedLayout
    ) {
        val inMemory = pageData?.bitmap
        val layout = pageData?.precomputedLayout
        val path = pageData?.imagePath
        value = when {
            inMemory != null -> inMemory.width to inMemory.height
            layout != null -> layout.pageWidthPx to layout.pageHeightPx
            !path.isNullOrBlank() -> withContext(Dispatchers.IO) {
                try {
                    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(path, opts)
                    if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
                } catch (_: Throwable) { null }
            }
            else -> null
        }
    }
    val imageWidth = pageDims?.first ?: 1 // Page width in pixels (fallback 1 to prevent division by zero)
    val imageHeight = pageDims?.second ?: 1 // Page height in pixels (fallback 1 to prevent division by zero)

    val segmentedItems = remember(blocks, imageWidth, imageHeight) { // Memoize sorted and de-duplicated single/two-column layout rows
        if (blocks.isNullOrEmpty()) { // Skip segmentation when page has no spatial OCR blocks
            emptyList() // Return empty layout row list
        } else { // Segment OCR blocks into top-to-bottom single and parallel two-column rows
            val safeWidth = imageWidth.coerceAtLeast(1) // Clamp image width to at least 1 pixel
            val safeHeight = imageHeight.coerceAtLeast(1) // Clamp image height to at least 1 pixel
            val sorted = blocks.sortedBy { it.boundingBox?.top ?: (it.relativeTopPercent * safeHeight).toInt() } // Sort blocks vertically by top edge
            val consumed = BooleanArray(sorted.size) // Track paired blocks so right-column partners are never rendered a second time
            val items = ArrayList<SegmentedLayoutItem>(sorted.size) // Allocate output list of segmented layout rows
            var prevBottom = 0 // Track bottom Y pixel coordinate of previous rendered row

            for (i in sorted.indices) { // Iterate through sorted OCR blocks in reading order
                if (consumed[i]) continue // Skip blocks already paired as the right column of an earlier row
                consumed[i] = true // Mark current primary block as consumed
                val b1 = sorted[i] // Retrieve primary block at index i
                val box1 = b1.boundingBox // Read pixel bounding rectangle of primary block

                var matchedParallelIndex: Int? = null // Store index j of horizontally parallel column block if detected
                if (b1.relativeWidthPercent < 0.60f && !b1.isHeading && b1.alignment != TextAlignmentType.CENTER && box1 != null) { // Check if narrow non-heading block can form a column
                    for (j in (i + 1) until sorted.size) { // Scan subsequent unconsumed blocks for vertical overlap
                        if (consumed[j]) continue // Ignore blocks already paired earlier
                        val b2 = sorted[j] // Retrieve candidate partner block at index j
                        if (b2.relativeWidthPercent >= 0.60f || b2.isHeading || b2.alignment == TextAlignmentType.CENTER) continue // Skip wide spanning blocks and centered headings
                        val box2 = b2.boundingBox ?: continue // Require valid bounding box on candidate partner block
                        val topMax = maxOf(box1.top, box2.top) // Compute top boundary of vertical intersection
                        val bottomMin = minOf(box1.bottom, box2.bottom) // Compute bottom boundary of vertical intersection
                        val verticalOverlap = maxOf(0, bottomMin - topMax) // Calculate vertical overlap height in pixels
                        val minH = minOf(box1.height(), box2.height()) // Determine shorter block height for overlap ratio

                        if (verticalOverlap > minH * 0.35f) { // Pair blocks when vertical overlap exceeds 35% of shorter block height
                            val c1 = (box1.left + box1.right) / 2f // Calculate horizontal center X of primary block
                            val c2 = (box2.left + box2.right) / 2f // Calculate horizontal center X of partner block
                            if (abs(c1 - c2) > safeWidth * 0.22f) { // Require centers to be separated by more than 22% of page width
                                matchedParallelIndex = j // Record matched parallel column partner index
                                break // Stop scanning once matching parallel block is found
                            } // End of horizontal separation check
                        } // End of vertical overlap threshold check
                    } // End of inner partner search loop
                } // End of column candidate eligibility check

                if (matchedParallelIndex != null) { // Build a side-by-side TwoColumn layout row when a partner was matched
                    consumed[matchedParallelIndex] = true // Mark matched partner consumed even when matchedParallelIndex > i + 1
                    val b2 = sorted[matchedParallelIndex] // Retrieve matched partner block
                    val c1 = ((b1.boundingBox?.left ?: 0) + (b1.boundingBox?.right ?: 0)) / 2f // Compute center X of b1
                    val c2 = ((b2.boundingBox?.left ?: 0) + (b2.boundingBox?.right ?: 0)) / 2f // Compute center X of b2
                    val leftBlock = if (c1 <= c2) b1 else b2 // Place leftmost block in left column
                    val rightBlock = if (leftBlock === b1) b2 else b1 // Place rightmost block in right column

                    val currTop = minOf(b1.boundingBox?.top ?: prevBottom, b2.boundingBox?.top ?: prevBottom) // Determine top edge of paired row
                    val gapPixels = (currTop - prevBottom).coerceAtLeast(0) // Calculate non-negative pixel gap below previous row
                    val gapDp = ((gapPixels.toFloat() / safeHeight) * 160f).dp.coerceIn(4.dp, 24.dp) // Scale vertical gap into 4..24 dp range
                    items.add(SegmentedLayoutItem.TwoColumn(leftBlock = leftBlock, rightBlock = rightBlock, gapDp = gapDp)) // Append TwoColumn item
                    prevBottom = maxOf(b1.boundingBox?.bottom ?: prevBottom, b2.boundingBox?.bottom ?: prevBottom) // Update prevBottom to lowest edge of pair
                } else { // Build a standalone Single block layout row
                    val currTop = b1.boundingBox?.top ?: prevBottom // Determine top Y coordinate of standalone block
                    val gapPixels = (currTop - prevBottom).coerceAtLeast(0) // Calculate non-negative pixel gap below previous row
                    val gapDp = ((gapPixels.toFloat() / safeHeight) * 160f).dp.coerceIn(4.dp, 24.dp) // Scale vertical gap into 4..24 dp range
                    items.add(SegmentedLayoutItem.Single(block = b1, gapDp = gapDp)) // Append Single block item
                    prevBottom = b1.boundingBox?.bottom ?: prevBottom // Update prevBottom to bottom of standalone block
                } // End of TwoColumn vs Single branch
            } // End of sorted blocks loop
            items // Return memoized list of segmented layout items
        } // End of non-empty blocks segmentation branch
    } // End of segmentedItems remember block

    Card( // Render warm ivory paper sheet card with soft drop shadow
        modifier = modifier // Start from caller-provided sizing modifier
            .shadow(12.dp, RoundedCornerShape(14.dp)), // Cast 12dp paper elevation shadow
        shape = RoundedCornerShape(14.dp), // Round paper card corners to 14dp
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFBF8F5)), // Fill card with warm archival paper tone
        border = BorderStroke(1.dp, Color(0xFFE0D7CC)) // Frame paper card with subtle parchment border
    ) { // Begin paper Card content
        Column( // Stack reconstructed paragraphs and multi-column rows inside scrollable paper margin
            modifier = Modifier // Fill paper card with 18dp page margins and vertical scrolling
                .fillMaxSize() // Expand column across paper card
                .padding(18.dp) // Simulate clean document page margins
                .verticalScroll(rememberScrollState()) // Enable vertical scrolling through page content
        ) { // Begin scrollable paper Column
            if (!overrideText.isNullOrBlank()) { // Render AI-refined structured paragraphs when overrideText is active
                val paragraphs = remember(overrideText) { // Memoize paragraph splitting across scroll recompositions
                    overrideText.split("\n\n").filter { it.isNotBlank() } // Split refined text on blank lines
                } // End of paragraphs remember block
                for (p in paragraphs) { // Render each AI-refined paragraph in sequence
                    val lines = p.split("\n").filter { it.isNotBlank() } // Split paragraph into non-empty lines for heading heuristic
                    val isHeading = lines.size == 1 && lines[0].length < 45 && !lines[0].endsWith(".") // Detect short single-line headings
                    Text( // Render heading or body paragraph text on paper sheet
                        text = p, // Bind paragraph string
                        color = if (isHeading) Color(0xFF0D47A1) else Color(0xFF1E1E1E), // Style headings in deep navy or body in charcoal ink
                        fontSize = if (isHeading) 16.sp else 13.sp, // Enlarge headings to 16sp vs 13sp body text
                        fontWeight = if (isHeading) FontWeight.Bold else FontWeight.Normal, // Bolden detected headings
                        lineHeight = if (isHeading) 22.sp else 19.sp, // Provide generous line height for Indic matras and Latin legibility
                        textAlign = if (isHeading) TextAlign.Center else TextAlign.Start, // Center headings and start-align paragraphs
                        modifier = Modifier // Span paper width with bottom paragraph spacing
                            .fillMaxWidth() // Expand across paper margin width
                            .padding(bottom = 10.dp) // Add 10dp spacing after each paragraph
                    ) // End of refined paragraph Text
                } // End of refined paragraphs loop
            } else if (segmentedItems.isNotEmpty()) { // Render spatially segmented single and two-column OCR layout items
                for (item in segmentedItems) { // Iterate through memoized de-duplicated layout items
                    Spacer(modifier = Modifier.height(item.gapDp)) // Insert proportional vertical spacing preceding this row
                    when (item) { // Branch between two-column parallel row and single-column block
                        is SegmentedLayoutItem.TwoColumn -> { // Render paired left and right column blocks side by side
                            Row( // Lay out two equal-width columns with 12dp gutter
                                modifier = Modifier.fillMaxWidth(), // Span full paper width
                                horizontalArrangement = Arrangement.spacedBy(12.dp) // Insert 12dp column gutter
                            ) { // Begin two-column Row
                                Box(modifier = Modifier.weight(1f)) { // Allocate left 50% column container
                                    RenderBlockElement(item.leftBlock) // Render left-column OCR block
                                } // End of left column Box
                                Box(modifier = Modifier.weight(1f)) { // Allocate right 50% column container
                                    RenderBlockElement(item.rightBlock) // Render right-column OCR block
                                } // End of right column Box
                            } // End of two-column Row
                        } // End of TwoColumn branch
                        is SegmentedLayoutItem.Single -> { // Render standalone full-width or indented OCR block
                            RenderBlockElement(item.block) // Render single OCR block element
                        } // End of Single branch
                    } // End of SegmentedLayoutItem when block
                } // End of segmentedItems loop
            } else if (!pageData?.ocrText.isNullOrBlank()) { // Fall back to plain OCR text paragraphs when spatial blocks are absent
                val fallbackText = pageData.ocrText.orEmpty() // Safely read plain OCR string (pageData smart-cast non-null)
                val rawParagraphs = remember(fallbackText) { // Memoize fallback paragraph splitting
                    fallbackText.split("\n\n").filter { it.isNotBlank() } // Split raw text by double newline
                } // End of rawParagraphs remember block
                for (p in rawParagraphs) { // Render each plain OCR paragraph
                    Text( // Display fallback paragraph text
                        text = p, // Bind paragraph string
                        color = Color(0xFF1E1E1E), // Render in dark charcoal paper ink
                        fontSize = 13.sp, // Use 13sp body font size
                        lineHeight = 19.sp, // Provide comfortable 19sp line spacing
                        modifier = Modifier // Fill width with 8dp bottom spacing
                            .fillMaxWidth() // Span full paper width
                            .padding(bottom = 8.dp) // Separate paragraphs by 8dp
                    ) // End of fallback paragraph Text
                } // End of rawParagraphs loop
            } else { // Show centered empty-state message when no OCR text was detected on the page
                Box( // Center placeholder message inside 200dp vertical region
                    modifier = Modifier // Size placeholder box
                        .fillMaxWidth() // Span full paper width
                        .height(200.dp), // Provide 200dp height for visual balance
                    contentAlignment = Alignment.Center // Center empty-state label
                ) { // Begin empty-state Box
                    Text( // Display informative no-text placeholder
                        text = "No OCR text detected for this page.", // Inform user page had no recognizable text
                        color = Color(0xFF757575), // Tint placeholder in neutral medium gray
                        fontSize = 13.sp // Set 13sp font size
                    ) // End of empty-state Text
                } // End of empty-state Box
            } // End of content source conditional
        } // End of scrollable paper Column
    } // End of paper Card
} // End of FormatAccurateDocumentSheet composable

@Composable // Mark block renderer helper as a Jetpack Compose UI component
private fun RenderBlockElement(block: OcrBlockData) { // Render an individual OCR text block preserving alignment, indent, and heading style
    val blockText = remember(block) { // Memoize NFC-normalized multi-line block string across recompositions
        block.lines.joinToString("\n") { Normalizer.normalize(it.text, Normalizer.Form.NFC) } // Join normalized lines with newlines
    } // End of blockText remember block
    val textAlign = when (block.alignment) { // Map domain TextAlignmentType enum to Compose TextAlign
        TextAlignmentType.CENTER -> TextAlign.Center // Center-align centered titles and headers
        TextAlignmentType.RIGHT -> TextAlign.End // End-align right-justified dates, totals, or signatures
        TextAlignmentType.JUSTIFY -> TextAlign.Justify // Justify dense multi-line body paragraphs
        TextAlignmentType.LEFT -> TextAlign.Start // Start-align standard left-aligned text blocks
    } // End of textAlign mapping

    val indentPadding = if (block.alignment == TextAlignmentType.LEFT && block.relativeLeftPercent > 0.12f) { // Preserve left indentation for inset blocks
        ((block.relativeLeftPercent - 0.06f) * 120f).dp.coerceIn(0.dp, 36.dp) // Scale relative left offset into 0..36 dp start padding
    } else { // Apply zero indentation for flush-left or non-left-aligned blocks
        0.dp // No extra start indent
    } // End of indentPadding calculation

    Column( // Wrap block Text inside padded full-width Column
        modifier = Modifier // Apply full width and calculated start indentation
            .fillMaxWidth() // Expand across column or page width
            .padding(start = indentPadding) // Apply preserved left indentation
    ) { // Begin block Column
        Text( // Render formatted OCR block text
            text = blockText, // Bind NFC-normalized block string
            color = if (block.isHeading) Color(0xFF0D47A1) else Color(0xFF212121), // Highlight headings in deep blue or body in dark ink
            fontSize = if (block.isHeading) (block.fontSizePt + 2f).sp else block.fontSizePt.sp, // Scale font size from detected point size
            fontWeight = if (block.isHeading) FontWeight.Bold else FontWeight.Normal, // Bolden heading blocks
            textAlign = textAlign, // Apply preserved horizontal text alignment
            lineHeight = if (block.isHeading) 22.sp else 18.sp, // Set line height preventing Devanagari matra clipping
            modifier = Modifier.fillMaxWidth() // Fill width so Center/End/Justify alignments take effect
        ) // End of block Text
    } // End of block Column
} // End of RenderBlockElement composable

@Composable // Mark scanned image sheet as a Jetpack Compose UI component
fun ScannedImageSheet( // Render framed dark-brown glass card displaying the enhanced scanned page bitmap
    bitmap: Bitmap?, // Enhanced page Bitmap to display (or null if unavailable)
    pageNumber: Int, // 1-based page index used for accessibility content description
    modifier: Modifier = Modifier // External sizing modifier
) { // Begin ScannedImageSheet composable body
    val imageBitmap = remember(bitmap) { // Memoize Compose ImageBitmap wrapper so it is not recreated on every recomposition
        bitmap?.asImageBitmap() // Convert Android Bitmap to ImageBitmap only when bitmap reference changes
    } // End of imageBitmap remember block

    Card( // Render dark brown glass-bordered card framing the scanned image
        modifier = modifier // Start from caller sizing modifier
            .shadow(8.dp, RoundedCornerShape(14.dp)), // Cast 8dp elevation shadow around image card
        shape = RoundedCornerShape(14.dp), // Round card corners to 14dp
        colors = CardDefaults.cardColors(containerColor = DarkBrown850), // Fill backdrop behind fitted image with DarkBrown850
        border = BorderStroke(1.dp, GlassBorder) // Frame image card with 1dp frosted glass border
    ) { // Begin image Card content
        if (imageBitmap != null) { // Render scanned page bitmap when available
            Image( // Draw memoized ImageBitmap scaled proportionally inside card
                bitmap = imageBitmap, // Bind memoized Compose ImageBitmap
                contentDescription = "Scanned Page $pageNumber", // Provide page-numbered accessibility description
                modifier = Modifier.fillMaxSize(), // Fill card viewport
                contentScale = ContentScale.Fit // Preserve full page aspect ratio without cropping
            ) // End of scanned page Image
        } else { // Show centered fallback label when page bitmap is null
            Box( // Center fallback message inside card
                modifier = Modifier.fillMaxSize(), // Fill card dimensions
                contentAlignment = Alignment.Center // Center message both horizontally and vertically
            ) { // Begin fallback Box
                Text("Page image not available", color = WarmMutedWhite) // Display unavailable bitmap placeholder
            } // End of fallback Box
        } // End of imageBitmap availability check
    } // End of image Card
} // End of ScannedImageSheet composable
