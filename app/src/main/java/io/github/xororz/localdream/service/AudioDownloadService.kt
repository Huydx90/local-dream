package io.github.xororz.localdream.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.xororz.localdream.R
import io.github.xororz.localdream.audio.AudioModelState
import io.github.xororz.localdream.audio.AudioModelStatus
import io.github.xororz.localdream.audio.AudioRuntimeRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Keeps the app in the foreground while audio models download. The downloads
 * run in [AudioRuntimeRegistry]; this only shows their progress and stops when
 * the last one ends, like [ModelMoveService] does for a move.
 */
class AudioDownloadService : Service() {
    companion object {
        private const val TAG = "AudioDownloadService"
        private const val CHANNEL_ID = "audio_download_channel"
        private const val NOTIFICATION_ID = 2003

        fun start(context: Context) {
            // Refused when the API starts a download while the app is in the
            // background. The host service then keeps the process alive anyway.
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, AudioDownloadService::class.java))
            }.onFailure { Log.w(TAG, "downloading without a foreground service", it) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null

    private val registry by lazy { AudioRuntimeRegistry.getInstance(this) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.audio_models), NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, createNotification("", 0))
        } catch (e: Exception) {
            Log.w(TAG, "startForeground rejected: ${e.message}")
        }
        if (watcher == null) {
            watcher = scope.launch {
                combine(registry.specs.map { registry.status(it.id) }) { all -> summarize(all) }
                    // Whole percents only: the system drops faster updates.
                    .distinctUntilChanged()
                    .collect { summary ->
                        if (summary == null) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        } else {
                            notificationManager.notify(
                                NOTIFICATION_ID,
                                createNotification(summary.first, summary.second),
                            )
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    private fun summarize(all: Array<AudioModelStatus>): Pair<String, Int>? {
        val active = all.filter { it.state == AudioModelState.DOWNLOADING }
        if (active.isEmpty()) return null
        val percent = active.sumOf { it.downloadedBytes } * 100 / active.sumOf { it.spec.downloadBytes }
        return active.joinToString { it.spec.name } to percent.toInt()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        Log.w(TAG, "Foreground service timeout (fgsType=$fgsType)")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotification(names: String, percent: Int): Notification {
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.downloading_model, names))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setProgress(100, percent, false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE))
            .build()
    }
}
