package com.example.scanocr.ui // Static in-layout activity panel rendered ONLY inside Saved Documents view (GalleryScreen)

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ModelDownloadSnapshot
import com.example.scanocr.ai.ResumableModelDownloader
import com.example.scanocr.background.BackgroundProcessingManager
import com.example.scanocr.background.BackgroundProcessingTask
import com.example.scanocr.ui.theme.*

/**
 * Static, non-floating activity section embedded inside the **Saved Documents** screen (`GalleryScreen`).
 *
 * - Participates strictly in normal vertical layout flow (NEVER floats over TopAppBar, camera, or buttons).
 * - System notifications are delivered exclusively through Android's notification service
 *   (`BackgroundProcessingService` and `ModelDownloadService`).
 * - Tracks all ongoing/recent document processing tasks and resumable background model downloads
 *   in one tidy collapsible card inside Saved Documents.
 */
@Composable
fun SavedDocumentsActivityPanel(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val modelManager = remember(context) { AiModelManager.getInstance(context) }

    val docTasks by BackgroundProcessingManager.activeTasks.collectAsState()
    val aiDownload by modelManager.aiDownloadSnapshot.collectAsState()
    val layoutDownload by modelManager.layoutDownloadSnapshot.collectAsState()

    val activeDownloads = remember(aiDownload, layoutDownload) {
        listOfNotNull(aiDownload, layoutDownload)
    }

    if (docTasks.isEmpty() && activeDownloads.isEmpty()) return

    var isExpanded by remember { mutableStateOf(true) }
    val runningDocCount = docTasks.count { it.isRunning }
    val runningDlCount = activeDownloads.count { it.isDownloading }
    val totalRunning = runningDocCount + runningDlCount

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
        border = BorderStroke(
            width = 1.dp,
            color = if (totalRunning > 0) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
            else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Static header bar with inline expand/collapse toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { isExpanded = !isExpanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    if (totalRunning > 0) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF2E7D32))
                        )
                    }
                    Text(
                        text = if (totalRunning > 0) {
                            "Ongoing Processing ($totalRunning active)"
                        } else {
                            "Recent Processing Activity"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (runningDocCount > 1) {
                        TextButton(
                            onClick = { BackgroundProcessingManager.cancelAllRunningTasks(context) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(24.dp)
                        ) {
                            Text(
                                text = "Cancel All",
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Text(
                        text = if (isExpanded) "Collapse ▲" else "Expand ▼",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (isExpanded) {
                docTasks.forEach { task ->
                    StaticDocumentTaskRow(
                        task = task,
                        onCancel = { BackgroundProcessingManager.cancelTask(context, task.id) },
                        onDismiss = { BackgroundProcessingManager.dismissTask(task.id) }
                    )
                }

                activeDownloads.forEach { dl ->
                    StaticModelDownloadRow(
                        snapshot = dl,
                        onPause = {
                            if (dl.isLayoutModel) modelManager.cancelLayoutModelDownload()
                            else modelManager.cancelDownload()
                        },
                        onResume = {
                            if (dl.isLayoutModel) {
                                modelManager.selectLayoutModelType(LayoutModelType.fromId(dl.modelId))
                                modelManager.startLayoutModelDownload()
                            } else {
                                modelManager.selectModelType(AiModelType.fromId(dl.modelId))
                                modelManager.startDownload()
                            }
                        },
                        onDismiss = {
                            if (dl.isLayoutModel) modelManager.dismissLayoutDownloadBanner()
                            else modelManager.dismissAiDownloadBanner()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun StaticDocumentTaskRow(
    task: BackgroundProcessingTask,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val accent = when {
        task.isCompleted -> Color(0xFF2E7D32)
        task.isError -> MaterialTheme.colorScheme.error
        task.isCancelled -> Color(0xFFE65100)
        else -> MaterialTheme.colorScheme.primary
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        border = BorderStroke(0.8.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (task.isRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = accent
                        )
                    } else {
                        Text(
                            text = when {
                                task.isCompleted -> "✓"
                                task.isCancelled -> "⊘"
                                else -> "⚠"
                            },
                            color = accent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                task.isCompleted -> "${task.type.displayName} Complete"
                                task.isCancelled -> "${task.type.displayName} Cancelled"
                                task.isError -> "${task.type.displayName} Failed"
                                else -> task.type.displayName
                            },
                            color = accent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = task.targetFileName?.let { "${task.documentName} → $it" } ?: task.documentName,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!task.isRunning) {
                    TextButton(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(26.dp)
                    ) {
                        Text("Dismiss", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (task.totalPages > 0) {
                            val pct = ((task.currentPage * 100f) / task.totalPages.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                            Text(
                                text = "${task.currentPage}/${task.totalPages} ($pct%)",
                                color = accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        TextButton(
                            onClick = onCancel,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text(
                                text = "Cancel",
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
            Text(
                text = task.statusMessage,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 10.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (task.isRunning) {
                if (task.totalPages > 0) {
                    LinearProgressIndicator(
                        progress = { (task.currentPage.toFloat() / task.totalPages.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                    )
                }
            }
        }
    }
}

@Composable
private fun StaticModelDownloadRow(
    snapshot: ModelDownloadSnapshot,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDismiss: () -> Unit
) {
    val accent = when {
        snapshot.isCompleted -> Color(0xFF2E7D32)
        snapshot.isError -> MaterialTheme.colorScheme.error
        snapshot.isPausedResumable -> Color(0xFFE65100)
        else -> CaramelAccent
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        border = BorderStroke(0.8.dp, accent.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (snapshot.isDownloading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 2.dp,
                            color = accent
                        )
                    } else {
                        Text(
                            text = when {
                                snapshot.isCompleted -> "✓"
                                snapshot.isPausedResumable -> "⏸"
                                else -> "⚠"
                            },
                            color = accent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                snapshot.isDownloading -> "Downloading ${snapshot.displayName}"
                                snapshot.isCompleted -> "${snapshot.displayName} Ready"
                                snapshot.isPausedResumable -> "${snapshot.displayName} Paused (Resumable)"
                                else -> "${snapshot.displayName} Download Interrupted"
                            },
                            color = accent,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val bytesLine = if (snapshot.totalBytes > 0L) {
                            val pct = (snapshot.progress * 100).toInt().coerceIn(0, 100)
                            val spd = if (snapshot.speedBytesPerSec > 0L && snapshot.isDownloading) {
                                " • ${ResumableModelDownloader.formatBytes(snapshot.speedBytesPerSec)}/s"
                            } else {
                                ""
                            }
                            "${ResumableModelDownloader.formatBytes(snapshot.bytesDownloaded)} / ${ResumableModelDownloader.formatBytes(snapshot.totalBytes)} ($pct%$spd)"
                        } else {
                            snapshot.statusText
                        }
                        Text(
                            text = bytesLine,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (snapshot.isDownloading) {
                        TextButton(
                            onClick = onPause,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Pause", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        if (snapshot.isPausedResumable || snapshot.isError) {
                            TextButton(
                                onClick = onResume,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(26.dp)
                            ) {
                                Text("Resume", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        TextButton(
                            onClick = onDismiss,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Dismiss", fontSize = 11.sp)
                        }
                    }
                }
            }
            if (snapshot.isDownloading || snapshot.isPausedResumable) {
                LinearProgressIndicator(
                    progress = { snapshot.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                )
            }
        }
    }
}
