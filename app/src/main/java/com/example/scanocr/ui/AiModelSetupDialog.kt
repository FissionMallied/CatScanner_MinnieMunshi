package com.example.scanocr.ui // Declare UI package for ScanOCR Jetpack Compose dialogs and screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.scanocr.ai.AiGpuExecutionMode
import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelRuntimeState
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ProcessingEngine
import com.example.scanocr.ai.ResumableModelDownloader
import com.example.scanocr.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * AI Model Hub Dialog:
 * - Compact dropdown selector for choosing among <2 GB LiteRT-LM Vision VLMs (Qwen2-VL 2B,
 *   Qwen3.5 0.8B VL, InternVL3.5 2B / 1B, Apple FastVLM 0.5B) and ONNX Layout engines
 *   (DocLayout-YOLO ONNX & Bodhan AI IndicOCR Layout).
 * - Explicit lifecycle status box clearly showing Loading, Loaded (Standby), Active, Not Loaded,
 *   Downloading, Paused (Resumable), Not Installed, or Error.
 * - Background Foreground Service downloading with live notification progress and HTTP Range resume.
 */
@Composable
fun AiModelSetupDialog(
    modelManager: AiModelManager,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val engineMode by modelManager.engineMode.collectAsState()
    val selectedModelType by modelManager.selectedModelType.collectAsState()
    val modelFile by modelManager.modelFileState.collectAsState()
    val isDownloading by modelManager.isDownloading.collectAsState()
    val progress by modelManager.downloadProgress.collectAsState()
    val statusMessage by modelManager.statusMessage.collectAsState()
    val runtimeState by modelManager.runtimeState.collectAsState()
    val loadedModelType by modelManager.loadedModelType.collectAsState()
    val activeBackend by modelManager.activeBackendState.collectAsState()
    val gpuExecutionMode by modelManager.gpuExecutionMode.collectAsState()
    val lastGpuProbeRecord by modelManager.lastGpuProbeRecord.collectAsState()
    val aiDownloadSnap by modelManager.aiDownloadSnapshot.collectAsState()

    val selectedLayoutModelType by modelManager.selectedLayoutModelType.collectAsState()
    val layoutModelFile by modelManager.layoutModelFileState.collectAsState()
    val isDownloadingLayout by modelManager.isDownloadingLayoutModel.collectAsState()
    val layoutProgress by modelManager.layoutDownloadProgress.collectAsState()
    val layoutStatusMessage by modelManager.layoutStatusMessage.collectAsState()
    val layoutRuntimeState by modelManager.layoutRuntimeState.collectAsState()
    val layoutDownloadSnap by modelManager.layoutDownloadSnapshot.collectAsState()

    // Async disk scan for installed models and resumable .part downloads
    val availableModels by produceState(
        initialValue = emptyMap<AiModelType, File?>(),
        key1 = modelFile,
        key2 = isDownloading,
        key3 = selectedModelType
    ) {
        value = withContext(Dispatchers.IO) { modelManager.getAvailableModels() }
    }

    val partialAiDownloads by produceState(
        initialValue = emptyMap<AiModelType, ResumableModelDownloader.PartialDownloadInfo?>(),
        key1 = isDownloading,
        key2 = aiDownloadSnap,
        key3 = selectedModelType
    ) {
        value = withContext(Dispatchers.IO) { modelManager.getAllPartialAiDownloads() }
    }

    val availableLayoutModels by produceState(
        initialValue = emptyMap<LayoutModelType, File?>(),
        key1 = layoutModelFile,
        key2 = isDownloadingLayout,
        key3 = selectedLayoutModelType
    ) {
        value = withContext(Dispatchers.IO) { modelManager.getAvailableLayoutModels() }
    }

    val partialLayoutDownloads by produceState(
        initialValue = emptyMap<LayoutModelType, ResumableModelDownloader.PartialDownloadInfo?>(),
        key1 = isDownloadingLayout,
        key2 = layoutDownloadSnap,
        key3 = selectedLayoutModelType
    ) {
        value = withContext(Dispatchers.IO) { modelManager.getAllPartialLayoutDownloads() }
    }

    var aiDropdownExpanded by remember { mutableStateOf(false) }
    var layoutDropdownExpanded by remember { mutableStateOf(false) }
    var customDownloadUrl by remember { mutableStateOf("") }
    var showUrlField by remember { mutableStateOf(false) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val success = modelManager.importLocalModelFile(uri)
                Toast.makeText(
                    context,
                    if (success) "${selectedModelType.displayName} imported successfully!"
                    else "Failed to import selected model file.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    val layoutPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val ok = modelManager.importLocalLayoutModelFile(uri)
                Toast.makeText(
                    context,
                    if (ok) "${selectedLayoutModelType.displayName} imported & activated!"
                    else "Selected file is not a valid .onnx layout model.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = DarkGlassBarBg,
            border = BorderStroke(1.dp, GlassBorderSpecular),
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight()
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBrown800,
                        border = BorderStroke(1.dp, CaramelAccent.copy(alpha = 0.55f))
                    ) {
                        Text(
                            text = "✦ AI HUB",
                            color = CaramelAccent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Vision & OCR Model Hub",
                            color = WarmOffWhite,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Text(
                            text = "Resumable Background Downloads • LiteRT-LM",
                            color = CaramelLight,
                            fontSize = 11.sp
                        )
                    }
                }

                HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp)

                // Active OCR Processing Engine Selector (3 modes)
                Text(
                    text = "ACTIVE OCR ENGINE MODE",
                    color = CaramelLight,
                    fontSize = 10.5.sp,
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
                                        ProcessingEngine.TESSERACT -> "Tess + Layout"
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

                HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp)

                // =========================================================================
                // REHAULED AI VISION MODEL DROPDOWN SELECTOR (Replaces long scroll list)
                // =========================================================================
                Text(
                    text = "AI VISION MODEL (<2 GB)",
                    color = CaramelLight,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth()
                )

                val selectedIsInstalled = availableModels[selectedModelType] != null
                val selectedPartial = partialAiDownloads[selectedModelType]
                val isDownloadingSelected = isDownloading && aiDownloadSnap?.modelId == selectedModelType.id

                Box(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = DarkBrown800,
                        border = BorderStroke(1.2.dp, if (aiDropdownExpanded) CaramelAccent else GlassBorderSpecular),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { aiDropdownExpanded = true }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val triggerDotColor = when {
                                loadedModelType == selectedModelType && engineMode == ProcessingEngine.AI -> Color(0xFF81C784)
                                loadedModelType == selectedModelType -> Color(0xFF4DD0E1)
                                selectedIsInstalled -> Color(0xFF90CAF9)
                                selectedPartial != null -> Color(0xFFFFB74D)
                                else -> WarmSubtle
                            }
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(triggerDotColor)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = selectedModelType.displayName,
                                        color = WarmOffWhite,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Surface(
                                        shape = RoundedCornerShape(5.dp),
                                        color = CaramelAccent.copy(alpha = 0.18f)
                                    ) {
                                        Text(
                                            text = selectedModelType.parameterCount,
                                            color = CaramelAccent,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                val subBadge = when {
                                    loadedModelType == selectedModelType && engineMode == ProcessingEngine.AI -> "Active in memory"
                                    loadedModelType == selectedModelType -> "Loaded (Standby)"
                                    selectedIsInstalled -> "Installed on disk"
                                    selectedPartial != null -> {
                                        val pct = (selectedPartial.progressFraction * 100).toInt()
                                        "Paused • Resume ($pct%)"
                                    }
                                    else -> "Not downloaded"
                                }
                                Text(
                                    text = "~${selectedModelType.approxSizeMb} MB • $subBadge",
                                    color = CaramelLight,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = if (aiDropdownExpanded) "▲" else "▼",
                                color = CaramelAccent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = aiDropdownExpanded,
                        onDismissRequest = { aiDropdownExpanded = false },
                        modifier = Modifier
                            .background(DarkBrown800)
                            .widthIn(min = 270.dp, max = 340.dp)
                    ) {
                        AiModelType.entries.forEach { modelType ->
                            val isSel = modelType == selectedModelType
                            val isInst = availableModels[modelType] != null
                            val isLoaded = loadedModelType == modelType
                            val partial = partialAiDownloads[modelType]

                            val tagText = when {
                                isLoaded && engineMode == ProcessingEngine.AI -> "ACTIVE"
                                isLoaded -> "LOADED"
                                isDownloading && aiDownloadSnap?.modelId == modelType.id -> "DL ${(progress * 100).toInt()}%"
                                isInst -> "Installed"
                                partial != null -> "Resume ${(partial.progressFraction * 100).toInt()}%"
                                else -> "Download"
                            }
                            val tagColor = when {
                                isLoaded && engineMode == ProcessingEngine.AI -> Color(0xFF81C784)
                                isLoaded -> Color(0xFF4DD0E1)
                                isInst -> Color(0xFF90CAF9)
                                partial != null -> Color(0xFFFFB74D)
                                else -> WarmSubtle
                            }

                            DropdownMenuItem(
                                onClick = {
                                    aiDropdownExpanded = false
                                    modelManager.selectModelType(modelType)
                                },
                                text = {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                if (isSel) {
                                                    Text("✓", color = CaramelAccent, fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                                                }
                                                Text(
                                                    text = modelType.displayName,
                                                    color = if (isSel) CaramelAccent else WarmOffWhite,
                                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Text(
                                                text = "${modelType.badge} • ~${modelType.approxSizeMb} MB",
                                                color = WarmSubtle,
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = tagColor.copy(alpha = 0.16f),
                                            border = BorderStroke(0.6.dp, tagColor.copy(alpha = 0.55f))
                                        ) {
                                            Text(
                                                text = tagText,
                                                color = tagColor,
                                                fontSize = 9.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    }
                }

                // Compact Selected Model Description Strip
                Text(
                    text = selectedModelType.description,
                    color = WarmSubtle,
                    fontSize = 10.5.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )

                // =========================================================================
                // UPGRADED RUNTIME STATUS BOX (Loading / Loaded / Active / Not Loaded / etc.)
                // =========================================================================
                val stateColor = when (runtimeState) {
                    AiModelRuntimeState.ACTIVE -> Color(0xFF81C784)
                    AiModelRuntimeState.LOADED_STANDBY -> Color(0xFF4DD0E1)
                    AiModelRuntimeState.LOADING -> CaramelAccent
                    AiModelRuntimeState.DOWNLOADING -> Color(0xFF4DD0E1)
                    AiModelRuntimeState.INSTALLED_NOT_LOADED -> Color(0xFF90CAF9)
                    AiModelRuntimeState.PAUSED_RESUMABLE -> Color(0xFFFFB74D)
                    AiModelRuntimeState.NOT_INSTALLED -> WarmSubtle
                    AiModelRuntimeState.ERROR -> Color(0xFFE57373)
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = DarkBrown800,
                    border = BorderStroke(1.dp, stateColor.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // Top status row: spinner/dot + title + vivid lifecycle badge
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                if (runtimeState == AiModelRuntimeState.LOADING || runtimeState == AiModelRuntimeState.DOWNLOADING) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp,
                                        color = stateColor
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(9.dp)
                                            .clip(CircleShape)
                                            .background(stateColor)
                                    )
                                }
                                Text(
                                    text = selectedModelType.displayName,
                                    color = WarmOffWhite,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = stateColor.copy(alpha = 0.18f),
                                border = BorderStroke(0.8.dp, stateColor.copy(alpha = 0.7f))
                            ) {
                                Text(
                                    text = if (runtimeState == AiModelRuntimeState.DOWNLOADING) {
                                        "DOWNLOADING ${(progress * 100).toInt()}%"
                                    } else {
                                        runtimeState.badgeLabel.uppercase()
                                    },
                                    color = stateColor,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }

                        // Explicit human-readable lifecycle explanation
                        val lifecycleSummary = when (runtimeState) {
                            AiModelRuntimeState.ACTIVE -> "Model is loaded in memory and actively accelerating ✦ AI OCR."
                            AiModelRuntimeState.LOADED_STANDBY -> "Model is loaded in memory (standby). Switch OCR mode to ✦ AI to activate."
                            AiModelRuntimeState.LOADING -> "Loading LiteRT-LM weights into memory — please wait..."
                            AiModelRuntimeState.DOWNLOADING -> "Downloading in background (progress shown in phone notification bar)."
                            AiModelRuntimeState.INSTALLED_NOT_LOADED -> "Weights installed on disk, currently NOT loaded in RAM."
                            AiModelRuntimeState.PAUSED_RESUMABLE -> "Partial download saved safely — tap Resume to continue from where it stopped."
                            AiModelRuntimeState.NOT_INSTALLED -> "Not downloaded yet. Download in background or import a local .litertlm file."
                            AiModelRuntimeState.ERROR -> "Model could not initialize — safely using Google ML Kit fallback."
                        }
                        Text(
                            text = lifecycleSummary,
                            color = WarmOffWhite.copy(alpha = 0.92f),
                            fontSize = 11.sp
                        )

                        // Show which other model is currently loaded in RAM if browsing a different model
                        if (loadedModelType != null && loadedModelType != selectedModelType) {
                            Text(
                                text = "Currently loaded in RAM: ${loadedModelType!!.displayName} (${if (engineMode == ProcessingEngine.AI) "Active" else "Standby"})",
                                color = Color(0xFF4DD0E1),
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        var isStatusExpanded by remember { mutableStateOf(false) }
                        Text(
                            text = statusMessage,
                            color = WarmMutedWhite,
                            fontSize = 10.5.sp,
                            maxLines = if (isStatusExpanded) 12 else 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { isStatusExpanded = !isStatusExpanded }
                        )

                        if (activeBackend.isNotBlank() && loadedModelType == selectedModelType) {
                            Text(
                                text = "Acceleration: ${activeBackend.lines().firstOrNull()?.take(80) ?: activeBackend}",
                                color = CaramelLight,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        // Compact Option 1 GPU Backend Selector (Auto Safe / Mali Split GPU Probe / Force CPU)
                        HorizontalDivider(color = DarkBrown600.copy(alpha = 0.7f), thickness = 0.6.dp)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "HARDWARE BACKEND",
                                color = WarmSubtle,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (gpuExecutionMode == AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED) {
                                Text(
                                    text = "Re-test GPU",
                                    color = CaramelAccent,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable {
                                            modelManager.resetMaliGpuProbeAndReload()
                                            Toast.makeText(context, "Re-running Option 1 Mali GPU probe...", Toast.LENGTH_SHORT).show()
                                        }
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            AiGpuExecutionMode.entries.forEach { mode ->
                                val selected = gpuExecutionMode == mode
                                val chipColor = when (mode) {
                                    AiGpuExecutionMode.AUTO_SAFE -> Color(0xFF81C784)
                                    AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED -> CaramelAccent
                                    AiGpuExecutionMode.FORCE_CPU -> Color(0xFF90CAF9)
                                }
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (selected) chipColor.copy(alpha = 0.18f) else DarkBrown900.copy(alpha = 0.6f),
                                    border = BorderStroke(if (selected) 1.1.dp else 0.7.dp, if (selected) chipColor else GlassBorder),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            modelManager.setGpuExecutionMode(mode)
                                            Toast.makeText(context, "AI Backend: ${mode.displayName}", Toast.LENGTH_SHORT).show()
                                        }
                                ) {
                                    Text(
                                        text = mode.shortBadge,
                                        color = if (selected) chipColor else WarmMutedWhite,
                                        fontSize = 10.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                        if (gpuExecutionMode == AiGpuExecutionMode.MALI_SPLIT_GPU_PROBED && lastGpuProbeRecord != null) {
                            val probe = lastGpuProbeRecord!!
                            Text(
                                text = if (probe.passed) {
                                    "Option 1 Probe: PASSED (${probe.latencyMs} ms, decode ${"%.1f".format(probe.decodeTokPerSec)} tok/s)"
                                } else {
                                    "Option 1 Probe: FALLBACK TO CPU (${probe.detail.take(72)})"
                                },
                                color = if (probe.passed) Color(0xFF81C784) else Color(0xFFFFB74D),
                                fontSize = 9.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Active AI Download Progress Bar (when downloading)
                if (isDownloading) {
                    val dlSnap = aiDownloadSnap
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = CaramelAccent,
                            trackColor = DarkBrown600
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val label = if (dlSnap != null && dlSnap.totalBytes > 0L) {
                                "${dlSnap.displayName}: ${ResumableModelDownloader.formatBytes(dlSnap.bytesDownloaded)} / ${ResumableModelDownloader.formatBytes(dlSnap.totalBytes)}"
                            } else {
                                "Downloading ${dlSnap?.displayName ?: selectedModelType.displayName}"
                            }
                            Text(
                                text = label,
                                color = WarmSubtle,
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                color = CaramelAccent,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                        }
                        Text(
                            text = "🔔 Running in background — safe to close this dialog or switch apps",
                            color = Color(0xFF4DD0E1),
                            fontSize = 10.sp
                        )
                    }
                }

                if (showUrlField) {
                    OutlinedTextField(
                        value = customDownloadUrl,
                        onValueChange = { customDownloadUrl = it },
                        label = { Text("Custom Model HTTPS URL", fontSize = 11.sp) },
                        placeholder = { Text("https://...", fontSize = 11.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CaramelAccent,
                            unfocusedBorderColor = DarkBrown600,
                            focusedTextColor = WarmOffWhite,
                            unfocusedTextColor = WarmOffWhite
                        )
                    )
                }

                // Primary & Secondary Action Buttons for Selected AI Vision Model
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isDownloadingSelected || isDownloading) {
                        OutlinedButton(
                            onClick = { modelManager.cancelDownload() },
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFB74D))
                        ) {
                            Text("Pause Download (Resume Later)", fontWeight = FontWeight.SemiBold)
                        }
                    } else if (selectedIsInstalled) {
                        when (runtimeState) {
                            AiModelRuntimeState.LOADING -> {
                                Button(
                                    onClick = {},
                                    enabled = false,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Loading ${selectedModelType.displayName}...")
                                }
                            }
                            AiModelRuntimeState.ACTIVE -> {
                                OutlinedButton(
                                    onClick = { modelManager.unloadInference() },
                                    modifier = Modifier.fillMaxWidth(),
                                    border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFB74D))
                                ) {
                                    Text("Unload Model from Memory", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            else -> {
                                Button(
                                    onClick = { modelManager.loadSelectedModel(activateAiMode = true) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = CaramelAccent,
                                        contentColor = DarkBrown900
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = if (runtimeState == AiModelRuntimeState.LOADED_STANDBY) {
                                            "Activate ${selectedModelType.displayName} (✦ AI Mode)"
                                        } else {
                                            "Load & Activate ${selectedModelType.displayName}"
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    modelManager.startDownload(
                                        customUrl = customDownloadUrl.takeIf { it.isNotBlank() },
                                        forceRestart = true
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(1.dp, GlassBorderSpecular),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite)
                            ) {
                                Text("Re-download", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    filePickerLauncher.launch(arrayOf("*/*", "application/octet-stream", "application/x-binary"))
                                },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(1.dp, GlassBorderSpecular),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite)
                            ) {
                                Text("Import .litertlm", fontSize = 11.sp)
                            }
                        }
                    } else {
                        // Not installed (may have resumable partial .part file on disk!)
                        Button(
                            onClick = {
                                modelManager.startDownload(
                                    customUrl = customDownloadUrl.takeIf { it.isNotBlank() },
                                    forceRestart = false
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CaramelAccent,
                                contentColor = DarkBrown900
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val btnText = if (selectedPartial != null && selectedPartial.bytesDownloaded > 0L) {
                                "Resume Download (${ResumableModelDownloader.formatBytes(selectedPartial.bytesDownloaded)} / ~${selectedModelType.approxSizeMb} MB)"
                            } else {
                                "Download in Background (~${selectedModelType.approxSizeMb} MB)"
                            }
                            Text(text = btnText, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (selectedPartial != null && selectedPartial.bytesDownloaded > 0L) {
                                OutlinedButton(
                                    onClick = { modelManager.discardPartialDownload(selectedModelType) },
                                    modifier = Modifier.weight(1f),
                                    border = BorderStroke(1.dp, Color(0xFFE57373).copy(alpha = 0.7f)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFE57373))
                                ) {
                                    Text("Discard Partial", fontSize = 11.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    filePickerLauncher.launch(arrayOf("*/*", "application/octet-stream", "application/x-binary"))
                                },
                                modifier = Modifier.weight(1f),
                                border = BorderStroke(1.dp, GlassBorderSpecular),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite)
                            ) {
                                Text("Import Local .litertlm", fontSize = 11.sp)
                            }
                        }
                    }

                    HorizontalDivider(color = DarkBrown600, thickness = 0.8.dp)

                    // =========================================================================
                    // NEURAL FORMAT LAYOUT ENGINE (ONNX) — Compact Dropdown + Resumable Download
                    // =========================================================================
                    val layoutStateColor = when (layoutRuntimeState) {
                        AiModelRuntimeState.ACTIVE -> Color(0xFF81C784)
                        AiModelRuntimeState.LOADING -> CaramelAccent
                        AiModelRuntimeState.DOWNLOADING -> Color(0xFF4DD0E1)
                        AiModelRuntimeState.PAUSED_RESUMABLE -> Color(0xFFFFB74D)
                        AiModelRuntimeState.ERROR -> Color(0xFFE57373)
                        else -> WarmSubtle
                    }
                    val selLayoutInstalled = availableLayoutModels[selectedLayoutModelType] != null
                    val selLayoutPartial = partialLayoutDownloads[selectedLayoutModelType]

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = DarkBrown900.copy(alpha = 0.78f),
                        border = BorderStroke(1.dp, GlassBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                                ) {
                                    if (layoutRuntimeState == AiModelRuntimeState.LOADING || layoutRuntimeState == AiModelRuntimeState.DOWNLOADING) {
                                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 2.dp, color = layoutStateColor)
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(layoutStateColor)
                                        )
                                    }
                                    Text(
                                        text = "Format Layout Engine (ONNX)",
                                        color = WarmOffWhite,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = layoutStateColor.copy(alpha = 0.16f)
                                ) {
                                    Text(
                                        text = if (layoutRuntimeState == AiModelRuntimeState.DOWNLOADING) {
                                            "DL ${(layoutProgress * 100).toInt()}%"
                                        } else {
                                            layoutRuntimeState.badgeLabel.uppercase()
                                        },
                                        color = layoutStateColor,
                                        fontSize = 8.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                            }

                            // Dropdown selector for ONNX Layout Engine
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = DarkBrown800,
                                    border = BorderStroke(1.dp, if (layoutDropdownExpanded) CaramelAccent else GlassBorder),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { layoutDropdownExpanded = true }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = selectedLayoutModelType.displayName,
                                                color = WarmOffWhite,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 12.5.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "~${selectedLayoutModelType.approxSizeMb} MB • " + when {
                                                    selLayoutInstalled -> "Installed"
                                                    selLayoutPartial != null -> "Paused (${(selLayoutPartial.progressFraction * 100).toInt()}%)"
                                                    else -> "Not Downloaded"
                                                },
                                                color = CaramelLight,
                                                fontSize = 10.sp
                                            )
                                        }
                                        Text(
                                            text = if (layoutDropdownExpanded) "▲" else "▼",
                                            color = CaramelAccent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                DropdownMenu(
                                    expanded = layoutDropdownExpanded,
                                    onDismissRequest = { layoutDropdownExpanded = false },
                                    modifier = Modifier
                                        .background(DarkBrown800)
                                        .widthIn(min = 250.dp, max = 320.dp)
                                ) {
                                    LayoutModelType.entries.forEach { lt ->
                                        val isSel = lt == selectedLayoutModelType
                                        val isInst = availableLayoutModels[lt] != null
                                        DropdownMenuItem(
                                            onClick = {
                                                layoutDropdownExpanded = false
                                                modelManager.selectLayoutModelType(lt)
                                            },
                                            text = {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.SpaceBetween
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = (if (isSel) "✓ " else "") + lt.displayName,
                                                            color = if (isSel) CaramelAccent else WarmOffWhite,
                                                            fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                                            fontSize = 12.5.sp
                                                        )
                                                        Text(
                                                            text = "~${lt.approxSizeMb} MB • .onnx",
                                                            color = WarmSubtle,
                                                            fontSize = 10.sp
                                                        )
                                                    }
                                                    Text(
                                                        text = if (isInst) "Installed" else "Download",
                                                        color = if (isInst) Color(0xFF81C784) else WarmSubtle,
                                                        fontSize = 9.5.sp,
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                }
                                            }
                                        )
                                    }
                                }
                            }

                            Text(
                                text = layoutStatusMessage,
                                color = WarmMutedWhite,
                                fontSize = 10.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )

                            if (isDownloadingLayout) {
                                LinearProgressIndicator(
                                    progress = { layoutProgress.coerceIn(0f, 1f) },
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
                                    border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFFB74D))
                                ) {
                                    Text("Pause Layout Download (${(layoutProgress * 100).toInt()}%)", fontSize = 11.sp)
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            modelManager.startLayoutModelDownload(forceRestart = selLayoutInstalled)
                                        },
                                        modifier = Modifier.weight(1f),
                                        border = BorderStroke(1.dp, CaramelAccent),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = CaramelAccent)
                                    ) {
                                        val lbl = when {
                                            selLayoutInstalled -> "Re-download"
                                            selLayoutPartial != null && selLayoutPartial.bytesDownloaded > 0L ->
                                                "Resume (${(selLayoutPartial.progressFraction * 100).toInt()}%)"
                                            else -> "Download (~${selectedLayoutModelType.approxSizeMb} MB)"
                                        }
                                        Text(text = lbl, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            layoutPickerLauncher.launch(arrayOf("*/*", "application/octet-stream"))
                                        },
                                        modifier = Modifier.weight(1f),
                                        border = BorderStroke(1.dp, GlassBorderSpecular),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = WarmOffWhite)
                                    ) {
                                        Text("Import .onnx", fontSize = 10.5.sp)
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { showUrlField = !showUrlField }) {
                            Text(
                                text = if (showUrlField) "Hide Custom URL" else "Custom URL",
                                fontSize = 11.sp,
                                color = CaramelAccent
                            )
                        }
                        TextButton(onClick = onDismiss) {
                            Text("Close", color = WarmMutedWhite)
                        }
                    }
                }
            }
        }
    }
}
