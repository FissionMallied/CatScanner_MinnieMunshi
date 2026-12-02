package com.example.scanocr.ui // Declare UI package for ScanOCR Jetpack Compose dialogs and screens
// Blank line
import android.net.Uri // Represent content URIs returned by the Android system document picker
import android.widget.Toast // Show brief user feedback notifications after importing local model files
import androidx.activity.compose.rememberLauncherForActivityResult // Register Activity Result launcher inside Compose lifecycle
import androidx.activity.result.contract.ActivityResultContracts // Provide standard OpenDocument file picker contract
import androidx.compose.foundation.BorderStroke // Define border thickness and color on glass cards and buttons
import androidx.compose.foundation.background // Fill radio indicators and status dots with solid colors
import androidx.compose.foundation.border // Draw circular radio button outline borders
import androidx.compose.foundation.clickable // Enable tap selection on model cards and expandable status text
import androidx.compose.foundation.layout.* // Provide Column, Row, Box, Spacer, padding, and sizing modifiers
import androidx.compose.foundation.rememberScrollState // Maintain vertical scroll position inside dialog content
import androidx.compose.foundation.shape.CircleShape // Clip radio indicators and status dots into circles
import androidx.compose.foundation.shape.RoundedCornerShape // Shape cards, badges, and progress bars with rounded corners
import androidx.compose.foundation.verticalScroll // Allow dialog content to scroll smoothly on compact screens
import androidx.compose.material3.* // Provide Material 3 Surface, Text, Button, OutlinedTextField, and Progress components
import androidx.compose.runtime.* // Provide Composable state, produceState, collectAsState, and coroutine scope hooks
import androidx.compose.ui.Alignment // Align dialog headers, radio buttons, and rows
import androidx.compose.ui.Modifier // Compose UI modifier chain carrier
import androidx.compose.ui.draw.clip // Clip shapes for circular indicators and rounded progress bars
import androidx.compose.ui.graphics.Color // Define semantic status colors (installed green, warning amber, error red)
import androidx.compose.ui.platform.LocalContext // Access Android Context for Toast messages
import androidx.compose.ui.text.font.FontWeight // Configure Bold, SemiBold, and Medium typography weights
import androidx.compose.ui.text.style.TextOverflow // Ellipsize multi-line model descriptions and status logs cleanly
import androidx.compose.ui.unit.dp // Define density-independent pixel spacing and border dimensions
import androidx.compose.ui.unit.sp // Define scale-independent pixel font sizes
import androidx.compose.ui.window.Dialog // Display modal floating window over active screen
import com.example.scanocr.ai.AiModelManager // Manager coordinating AI model selection, downloads, and runtime status
import com.example.scanocr.ai.AiModelType // Enum defining all supported on-device vision and OCR AI models
import com.example.scanocr.ai.ProcessingEngine // Enum selecting Hybrid ML+T, Pure Tesseract+Leptonica+YOLO, or AI VLM
import com.example.scanocr.ui.theme.* // Import dark brown, caramel accent, and frosted glass theme colors
import kotlinx.coroutines.Dispatchers // Provide background IO thread pool for non-blocking disk checks
import kotlinx.coroutines.launch // Launch asynchronous coroutines for local model file importing
import kotlinx.coroutines.withContext // Switch coroutine execution context to Dispatchers.IO
import java.io.File // Represent local model bundle files discovered on device storage
// Blank line
/** // Begin Javadoc comment for AiModelSetupDialog
 * AI Model Hub Dialog: // Purpose summary line 1
 * Compact (<2 GB) on-device Vision-Language Models (Qwen2-VL 2B, InternVL3.5 2B / 1B, FastVLM 0.5B) // Model title line
 * for on-device English and Devanagari OCR and layout preservation. // Capability line
 * // Blank comment line
 * Supports one-tap background downloading, runtime status monitoring, and local file importing (.onnx / .litertlm / .task). // Feature list line
 */ // End Javadoc comment
@Composable // Mark function as a Jetpack Compose UI component
fun AiModelSetupDialog( // Define modal dialog for selecting, downloading, and importing on-device AI models
    modelManager: AiModelManager, // Singleton manager owning AI model state flows and download actions
    onDismiss: () -> Unit // Callback invoked when the user closes or dismisses the dialog
) { // Begin AiModelSetupDialog composable body
    val context = LocalContext.current // Obtain current Android Context for displaying Toast notifications
    val coroutineScope = rememberCoroutineScope() // Create composition-scoped coroutine launcher for file imports
// Blank line
    val engineMode by modelManager.engineMode.collectAsState() // Observe active 3-mode OCR engine selection
    val selectedModelType by modelManager.selectedModelType.collectAsState() // Observe currently selected AI model type
    val modelFile by modelManager.modelFileState.collectAsState() // Observe active resolved model File on disk
    val isDownloading by modelManager.isDownloading.collectAsState() // Observe whether a model download is running
    val progress by modelManager.downloadProgress.collectAsState() // Observe download completion fraction (0.0f..1.0f)
    val statusMessage by modelManager.statusMessage.collectAsState() // Observe human-readable runtime or download status text
    val isModelReady = modelManager.isModelReady // Check whether the selected AI inference engine is loaded and ready
    val layoutModelFile by modelManager.layoutModelFileState.collectAsState() // Phase 3 DocLayout-YOLO ONNX file
    val isDownloadingLayout by modelManager.isDownloadingLayoutModel.collectAsState() // Phase 3 ONNX download state
    val layoutProgress by modelManager.layoutDownloadProgress.collectAsState() // Phase 3 ONNX download progress
    val layoutStatusMessage by modelManager.layoutStatusMessage.collectAsState() // Phase 3 ONNX status message
// Blank line
    val availableModels by produceState( // Asynchronously scan disk for installed AI models without blocking the UI thread
        initialValue = emptyMap<AiModelType, File?>(), // Start with an empty map before background IO probe finishes
        key1 = modelFile, // Re-scan storage whenever the active model file reference updates
        key2 = isDownloading, // Re-scan storage whenever a background download begins or completes
        key3 = selectedModelType // Re-scan storage whenever the user switches the selected AI model type
    ) { // Begin produceState asynchronous loader lambda
        value = withContext(Dispatchers.IO) { // Offload filesystem directory traversal to background IO thread pool
            modelManager.getAvailableModels() // Query presence and File paths of all 4 supported AI models
        } // End of background IO block
    } // End of produceState declaration
// Blank line
    var customDownloadUrl by remember { mutableStateOf("") } // Hold optional user-entered custom model download URL
    var showUrlField by remember { mutableStateOf(false) } // Track visibility toggle of the custom URL text field
// Blank line
    val filePickerLauncher = rememberLauncherForActivityResult( // Register system file picker for importing local model weights
        contract = ActivityResultContracts.OpenDocument() // Use OpenDocument SAF contract for arbitrary binary model files
    ) { uri: Uri? -> // Handle URI returned from system document picker
        if (uri != null) { // Proceed only when the user actually selected a file
            coroutineScope.launch { // Launch coroutine to copy and validate selected model bundle
                val success = modelManager.importLocalModelFile(uri) // Import chosen model file into app storage
                if (success) { // Notify user when model import and validation succeed
                    Toast.makeText(context, "${selectedModelType.displayName} model imported successfully!", Toast.LENGTH_SHORT).show() // Show success Toast
                } else { // Notify user when file copy or format check fails
                    Toast.makeText(context, "Failed to import selected model file.", Toast.LENGTH_LONG).show() // Show failure Toast
                } // End of import result branch
            } // End of import coroutine
        } // End of non-null URI check
    } // End of filePickerLauncher registration
// Blank line
    val layoutPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val ok = modelManager.importLocalLayoutModelFile(uri)
                Toast.makeText(
                    context,
                    if (ok) "DocLayout-YOLO ONNX imported successfully!" else "Invalid DocLayout-YOLO .onnx file.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) { // Render modal dialog window dismissing via onDismiss callback
        Surface( // Draw dark-brown frosted glass card container for the AI Hub dialog
            shape = RoundedCornerShape(22.dp), // Round outer dialog corners to 22dp
            color = DarkBrown850, // Fill dialog surface with rich DarkBrown850 background
            border = BorderStroke(1.dp, GlassBorder), // Frame dialog with 1dp translucent glass border
            tonalElevation = 10.dp, // Apply elevated Material 3 surface depth
            modifier = Modifier // Configure outer width and margin of dialog surface
                .fillMaxWidth() // Expand dialog across available window width
                .padding(6.dp) // Leave 6dp breathing room around dialog edges
        ) { // Begin outer Surface content
            Column( // Arrange dialog sections vertically with scrolling support
                modifier = Modifier // Configure scrollable padded column layout
                    .fillMaxWidth() // Fill dialog surface width
                    .verticalScroll(rememberScrollState()) // Enable vertical scrolling for all 4 model cards and controls
                    .padding(20.dp), // Apply 20dp inner content padding
                horizontalAlignment = Alignment.CenterHorizontally, // Center child sections horizontally
                verticalArrangement = Arrangement.spacedBy(14.dp) // Space major dialog sections 14dp apart
            ) { // Begin main dialog Column
                // Header row displaying AI Hub badge and hardware acceleration subtitle
                Row( // Lay out AI HUB badge beside dialog title and subtitle
                    modifier = Modifier.fillMaxWidth(), // Span full dialog content width
                    verticalAlignment = Alignment.CenterVertically, // Vertically center badge with title column
                    horizontalArrangement = Arrangement.spacedBy(10.dp) // Separate badge and title column by 10dp
                ) { // Begin header Row
                    Surface( // Render accented pill badge reading "âœ¦ AI HUB"
                        shape = RoundedCornerShape(12.dp), // Round badge corners to 12dp
                        color = DarkBrown800, // Fill badge with slightly lighter dark brown surface
                        border = BorderStroke(1.dp, CaramelAccent.copy(alpha = 0.5f)) // Outline badge with semi-transparent caramel border
                    ) { // Begin badge Surface content
                        Text( // Display sparkle icon and AI HUB badge text
                            text = "✦ AI HUB", // Render AI Hub badge label
                            color = CaramelAccent, // Tint badge text in warm caramel accent
                            fontWeight = FontWeight.Bold, // Use bold font weight for badge emphasis
                            fontSize = 12.sp, // Set compact 12sp badge font size
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp) // Pad text inside badge surface
                        ) // End of badge Text
                    } // End of badge Surface
// Blank line
                    Column(modifier = Modifier.weight(1f)) { // Stack dialog title and hardware subtitle in remaining width
                        Text( // Render primary dialog heading
                            text = "Vision & OCR Model Selector", // Display selector title
                            color = WarmOffWhite, // Use high-contrast warm off-white text color
                            fontWeight = FontWeight.Bold, // Render heading in bold weight
                            fontSize = 16.sp // Set 16sp heading font size
                        ) // End of dialog title Text
                        Text( // Render hardware acceleration capabilities subtitle
                            text = "Compact <2 GB Vision VLMs (Google LiteRT-LM)", // Describe local runtime acceleration
                            color = CaramelLight, // Tint subtitle with soft light caramel color
                            fontSize = 11.sp // Set 11sp subtitle font size
                        ) // End of subtitle Text
                    } // End of title Column
                } // End of header Row
// Blank line
                HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp) // Draw subtle divider below header
                Text(
                    text = "ACTIVE OCR ENGINE MODE",
                    color = CaramelLight,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ProcessingEngine.entries.forEach { mode ->
                        val active = engineMode == mode
                        val modeTint = when (mode) {
                            ProcessingEngine.ML_KIT -> Color(0xFF81C784)
                            ProcessingEngine.TESSERACT -> Color(0xFF4DD0E1)
                            ProcessingEngine.AI -> CaramelAccent
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) modeTint.copy(alpha = 0.18f) else DarkBrown900.copy(alpha = 0.7f),
                            border = BorderStroke(if (active) 1.4.dp else 0.8.dp, if (active) modeTint else GlassBorder),
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    modelManager.setEngineMode(mode)
                                    Toast.makeText(context, "Active OCR: ${mode.displayLabel}", Toast.LENGTH_SHORT).show()
                                }
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "${mode.glyph} ${mode.shortBadge}",
                                    color = if (active) modeTint else WarmOffWhite,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 11.sp,
                                    maxLines = 1
                                )
                                Text(
                                    text = when (mode) {
                                        ProcessingEngine.ML_KIT -> "ML + Tess"
                                        ProcessingEngine.TESSERACT -> "Tess + YOLO"
                                        ProcessingEngine.AI -> "Hybrid VLM"
                                    },
                                    color = WarmMutedWhite,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
// Blank line
                // Section label introducing on-device compact (<2 GB) multimodal Vision models
                Text( // Render uppercase section header above model list
                    text = "SELECT ON-DEVICE AI ENGINE (<2 GB)", // Display model list section heading
                    color = CaramelLight, // Tint section header in light caramel
                    fontSize = 11.sp, // Set compact 11sp label size
                    fontWeight = FontWeight.Bold, // Emphasize section label with bold weight
                    modifier = Modifier.fillMaxWidth() // Left-align section label across full width
                ) // End of section header Text
// Blank line
                Column( // Stack selectable cards for every AiModelType entry
                    modifier = Modifier.fillMaxWidth(), // Expand model card list to full width
                    verticalArrangement = Arrangement.spacedBy(8.dp) // Separate each model card by 8dp
                ) { // Begin model cards Column
                    AiModelType.entries.forEach { modelType -> // Iterate over supported AI model entries
                        val isSelected = modelType == selectedModelType // Check whether this card represents the active model selection
                        val isInstalled = availableModels[modelType] != null // Check asynchronous map for local installation presence
// Blank line
                        Surface( // Render interactive card for an individual AI model option
                            shape = RoundedCornerShape(14.dp), // Round model card corners to 14dp
                            color = if (isSelected) DarkBrown800 else DarkBrown900.copy(alpha = 0.7f), // Highlight selected card background
                            border = BorderStroke( // Configure border stroke width and color based on selection state
                                if (isSelected) 1.5.dp else 0.8.dp, // Thicken border to 1.5dp when selected
                                if (isSelected) CaramelAccent else GlassBorder // Highlight selected card with caramel border
                            ), // End of card BorderStroke
                            modifier = Modifier // Make full card width tappable to select this model
                                .fillMaxWidth() // Span full dialog column width
                                .clickable { // Handle user tap on model card
                                    modelManager.selectModelType(modelType) // Switch active AI model type in manager
                                } // End of clickable modifier
                        ) { // Begin model card Surface content
                            Row( // Arrange custom radio indicator and model metadata horizontally
                                modifier = Modifier // Apply full width and inner card padding
                                    .fillMaxWidth() // Span entire card width
                                    .padding(12.dp), // Pad card contents by 12dp
                                verticalAlignment = Alignment.CenterVertically, // Center radio circle vertically against metadata
                                horizontalArrangement = Arrangement.spacedBy(10.dp) // Space radio indicator 10dp from text column
                            ) { // Begin card inner Row
                                // Custom circular radio button indicator
                                Box( // Draw outer ring of radio selection indicator
                                    modifier = Modifier // Configure 18dp circular bordered box
                                        .size(18.dp) // Set outer ring diameter to 18dp
                                        .clip(CircleShape) // Clip box to circular shape
                                        .border( // Draw 2dp circular border around radio ring
                                            2.dp, // Set border thickness to 2dp
                                            if (isSelected) CaramelAccent else DarkBrown600, // Color ring caramel when selected
                                            CircleShape // Match border to circular geometry
                                        ), // End of border modifier
                                    contentAlignment = Alignment.Center // Center inner filled dot inside outer ring
                                ) { // Begin radio indicator Box
                                    if (isSelected) { // Draw solid inner dot only when this model is selected
                                        Box( // Render filled caramel center dot
                                            modifier = Modifier // Size and fill inner radio dot
                                                .size(10.dp) // Set inner dot diameter to 10dp
                                                .clip(CircleShape) // Clip inner dot to circle
                                                .background(CaramelAccent) // Fill inner dot with caramel accent color
                                        ) // End of inner radio dot Box
                                    } // End of selected dot conditional
                                } // End of outer radio indicator Box
// Blank line
                                Column(modifier = Modifier.weight(1f)) { // Stack model name, description, and install metadata
                                    Row( // Display model display name alongside parameter count pill
                                        verticalAlignment = Alignment.CenterVertically, // Align name and parameter badge vertically
                                        horizontalArrangement = Arrangement.spacedBy(6.dp) // Separate name and parameter badge by 6dp
                                    ) { // Begin title and parameter badge Row
                                        Text( // Render human-readable AI model name
                                            text = modelType.displayName, // Show displayName (e.g., Qwen2-VL 2B, InternVL3.5 2B, Apple FastVLM 0.5B)
                                            color = if (isSelected) WarmOffWhite else WarmMutedWhite, // Brighten text when selected
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold, // Bolden active model name
                                            fontSize = 14.sp // Set 14sp model title size
                                        ) // End of model name Text
                                        Surface( // Render compact parameter count chip (e.g., "0.9B VLM", "3B VLM")
                                            shape = RoundedCornerShape(6.dp), // Round chip corners to 6dp
                                            color = if (isSelected) CaramelAccent.copy(alpha = 0.15f) else DarkBrown700 // Tint chip background by selection
                                        ) { // Begin parameter chip Surface
                                            Text( // Display model parameter count badge text
                                                text = modelType.parameterCount, // Show parameter count string from enum
                                                color = if (isSelected) CaramelAccent else WarmSubtle, // Highlight badge text in caramel when selected
                                                fontSize = 9.sp, // Use compact 9sp badge typography
                                                fontWeight = FontWeight.Bold, // Render badge text in bold
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp) // Apply tight badge padding
                                            ) // End of parameter count Text
                                        } // End of parameter chip Surface
                                    } // End of title and parameter badge Row
// Blank line
                                    Text( // Display concise capability summary for this AI model
                                        text = modelType.description, // Show enum description text
                                        color = WarmSubtle, // Render description in muted warm tone
                                        fontSize = 10.5.sp, // Set compact 10.5sp description font size
                                        maxLines = 2, // Limit description to two lines for compact cards
                                        overflow = TextOverflow.Ellipsis // Ellipsize text exceeding two lines
                                    ) // End of model description Text
// Blank line
                                    Spacer(modifier = Modifier.height(3.dp)) // Insert 3dp vertical gap above runtime and format chips
// Blank line
                                    Row( // Display runtime framework implementation and file format tags
                                        verticalAlignment = Alignment.CenterVertically, // Center tags vertically
                                        horizontalArrangement = Arrangement.spacedBy(6.dp) // Space tags by 6dp
                                    ) { // Begin runtime and format row
                                        Surface( // Runtime implementation badge
                                            shape = RoundedCornerShape(4.dp), // Rounded chip shape
                                            color = if (isSelected) CaramelAccent.copy(alpha = 0.20f) else DarkBrown700 // Subtle background
                                        ) { // Chip surface
                                            Text( // Implementation label
                                                text = modelType.runtimeFramework.displayName, maxLines = 1, softWrap = false, // Keep runtime badge on one line
                                                color = if (isSelected) CaramelAccent else CaramelLight, // Text color
                                                fontSize = 9.sp, // 9sp text size
                                                fontWeight = FontWeight.Bold, // Bold weight
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp) // Padding
                                            ) // End text
                                        } // End chip
                                        Surface( // Format badge
                                            shape = RoundedCornerShape(4.dp), // Rounded chip shape
                                            color = DarkBrown700 // Background
                                        ) { // Chip surface
                                            Text( // Format label
                                                text = modelType.primaryFormat, maxLines = 1, softWrap = false, // Keep format badge on one line
                                                color = WarmSubtle, // Color
                                                fontSize = 9.sp, // 9sp text
                                                fontWeight = FontWeight.Medium, // Medium weight
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp) // Padding
                                            ) // End text
                                        } // End chip
                                    } // End runtime and format row
// Blank line
                                    Spacer(modifier = Modifier.height(2.dp)) // Insert 2dp vertical gap above size and status row
// Blank line
                                    Row( // Show approximate download size beside installation status indicator
                                        verticalAlignment = Alignment.CenterVertically, // Center size and status labels vertically
                                        horizontalArrangement = Arrangement.spacedBy(8.dp) // Space size and install status 8dp apart
                                    ) { // Begin size and install status Row
                                        Text( // Display approximate quantized footprint in megabytes
                                            text = "Size: ~${modelType.approxSizeMb} MB", // Format approximate model size
                                            color = CaramelLight, // Tint size label in light caramel
                                            fontSize = 10.sp // Set 10sp metadata font size
                                        ) // End of model size Text
                                        Text( // Display whether model weights are currently present on local storage
                                            text = if (isInstalled) "•  Installed" else "•  Not Downloaded", // Show installation state label
                                            color = if (isInstalled) Color(0xFF81C784) else Color(0xFFFFB74D), // Color green if installed or amber if missing
                                            fontSize = 10.sp, // Set 10sp status font size
                                            fontWeight = FontWeight.Medium // Use medium weight for status readability
                                        ) // End of installation status Text
                                    } // End of size and install status Row
                                } // End of model metadata Column
                            } // End of card inner Row
                        } // End of model card Surface
                    } // End of AiModelType iteration loop
                } // End of model cards Column
// Blank line
                HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp) // Draw divider between model cards and runtime status card
// Blank line
                // Current Model Status Card summarizing runtime state and active hardware backend
                Surface( // Render status card container
                    shape = RoundedCornerShape(12.dp), // Round status card corners to 12dp
                    color = DarkBrown800, // Fill card with DarkBrown800 surface tone
                    border = BorderStroke(0.8.dp, GlassBorder), // Outline status card with thin glass border
                    modifier = Modifier.fillMaxWidth() // Expand status card across full dialog width
                ) { // Begin status card Surface
                    Column( // Stack status headline, expandable log message, and active backend label
                        modifier = Modifier.padding(12.dp), // Pad status card contents by 12dp
                        verticalArrangement = Arrangement.spacedBy(6.dp) // Separate status lines by 6dp
                    ) { // Begin status card Column
                        Row( // Align colored state indicator dot beside status headline
                            verticalAlignment = Alignment.CenterVertically, // Center dot and headline text vertically
                            horizontalArrangement = Arrangement.spacedBy(8.dp) // Space dot 8dp from headline text
                        ) { // Begin status headline Row
                            val isError = statusMessage.contains("Failed", ignoreCase = true) || // Flag failure keywords in status message
                                statusMessage.contains("Error", ignoreCase = true) || // Flag error keywords in status message
                                statusMessage.contains("Unavailable", ignoreCase = true) // Flag unavailable runtime state in status message
// Blank line
                            Box( // Draw 8dp circular health indicator dot
                                modifier = Modifier // Configure dot size, circular clip, and state-driven fill color
                                    .size(8.dp) // Size health dot to 8x8 dp
                                    .clip(CircleShape) // Clip health dot to circle
                                    .background( // Select dot fill color from current engine lifecycle state
                                        when { // Evaluate priority-ordered engine states
                                            isModelReady -> Color(0xFF81C784) // Green when model is loaded and ready
                                            isDownloading -> CaramelAccent // Caramel while model weights are downloading
                                            isError -> Color(0xFFE57373) // Soft red when an error or fallback occurred
                                            else -> Color(0xFFFFB74D) // Amber when model is uninitialized or not installed
                                        } // End of dot color when expression
                                    ) // End of background modifier
                            ) // End of health indicator dot Box
                            Text( // Render concise status headline for selected model
                                text = when { // Select headline string matching current lifecycle state
                                    isModelReady -> "Status: ${selectedModelType.displayName} Active" // Confirm active ready model
                                    isDownloading -> "Status: Downloading ${selectedModelType.displayName}" // Indicate active download
                                    isError -> "Status: Engine Fallback Active" // Indicate graceful fallback on error
                                    modelFile != null -> "Status: Initializing Runtime" // Indicate runtime warm-up when file exists
                                    else -> "Status: ${selectedModelType.displayName} Not Installed" // Indicate weights need download/import
                                }, // End of status headline when expression
                                color = WarmOffWhite, // Render headline in high-contrast warm off-white
                                fontWeight = FontWeight.SemiBold, // Use semi-bold weight for status headline
                                fontSize = 13.sp // Set 13sp headline font size
                            ) // End of status headline Text
                        } // End of status headline Row
// Blank line
                        var isStatusExpanded by remember { mutableStateOf(false) } // Track whether detailed status message is expanded
                        Text( // Display detailed runtime message (tap to toggle 3 lines vs 20 lines)
                            text = statusMessage, // Bind latest statusMessage flow text
                            color = WarmMutedWhite, // Tint details in warm muted white
                            fontSize = 11.sp, // Set 11sp detail font size
                            maxLines = if (isStatusExpanded) 20 else 3, // Expand up to 20 lines on tap or collapse to 3
                            overflow = TextOverflow.Ellipsis, // Ellipsize truncated status details
                            modifier = Modifier.clickable { isStatusExpanded = !isStatusExpanded } // Toggle expansion when tapped
                        ) // End of status detail Text
// Blank line
                        Text( // Display active runtime framework implementation
                            text = "Implementation: ${selectedModelType.runtimeFramework.displayName} (${selectedModelType.primaryFormat})", // Runtime framework and file format
                            color = CaramelAccent, // Caramel accent highlight
                            fontSize = 11.sp, // 11sp font size
                            fontWeight = FontWeight.SemiBold // Semi-bold weight
                        ) // End of implementation Text
                        Text( // Display pipeline architecture
                            text = "Architecture: ML Kit Paragraph Layout + <2 GB Vision Crop Escalation", // Honest hybrid pipeline description
                            color = WarmMutedWhite, // Soft warm white text
                            fontSize = 10.5.sp // 10.5sp font size
                        ) // End of architecture Text
// Blank line
                        val backend = modelManager.inferenceService?.activeBackend // Read active hardware backend string if loaded
                        if (!backend.isNullOrBlank()) { // Display acceleration line only when backend info is non-empty
                            val cleanBackend = backend.lines().firstOrNull()?.take(80) ?: backend // Trim multi-line backend info to single concise line
                            Text( // Render active GPU/NPU/CPU acceleration summary
                                text = "Active Acceleration: $cleanBackend", // Format active hardware backend label
                                color = CaramelLight, // Highlight acceleration info in light caramel
                                fontSize = 11.sp, // Set 11sp font size
                                fontWeight = FontWeight.Medium // Use medium weight for emphasis
                            ) // End of active acceleration Text
                        } // End of non-blank backend check
                    } // End of status card Column
                } // End of status card Surface
// Blank line
                // Linear download progress bar shown while background model download is active
                if (isDownloading) { // Render progress bar section only during active downloads
                    Column( // Stack progress track above filename and percentage row
                        modifier = Modifier.fillMaxWidth(), // Span full dialog width
                        verticalArrangement = Arrangement.spacedBy(4.dp) // Space bar and percentage labels 4dp apart
                    ) { // Begin download progress Column
                        LinearProgressIndicator( // Render determinate download progress bar
                            progress = { progress }, // Provide current 0..1 download progress lambda
                            modifier = Modifier // Size and clip progress bar track
                                .fillMaxWidth() // Stretch bar across full width
                                .height(6.dp) // Set bar thickness to 6dp
                                .clip(RoundedCornerShape(3.dp)), // Pill-round ends of progress bar
                            color = CaramelAccent, // Fill completed portion with caramel accent
                            trackColor = DarkBrown600 // Tint remaining track with DarkBrown600
                        ) // End of LinearProgressIndicator
                        Row( // Place downloading label on left and integer percentage on right
                            modifier = Modifier.fillMaxWidth(), // Span full width
                            horizontalArrangement = Arrangement.SpaceBetween // Push label and percentage to opposite edges
                        ) { // Begin progress caption Row
                            Text( // Show which model is currently downloading
                                text = "Downloading ${selectedModelType.displayName}", // Format active download label
                                color = WarmSubtle, // Render caption in subtle warm gray-brown
                                fontSize = 11.sp // Set 11sp caption font size
                            ) // End of downloading caption Text
                            Text( // Show numeric percentage completed
                                text = "${(progress * 100).toInt()}%", // Convert 0..1 progress float to integer percentage
                                color = CaramelAccent, // Highlight percentage in caramel accent
                                fontWeight = FontWeight.Bold, // Bolden percentage readout
                                fontSize = 11.sp // Set 11sp percentage font size
                            ) // End of percentage Text
                        } // End of progress caption Row
                    } // End of download progress Column
                } // End of active download progress conditional
// Blank line
                // Optional custom URL input field revealed when showUrlField is toggled on
                if (showUrlField) { // Render text field only when user expands custom URL option
                    OutlinedTextField( // Provide single-line URL input field for custom HuggingFace/mirror weights
                        value = customDownloadUrl, // Bind current custom URL string state
                        onValueChange = { customDownloadUrl = it }, // Update custom URL state on text input
                        label = { Text("Custom Model Download URL", fontSize = 11.sp) }, // Show field label
                        placeholder = { Text("https://...", fontSize = 11.sp) }, // Show HTTPS placeholder hint
                        singleLine = true, // Restrict URL input to a single horizontal line
                        modifier = Modifier.fillMaxWidth(), // Stretch input field across dialog width
                        colors = OutlinedTextFieldDefaults.colors( // Style text field borders and text for dark brown theme
                            focusedBorderColor = CaramelAccent, // Highlight border in caramel when focused
                            unfocusedBorderColor = DarkBrown600, // Use subtle dark brown border when unfocused
                            focusedTextColor = WarmOffWhite, // Render typed URL text in warm off-white when focused
                            unfocusedTextColor = WarmOffWhite // Keep typed URL text warm off-white when unfocused
                        ) // End of OutlinedTextField color customization
                    ) // End of custom URL OutlinedTextField
                } // End of custom URL field conditional
// Blank line
                // Primary and secondary action buttons (Download / Cancel / Import Local File / Close)
                Column( // Stack action buttons vertically at bottom of dialog
                    modifier = Modifier.fillMaxWidth(), // Span full dialog width
                    verticalArrangement = Arrangement.spacedBy(8.dp) // Separate action buttons by 8dp
                ) { // Begin actions Column
                    if (isDownloading) { // Show Cancel Download button while a download job is active
                        OutlinedButton( // Render red-tinted outlined button to abort ongoing download
                            onClick = { modelManager.cancelDownload() }, // Cancel active HTTP download job
                            modifier = Modifier.fillMaxWidth(), // Span full dialog width
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE57373)) // Tint label soft error red
                        ) { // Begin Cancel button content
                            Text("Cancel Download") // Display Cancel Download action text
                        } // End of Cancel Download OutlinedButton
                    } else { // Show Download and Select Local Model buttons when idle
                        val isCurrentModelInstalled = availableModels[selectedModelType] != null // Check if selected model already exists on disk
// Blank line
                        Button( // Render primary caramel button to download or re-download selected model
                            onClick = { // Trigger background download using custom URL if non-blank or default URL
                                modelManager.startDownload(customDownloadUrl.takeIf { it.isNotBlank() }) // Start model download in manager
                            }, // End of Download button click handler
                            colors = ButtonDefaults.buttonColors( // Style primary button with caramel fill and dark brown text
                                containerColor = CaramelAccent, // Fill button container with warm caramel accent
                                contentColor = DarkBrown900 // Contrast button label in deep DarkBrown900
                            ), // End of primary button colors
                            modifier = Modifier.fillMaxWidth() // Expand primary button across full width
                        ) { // Begin Download button content
                            Text( // Display context-sensitive Download or Re-download label
                                text = if (!isCurrentModelInstalled) { // Include approximate MB size when not yet installed
                                    "Download ${selectedModelType.displayName} (~${selectedModelType.approxSizeMb} MB)" // Prompt initial model download
                                } else { // Offer re-download when weights are already installed
                                    "Re-download ${selectedModelType.displayName}" // Prompt model re-download
                                }, // End of button label conditional
                                fontWeight = FontWeight.Bold // Render primary CTA label in bold
                            ) // End of Download button Text
                        } // End of primary Download Button
// Blank line
                        // Local file picker button supporting .onnx, .litertlm, and .gguf weight bundles
                        OutlinedButton( // Render frosted-border secondary button for local model file selection
                            onClick = { // Launch Android document picker filtered to binary streams
                                filePickerLauncher.launch( // Invoke registered OpenDocument launcher
                                    arrayOf( // Pass accepted MIME types for model weight files
                                        "*/*", // Allow any file extension on devices that misclassify model binaries
                                        "application/octet-stream", // Match generic binary model weights
                                        "application/x-binary" // Match alternate binary MIME type
                                    ) // End of MIME types array
                                ) // End of filePickerLauncher.launch call
                            }, // End of local file button click handler
                            modifier = Modifier.fillMaxWidth(), // Expand button across full dialog width
                            border = BorderStroke(1.dp, GlassBorderSpecular), // Draw specular glass outline border
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite) // Tint label warm off-white
                        ) { // Begin local model button content
                            Text("Select Local Vision Model (.litertlm)", fontSize = 12.sp) // Display supported LiteRT-LM format
                        } // End of local model OutlinedButton
                    } // End of downloading vs idle action branch

                    HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp)

                    // Phase 3 Format-Accurate Layout Engine (DocLayout-YOLO ONNX — active in BOTH ML Kit & AI Mode)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = DarkBrown900.copy(alpha = 0.75f),
                        border = BorderStroke(1.dp, GlassBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (layoutModelFile != null) Color(0xFF81C784) else CaramelAccent)
                                )
                                Text(
                                    text = "Format Layout Engine: DocLayout-YOLO ONNX",
                                    color = WarmOffWhite,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 12.5.sp
                                )
                            }
                            Text(
                                text = layoutStatusMessage,
                                color = WarmMutedWhite,
                                fontSize = 10.5.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (isDownloadingLayout) {
                                LinearProgressIndicator(
                                    progress = { layoutProgress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = CaramelAccent,
                                    trackColor = DarkBrown600
                                )
                                OutlinedButton(
                                    onClick = { modelManager.cancelLayoutModelDownload() },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE57373))
                                ) {
                                    Text("Cancel Layout Download (${(layoutProgress * 100).toInt()}%)", fontSize = 11.5.sp)
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { modelManager.startLayoutModelDownload() },
                                        modifier = Modifier.weight(1f),
                                        border = BorderStroke(1.dp, CaramelAccent),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = CaramelAccent)
                                    ) {
                                        Text(
                                            text = if (layoutModelFile == null) "Download (~77 MB)" else "Re-download",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            layoutPickerLauncher.launch(arrayOf("*/*", "application/octet-stream"))
                                        },
                                        modifier = Modifier.weight(1f),
                                        border = BorderStroke(1.dp, GlassBorderSpecular),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite)
                                    ) {
                                        Text("Import .onnx", fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
// Blank line
                    Row( // Place Custom URL toggle on bottom-left and Close button on bottom-right
                        modifier = Modifier.fillMaxWidth(), // Span full dialog width
                        horizontalArrangement = Arrangement.SpaceBetween, // Separate footer buttons to opposite edges
                        verticalAlignment = Alignment.CenterVertically // Vertically align footer text buttons
                    ) { // Begin footer Row
                        TextButton( // Render toggle button showing or hiding custom URL input field
                            onClick = { showUrlField = !showUrlField } // Flip custom URL field visibility state
                        ) { // Begin Custom URL TextButton content
                            Text( // Display toggle label matching current visibility state
                                text = if (showUrlField) "Hide Custom URL" else "Custom URL", // Switch label text
                                fontSize = 11.sp, // Use compact 11sp footer font size
                                color = CaramelAccent // Tint toggle label in caramel accent
                            ) // End of Custom URL toggle Text
                        } // End of Custom URL TextButton
// Blank line
                        TextButton(onClick = onDismiss) { // Render Close button dismissing the AI Hub dialog
                            Text("Close", color = WarmMutedWhite) // Display muted Close button label
                        } // End of Close TextButton
                    } // End of footer Row
                } // End of actions Column
            } // End of main dialog Column
        } // End of outer dialog Surface
    } // End of modal Dialog
} // End of AiModelSetupDialog composable
