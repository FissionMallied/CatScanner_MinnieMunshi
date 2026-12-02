package com.example.scanocr.background // Foreground service for resumable background AI and layout model downloads

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.scanocr.MainActivity
import com.example.scanocr.R
import com.example.scanocr.ai.AiModelManager
import com.example.scanocr.ai.AiModelType
import com.example.scanocr.ai.LayoutModelType
import com.example.scanocr.ai.ResumableModelDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Android Foreground Service (`foregroundServiceType="dataSync"`) executing resumable HTTPS
 * downloads for on-device AI Vision models (`.litertlm`) and Neural Layout models (`.onnx`).
 *
 * - Continues downloading reliably while the app is backgrounded or screen-off.
 * - Publishes live determinate progress notifications (%, MB/MB, speed, Pause action).
 * - Automatically retries transient network drops and preserves `.part` files on pause,
 *   network failure, or OS/app kill so downloads resume cleanly from the exact saved byte.
 */
class ModelDownloadService : Service() {

    companion object {
        const val ACTION_DOWNLOAD_AI = "com.example.scanocr.action.DOWNLOAD_AI_MODEL"
        const val ACTION_DOWNLOAD_LAYOUT = "com.example.scanocr.action.DOWNLOAD_LAYOUT_MODEL"
        const val ACTION_PAUSE_AI = "com.example.scanocr.action.PAUSE_AI_DOWNLOAD"
        const val ACTION_PAUSE_LAYOUT = "com.example.scanocr.action.PAUSE_LAYOUT_DOWNLOAD"

        const val EXTRA_MODEL_ID = "extra_model_id"
        const val EXTRA_CUSTOM_URL = "extra_custom_url"
        const val EXTRA_FORCE_RESTART = "extra_force_restart"

        private const val CHANNEL_ID = "scanocr_model_downloads_channel"
        private const val AI_NOTIF_ID = 3001
        private const val LAYOUT_NOTIF_ID = 3002
        private const val AI_DONE_NOTIF_ID = 3003
        private const val LAYOUT_DONE_NOTIF_ID = 3004

        fun startAiDownload(
            context: Context,
            modelType: AiModelType,
            customUrl: String? = null,
            forceRestart: Boolean = false
        ) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_DOWNLOAD_AI
                putExtra(EXTRA_MODEL_ID, modelType.id)
                if (!customUrl.isNullOrBlank()) putExtra(EXTRA_CUSTOM_URL, customUrl)
                putExtra(EXTRA_FORCE_RESTART, forceRestart)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startLayoutDownload(
            context: Context,
            layoutType: LayoutModelType,
            customUrl: String? = null,
            forceRestart: Boolean = false
        ) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_DOWNLOAD_LAYOUT
                putExtra(EXTRA_MODEL_ID, layoutType.id)
                if (!customUrl.isNullOrBlank()) putExtra(EXTRA_CUSTOM_URL, customUrl)
                putExtra(EXTRA_FORCE_RESTART, forceRestart)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun pauseAiDownload(context: Context) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_PAUSE_AI
            }
            try { context.startService(intent) } catch (_: Exception) {}
        }

        fun pauseLayoutDownload(context: Context) {
            val intent = Intent(context, ModelDownloadService::class.java).apply {
                action = ACTION_PAUSE_LAYOUT
            }
            try { context.startService(intent) } catch (_: Exception) {}
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager
    private lateinit var modelManager: AiModelManager

    private var aiJob: Job? = null
    private var layoutJob: Job? = null
    private var activeAiType: AiModelType? = null
    private var activeLayoutType: LayoutModelType? = null
    private var foregroundNotifId: Int = 0

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        modelManager = AiModelManager.getInstance(applicationContext)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_DOWNLOAD_AI -> {
                val modelType = AiModelType.fromId(intent.getStringExtra(EXTRA_MODEL_ID))
                val customUrl = intent.getStringExtra(EXTRA_CUSTOM_URL)
                val forceRestart = intent.getBooleanExtra(EXTRA_FORCE_RESTART, false)
                ensureForeground(
                    notifId = AI_NOTIF_ID,
                    title = "Downloading ${modelType.displayName}",
                    message = "Preparing resumable background download...",
                    pauseAction = ACTION_PAUSE_AI
                )
                launchAiDownload(modelType, customUrl, forceRestart)
            }

            ACTION_DOWNLOAD_LAYOUT -> {
                val layoutType = LayoutModelType.fromId(intent.getStringExtra(EXTRA_MODEL_ID))
                val customUrl = intent.getStringExtra(EXTRA_CUSTOM_URL)
                val forceRestart = intent.getBooleanExtra(EXTRA_FORCE_RESTART, false)
                ensureForeground(
                    notifId = LAYOUT_NOTIF_ID,
                    title = "Downloading ${layoutType.displayName}",
                    message = "Preparing resumable background download...",
                    pauseAction = ACTION_PAUSE_LAYOUT
                )
                launchLayoutDownload(layoutType, customUrl, forceRestart)
            }

            ACTION_PAUSE_AI -> {
                val pausedType = activeAiType ?: modelManager.selectedModelType.value
                aiJob?.cancel()
                aiJob = null
                activeAiType = null
                val targetDir = File(filesDir, "models")
                val partial = ResumableModelDownloader.getPartialInfo(targetDir, pausedType.id)
                val saved = partial?.bytesDownloaded ?: 0L
                val total = partial?.expectedTotalBytes ?: (pausedType.approxSizeMb.toLong() * 1024L * 1024L)
                modelManager.onAiDownloadPausedOrFailed(
                    modelType = pausedType,
                    message = if (saved > 0L) {
                        "Download paused at ${ResumableModelDownloader.formatBytes(saved)} — tap Resume to continue."
                    } else {
                        "Download paused."
                    },
                    isError = false,
                    bytesSaved = saved,
                    totalBytes = total
                )
                notificationManager.cancel(AI_NOTIF_ID)
                if (saved > 0L) {
                    postTerminalNotification(
                        notifId = AI_DONE_NOTIF_ID,
                        title = "${pausedType.displayName} Download Paused",
                        message = "Saved ${ResumableModelDownloader.formatBytes(saved)} — open AI Hub to resume from where it stopped.",
                        isError = false
                    )
                }
                stopIfIdle()
            }

            ACTION_PAUSE_LAYOUT -> {
                val pausedType = activeLayoutType ?: modelManager.selectedLayoutModelType.value
                layoutJob?.cancel()
                layoutJob = null
                activeLayoutType = null
                val targetDir = File(filesDir, "models")
                val partial = ResumableModelDownloader.getPartialInfo(targetDir, pausedType.id)
                val saved = partial?.bytesDownloaded ?: 0L
                val total = partial?.expectedTotalBytes ?: (pausedType.approxSizeMb.toLong() * 1024L * 1024L)
                modelManager.onLayoutDownloadPausedOrFailed(
                    layoutType = pausedType,
                    message = if (saved > 0L) {
                        "Layout download paused at ${ResumableModelDownloader.formatBytes(saved)} — tap Resume to continue."
                    } else {
                        "Layout download paused."
                    },
                    isError = false,
                    bytesSaved = saved,
                    totalBytes = total
                )
                notificationManager.cancel(LAYOUT_NOTIF_ID)
                stopIfIdle()
            }

            else -> stopIfIdle()
        }

        return START_NOT_STICKY
    }

    private fun launchAiDownload(modelType: AiModelType, customUrl: String?, forceRestart: Boolean) {
        aiJob?.cancel()
        activeAiType = modelType
        val targetDir = File(filesDir, "models").apply { mkdirs() }
        val finalFile = File(targetDir, modelType.defaultFilename)
        val url = customUrl?.takeIf { it.isNotBlank() } ?: modelType.downloadUrl
        val approxTotal = modelType.approxSizeMb.toLong() * 1024L * 1024L

        aiJob = serviceScope.launch {
            var lastNotifUpdateMs = 0L
            val outcome = ResumableModelDownloader.downloadResumable(
                downloadUrl = url,
                targetDir = targetDir,
                modelId = modelType.id,
                displayName = modelType.displayName,
                finalFile = finalFile,
                validator = { f -> modelManager.isValidModelBundle(f) },
                forceRestart = forceRestart,
                onProgress = { ev ->
                    val effectiveTotal = if (ev.totalBytes > 0L) ev.totalBytes else approxTotal
                    modelManager.onAiDownloadProgress(modelType, ev.copy(totalBytes = effectiveTotal))
                    val now = System.currentTimeMillis()
                    if (now - lastNotifUpdateMs >= 450L || ev.isRetrying) {
                        lastNotifUpdateMs = now
                        val pct = if (effectiveTotal > 0L) ((ev.bytesDownloaded * 100L) / effectiveTotal).toInt().coerceIn(0, 100) else 0
                        val notif = buildProgressNotification(
                            title = "Downloading ${modelType.displayName} ($pct%)",
                            message = ev.statusText,
                            progressPct = pct,
                            isIndeterminate = effectiveTotal <= 0L || ev.isRetrying,
                            pauseAction = ACTION_PAUSE_AI
                        )
                        notificationManager.notify(AI_NOTIF_ID, notif)
                    }
                }
            )

            activeAiType = null
            aiJob = null
            when (outcome) {
                is ResumableModelDownloader.Outcome.Success -> {
                    modelManager.onAiDownloadCompleted(modelType, outcome.file)
                    notificationManager.cancel(AI_NOTIF_ID)
                    postTerminalNotification(
                        notifId = AI_DONE_NOTIF_ID,
                        title = "${modelType.displayName} Ready",
                        message = "Downloaded ${ResumableModelDownloader.formatBytes(outcome.totalBytes)} cleanly. Tap to open ScanOCR.",
                        isError = false
                    )
                }
                is ResumableModelDownloader.Outcome.Paused -> {
                    modelManager.onAiDownloadPausedOrFailed(
                        modelType = modelType,
                        message = outcome.reason,
                        isError = false,
                        bytesSaved = outcome.bytesDownloaded,
                        totalBytes = if (outcome.totalBytes > 0L) outcome.totalBytes else approxTotal
                    )
                    notificationManager.cancel(AI_NOTIF_ID)
                }
                is ResumableModelDownloader.Outcome.Failed -> {
                    modelManager.onAiDownloadPausedOrFailed(
                        modelType = modelType,
                        message = outcome.message,
                        isError = true,
                        bytesSaved = outcome.bytesSaved,
                        totalBytes = if (outcome.totalBytes > 0L) outcome.totalBytes else approxTotal
                    )
                    notificationManager.cancel(AI_NOTIF_ID)
                    postTerminalNotification(
                        notifId = AI_DONE_NOTIF_ID,
                        title = "${modelType.displayName} Download Interrupted",
                        message = outcome.message,
                        isError = true
                    )
                }
            }
            stopIfIdle()
        }
    }

    private fun launchLayoutDownload(layoutType: LayoutModelType, customUrl: String?, forceRestart: Boolean) {
        layoutJob?.cancel()
        activeLayoutType = layoutType
        val targetDir = File(filesDir, "models").apply { mkdirs() }
        val finalFile = File(targetDir, layoutType.defaultFilename)
        val url = customUrl?.takeIf { it.isNotBlank() } ?: layoutType.downloadUrl
        val approxTotal = layoutType.approxSizeMb.toLong() * 1024L * 1024L

        layoutJob = serviceScope.launch {
            var lastNotifUpdateMs = 0L
            val outcome = ResumableModelDownloader.downloadResumable(
                downloadUrl = url,
                targetDir = targetDir,
                modelId = layoutType.id,
                displayName = layoutType.displayName,
                finalFile = finalFile,
                validator = { f -> modelManager.isValidOnnxLayoutModel(f) },
                forceRestart = forceRestart,
                onProgress = { ev ->
                    val effectiveTotal = if (ev.totalBytes > 0L) ev.totalBytes else approxTotal
                    modelManager.onLayoutDownloadProgress(layoutType, ev.copy(totalBytes = effectiveTotal))
                    val now = System.currentTimeMillis()
                    if (now - lastNotifUpdateMs >= 450L || ev.isRetrying) {
                        lastNotifUpdateMs = now
                        val pct = if (effectiveTotal > 0L) ((ev.bytesDownloaded * 100L) / effectiveTotal).toInt().coerceIn(0, 100) else 0
                        val notif = buildProgressNotification(
                            title = "Downloading ${layoutType.displayName} ($pct%)",
                            message = ev.statusText,
                            progressPct = pct,
                            isIndeterminate = effectiveTotal <= 0L || ev.isRetrying,
                            pauseAction = ACTION_PAUSE_LAYOUT
                        )
                        notificationManager.notify(LAYOUT_NOTIF_ID, notif)
                    }
                }
            )

            activeLayoutType = null
            layoutJob = null
            when (outcome) {
                is ResumableModelDownloader.Outcome.Success -> {
                    modelManager.onLayoutDownloadCompleted(layoutType, outcome.file)
                    notificationManager.cancel(LAYOUT_NOTIF_ID)
                    postTerminalNotification(
                        notifId = LAYOUT_DONE_NOTIF_ID,
                        title = "${layoutType.displayName} Ready",
                        message = "Downloaded ${ResumableModelDownloader.formatBytes(outcome.totalBytes)} cleanly for format-accurate layout.",
                        isError = false
                    )
                }
                is ResumableModelDownloader.Outcome.Paused -> {
                    modelManager.onLayoutDownloadPausedOrFailed(
                        layoutType = layoutType,
                        message = outcome.reason,
                        isError = false,
                        bytesSaved = outcome.bytesDownloaded,
                        totalBytes = if (outcome.totalBytes > 0L) outcome.totalBytes else approxTotal
                    )
                    notificationManager.cancel(LAYOUT_NOTIF_ID)
                }
                is ResumableModelDownloader.Outcome.Failed -> {
                    modelManager.onLayoutDownloadPausedOrFailed(
                        layoutType = layoutType,
                        message = outcome.message,
                        isError = true,
                        bytesSaved = outcome.bytesSaved,
                        totalBytes = if (outcome.totalBytes > 0L) outcome.totalBytes else approxTotal
                    )
                    notificationManager.cancel(LAYOUT_NOTIF_ID)
                    postTerminalNotification(
                        notifId = LAYOUT_DONE_NOTIF_ID,
                        title = "${layoutType.displayName} Download Interrupted",
                        message = outcome.message,
                        isError = true
                    )
                }
            }
            stopIfIdle()
        }
    }

    private fun ensureForeground(notifId: Int, title: String, message: String, pauseAction: String) {
        val notification = buildProgressNotification(title, message, 0, true, pauseAction)
        if (foregroundNotifId == 0) {
            foregroundNotifId = notifId
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(notifId, notification)
            }
        } else {
            notificationManager.notify(notifId, notification)
        }
    }

    private fun stopIfIdle() {
        val aiRunning = aiJob?.isActive == true
        val layoutRunning = layoutJob?.isActive == true
        if (!aiRunning && !layoutRunning) {
            foregroundNotifId = 0
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Exception) {}
            stopSelf()
        }
    }

    private fun buildProgressNotification(
        title: String,
        message: String,
        progressPct: Int,
        isIndeterminate: Boolean,
        pauseAction: String
    ) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_picture_as_pdf)
        .setContentTitle(title)
        .setContentText(message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setProgress(if (isIndeterminate) 0 else 100, if (isIndeterminate) 0 else progressPct, isIndeterminate)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(createOpenAppPendingIntent())
        .addAction(0, "Pause", createPausePendingIntent(pauseAction))
        .build()

    private fun postTerminalNotification(notifId: Int, title: String, message: String, isError: Boolean) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (isError) R.drawable.ic_delete else R.drawable.ic_picture_as_pdf)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(createOpenAppPendingIntent())
            .build()
        notificationManager.notify(notifId, notification)
    }

    private fun createOpenAppPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_SAVED_DOCUMENTS, true)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(this, 10, intent, flags)
    }

    private fun createPausePendingIntent(actionStr: String): PendingIntent {
        val intent = Intent(this, ModelDownloadService::class.java).apply { action = actionStr }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val reqCode = if (actionStr == ACTION_PAUSE_AI) 21 else 22
        return PendingIntent.getService(this, reqCode, intent, flags)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ScanOCR Model Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Resumable background download progress notifications for AI Vision and Layout models."
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }
}
