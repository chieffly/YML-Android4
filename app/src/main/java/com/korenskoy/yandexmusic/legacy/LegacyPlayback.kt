package com.korenskoy.yandexmusic.legacy

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import android.os.SystemClock
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.AudioEffectSession
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal class LegacyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }

    val transport by lazy { LegacyTransport() }
    val accounts by lazy { LegacyAccounts(this) }
    val settings by lazy { getSharedPreferences("legacy_settings", Context.MODE_PRIVATE) }
    val playback by lazy { LegacyPlayback(this) }
    val downloads by lazy { LegacyDownloads(this) }
    private val libraries = mutableMapOf<String, LegacyLibrary>()

    @Synchronized
    fun library(account: LegacyAccount): LegacyLibrary =
        libraries.getOrPut(account.id) { LegacyLibrary(this, account.id, transport) }

    fun catalog(account: LegacyAccount) = LegacyCatalog(transport, account, library(account))
    fun waveLimit() = settings.getInt("wave_mb", 512) * 1024L * 1024L
}

internal data class LegacyPlaybackState(
    val track: TrackDetailsDto? = null,
    val position: Int = 0,
    val duration: Int = 0,
    val playing: Boolean = false,
    val loading: Boolean = false,
    val quality: String? = null,
    val problem: String? = null,
    val source: PlaylistSource = PlaylistSource.NONE
)

internal class LegacyPlayback(private val app: LegacyApp) : AudioManager.OnAudioFocusChangeListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val sessionIo = Dispatchers.IO.limitedParallelism(1)
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mutableState = MutableStateFlow(LegacyPlaybackState())
    val state = mutableState.asStateFlow()
    private var account: LegacyAccount? = null
    private var queue = emptyList<TrackDetailsDto>()
    private var original = emptyList<TrackDetailsDto>()
    private var index = -1
    private var source = PlaylistSource.NONE
    private var restored = false
    private var current: Slot? = null
    private var next: Slot? = null
    private var generation = 0
    private var loading: Job? = null
    private var preload: Job? = null
    private var wavePreload: Job? = null
    private var crossfade: Fade? = null
    private var startWhenReady = true
    private var resumeAfterFocus = false
    private var waveWasOnline = false
    private var lastSave = 0L
    private var timer = 0L
    private var stopAtEnd = false

    private data class Fade(val start: Int, val duration: Int)

    private class Slot(
        val track: TrackDetailsDto,
        val player: MediaPlayer,
        val quality: String,
        val index: Int,
        val relay: LegacyAudioRelay?
    ) {
        var ready = false
        var hasPlayed = false
            private set

        fun start() {
            player.start()
            hasPlayed = true
        }

        fun close() {
            player.release()
            relay?.close()
        }
    }

    init {
        scope.launch {
            while (isActive) {
                tick()
                delay(180)
            }
        }
    }

    fun queueSnapshot() = queue.toList()

    suspend fun restoreSession(selected: LegacyAccount) {
        if (account != null) return
        val request = generation
        val snapshot = withContext(sessionIo) { app.library(selected).session() } ?: return
        if (request == generation && account == null) applySession(selected, snapshot)
    }

    private fun applySession(selected: LegacyAccount, snapshot: LegacySession): Boolean {
        val resume = snapshot.queue.indexOfFirst { it.idString == snapshot.id }
        val track = snapshot.queue.getOrNull(resume) ?: return false
        val duration = (track.durationMs ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val position = snapshot.position.coerceIn(0, if (duration > 0) duration else Int.MAX_VALUE)
        account = selected
        queue = snapshot.queue
        original = snapshot.original.ifEmpty { queue }
        index = resume
        source = snapshot.source
        waveWasOnline = source == PlaylistSource.VIBE
        restored = true
        mutableState.value = LegacyPlaybackState(track, position, duration, source = source)
        return true
    }

    fun upcomingTrack(): TrackDetailsDto? {
        if (index !in queue.indices) return null
        val following = queue.getOrNull(index + 1)
        if (following != null) return following
        val wave = source == PlaylistSource.VIBE || source == PlaylistSource.OFFLINE && waveWasOnline
        return queue.firstOrNull().takeIf { !wave && queue.size > 1 }
    }

    fun play(account: LegacyAccount, tracks: List<TrackDetailsDto>, start: Int, source: PlaylistSource) {
        if (start !in tracks.indices) return
        this.account = account
        this.source = source
        waveWasOnline = source == PlaylistSource.VIBE
        original = tracks
        val shuffle = PlaybackQueue.shuffleApplies(source) && app.settings.getBoolean("shuffle", false)
        queue = if (shuffle) PlaybackQueue.shuffledAround(tracks, start) else tracks
        launchTrack(if (shuffle) 0 else start)
    }

    fun wave(account: LegacyAccount) {
        stop()
        this.account = account
        val request = generation
        LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
        mutableState.value = LegacyPlaybackState(loading = true, source = PlaylistSource.VIBE)
        loading = scope.launch {
            val online = attempt { app.catalog(account).wave() }.orEmpty()
            if (request != generation) return@launch
            val offline = if (online.isEmpty()) withContext(Dispatchers.IO) { app.library(account).cachedWave().map { it.track } } else emptyList()
            if (request != generation) return@launch
            when {
                online.isNotEmpty() -> play(account, online, 0, PlaylistSource.VIBE)
                offline.isNotEmpty() -> {
                    play(account, offline, 0, PlaylistSource.OFFLINE)
                    waveWasOnline = true
                }
                else -> mutableState.value = LegacyPlaybackState(problem = "Моя волна недоступна")
            }
        }
    }

    fun enqueue(track: TrackDetailsDto, immediately: Boolean) {
        if (index !in queue.indices) return
        val mutable = queue.toMutableList()
        mutable.add(if (immediately) index + 1 else mutable.size, track)
        queue = mutable
        resetPreload()
        prepareNext()
    }

    fun playQueued(position: Int) {
        if (position in queue.indices) launchTrack(position)
    }

    fun shuffle() {
        val enabled = !app.settings.getBoolean("shuffle", false)
        app.settings.edit().putBoolean("shuffle", enabled).apply()
        if (!PlaybackQueue.shuffleApplies(source) || index !in queue.indices) return
        val selected = queue[index]
        queue = if (enabled) {
            original = queue
            PlaybackQueue.shuffledAround(queue, index)
        } else {
            PlaybackQueue.restoreOrder(original, queue, TrackDetailsDto::idString)
        }
        index = queue.indexOfFirst { it.idString == selected.idString }
        resetPreload()
        prepareNext()
        remember()
    }

    fun seek(position: Int) {
        if (restored) {
            val state = mutableState.value
            mutableState.value = state.copy(position = position.coerceIn(0, state.duration))
            return
        }
        val slot = current?.takeIf { it.ready } ?: return
        resetPreload()
        slot.player.seekTo(position.coerceIn(0, duration(slot)))
        publish()
        prepareNext()
    }

    fun previous() {
        val progress = if (restored) mutableState.value.position else position(current)
        val previous = PlaybackQueue.previousIndex(index, progress.toLong())
        if (previous != null) launchTrack(previous) else seek(0)
    }

    fun next() = advance(completed = false)

    fun pause() {
        startWhenReady = false
        current?.takeIf { it.ready }?.let { if (playing(it)) it.player.pause() }
        next?.takeIf { it.ready }?.let { if (playing(it)) it.player.pause() }
        remember()
        publish()
    }

    fun toggle() {
        val active = current
        if (active == null) {
            if (mutableState.value.loading) return
            if (!restored) {
                val selected = runCatching { app.accounts.active() }.getOrNull() ?: return
                val snapshot = app.library(selected).session() ?: return
                if (!applySession(selected, snapshot)) return
            }
            launchTrack(index, mutableState.value.position)
        } else if (active.ready) {
            if (playing(active)) pause() else if (focus()) {
                startWhenReady = true
                active.start()
                if (crossfade != null) next?.takeIf { it.ready }?.start()
                remember()
                LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
                publish()
            }
        } else startWhenReady = !startWhenReady
    }

    fun resume() {
        if (current?.let(::playing) != true) toggle()
    }

    fun sleep(minutes: Int?, atEnd: Boolean = false) {
        timer = minutes?.let { SystemClock.elapsedRealtime() + it * 60_000L } ?: 0L
        stopAtEnd = atEnd
    }

    fun stop() {
        remember()
        generation++
        loading?.cancel()
        resetPreload()
        current?.close()
        current = null
        queue = emptyList()
        original = emptyList()
        index = -1
        source = PlaylistSource.NONE
        restored = false
        account = null
        audio.abandonAudioFocus(this)
        AudioEffectSession.announceClose(app)
        mutableState.value = LegacyPlaybackState()
    }

    private fun launchTrack(position: Int, resume: Int = 0, skipped: Int = 0, fromFile: Boolean = false) {
        val selected = account ?: return
        val track = queue.getOrNull(position) ?: return
        generation++
        val request = generation
        loading?.cancel()
        resetPreload()
        current?.close()
        current = null
        index = position
        restored = false
        if (!fromFile) startWhenReady = true
        mutableState.value = LegacyPlaybackState(track, loading = true, source = source)
        LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
        loading = scope.launch {
            try {
                val catalog = app.catalog(selected)
                if (!fromFile && app.settings.getBoolean("skip_ai", false) && catalog.ai(track)) {
                    if (request != generation) return@launch
                    if (skipped + 1 < queue.size) {
                        launchTrack((position + 1) % queue.size, skipped = skipped + 1)
                    } else {
                        mutableState.value = mutableState.value.copy(loading = false, problem = "В очереди нет треков без отметки об ИИ")
                    }
                    return@launch
                }
                val library = app.library(selected)
                val cached = withContext(Dispatchers.IO) { library.saved(track) }
                if (fromFile || cached != null) {
                    val record = cached ?: acquire(selected, track, forWave = false)
                    if (request == generation) current = openFile(record, selected, position, request, resume, start = true)
                } else {
                    val stream = catalog.stream(track, app.settings.getBoolean("lossless", false))
                    if (request == generation) {
                        val relay = LegacyAudioRelay(app.transport, stream)
                        current = open(track, relay.url, stream.quality, position, request, resume, start = true, relay = relay)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (request == generation) mutableState.value = mutableState.value.copy(loading = false, problem = e.message ?: "Не удалось открыть трек")
            }
        }
    }

    private suspend fun acquire(account: LegacyAccount, track: TrackDetailsDto, forWave: Boolean): LegacyRecording {
        val group = if (forWave) LegacyLibrary.Group.WAVE else LegacyLibrary.Group.PLAYBACK
        return app.library(account).acquire(track, group, app.waveLimit()) {
            app.catalog(account).stream(track, app.settings.getBoolean("lossless", false))
        }
    }

    private fun openFile(
        record: LegacyRecording, selected: LegacyAccount, position: Int, request: Int, resume: Int = 0, start: Boolean
    ): Slot {
        val file = app.library(selected).audio(record) ?: error("Аудиофайл недоступен")
        return open(record.track, file.absolutePath, record.quality, position, request, resume, start)
    }

    private fun open(
        track: TrackDetailsDto, location: String, quality: String, position: Int, request: Int,
        resume: Int, start: Boolean, relay: LegacyAudioRelay? = null
    ): Slot {
        val media = MediaPlayer()
        val slot = Slot(track, media, quality, position, relay)
        try {
            media.setAudioStreamType(AudioManager.STREAM_MUSIC)
            val own = media.audioSessionId
            val session = AudioEffectSession.obtain(app, own)
            if (session > 0 && own != session) media.setAudioSessionId(session)
            media.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            media.setDataSource(location)
            media.setOnPreparedListener {
                if (request != generation) return@setOnPreparedListener
                slot.ready = true
                val resumePosition = resume.coerceIn(0, duration(slot))
                if (resumePosition > 0) media.seekTo(resumePosition)
                if (start) {
                    if (startWhenReady && focus()) slot.start()
                    started(slot, resumePosition)
                }
            }
            media.setOnCompletionListener {
                if (request == generation && slot === current) advance(completed = true)
            }
            media.setOnErrorListener { _, _, _ ->
                if (request == generation && current === slot) {
                    if (relay != null && !slot.ready) launchTrack(position, resume, fromFile = true)
                    else mutableState.value = mutableState.value.copy(loading = false, playing = false, problem = "Системный декодер не воспроизвёл этот файл")
                }
                true
            }
            media.prepareAsync()
        } catch (failure: Exception) {
            slot.close()
            throw failure
        }
        return slot
    }

    private fun started(slot: Slot, resumePosition: Int = 0) {
        AudioEffectSession.announceOpen(app)
        val progress = maxOf(resumePosition, position(slot))
        mutableState.value = LegacyPlaybackState(slot.track, progress, duration(slot), playing(slot),
            quality = slot.quality, source = source)
        remember(progress)
        if (source == PlaylistSource.VIBE) {
            val selected = account ?: return
            scope.launch { app.catalog(selected).feedback("trackStarted", slot.track, 0) }
        }
        prepareNext()
        cacheUpcomingWave()
    }

    private fun prepareNext() {
        val selected = account ?: return
        if (next != null || preload?.isActive == true || queue.size < 2) return
        val upcoming = index + 1
        val track = queue.getOrNull(upcoming) ?: return
        val request = generation
        val waveCache = source == PlaylistSource.VIBE && app.settings.getBoolean("offline_wave", true)
        preload = scope.launch {
            if (app.settings.getBoolean("skip_ai", false) && app.catalog(selected).ai(track)) return@launch
            val record = attempt { acquire(selected, track, waveCache) } ?: return@launch
            if (generation == request && index + 1 == upcoming) {
                next = attempt { openFile(record, selected, upcoming, request, start = false) }
            }
        }
    }

    private fun cacheUpcomingWave() {
        val selected = account ?: return
        if (source != PlaylistSource.VIBE || !app.settings.getBoolean("offline_wave", true)) return
        wavePreload?.cancel()
        val ahead = queue.drop(index + 2).take(4)
        wavePreload = scope.launch {
            val catalog = app.catalog(selected)
            for (track in ahead) {
                if (app.settings.getBoolean("skip_ai", false) && catalog.ai(track)) continue
                val saved = attempt { acquire(selected, track, forWave = true) }
                if (saved != null) attempt { catalog.lyrics(track) }
            }
        }
    }

    private fun advance(completed: Boolean) {
        val selected = account ?: return
        val previous = current
        if (completed) publish()
        if (completed && stopAtEnd) {
            stopAtEnd = false
            pause()
            return
        }
        if (source == PlaylistSource.VIBE && previous != null) {
            val elapsed = position(previous)
            scope.launch { app.catalog(selected).feedback(if (completed) "trackFinished" else "skip", previous.track, elapsed) }
        }
        if (source == PlaylistSource.OFFLINE && waveWasOnline) {
            val request = generation
            scope.launch {
                val online = attempt { app.catalog(selected).wave(previous?.track?.idString) }.orEmpty()
                if (request != generation) return@launch
                if (online.isEmpty()) advanceInQueue() else play(selected, online, 0, PlaylistSource.VIBE)
            }
        } else {
            advanceInQueue()
        }
    }

    private fun advanceInQueue() {
        val ready = next?.takeIf { it.ready && it.index == index + 1 }
        if (ready != null) {
            current?.close()
            current = ready
            next = null
            crossfade = null
            index = ready.index
            ready.player.setVolume(1f, 1f)
            if (!playing(ready) && focus()) ready.start()
            started(ready)
            return
        }
        val following = index + 1
        if (following in queue.indices) {
            launchTrack(following)
        } else if (source == PlaylistSource.VIBE) {
            val selected = account ?: return
            val request = generation
            val last = queue.lastOrNull()?.idString
            loading = scope.launch {
                val upcoming = attempt { app.catalog(selected).wave(last) }.orEmpty().filter { it.idString != last }
                if (request != generation) return@launch
                if (upcoming.isNotEmpty()) {
                    queue = upcoming
                    launchTrack(0)
                } else {
                    val saved = withContext(Dispatchers.IO) { app.library(selected).cachedWave().map { it.track } }
                    if (request != generation) return@launch
                    if (saved.isNotEmpty()) {
                        play(selected, saved, 0, PlaylistSource.OFFLINE)
                        waveWasOnline = true
                    } else mutableState.value = mutableState.value.copy(playing = false, problem = "Моя волна временно недоступна")
                }
            }
        } else if (queue.isNotEmpty()) {
            launchTrack(0)
        }
    }

    private fun tick() {
        val slot = current?.takeIf { it.ready } ?: return
        if (!playing(slot)) return
        val now = SystemClock.elapsedRealtime()
        if (timer != 0L && now >= timer) {
            timer = 0L
            pause()
            return
        }
        val fadeMs = app.settings.getInt("crossfade", 0) * 1000
        val upcoming = next?.takeIf { it.ready }
        if (!stopAtEnd && fadeMs > 0 && upcoming != null) {
            val position = position(slot)
            val remaining = duration(slot) - position
            if (crossfade == null && remaining in 1..fadeMs) {
                crossfade = Fade(position, remaining)
                upcoming.player.setVolume(0f, 0f)
                upcoming.start()
            }
            val fade = crossfade
            if (fade != null) {
                val ratio = ((position - fade.start).toDouble() / fade.duration).coerceIn(0.0, 1.0)
                val old = cos(ratio * PI / 2).let { (it * it).toFloat() }
                val new = sin(ratio * PI / 2).let { (it * it).toFloat() }
                slot.player.setVolume(old, old)
                upcoming.player.setVolume(new, new)
            }
        }
        publish()
        if (now - lastSave >= 5_000) remember()
    }

    private fun resetPreload() {
        preload?.cancel()
        preload = null
        wavePreload?.cancel()
        wavePreload = null
        next?.close()
        next = null
        crossfade = null
        current?.takeIf { it.ready }?.player?.setVolume(1f, 1f)
    }

    private fun publish() {
        val slot = current ?: return
        mutableState.value = mutableState.value.copy(
            position = position(slot), duration = duration(slot), playing = playing(slot)
        )
    }

    private fun remember(checkpoint: Int? = null) {
        val selected = account ?: return
        val slot = current?.takeIf { it.hasPlayed } ?: return
        lastSave = SystemClock.elapsedRealtime()
        val session = LegacySession(PlaybackQueue.snapshotWindow(queue, index), slot.track.idString, checkpoint ?: position(slot), source,
            PlaybackQueue.snapshotWindow(original, original.indexOfFirst { it.idString == slot.track.idString }))
        scope.launch(sessionIo) { runCatching { app.library(selected).saveSession(session) } }
    }

    private fun position(slot: Slot?) = if (slot?.ready == true) runCatching { slot.player.currentPosition }.getOrDefault(0) else 0
    private fun duration(slot: Slot) = if (slot.ready) runCatching { slot.player.duration }.getOrDefault(0).coerceAtLeast(0) else 0
    private fun playing(slot: Slot) = slot.ready && runCatching { slot.player.isPlaying }.getOrDefault(false)
    private fun focus() = audio.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    override fun onAudioFocusChange(change: Int) {
        scope.launch {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> { resumeAfterFocus = false; pause() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    resumeAfterFocus = current?.let(::playing) == true
                    pause()
                }
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterFocus) {
                    resumeAfterFocus = false
                    if (current?.let(::playing) == false) toggle()
                }
            }
        }
    }
}
