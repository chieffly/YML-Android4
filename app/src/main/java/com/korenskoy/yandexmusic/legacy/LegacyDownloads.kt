package com.korenskoy.yandexmusic.legacy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal data class LegacyDownloadProgress(
    val title: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val failed: Int = 0,
    val running: Boolean = false
)

internal class LegacyDownloads(private val app: LegacyApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var clearing = false
    private val mutableProgress = MutableStateFlow(LegacyDownloadProgress())
    val progress = mutableProgress.asStateFlow()

    fun start(account: LegacyAccount, tracks: List<TrackDetailsDto>): Boolean {
        if (clearing || job?.isCompleted == false || tracks.isEmpty()) return false
        mutableProgress.value = LegacyDownloadProgress(total = tracks.size, running = true)
        LegacyDownloadService.start(app)
        job = scope.launch {
            val catalog = app.catalog(account)
            try {
                for ((i, track) in tracks.withIndex()) {
                    mutableProgress.value = mutableProgress.value.copy(title = track.title.orEmpty())
                    val item = attempt {
                        app.library(account).acquire(track, LegacyLibrary.Group.DOWNLOADS, app.waveLimit()) {
                            catalog.stream(track, app.settings.getBoolean("lossless", false))
                        }
                    }
                    if (item != null) attempt { catalog.lyrics(track) }
                    val state = mutableProgress.value
                    mutableProgress.value = state.copy(done = i + 1, failed = state.failed + if (item == null) 1 else 0)
                }
            } finally {
                mutableProgress.value = mutableProgress.value.copy(running = false)
            }
        }
        return true
    }

    suspend fun clear(account: LegacyAccount) {
        check(!clearing && job?.isCompleted != false) { "Дождитесь завершения скачивания или удаления треков" }
        clearing = true
        try {
            app.library(account).clearDownloads()
        } finally {
            clearing = false
        }
    }

    fun stop() { job?.cancel() }
}

internal class LegacyDownloadService : Service() {
    private val downloads get() = (application as LegacyApp).downloads
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Загрузки", NotificationManager.IMPORTANCE_LOW))
        }
        scope.launch {
            downloads.progress.collect {
                if (it.running) startForeground(ID, notification(it))
                else stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification(downloads.progress.value))
        if (intent?.action == CANCEL) downloads.stop()
        if (!downloads.progress.value.running) stopSelf()
        return START_NOT_STICKY
    }

    private fun notification(state: LegacyDownloadProgress): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val stop = Intent(this, LegacyDownloadService::class.java).setAction(CANCEL)
        val commands = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val cancel = if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(this, 21, stop, commands)
            else PendingIntent.getService(this, 21, stop, commands)
        return builder.setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Скачивание треков")
            .setContentText(state.title.ifBlank { "${state.done} из ${state.total}" })
            .setProgress(state.total, state.done, state.total == 0)
            .setOnlyAlertOnce(true)
            .setContentIntent(LegacyPlaybackService.openApp(this))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Остановить", cancel)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CANCEL = "yml.CANCEL_DOWNLOADS"
        private const val CHANNEL = "legacy_downloads"
        private const val ID = 421

        fun start(app: Context) {
            val intent = Intent(app, LegacyDownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
        }
    }
}
