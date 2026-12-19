package com.korenskoy.yandexmusic.legacy

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.AudioEffectSession
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    val source: PlaylistSource = PlaylistSource.NONE,
    val bufferedPercent: Int = 0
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
    private var reserveLoad: Job? = null
    private var waveNext: WaveCandidate? = null
    private var waveReserve: WaveCandidate? = null
    private var waitingForWave = false
    private val failedWaveFiles = mutableSetOf<WaveRecording>()
    private val playedWaveDownloads = mutableSetOf<String>()
    private var crossfade: Fade? = null
    private var startWhenReady = true
    private var resumeAfterFocus = false
    private var waveFallback: WaveFallback? = null
    private var announcedFallback: WaveFallback? = null
    private var waveAnchor: String? = null
    private var lastSave = 0L
    private var failedTrack: FailedTrack? = null

    val canShuffle get() = PlaybackQueue.shuffleApplies(source) && waveFallback == null
    val shuffleEnabled get() = app.settings.getBoolean("shuffle", false)
    var volumePercent = app.settings.getInt("player_volume_percent", 100).coerceIn(0, 100)
        private set

    private data class Fade(val slot: Slot, val start: Int, val duration: Int)

    private data class WaveCandidate(val slot: Slot, val queue: List<TrackDetailsDto>, val fallback: WaveFallback? = null)

    private enum class LoadMode(val fromFile: Boolean = false, val mp3Only: Boolean = false) {
        DEFAULT, FILE(fromFile = true), MP3(mp3Only = true), MP3_FILE(fromFile = true, mp3Only = true)
    }

    private data class FailedTrack(val resume: Int, val mode: LoadMode)

    private class Slot(
        val track: TrackDetailsDto,
        val player: MediaPlayer,
        val codec: String,
        val quality: String,
        val index: Int,
        val resume: Int,
        val mode: LoadMode,
        val relay: LegacyAudioRelay?,
        val waveRecording: WaveRecording?
    ) {
        val prepared = CompletableDeferred<Boolean>()
        var transfer: Job? = null
        var ready = false
        var bufferingSince: Long? = null
        var streamingBufferPercent = 0
        var fadeGain = 1f
        var hasPlayed = false
            private set
        var closed = false
            private set

        fun start() {
            player.start()
            hasPlayed = true
        }

        fun close() {
            if (closed) return
            closed = true
            ready = false
            prepared.complete(false)
            transfer?.cancel()
            try {
                relay?.close()
            } finally {
                player.release()
            }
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

    fun setPlayerVolume(percent: Int) {
        val level = percent.coerceIn(0, 100)
        if (volumePercent == level) return
        volumePercent = level
        app.settings.edit().putInt("player_volume_percent", level).apply()
        current?.takeIf { it.ready }?.let { applyVolume(it) }
        crossfade?.slot?.takeIf { it.ready }?.let { applyVolume(it) }
    }

    private fun applyVolume(slot: Slot, fadeGain: Float = slot.fadeGain) {
        slot.fadeGain = fadeGain
        val gain = volumePercent / 100f * fadeGain
        slot.player.setVolume(gain, gain)
    }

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
        waveFallback = snapshot.waveFallback.takeIf { source == PlaylistSource.OFFLINE }
        waveAnchor = snapshot.waveAnchor
        restored = true
        mutableState.value = LegacyPlaybackState(track, position, duration, source = source)
        return true
    }

    fun upcomingTrack(): TrackDetailsDto? {
        if (index !in queue.indices) return null
        val prepared = readyWaveCandidate()?.slot?.track
        if (prepared != null) return prepared
        val following = queue.getOrNull(index + 1)
        if (following != null) return following
        return queue.firstOrNull().takeIf { source != PlaylistSource.VIBE && queue.size > 1 }
    }

    fun play(account: LegacyAccount, tracks: List<TrackDetailsDto>, start: Int, source: PlaylistSource) {
        if (start !in tracks.indices) return
        this.account = account
        this.source = source
        waveFallback = null
        announcedFallback = null
        waveAnchor = null
        failedWaveFiles.clear()
        playedWaveDownloads.clear()
        original = tracks
        val shuffle = canShuffle && shuffleEnabled
        queue = if (shuffle) PlaybackQueue.shuffledAround(tracks, start) else tracks
        launchTrack(if (shuffle) 0 else start)
    }

    fun wave(account: LegacyAccount) {
        stop()
        this.account = account
        source = PlaylistSource.VIBE
        startWhenReady = true
        val request = generation
        LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
        mutableState.value = LegacyPlaybackState(loading = true, source = PlaylistSource.VIBE)
        prepareWaveReserve()
        val reserve = reserveLoad
        loading = scope.launch {
            val online = async { attempt { app.catalog(account).wave() }.orEmpty() }
            val localReady = async {
                // Prefer the online queue briefly when a playable local track is available.
                delay(WAVE_START_GRACE_MS)
                reserve?.join()
                waveReserve?.slot?.ready == true
            }
            val tracks = select<List<TrackDetailsDto>> {
                online.onAwait { it }
                localReady.onAwait { ready ->
                    if (ready) {
                        online.cancel()
                        emptyList()
                    } else online.await()
                }
            }
            localReady.cancel()
            if (request != generation) return@launch
            if (tracks.isNotEmpty()) {
                original = tracks
                queue = tracks
                launchTrack(0, keepPlayIntent = true)
            } else {
                waitingForWave = true
                continueWave()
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
        if (!canShuffle) return
        val enabled = !shuffleEnabled
        app.settings.edit().putBoolean("shuffle", enabled).apply()
        if (index !in queue.indices) return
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
        if (slot.bufferingSince != null) slot.bufferingSince = SystemClock.elapsedRealtime()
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
        resumeAfterFocus = false
        pausePlayback()
    }

    private fun pausePlayback() {
        startWhenReady = false
        current?.takeIf { it.ready }?.let {
            if (playing(it)) {
                it.player.pause()
                it.bufferingSince = null
            }
        }
        crossfade?.slot?.let { if (playing(it)) it.player.pause() }
        remember()
        publish()
    }

    fun toggle() {
        val active = current
        if (waitingForWave || active == null && mutableState.value.loading) {
            startWhenReady = !startWhenReady
            return
        }
        if (active == null) {
            failedTrack?.let {
                launchTrack(index, it.resume, mode = it.mode)
                return
            }
            if (!restored) {
                val selected = runCatching { app.accounts.active() }.getOrNull() ?: return
                val snapshot = app.library(selected).session() ?: return
                if (!applySession(selected, snapshot)) return
            }
            launchTrack(index, mutableState.value.position)
        } else if (active.ready) {
            if (playing(active)) pause() else if (focus()) {
                startWhenReady = true
                if (!attemptStart(active)) return
                crossfade?.slot?.takeIf { it.ready }?.let(::attemptStart)
                announceWaveFallback()
                remember()
                LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
                publish()
            }
        } else startWhenReady = !startWhenReady
    }

    fun resume() {
        if (waitingForWave || mutableState.value.loading) startWhenReady = true
        else if (current?.let(::playing) != true) toggle()
    }

    fun stop() {
        remember()
        resumeAfterFocus = false
        failedTrack = null
        generation++
        loading?.cancel()
        resetPreload()
        current?.close()
        current = null
        queue = emptyList()
        original = emptyList()
        index = -1
        source = PlaylistSource.NONE
        waveFallback = null
        announcedFallback = null
        waveAnchor = null
        failedWaveFiles.clear()
        playedWaveDownloads.clear()
        restored = false
        account = null
        audio.abandonAudioFocus(this)
        AudioEffectSession.announceClose(app)
        mutableState.value = LegacyPlaybackState()
    }

    private fun launchTrack(
        position: Int, resume: Int = 0, skipped: Int = 0,
        mode: LoadMode = LoadMode.DEFAULT, keepPlayIntent: Boolean = false
    ) {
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
        failedTrack = null
        if (!keepPlayIntent) startWhenReady = true
        mutableState.value = LegacyPlaybackState(track, position = resume, loading = true, source = source)
        LegacyPlaybackService.send(app, LegacyPlaybackService.REFRESH)
        if (isWave()) prepareWaveReserve()
        loading = scope.launch {
            var attemptedFlac = false
            var attemptedLocal: WaveRecording? = null
            try {
                val library = app.library(selected)
                val codec = "mp3".takeIf { mode.mp3Only }
                val fallback = waveFallback
                if (fallback != null) {
                    val local = withContext(Dispatchers.IO) { library.waveRecording(track, fallback, codec) }
                    if (request != generation) return@launch
                    if (local == null || local in failedWaveFiles) {
                        advanceWave()
                    } else {
                        attemptedLocal = local
                        attemptedFlac = local.record.codec == "flac"
                        current = openFile(local.record, selected, index, request, resume, start = true, local = local, mode = mode)
                    }
                    return@launch
                }
                val catalog = app.catalog(selected)
                if (mode == LoadMode.DEFAULT && app.settings.getBoolean("skip_ai", false) && catalog.ai(track)) {
                    if (request != generation) return@launch
                    if (skipped + 1 < queue.size) {
                        launchTrack((index + 1) % queue.size, skipped = skipped + 1, keepPlayIntent = true)
                    } else {
                        mutableState.value = mutableState.value.copy(loading = false, problem = "В очереди нет треков без отметки об ИИ")
                    }
                    return@launch
                }
                val cached = withContext(Dispatchers.IO) { library.saved(track, codec) }
                if (mode.fromFile || cached != null) {
                    val record = cached ?: acquire(selected, track, forWave = false, mp3Only = mode.mp3Only,
                        onDownloadProgress = { percent ->
                            withContext(Dispatchers.Main) {
                                if (request == generation) publishBufferedPercent(percent)
                            }
                        })
                    attemptedFlac = record.codec == "flac"
                    val local = if (isWave()) withContext(Dispatchers.IO) {
                        library.waveRecording(track, codec = codec)?.takeIf { it.record == record }
                    } else null
                    if (request == generation) {
                        attemptedLocal = local
                        current = openFile(record, selected, index, request, resume, start = true, local = local, mode = mode)
                    }
                } else {
                    val stream = catalog.stream(track, app.settings.getBoolean("lossless", false), mp3Only = mode.mp3Only)
                    attemptedFlac = stream.codec == "flac"
                    if (request == generation) {
                        val relay = LegacyAudioRelay(app.transport, stream, title = track.title)
                        current = open(track, relay.url, stream.codec, stream.quality, index, request, resume,
                            start = true, relay = relay, mode = mode)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (request == generation) {
                    attemptedLocal?.let { failedWaveFiles.add(it) }
                    when {
                        attemptedFlac -> launchTrack(index, resume, mode = LoadMode.MP3, keepPlayIntent = true)
                        isWave() -> advanceWave()
                        else -> failTrack(e.message ?: "Не удалось открыть трек", resume, mode)
                    }
                }
            }
        }
    }

    private suspend fun acquire(
        account: LegacyAccount, track: TrackDetailsDto, forWave: Boolean, mp3Only: Boolean = false,
        onDownloadProgress: (suspend (Int) -> Unit)? = null,
        onPartial: ((LegacyPartialAudio) -> Boolean)? = null
    ): LegacyRecording {
        val group = if (forWave) LegacyLibrary.Group.WAVE else LegacyLibrary.Group.PLAYBACK
        return app.library(account).acquire(track, group, app.waveLimit(), "mp3".takeIf { mp3Only },
            onPartial = onPartial, onDownloadProgress = onDownloadProgress) {
            app.catalog(account).stream(track, app.settings.getBoolean("lossless", false), mp3Only = mp3Only)
        }
    }

    private fun openFile(
        record: LegacyRecording, selected: LegacyAccount, position: Int, request: Int, resume: Int = 0,
        start: Boolean, local: WaveRecording? = null, mode: LoadMode = LoadMode.DEFAULT
    ): Slot {
        val library = app.library(selected)
        val file = (if (local == null) library.audio(record) else library.audio(local)) ?: error("Аудиофайл недоступен")
        return open(record.track, file.absolutePath, record.codec, record.quality, position, request, resume,
            start, local = local, mode = mode)
    }

    private fun open(
        track: TrackDetailsDto, location: String, codec: String, quality: String, position: Int, request: Int,
        resume: Int, start: Boolean, relay: LegacyAudioRelay? = null, local: WaveRecording? = null,
        mode: LoadMode = LoadMode.DEFAULT
    ): Slot {
        val media = try {
            MediaPlayer()
        } catch (failure: Exception) {
            relay?.close()
            throw failure
        }
        val slot = Slot(track, media, codec, quality, position, resume, mode, relay, local)
        try {
            media.setAudioStreamType(AudioManager.STREAM_MUSIC)
            val own = media.audioSessionId
            val session = AudioEffectSession.obtain(app, own)
            if (session > 0 && own != session) media.setAudioSessionId(session)
            media.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            media.setDataSource(location)
            media.setOnPreparedListener {
                if (request != generation || slot.closed) return@setOnPreparedListener
                slot.ready = true
                val resumePosition = resume.coerceIn(0, duration(slot))
                try {
                    applyVolume(slot)
                    if (resumePosition > 0) media.seekTo(resumePosition)
                } catch (_: IllegalStateException) {
                    slotFailed(slot)
                    return@setOnPreparedListener
                }
                slot.prepared.complete(true)
                if (start) {
                    if (startWhenReady && focus() && !attemptStart(slot)) return@setOnPreparedListener
                    started(slot, resumePosition)
                }
            }
            media.setOnCompletionListener {
                if (request == generation && slot === current && !slot.closed) {
                    if (relay?.downloadFailed == true) slotFailed(slot) else advance(completed = true)
                }
            }
            if (relay != null) {
                media.setOnBufferingUpdateListener { _, percent ->
                    if (request == generation && !slot.closed) {
                        slot.streamingBufferPercent = percent.coerceIn(0, 100)
                        if (slot === current) publishBufferedPercent(bufferedPercent(slot))
                    }
                }
                media.setOnInfoListener { _, what, _ ->
                    when (what) {
                        MediaPlayer.MEDIA_INFO_BUFFERING_START -> if (slot.bufferingSince == null) {
                            slot.bufferingSince = SystemClock.elapsedRealtime()
                        }
                        MediaPlayer.MEDIA_INFO_BUFFERING_END -> slot.bufferingSince = null
                    }
                    false
                }
            }
            media.setOnErrorListener { _, _, _ ->
                if (request == generation && !slot.closed) slotFailed(slot)
                true
            }
            media.prepareAsync()
        } catch (failure: Exception) {
            slot.close()
            throw failure
        }
        return slot
    }

    private fun slotFailed(slot: Slot) {
        val wasReady = slot.ready
        slot.ready = false
        slot.prepared.complete(false)
        val resume = if (slot.hasPlayed) mutableState.value.position else slot.resume
        when {
            slot === current && slot.codec == "flac" -> {
                slot.waveRecording?.let { failedWaveFiles.add(it) }
                launchTrack(index, resume, mode = LoadMode.MP3, keepPlayIntent = true)
            }
            isWave() -> waveSlotFailed(slot)
            slot === current && slot.relay != null && !wasReady -> {
                val mode = if (slot.mode.mp3Only) LoadMode.MP3_FILE else LoadMode.FILE
                launchTrack(index, resume, mode = mode, keepPlayIntent = true)
            }
            slot === current -> failTrack("Системный декодер не воспроизвёл этот файл", resume, slot.mode)
            slot === next -> {
                next = null
                slot.close()
                clearFade()
            }
        }
    }

    private fun failTrack(message: String, resume: Int, mode: LoadMode) {
        current?.close()
        current = null
        resetPreload()
        failedTrack = FailedTrack(resume, mode)
        mutableState.value = mutableState.value.copy(position = resume, loading = false, playing = false,
            problem = message, bufferedPercent = 0)
    }

    private fun started(slot: Slot, resumePosition: Int = 0) {
        AudioEffectSession.announceOpen(app)
        val progress = maxOf(resumePosition, position(slot))
        mutableState.value = LegacyPlaybackState(slot.track, progress, duration(slot), playing(slot),
            quality = slot.quality, source = source, bufferedPercent = bufferedPercent(slot))
        if (source == PlaylistSource.VIBE) {
            waveAnchor = slot.track.idString
            val selected = account ?: return
            scope.launch { app.catalog(selected).feedback("trackStarted", slot.track, 0) }
        }
        if (waveFallback == WaveFallback.DOWNLOADS) playedWaveDownloads.add(slot.track.idString)
        remember(progress)
        if (playing(slot)) announceWaveFallback()
        prepareNext()
    }

    private fun prepareNext() {
        if (isWave()) {
            prepareWaveOnline()
            prepareWaveReserve()
            return
        }
        val selected = account ?: return
        if (next != null || preload?.isActive == true || queue.size < 2) return
        val upcoming = index + 1
        val track = queue.getOrNull(upcoming) ?: return
        val request = generation
        preload = scope.launch {
            if (app.settings.getBoolean("skip_ai", false) && app.catalog(selected).ai(track)) return@launch
            val slot = attempt { prepareDownloadedTrack(track, selected, upcoming, request, keepInCache = false) }
                ?: return@launch
            if (generation == request && index + 1 == upcoming) {
                next = slot
            } else {
                slot.close()
            }
        }
    }

    private fun isWave() = source == PlaylistSource.VIBE || waveFallback != null

    private fun prepareWaveOnline() {
        val selected = account ?: return
        if (preload != null) return
        val request = generation
        val upcoming = index + 1
        val currentQueue = queue
        val anchor = waveAnchor ?: currentQueue.getOrNull(index)?.idString
        val continueQueue = source == PlaylistSource.VIBE && upcoming in currentQueue.indices
        preload = scope.launch {
            val catalog = app.catalog(selected)
            val tracks = if (continueQueue) currentQueue else {
                attempt { catalog.wave(anchor) }.orEmpty().filter { it.idString != anchor }
            }
            val keepInCache = app.settings.getBoolean("offline_wave", true)
            val first = if (continueQueue) upcoming else 0
            for (position in first until tracks.size) {
                val track = tracks[position]
                if (app.settings.getBoolean("skip_ai", false) && catalog.ai(track)) continue
                val slot = prepareWaveTrack(track, selected, position, request, keepInCache) ?: continue
                waveNext = WaveCandidate(slot, tracks)
                if (continueQueue && !waitingForWave) cacheUpcomingWave()
                break
            }
        }.also(::refreshWaveWhenDone)
    }

    private suspend fun prepareWaveTrack(
        track: TrackDetailsDto, selected: LegacyAccount, position: Int, request: Int, keepInCache: Boolean
    ): Slot? {
        val slot = attempt { prepareDownloadedTrack(track, selected, position, request, keepInCache) }
        if (slot != null) return slot
        val savedFlac = withContext(Dispatchers.IO) { app.library(selected).saved(track, "flac") }
        if (savedFlac == null) return null
        return attempt { prepareDownloadedTrack(track, selected, position, request, keepInCache, LoadMode.MP3) }
    }

    private suspend fun prepareDownloadedTrack(
        track: TrackDetailsDto, selected: LegacyAccount, position: Int, request: Int, keepInCache: Boolean,
        mode: LoadMode = LoadMode.DEFAULT
    ): Slot? {
        val available = Channel<LegacyPartialAudio>(1, onUndeliveredElement = { runCatching { it.close() } })
        // A prepared slot takes ownership so promotion to current playback can cancel preloading safely.
        val transfer = scope.async {
            try {
                acquire(selected, track, keepInCache, mode.mp3Only) { available.trySend(it).isSuccess }
            } finally {
                available.close()
            }
        }
        var streamingSlot: Slot? = null
        var handedOff = false
        try {
            val partial = available.receiveCatching().getOrNull()
            if (partial != null) {
                val slot = attempt {
                    val relay = LegacyAudioRelay(app.transport, partial.stream, partial, title = track.title)
                    open(track, relay.url, partial.recording.codec, partial.recording.quality, position, request, 0,
                        start = false, relay = relay, mode = mode)
                }
                streamingSlot = slot
                if (slot == null) {
                    partial.close()
                } else {
                    val ready = select {
                        slot.prepared.onAwait { it }
                        transfer.onAwait { withTimeoutOrNull(3_000) { slot.prepared.await() } == true }
                    }
                    if (ready && slot.ready) {
                        slot.transfer = transfer
                        handedOff = true
                        return slot
                    }
                    slot.close()
                    streamingSlot = null
                }
            }

            val record = transfer.await()
            val local = when {
                keepInCache -> WaveRecording(record, LegacyLibrary.Group.WAVE)
                isWave() -> withContext(Dispatchers.IO) {
                    app.library(selected).waveRecording(track, codec = record.codec)?.takeIf { it.record == record }
                }
                else -> null
            }
            if (local in failedWaveFiles) return null
            return prepareLocalFile(record, selected, position, request, local, mode)
        } finally {
            if (!handedOff) {
                transfer.cancel()
                streamingSlot?.close()
            }
            available.cancel()
        }
    }

    private fun prepareWaveReserve() {
        val selected = account ?: return
        if (reserveLoad != null) return
        val request = generation
        val trackId = queue.getOrNull(index)?.idString
        val followingId = queue.getOrNull(index + 1)?.idString.takeIf { source == PlaylistSource.VIBE }
        val fallback = waveFallback
        reserveLoad = scope.launch {
            val groups = attempt { withContext(Dispatchers.IO) { app.library(selected).localWaveRecordings() } } ?: return@launch
            val tracksByGroup = groups.mapValues { (_, records) -> records.map { it.record.track }.distinctBy { it.idString } }
            val downloads = groups.getValue(WaveFallback.DOWNLOADS)
                .filterNot { it in failedWaveFiles }
            // Start a new rotation if the only unseen entries are no longer playable.
            if (downloads.all { it.record.track.idString in playedWaveDownloads }) playedWaveDownloads.clear()
            val candidates = orderWaveRecordings(groups, trackId, followingId,
                fallback ?: WaveFallback.CACHE, playedWaveDownloads)
            for (local in candidates) {
                if (local in failedWaveFiles) continue
                val tracks = tracksByGroup.getValue(local.fallback)
                val position = tracks.indexOfFirst { it.idString == local.record.track.idString }
                val slot = prepareLocalFile(local.record, selected, position, request, local) ?: continue
                waveReserve = WaveCandidate(slot, tracks, local.fallback)
                break
            }
        }.also(::refreshWaveWhenDone)
    }

    private suspend fun prepareLocalFile(
        record: LegacyRecording, selected: LegacyAccount, position: Int, request: Int, local: WaveRecording?,
        mode: LoadMode = LoadMode.DEFAULT
    ): Slot? {
        val slot = attempt { openFile(record, selected, position, request, start = false, local = local, mode = mode) }
        if (slot != null) {
            var prepared = false
            try {
                prepared = withTimeoutOrNull(3_000) { slot.prepared.await() } == true && slot.ready
                if (prepared) return slot
            } finally {
                if (!prepared) slot.close()
            }
        }
        local?.let { failedWaveFiles.add(it) }
        return null
    }

    private fun refreshWaveWhenDone(job: Job) {
        job.invokeOnCompletion { failure ->
            if (failure == null) scope.launch {
                if (job === preload || job === reserveLoad) continueWave()
            }
        }
    }

    private fun readyWaveCandidate(): WaveCandidate? {
        val online = waveNext?.takeIf { it.slot.ready }
        val local = waveReserve?.takeIf { it.slot.ready }
        return local?.takeIf { it.slot === crossfade?.slot } ?: online ?: local
    }

    private fun advanceWave(preferReserve: Boolean = false) {
        if (waitingForWave) return
        // A download can finish while the current song is playing, after the first local lookup.
        if (waveReserve == null && reserveLoad?.isCompleted == true) reserveLoad = null
        prepareWaveReserve()
        prepareWaveOnline()
        waitingForWave = true
        continueWave(preferReserve)
    }

    private fun continueWave(preferReserve: Boolean = false) {
        if (!waitingForWave) return
        val reserve = waveReserve?.takeIf { preferReserve && crossfade == null && it.slot.ready }
        val candidate = reserve ?: readyWaveCandidate()
        if (candidate == null) {
            val pending = preload?.isActive == true || reserveLoad?.isActive == true
            waitingForWave = pending
            mutableState.value = mutableState.value.copy(playing = false, loading = pending,
                problem = if (pending) null else "Моя волна недоступна, сохранённых треков нет")
            return
        }
        val slot = candidate.slot
        applyVolume(slot, 1f)
        if (!playing(slot) && startWhenReady && focus() && !attemptStart(slot)) return
        if (candidate === waveNext) waveNext = null else waveReserve = null
        current?.close()
        current = slot
        resetPreload()
        index = slot.index
        original = candidate.queue
        queue = candidate.queue
        waveFallback = candidate.fallback
        source = if (waveFallback == null) PlaylistSource.VIBE else PlaylistSource.OFFLINE
        if (waveFallback == null) announcedFallback = null
        started(slot)
    }

    private fun attemptStart(slot: Slot): Boolean {
        if (runCatching { slot.start() }.isSuccess) return true
        slotFailed(slot)
        return false
    }

    private fun waveSlotFailed(slot: Slot) {
        val local = slot.waveRecording
        if (slot !== current && slot !== waveNext?.slot && slot !== waveReserve?.slot) return
        local?.let { failedWaveFiles.add(it) }
        if (crossfade?.slot === slot) clearFade()
        if (waveNext?.slot === slot || local != null && waveNext?.slot?.waveRecording == local) {
            waveNext?.slot?.close()
            waveNext = null
        }
        if (waveReserve?.slot === slot || local != null && waveReserve?.slot?.waveRecording == local) {
            waveReserve?.slot?.close()
            waveReserve = null
            reserveLoad = null
            prepareWaveReserve()
        }
        if (current === slot) {
            current = null
            slot.close()
            advanceWave(preferReserve = true)
        } else {
            continueWave()
        }
    }

    private fun announceWaveFallback() {
        val fallback = waveFallback ?: return
        if (fallback == announcedFallback) return
        announcedFallback = fallback
        val message = when (fallback) {
            WaveFallback.CACHE -> "Моя волна: играет из кэша"
            WaveFallback.DOWNLOADS -> "Моя волна: играют скачанные треки"
        }
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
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
        if (waitingForWave || index !in queue.indices && loading?.isActive == true) return
        val previous = current
        if (completed) publish()
        if (source == PlaylistSource.VIBE && previous != null) {
            val elapsed = position(previous)
            scope.launch { app.catalog(selected).feedback(if (completed) "trackFinished" else "skip", previous.track, elapsed) }
        }
        if (!completed) startWhenReady = true
        if (isWave()) advanceWave() else advanceInQueue()
    }

    private fun advanceInQueue() {
        val ready = next?.takeIf { it.ready && it.index == index + 1 }
        if (ready != null) {
            current?.close()
            current = ready
            next = null
            crossfade = null
            index = ready.index
            applyVolume(ready, 1f)
            if (!playing(ready) && startWhenReady && focus() && !attemptStart(ready)) return
            started(ready)
            return
        }
        val following = index + 1
        if (following in queue.indices) {
            launchTrack(following, keepPlayIntent = true)
        } else if (queue.isNotEmpty()) {
            launchTrack(0, keepPlayIntent = true)
        }
    }

    private fun tick() {
        val slot = current ?: return
        slot.relay?.downloadedPercent?.let(::publishBufferedPercent)
        if (!slot.ready) return
        val now = SystemClock.elapsedRealtime()
        val bufferingSince = slot.bufferingSince
        if (source == PlaylistSource.VIBE && bufferingSince != null && now - bufferingSince >= WAVE_BUFFER_GRACE_MS &&
            startWhenReady && slot.hasPlayed && readyWaveCandidate() != null) {
            advanceWave(preferReserve = true)
            return
        }
        if (bufferingSince != null) return
        if (!playing(slot)) return
        val fadeMs = app.settings.getInt("crossfade", 0) * 1000
        val upcoming = crossfade?.slot ?: next?.takeIf { it.ready } ?: readyWaveCandidate()?.slot
        if (fadeMs > 0 && upcoming != null) {
            val position = position(slot)
            val remaining = duration(slot) - position
            if (crossfade == null && remaining in 1..fadeMs) {
                crossfade = Fade(upcoming, position, remaining)
                applyVolume(upcoming, 0f)
                if (!attemptStart(upcoming)) return
            }
            val fade = crossfade
            if (fade != null) {
                val ratio = ((position - fade.start).toDouble() / fade.duration).coerceIn(0.0, 1.0)
                val old = cos(ratio * PI / 2).let { (it * it).toFloat() }
                val new = sin(ratio * PI / 2).let { (it * it).toFloat() }
                applyVolume(slot, old)
                applyVolume(upcoming, new)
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
        reserveLoad?.cancel()
        reserveLoad = null
        next?.close()
        next = null
        waveNext?.slot?.close()
        waveNext = null
        waveReserve?.slot?.close()
        waveReserve = null
        waitingForWave = false
        clearFade()
    }

    private fun clearFade() {
        crossfade = null
        current?.takeIf { it.ready }?.let { applyVolume(it, 1f) }
    }

    private fun publish() {
        val slot = current ?: return
        mutableState.value = mutableState.value.copy(
            position = position(slot), duration = duration(slot), playing = playing(slot)
        )
    }

    private fun bufferedPercent(slot: Slot): Int {
        val relay = slot.relay ?: return 100
        return relay.downloadedPercent ?: slot.streamingBufferPercent
    }

    private fun publishBufferedPercent(percent: Int) {
        val state = mutableState.value
        if (state.bufferedPercent != percent) mutableState.value = state.copy(bufferedPercent = percent)
    }

    private fun remember(checkpoint: Int? = null) {
        val selected = account ?: return
        val slot = current?.takeIf { it.hasPlayed } ?: return
        lastSave = SystemClock.elapsedRealtime()
        val session = LegacySession(PlaybackQueue.snapshotWindow(queue, index), slot.track.idString, checkpoint ?: position(slot), source,
            PlaybackQueue.snapshotWindow(original, original.indexOfFirst { it.idString == slot.track.idString }), waveFallback, waveAnchor)
        scope.launch(sessionIo) { runCatching { app.library(selected).saveSession(session) } }
    }

    private fun position(slot: Slot?) = if (slot?.ready == true) runCatching { slot.player.currentPosition }.getOrDefault(0) else 0
    private fun duration(slot: Slot) = if (slot.ready) runCatching { slot.player.duration }.getOrDefault(0).coerceAtLeast(0) else 0
    private fun playing(slot: Slot) = slot.ready && runCatching { slot.player.isPlaying }.getOrDefault(false)
    private fun focus() = audio.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

    override fun onAudioFocusChange(change: Int) {
        scope.launch {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    resumeAfterFocus = resumeAfterFocus || current?.let(::playing) == true
                    pausePlayback()
                }
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterFocus) {
                    resumeAfterFocus = false
                    resume()
                }
            }
        }
    }

    private companion object {
        const val WAVE_START_GRACE_MS = 1_500L
        const val WAVE_BUFFER_GRACE_MS = 4_000L
    }
}
