package com.korenskoy.yandexmusic.legacy

import android.content.Context
import android.util.AtomicFile
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.Lyrics
import com.korenskoy.yandexmusic.data.lyrics.LyricsParser
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random

@Serializable
internal data class LegacyRecording(val track: TrackDetailsDto, val codec: String, val bitrate: Int, val file: String) {
    val quality: String get() = streamQuality(codec, bitrate)
}

@Serializable
internal enum class WaveFallback { CACHE, DOWNLOADS }

internal data class WaveRecording(val record: LegacyRecording, val group: LegacyLibrary.Group) {
    val fallback get() = if (group == LegacyLibrary.Group.DOWNLOADS) WaveFallback.DOWNLOADS else WaveFallback.CACHE
}

internal fun orderWaveRecordings(
    groups: Map<WaveFallback, List<WaveRecording>>,
    currentId: String?,
    followingId: String?,
    preferredGroup: WaveFallback,
    playedDownloads: Set<String>,
    random: Random = Random.Default
): List<WaveRecording> = groups.flatMap { (group, records) ->
    val ordered = when (group) {
        WaveFallback.CACHE -> {
            val after = records.indexOfFirst { it.record.track.idString == currentId } + 1
            records.drop(after) + records.take(after)
        }
        WaveFallback.DOWNLOADS -> records.shuffled(random)
    }
    ordered
}.sortedWith(
    compareBy<WaveRecording> { it.record.track.idString == currentId }
        .thenBy {
            it.record.track.idString != followingId ||
                it.fallback == WaveFallback.DOWNLOADS && it.record.track.idString in playedDownloads
        }
        .thenBy { it.fallback != preferredGroup }
        .thenBy { it.fallback == WaveFallback.DOWNLOADS && it.record.track.idString in playedDownloads }
)

@Serializable
internal data class LegacySession(
    val queue: List<TrackDetailsDto>,
    val id: String,
    val position: Int,
    val source: PlaylistSource,
    val original: List<TrackDetailsDto> = emptyList(),
    val waveFallback: WaveFallback? = null,
    val waveAnchor: String? = null
)

internal class LegacyLibrary(
    context: Context,
    accountId: String,
    private val transport: LegacyTransport
) {
    private val root = File(context.filesDir, "legacy/" + digest(accountId))
    private val offline = File(root, "downloads")
    private val wave = File(root, "wave")
    private val temporary = File(context.cacheDir, "legacy/" + digest(accountId))
    private val transfers = Group.entries.associateWith { Mutex() }
    private val metadata = ListSerializer(LegacyRecording.serializer())
    private val historySerializer = ListSerializer(String.serializer())
    private val json: Json = transport.json
    private val favoriteFile = File(root, "favorite-ids.json")
    private val favoriteFormat = SetSerializer(String.serializer())
    private val catalogUpdates = mutableMapOf<String, Mutex>()
    private val mutableFavoriteIds = MutableStateFlow<Set<String>?>(null)
    val favoriteIds = mutableFavoriteIds.asStateFlow()
    val favoriteUpdates = Mutex()
    private val mutableDownloadChanges = MutableStateFlow(0)
    val downloadChanges = mutableDownloadChanges.asStateFlow()

    enum class Group { PLAYBACK, WAVE, DOWNLOADS }

    fun downloads(): List<LegacyRecording> = records(offline)
    fun cachedWave(): List<LegacyRecording> = records(wave).sortedBy { media(wave, it).lastModified() }
    fun cacheBytes(): Long = sequenceOf(wave, temporary).flatMap { it.listFiles().orEmpty().asSequence() }
        .filter { it.extension != "json" }.sumOf(File::length)

    fun audio(record: LegacyRecording): File? =
        sequenceOf(offline, wave, temporary).map { media(it, record) }.firstOrNull { it.isFile }

    fun audio(recording: WaveRecording): File? =
        media(directory(recording.group), recording.record).takeIf { it.isFile }

    fun localWaveRecordings(): Map<WaveFallback, List<WaveRecording>> = mapOf(
        WaveFallback.CACHE to (cachedWave().map { WaveRecording(it, Group.WAVE) } +
            records(temporary).map { WaveRecording(it, Group.PLAYBACK) }),
        WaveFallback.DOWNLOADS to downloads().map { WaveRecording(it, Group.DOWNLOADS) }
    )

    fun waveRecording(track: TrackDetailsDto, fallback: WaveFallback? = null, codec: String? = null): WaveRecording? {
        // Match saved() when the caller can play from any group.
        val groups = when (fallback) {
            WaveFallback.DOWNLOADS -> listOf(Group.DOWNLOADS)
            WaveFallback.CACHE -> listOf(Group.WAVE, Group.PLAYBACK)
            null -> listOf(Group.DOWNLOADS, Group.WAVE, Group.PLAYBACK)
        }
        return groups.firstNotNullOfOrNull { group ->
            val dir = directory(group)
            record(dir, sidecar(dir, track))?.takeIf { codec == null || it.codec == codec }
                ?.let { WaveRecording(it, group) }
        }
    }

    private fun directory(group: Group) = when (group) {
        Group.DOWNLOADS -> offline
        Group.WAVE -> wave
        Group.PLAYBACK -> temporary
    }

    fun saved(track: TrackDetailsDto, codec: String? = null): LegacyRecording? =
        sequenceOf(offline, wave, temporary).firstNotNullOfOrNull { dir ->
            record(dir, sidecar(dir, track))?.takeIf { codec == null || it.codec == codec }
        }

    fun isDownloaded(track: TrackDetailsDto) = record(offline, sidecar(offline, track)) != null

    suspend fun deleteDownload(track: TrackDetailsDto) = transfers.getValue(Group.DOWNLOADS).withLock {
        remove(offline, track)
        mutableDownloadChanges.update { it + 1 }
    }

    suspend fun clearDownloads() = withContext(Dispatchers.IO) {
        transfers.getValue(Group.DOWNLOADS).withLock {
            if (!offline.exists()) return@withLock
            val files = offline.listFiles() ?: throw IOException("Не удалось открыть папку загрузок")
            try {
                // Keep metadata for any tracks whose audio could not be deleted.
                for (file in files.sortedBy { it.extension == "json" }) {
                    if (!file.delete() && file.exists()) throw IOException("Не удалось удалить все скачанные треки")
                }
            } finally {
                mutableDownloadChanges.update { it + 1 }
            }
        }
    }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        transfers.getValue(Group.WAVE).withLock {
            wave.listFiles()?.forEach { it.delete() }
        }
        transfers.getValue(Group.PLAYBACK).withLock {
            temporary.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun acquire(
        track: TrackDetailsDto, group: Group, waveLimit: Long, codec: String? = null,
        onPartial: ((LegacyPartialAudio) -> Boolean)? = null,
        onDownloadProgress: (suspend (Int) -> Unit)? = null,
        resolve: suspend () -> LegacyStream
    ): LegacyRecording = withContext(Dispatchers.IO) {
        transfers.getValue(group).withLock {
            val destination = directory(group)
            val existing = saved(track, codec)
            if (existing != null && group == Group.PLAYBACK) return@withLock existing
            val previous = record(destination, sidecar(destination, track))
            if (previous != null && (codec == null || previous.codec == codec)) return@withLock previous
            destination.mkdirs()
            val recording = if (existing != null) {
                val source = audio(existing) ?: throw IOException("Файл трека недоступен")
                writeAudio(destination, existing) { part -> source.copyTo(part, overwrite = true) }
                existing
            } else {
                val stream = resolve()
                val name = digest(track.idString) + "." + stream.codec
                val downloaded = LegacyRecording(track, stream.codec, stream.bitrate, name)
                writeAudio(destination, downloaded) { part ->
                    download(stream, part, downloaded, onPartial, onDownloadProgress)
                }
                downloaded
            }
            if (previous != null && previous.file != recording.file) media(destination, previous).delete()
            if (group == Group.WAVE) trim(wave, waveLimit, recording)
            if (group == Group.PLAYBACK) trim(temporary, 160L * 1024 * 1024, recording)
            if (group == Group.DOWNLOADS) mutableDownloadChanges.update { it + 1 }
            recording
        }
    }

    private fun records(dir: File): List<LegacyRecording> = dir.listFiles().orEmpty()
        .filter { it.extension == "json" }
        .mapNotNull { file -> record(dir, file) }

    private fun record(dir: File, file: File): LegacyRecording? =
        read(file) { json.decodeFromString(LegacyRecording.serializer(), it) }
            ?.takeIf { it.file.matches(Regex("[a-f0-9]{64}\\.[a-z0-9]+")) && media(dir, it).isFile }

    private fun media(dir: File, track: LegacyRecording) = File(dir, track.file)
    private fun sidecar(dir: File, track: TrackDetailsDto) = File(dir, digest(track.idString) + ".json")

    private fun remove(dir: File, track: TrackDetailsDto) {
        val record = record(dir, sidecar(dir, track)) ?: return
        sidecar(dir, track).delete()
        media(dir, record).delete()
    }

    private fun trim(dir: File, limit: Long, keep: LegacyRecording) {
        val stored = records(dir)
        var size = stored.sumOf { media(dir, it).length() }
        for (record in stored.sortedBy { media(dir, it).lastModified() }) {
            if (size <= limit) return
            if (record.file == keep.file) continue
            val bytes = media(dir, record).length()
            remove(dir, record.track)
            size -= bytes
        }
    }

    private suspend fun writeAudio(dir: File, recording: LegacyRecording, receive: suspend (File) -> Unit) {
        val part = File.createTempFile("audio-", ".part", dir)
        try {
            receive(part)
            if (part.length() == 0L || !part.renameTo(media(dir, recording))) throw IOException("Не удалось сохранить аудио")
            write(sidecar(dir, recording.track), json.encodeToString(LegacyRecording.serializer(), recording))
        } finally {
            part.delete()
        }
    }

    private suspend fun download(
        stream: LegacyStream, part: File, recording: LegacyRecording, onPartial: ((LegacyPartialAudio) -> Boolean)?,
        onDownloadProgress: (suspend (Int) -> Unit)?
    ) {
        val job = currentCoroutineContext()
        var last: IOException? = null
        var offeredPartial = false
        for (url in stream.urls) {
            job.ensureActive()
            onDownloadProgress?.invoke(0)
            try {
                val request = Request.Builder().url(transport.httpsUrl(url)).header("Accept-Encoding", "identity").build()
                transport.files.newCall(request).execute().use { response ->
                    if (!response.isSuccessful || response.code() == 206) throw IOException("Аудио: HTTP ${response.code()}")
                    val body = response.body() ?: throw IOException("Пустой аудиопоток")
                    val input = body.byteStream()
                    val audio = if (stream.key == null) input else EncrawDecryptor.wrapInputStream(input, stream.key)
                    val expected = body.contentLength()
                    audio.use { source ->
                        if (expected > MAX_TRACK_BYTES) throw IOException("Аудиофайл слишком большой")
                        var partial: LegacyPartialAudio? = null
                        var complete = false
                        try {
                            part.outputStream().use { output ->
                                if (onPartial != null && !offeredPartial && expected > 0) {
                                    val growing = LegacyPartialAudio(recording, stream, part, expected)
                                    offeredPartial = onPartial(growing)
                                    if (offeredPartial) partial = growing else growing.close()
                                }
                                val buffer = ByteArray(32 * 1024)
                                var length = 0L
                                var reportedPercent = 0
                                while (true) {
                                    job.ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    length += count
                                    if (length > MAX_TRACK_BYTES) throw IOException("Аудиофайл слишком большой")
                                    if (expected >= 0 && length > expected) throw IOException("Неверный размер аудиофайла")
                                    output.write(buffer, 0, count)
                                    partial?.publish(length)
                                    if (onDownloadProgress != null && expected > 0) {
                                        val percent = (length * 100 / expected).toInt()
                                        if (percent != reportedPercent) {
                                            reportedPercent = percent
                                            onDownloadProgress(percent)
                                        }
                                    }
                                }
                                if (expected >= 0 && length != expected) throw IOException("Аудиофайл загружен не полностью")
                            }
                            complete = true
                        } finally {
                            if (!complete) partial?.fail()
                        }
                    }
                }
                return
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("У аудио нет адреса загрузки")
    }

    private fun lyricsFile(track: TrackDetailsDto) = File(File(root, "lyrics"), digest(track.idString) + ".txt")

    suspend fun readLyrics(track: TrackDetailsDto): Lyrics? = withContext(Dispatchers.IO) {
        read(lyricsFile(track)) { text ->
            val body = text.substringAfter('\n', "")
            if (text.startsWith("lrc\n")) Lyrics.Synced(LyricsParser.parseLrc(body)) else Lyrics.Plain(body)
        }
    }

    suspend fun saveLyrics(track: TrackDetailsDto, text: String, synced: Boolean) = withContext(Dispatchers.IO) {
        runCatching { write(lyricsFile(track), (if (synced) "lrc\n" else "plain\n") + text) }
        Unit
    }

    @Synchronized
    fun session(): LegacySession? = read(File(root, "session.json")) {
        json.decodeFromString(LegacySession.serializer(), it)
    }

    @Synchronized
    fun saveSession(session: LegacySession) = write(
        File(root, "session.json"), json.encodeToString(LegacySession.serializer(), session)
    )

    @Synchronized
    fun history(): List<String> = read(File(root, "history.json")) { json.decodeFromString(historySerializer, it) }.orEmpty()

    @Synchronized
    fun rememberSearch(query: String) = write(
        File(root, "history.json"),
        json.encodeToString(historySerializer, (listOf(query) + history().filterNot { it.equals(query, true) }).take(20))
    )

    suspend fun restoreFavoriteIds(): Set<String> {
        mutableFavoriteIds.value?.let { return it }
        val saved = withContext(Dispatchers.IO) {
            read(favoriteFile) { json.decodeFromString(favoriteFormat, it) }
                ?: readCatalog(catalogFile("liked"), ListSerializer(TrackDetailsDto.serializer()))
                    ?.map { it.idString.substringBefore(':') }?.toSet()
        }.orEmpty()
        mutableFavoriteIds.value = saved
        return saved
    }

    suspend fun saveFavoriteIds(ids: Set<String>) {
        mutableFavoriteIds.value = ids
        withContext(Dispatchers.IO) { runCatching { write(favoriteFile, json.encodeToString(favoriteFormat, ids)) } }
    }

    private fun catalogFile(name: String) = File(root, "catalog/" + digest(name) + ".json")

    fun <T : Any> catalogEntry(name: String, serializer: KSerializer<T>, fetch: suspend CatalogEntry<T>.() -> T): CatalogEntry<T> {
        val file = catalogFile(name)
        val updates = synchronized(catalogUpdates) { catalogUpdates.getOrPut(name) { Mutex() } }
        return CatalogEntry(file, serializer, updates, fetch)
    }

    inner class CatalogEntry<T : Any>(
        private val file: File,
        private val serializer: KSerializer<T>,
        private val updates: Mutex,
        private val fetch: suspend CatalogEntry<T>.() -> T
    ) {
        suspend fun cached(): T? = withContext(Dispatchers.IO) { readCatalog(file, serializer) }

        suspend fun refresh(): T = updates.withLock {
            val fresh = fetch()
            withContext(Dispatchers.IO) { runCatching { write(file, json.encodeToString(serializer, fresh)) } }
            fresh
        }

        suspend fun latest(): T = try {
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            cached() ?: throw error
        }
    }

    @Synchronized
    private fun <T> readCatalog(file: File, serializer: KSerializer<T>): T? =
        read(file) { json.decodeFromString(serializer, it) }

    private inline fun <T> read(file: File, parse: (String) -> T): T? = runCatching {
        parse(AtomicFile(file).readFully().toString(Charsets.UTF_8))
    }.getOrNull()

    @Synchronized
    private fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val target = AtomicFile(file)
        val output = target.startWrite()
        try {
            output.write(text.toByteArray(Charsets.UTF_8))
            target.finishWrite(output)
        } catch (failure: Exception) {
            target.failWrite(output)
            throw failure
        }
    }

    private companion object {
        const val MAX_TRACK_BYTES = 192L * 1024 * 1024
        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
