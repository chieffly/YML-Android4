package com.korenskoy.yandexmusic.legacy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.RemoteControlClient
import android.os.Build
import android.os.IBinder
import android.view.KeyEvent
import android.widget.RemoteViews
import com.korenskoy.yandexmusic.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Suppress("DEPRECATION")
internal class LegacyPlaybackService : Service() {
    private val player get() = (application as LegacyApp).playback
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var audio: AudioManager
    private lateinit var remote: RemoteControlClient
    private lateinit var mediaReceiver: ComponentName
    private var last: LegacyPlaybackState? = null

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        mediaReceiver = ComponentName(this, LegacyMediaButtons::class.java)
        val mediaIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setComponent(mediaReceiver)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        remote = RemoteControlClient(PendingIntent.getBroadcast(this, 8, mediaIntent, flags))
        remote.setTransportControlFlags(
            RemoteControlClient.FLAG_KEY_MEDIA_PLAY_PAUSE or RemoteControlClient.FLAG_KEY_MEDIA_PLAY or
                RemoteControlClient.FLAG_KEY_MEDIA_PAUSE or RemoteControlClient.FLAG_KEY_MEDIA_NEXT or
                RemoteControlClient.FLAG_KEY_MEDIA_PREVIOUS
        )
        audio.registerMediaButtonEventReceiver(mediaReceiver)
        audio.registerRemoteControlClient(remote)
        if (Build.VERSION.SDK_INT >= 26) {
            val notifications = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Воспроизведение", NotificationManager.IMPORTANCE_LOW))
        }
        scope.launch {
            player.state.collect { now ->
                val summary = now.copy(position = 0, bufferedPercent = 0)
                if (summary != last) {
                    last = summary
                    updateRemote(now)
                    LegacyWidget.update(this@LegacyPlaybackService, now)
                    if (summary.track == null && !summary.loading) stopSelf()
                    else startForeground(NOTIFICATION, notification(now))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION, notification(player.state.value))
        when (intent?.action) {
            TOGGLE -> player.toggle()
            PLAY -> player.resume()
            PAUSE -> player.pause()
            NEXT -> player.next()
            PREVIOUS -> player.previous()
            STOP -> { player.stop(); stopSelf() }
        }
        if (player.state.value.track == null && !player.state.value.loading) stopSelf()
        return START_NOT_STICKY
    }

    private fun notification(state: LegacyPlaybackState): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val artists = state.track?.artists?.mapNotNull { it.name }?.joinToString(", ").orEmpty()
        val playIcon = if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        return builder
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.track?.title ?: "YML Авто")
            .setContentText(state.problem ?: artists.ifBlank { if (state.loading) "Загрузка…" else "Воспроизведение" })
            .setContentIntent(openApp(this))
            .setOngoing(state.playing || state.loading)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_previous, "Назад", control(this, PREVIOUS, 10))
            .addAction(playIcon, if (state.playing) "Пауза" else "Играть", control(this, TOGGLE, 11))
            .addAction(android.R.drawable.ic_media_next, "Далее", control(this, NEXT, 12))
            .build()
    }

    private fun updateRemote(state: LegacyPlaybackState) {
        remote.editMetadata(true)
            .putString(MediaMetadataRetriever.METADATA_KEY_TITLE, state.track?.title.orEmpty())
            .putString(MediaMetadataRetriever.METADATA_KEY_ARTIST, state.track?.artists?.mapNotNull { it.name }?.joinToString(", ").orEmpty())
            .putLong(MediaMetadataRetriever.METADATA_KEY_DURATION, state.duration.toLong())
            .apply()
        val playbackState = when {
            state.loading -> RemoteControlClient.PLAYSTATE_BUFFERING
            state.playing -> RemoteControlClient.PLAYSTATE_PLAYING
            state.track == null -> RemoteControlClient.PLAYSTATE_STOPPED
            else -> RemoteControlClient.PLAYSTATE_PAUSED
        }
        remote.setPlaybackState(playbackState, state.position.toLong(), if (state.playing) 1f else 0f)
    }

    override fun onDestroy() {
        scope.cancel()
        audio.unregisterRemoteControlClient(remote)
        audio.unregisterMediaButtonEventReceiver(mediaReceiver)
        stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val REFRESH = "yml.REFRESH"
        const val TOGGLE = "yml.TOGGLE"
        const val PLAY = "yml.PLAY"
        const val NEXT = "yml.NEXT"
        const val PREVIOUS = "yml.PREVIOUS"
        const val PAUSE = "yml.PAUSE"
        const val STOP = "yml.STOP"
        private const val CHANNEL = "legacy_playback"
        private const val NOTIFICATION = 420

        fun send(context: Context, action: String) {
            val intent = Intent(context, LegacyPlaybackService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun control(context: Context, action: String, request: Int): PendingIntent {
            val intent = Intent(context, LegacyPlaybackService::class.java).setAction(action)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(context, request, intent, flags)
            else PendingIntent.getService(context, request, intent, flags)
        }

        fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 24, Intent(context, LegacyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

internal class LegacyMediaButtons : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
            (context.applicationContext as LegacyApp).playback.pause()
            return
        }
        @Suppress("DEPRECATION")
        val key = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (key.action != KeyEvent.ACTION_DOWN || key.repeatCount != 0) return
        val command = when (key.keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> LegacyPlaybackService.TOGGLE
            KeyEvent.KEYCODE_MEDIA_PLAY -> LegacyPlaybackService.PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> LegacyPlaybackService.PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> LegacyPlaybackService.NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> LegacyPlaybackService.PREVIOUS
            else -> return
        }
        LegacyPlaybackService.send(context, command)
    }
}

internal class LegacyWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        update(context, (context.applicationContext as LegacyApp).playback.state.value, ids)
    }

    companion object {
        fun update(context: Context, state: LegacyPlaybackState, ids: IntArray? = null) {
            val manager = AppWidgetManager.getInstance(context)
            val targets = ids ?: manager.getAppWidgetIds(ComponentName(context, LegacyWidget::class.java))
            if (targets.isEmpty()) return
            val views = RemoteViews(context.packageName, R.layout.legacy_widget)
            views.setTextViewText(R.id.widget_track, state.track?.title ?: "YML Авто")
            views.setImageViewResource(R.id.widget_play, if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            views.setOnClickPendingIntent(R.id.widget_track, LegacyPlaybackService.openApp(context))
            views.setOnClickPendingIntent(R.id.widget_play, LegacyPlaybackService.control(context, LegacyPlaybackService.TOGGLE, 14))
            views.setOnClickPendingIntent(R.id.widget_next, LegacyPlaybackService.control(context, LegacyPlaybackService.NEXT, 15))
            manager.updateAppWidget(targets, views)
        }
    }
}
