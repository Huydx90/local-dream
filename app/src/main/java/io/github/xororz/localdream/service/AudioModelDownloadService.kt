package io.github.xororz.localdream.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.StatFs
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.xororz.localdream.R
import io.github.xororz.localdream.audio.AudioRuntimeRegistry
import io.github.xororz.localdream.data.AudioModelStorage
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.utils.Http
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Downloads and verifies MediaPipe audio bundles independently of the SD model
 * downloader. Partial files stay under audio_models/ and can be resumed safely.
 */
class AudioModelDownloadService : Service() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var downloadJob: Job? = null

    private val notificationManager by lazy {
        getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    }

    private val client = Http.client.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    sealed class DownloadState {
        object Idle : DownloadState()
        data class Queued(val modelId: String) : DownloadState()
        data class Downloading(val modelId: String, val downloadedBytes: Long, val totalBytes: Long) : DownloadState()
        data class Verifying(val modelId: String) : DownloadState()
        data class Installing(val modelId: String) : DownloadState()
        data class Success(val modelId: String) : DownloadState()
        data class Error(val modelId: String, val message: String) : DownloadState()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_DOWNLOAD) return START_NOT_STICKY
        val modelId = intent.getStringExtra(EXTRA_MODEL_ID) ?: return START_NOT_STICKY
        val model = AudioModelStorage.Model.entries.firstOrNull { it.id == modelId }
            ?: return START_NOT_STICKY

        startForeground(NOTIFICATION_ID, createNotification(model.fileName, 0, 0, "Starting"))
        downloadJob?.cancel()
        downloadJob = serviceScope.launch { download(model) }
        return START_NOT_STICKY
    }

    private suspend fun download(model: AudioModelStorage.Model) {
        val part = AudioModelStorage.partialFile(this, model)
        try {
            part.parentFile?.let {
                if (!it.exists() && !it.mkdirs()) throw IOException("Cannot create audio model directory")
            }

            // A complete verified .part file can be installed without downloading again.
            if (AudioModelStorage.isValid(part, model.sha256)) {
                _downloadState.value = DownloadState.Installing(model.id)
                AudioModelStorage.installVerified(this, model, part)
                finishSuccess(model)
                return
            }

            val existingBytes = part.length()
            val requiredBytes = (model.estimatedSizeBytes - existingBytes).coerceAtLeast(0L) +
                MIN_FREE_SPACE_BYTES
            val availableBytes = StatFs(part.parentFile!!.absolutePath).availableBytes
            if (availableBytes < requiredBytes) {
                throw IOException(
                    "Not enough free storage: need about ${requiredBytes / (1024L * 1024L)} MiB",
                )
            }
            val request = Request.Builder()
                .url(model.downloadUrl)
                .apply {
                    if (existingBytes > 0L) header("Range", "bytes=$existingBytes-")
                }
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body ?: throw IOException("Empty model download response")
                if (response.code == 416) {
                    part.delete()
                    throw IOException("The saved partial file cannot be resumed; retry the download")
                }
                if (response.code != 200 && response.code != 206) {
                    throw IOException("Model download failed: HTTP ${response.code}")
                }

                val append = response.code == 206 && existingBytes > 0L
                if (append) {
                    val range = response.header("Content-Range")
                    val start = range?.let {
                        CONTENT_RANGE.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    }
                    if (start != existingBytes) {
                        part.delete()
                        throw IOException("Invalid resume offset; partial file removed, retry the download")
                    }
                }

                val initialBytes = if (append) existingBytes else 0L
                val responseLength = body.contentLength()
                val totalBytes = if (responseLength > 0L) initialBytes + responseLength else 0L
                _downloadState.value = DownloadState.Downloading(model.id, initialBytes, totalBytes)
                updateNotification(model.fileName, initialBytes, totalBytes, "Downloading")

                var received = 0L
                FileOutputStream(part, append).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var lastUpdate = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            received += count
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 500L) {
                                lastUpdate = now
                                _downloadState.value = DownloadState.Downloading(
                                    model.id,
                                    initialBytes + received,
                                    totalBytes,
                                )
                                updateNotification(model.fileName, initialBytes + received, totalBytes, "Downloading")
                            }
                        }
                    }
                }

                if (responseLength > 0L && received != responseLength) {
                    throw IOException("Truncated model download: received $received of $responseLength bytes")
                }
                if (totalBytes > 0L && part.length() != totalBytes) {
                    throw IOException("Model size mismatch after download")
                }
            }

            _downloadState.value = DownloadState.Verifying(model.id)
            updateNotification(model.fileName, part.length(), part.length(), "Verifying SHA-256")
            if (!AudioModelStorage.isValid(part, model.sha256)) {
                part.delete()
                throw IOException("SHA-256 verification failed for ${model.fileName}")
            }

            _downloadState.value = DownloadState.Installing(model.id)
            updateNotification(model.fileName, part.length(), part.length(), "Installing")
            AudioModelStorage.installVerified(this, model, part)
            finishSuccess(model)
        } catch (e: CancellationException) {
            // Keep the partial file for a later Range resume.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Audio model download failed: ${model.id}", e)
            _downloadState.value = DownloadState.Error(model.id, e.message ?: e.javaClass.simpleName)
            updateNotification(model.fileName, 0, 0, e.message ?: "Download failed")
            withContext(Dispatchers.Main) {
                delay(ERROR_DISPLAY_MS)
                _downloadState.value = DownloadState.Idle
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun finishSuccess(model: AudioModelStorage.Model) {
        _downloadState.value = DownloadState.Success(model.id)
        updateNotification(model.fileName, 1, 1, "Installed")
        withContext(Dispatchers.Main) {
            delay(SUCCESS_DISPLAY_MS)
            _downloadState.value = DownloadState.Idle
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Audio model downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Downloads and verifies local speech models"
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(
        modelName: String,
        done: Long,
        total: Long,
        status: String,
    ) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Local Dream · $modelName")
        .setContentText(status)
        .setSmallIcon(R.drawable.ic_launcher_monochrome)
        .setOngoing(true)
        .setProgress(
            100,
            if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0,
            total <= 0L,
        )
        .build()

    private fun updateNotification(modelName: String, done: Long, total: Long, status: String) {
        notificationManager.notify(
            NOTIFICATION_ID,
            createNotification(modelName, done, total, status),
        )
    }

    override fun onDestroy() {
        downloadJob?.cancel()
        serviceScope.cancel()
        if (_downloadState.value !is DownloadState.Success &&
            _downloadState.value !is DownloadState.Error
        ) {
            _downloadState.value = DownloadState.Idle
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AudioModelDownload"
        private const val CHANNEL_ID = "audio_model_download_channel"
        private const val NOTIFICATION_ID = 2002
        private const val SUCCESS_DISPLAY_MS = 1500L
        private const val ERROR_DISPLAY_MS = 3000L
        private const val MIN_FREE_SPACE_BYTES = 64L * 1024L * 1024L
        private const val ACTION_DOWNLOAD = "io.github.xororz.localdream.action.DOWNLOAD_AUDIO_MODEL"
        private const val EXTRA_MODEL_ID = "audio_model_id"
        private val CONTENT_RANGE = Regex("^bytes (\\d+)-\\d+/(?:\\d+|\\*)$")

        private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
        val downloadState: StateFlow<DownloadState> = _downloadState
        val isBusy: Boolean
            get() = when (_downloadState.value) {
                is DownloadState.Queued,
                is DownloadState.Downloading,
                is DownloadState.Verifying,
                is DownloadState.Installing -> true
                else -> false
            }

        /**
         * Queue one audio download unless a model move or another download is
         * already active. The queued state is published inside ModelStorage's
         * move gate, closing the race with storage migration.
         */
        fun enqueue(context: Context, model: AudioModelStorage.Model): Boolean {
            return ModelStorage.unlessMoving {
                synchronized(_downloadState) {
                    val state = _downloadState.value
                    if (AudioRuntimeRegistry.isBusy ||
                        state is DownloadState.Queued ||
                        state is DownloadState.Downloading ||
                        state is DownloadState.Verifying ||
                        state is DownloadState.Installing
                    ) {
                        return@synchronized false
                    }
                    _downloadState.value = DownloadState.Queued(model.id)
                    try {
                        ContextCompat.startForegroundService(
                            context.applicationContext,
                            Intent(context, AudioModelDownloadService::class.java)
                                .setAction(ACTION_DOWNLOAD)
                                .putExtra(EXTRA_MODEL_ID, model.id),
                        )
                        true
                    } catch (e: Exception) {
                        _downloadState.value = DownloadState.Error(model.id, e.message ?: "Unable to start download")
                        false
                    }
                }
            } ?: false
        }
    }
}
