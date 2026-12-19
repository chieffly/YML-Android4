package com.korenskoy.yandexmusic.legacy

import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.lyrics.Lyrics
import com.korenskoy.yandexmusic.data.lyrics.LyricsParser
import com.korenskoy.yandexmusic.data.lyrics.LyricsSign
import com.korenskoy.yandexmusic.data.network.DownloadInfoParser
import com.korenskoy.yandexmusic.data.network.LosslessSigner
import com.korenskoy.yandexmusic.data.network.Md5Helper
import com.korenskoy.yandexmusic.data.repository.PlaylistDiff
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.PairSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

internal data class LegacyStream(val urls: List<String>, val codec: String, val bitrate: Int, val key: String? = null) {
    val quality: String get() = streamQuality(codec, bitrate)
    val mime: String get() = when (codec) {
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        else -> "audio/mpeg"
    }
}

internal fun streamQuality(codec: String, bitrate: Int): String =
    if (bitrate > 0) "${codec.uppercase()} · $bitrate кбит/с" else codec.uppercase()

internal class LegacyCatalog(
    private val transport: LegacyTransport,
    private val account: LegacyAccount,
    private val library: LegacyLibrary
) {
    private val api = transport.api(account.token)

    suspend fun search(term: String, page: Int = 0) = api.search(term, page = page).result
    suspend fun artistTracks(id: String, page: Int) =
        api.getArtistTracks(id, page).result ?: throw IOException("Не удалось загрузить треки исполнителя")

    suspend fun artistAlbums(id: String, page: Int) =
        api.getArtistAlbums(id, page).result ?: throw IOException("Не удалось загрузить альбомы исполнителя")

    suspend fun album(id: String) = api.getAlbumWithTracks(id).result

    fun liked() = library.catalogEntry("liked", ListSerializer(TrackDetailsDto.serializer())) {
        val rows = favoriteRows(richTracks = true)
        val missing = metadata(rows.filter { it.track == null }.map { it.idString })
        rows.mapNotNull { it.track ?: missing[it.idString.substringBefore(':')] }
    }

    suspend fun refreshFavoriteIds() {
        favoriteRows(richTracks = false)
    }

    private suspend fun favoriteRows(richTracks: Boolean) = library.favoriteUpdates.withLock {
        library.restoreFavoriteIds()
        val response = api.getLikedTracks(account.id, richTracks)
        val rows = response.result?.allTracks ?: throw IOException("Не удалось загрузить любимые треки")
        library.saveFavoriteIds(rows.map { it.idString.substringBefore(':') }.filter(String::isNotBlank).toSet())
        rows
    }

    fun playlists() = library.catalogEntry("playlists", ListSerializer(UserPlaylistDto.serializer())) {
        val own = api.getUserPlaylists(account.id).result ?: throw IOException("Не удалось загрузить плейлисты")
        val liked = attempt { api.getLikedPlaylists(account.id).result }
            ?.mapNotNull { it.playlist?.copy(isLikedByUser = true) }
            ?: cached().orEmpty().filter { it.isLikedByUser }
        own + liked
    }

    fun playlist(playlist: UserPlaylistDto): LegacyLibrary.CatalogEntry<Pair<UserPlaylistDto, List<TrackDetailsDto>>> {
        val owner = playlistOwner(playlist)
        val format = PairSerializer(UserPlaylistDto.serializer(), ListSerializer(TrackDetailsDto.serializer()))
        return library.catalogEntry("playlist:$owner:${playlist.kindString}", format) {
            val fresh = playlistDetails(playlist)
            val missing = metadata(fresh.tracks.filter { it.track == null }.mapNotNull { it.trackId })
            val tracks = fresh.tracks.mapNotNull { row -> row.track ?: row.trackId?.substringBefore(':')?.let(missing::get) }
            fresh.copy(isLikedByUser = playlist.isLikedByUser) to tracks
        }
    }

    private fun playlistOwner(playlist: UserPlaylistDto) = playlist.ownerUidString.ifBlank { account.id }

    private suspend fun playlistDetails(playlist: UserPlaylistDto): UserPlaylistDto =
        api.getUserPlaylist(playlistOwner(playlist), playlist.kindString).result ?: throw IOException("Плейлист недоступен")

    private suspend fun metadata(ids: List<String>): Map<String, TrackDetailsDto> =
        ids.filter(String::isNotBlank).distinct().chunked(100).flatMap {
            api.getTracksMetadata(it).result ?: throw IOException("Не удалось загрузить данные треков")
        }.associateBy { it.idString.substringBefore(':') }

    suspend fun like(track: TrackDetailsDto, value: Boolean) = library.favoriteUpdates.withLock {
        val ids = library.restoreFavoriteIds()
        val response = if (value) api.likeTrack(account.id, track.idString) else api.unlikeTrack(account.id, track.idString)
        response.error?.let { throw IOException(it.message) }
        val id = track.idString.substringBefore(':')
        library.saveFavoriteIds(if (value) ids + id else ids - id)
    }

    suspend fun dislike(track: TrackDetailsDto, value: Boolean) {
        if (value) api.dislikeTrack(account.id, track.idString) else api.removeDislikeTrack(account.id, track.idString)
    }

    suspend fun createPlaylist(title: String) { api.createPlaylist(account.id, title) }
    suspend fun renamePlaylist(playlist: UserPlaylistDto, title: String) {
        api.renamePlaylist(account.id, playlist.kindString, title)
    }
    suspend fun visibility(playlist: UserPlaylistDto, public: Boolean) {
        api.setPlaylistVisibility(account.id, playlist.kindString, if (public) "public" else "private")
    }
    suspend fun deletePlaylist(playlist: UserPlaylistDto) { api.deletePlaylist(account.id, playlist.kindString) }

    suspend fun insert(playlist: UserPlaylistDto, track: TrackDetailsDto) {
        val album = track.albumId ?: throw IOException("Сервис не указал альбом этого трека")
        val fresh = playlistDetails(playlist)
        val diff = PlaylistDiff.insert(fresh.tracks.size, track.idString.substringBefore(':'), album)
        api.changePlaylist(account.id, fresh.kindString, diff, fresh.revision)
    }

    suspend fun move(playlist: UserPlaylistDto, position: Int, offset: Int) {
        val item = playlist.tracks.getOrNull(position) ?: return
        val album = item.albumIdString ?: throw IOException("Сервис не указал альбом этого трека")
        val track = item.trackId ?: return
        val target = (position + offset).coerceIn(0, playlist.tracks.lastIndex)
        if (target == position) return
        val remove = PlaylistDiff.delete(listOf(position)).removeSuffix("]")
        val insert = PlaylistDiff.insert(target, track.substringBefore(':'), album).removePrefix("[")
        api.changePlaylist(account.id, playlist.kindString, "$remove,$insert", playlist.revision)
    }

    suspend fun remove(playlist: UserPlaylistDto, position: Int) {
        if (position in playlist.tracks.indices) {
            api.changePlaylist(account.id, playlist.kindString, PlaylistDiff.delete(listOf(position)), playlist.revision)
        }
    }

    suspend fun wave(after: String? = null): List<TrackDetailsDto> =
        api.getMyWaveTracks(after).result?.sequence.orEmpty().mapNotNull { it.track }

    suspend fun waveTuning(): WaveTuning {
        val values = api.getMyWaveInfo().result?.firstOrNull()?.settings2
        return WaveTuning.fromWire(values?.diversity, values?.moodEnergy, values?.language)
    }

    suspend fun tuneWave(tuning: WaveTuning) {
        api.setMyWaveSettings(buildJsonObject {
            put("diversity", tuning.diversity.wire)
            put("moodEnergy", tuning.mood.wire)
            put("language", tuning.language.wire)
        })
    }

    suspend fun feedback(type: String, track: TrackDetailsDto, position: Int) {
        attempt { api.sendRotorFeedback(type, track.idString.substringBefore(':'), track.albumId, totalPlayedSeconds = position / 1000.0) }
    }

    suspend fun ai(track: TrackDetailsDto): Boolean {
        val id = track.idString.substringBefore(':')
        if (id.isEmpty() || !id.all(Char::isDigit)) return false
        val answer = attempt { api.getTrackCredits(id).result } ?: return false
        val line = answer.credits.firstOrNull { it.title?.trim()?.lowercase() in listOf("использование ии", "ai use") }
        val value = line?.value?.trim()?.lowercase().orEmpty()
        return value.isNotEmpty() && listOf("возможно", "possibl", "probabl", "may have", "might").none { it in value }
    }

    suspend fun lyrics(track: TrackDetailsDto): Lyrics? {
        library.readLyrics(track)?.let { return it }
        val id = LyricsSign.trackIdOf(track.idString)
        suspend fun fetch(format: String): String? {
            val now = System.currentTimeMillis() / 1000
            val url = api.getLyrics(id, format, now, LyricsSign.sign(id, now)).result?.downloadUrl ?: return null
            return withContext(Dispatchers.IO) { transport.readText(url) }.trim().takeIf(String::isNotEmpty)
        }
        val lrc = attempt { fetch("LRC") }
        val lines = lrc?.let(LyricsParser::parseLrc).orEmpty()
        if (lrc != null && lines.isNotEmpty()) {
            library.saveLyrics(track, lrc, synced = true)
            return Lyrics.Synced(lines)
        }
        val plain = attempt { fetch("TEXT") } ?: attempt {
            api.getTrackSupplement(id).result?.lyrics?.takeIf { it.hasRights != false }?.fullLyrics
        }
        return plain?.let { library.saveLyrics(track, it, synced = false); Lyrics.Plain(it) }
    }

    suspend fun stream(track: TrackDetailsDto, highQuality: Boolean, mp3Only: Boolean = false): LegacyStream {
        val trackId = track.idString.substringBefore(':')
        val numeric = LosslessSigner.parseNumericTrackId(trackId)
        if (highQuality && !mp3Only && numeric != null) {
            val choices = listOf("lossless" to LosslessSigner.LOSSLESS_STRATEGIES, "hq" to LosslessSigner.HQ_STRATEGIES)
            for ((quality, strategies) in choices) {
                val expected = if (quality == "lossless") "flac" else "mp3"
                for (strategy in strategies) {
                    val sig = LosslessSigner.signFileInfo(numeric, quality, expected, strategy.transport, key = strategy.key)
                    val info = attempt {
                        api.getFileInfo(strategy.clientHeader, strategy.userAgent, trackId, quality,
                            expected, strategy.transport, sig.ts, sig.sign).activeDownloadInfo
                    } ?: continue
                    val codec = info.codec?.lowercase() ?: continue
                    if (codec != expected || info.isPreview) continue
                    val encryption = info.key?.takeIf(String::isNotBlank)
                    if (info.transport == "encraw" && encryption == null) continue
                    val urls = info.streamUrls.filter { it.startsWith("https://", ignoreCase = true) }
                    if (urls.isNotEmpty()) return LegacyStream(urls, codec, info.bitrate ?: 0, encryption)
                }
            }
        }
        val variants = api.getTrackDownloadInfo(trackId).result.orEmpty()
            .filter { !it.preview && (it.codec.equals("mp3", true) || !mp3Only && it.codec.equals("aac", true)) }
            .sortedWith(compareByDescending<DownloadInfoResponseDto> { it.bitrateInKbps }
                .thenBy { if (it.codec.equals("mp3", true)) 0 else 1 })
        for (variant in variants) {
            val codec = variant.codec.lowercase()
            val url = attempt {
                if (variant.direct) variant.downloadInfoUrl else {
                    val xml = withContext(Dispatchers.IO) { transport.readText(variant.downloadInfoUrl) }
                    DownloadInfoParser.parseXml(xml)?.let { Md5Helper.generateStreamUrl(it.host, it.path, it.ts, it.s, codec) }
                }
            }
            if (url?.startsWith("https://", true) == true) return LegacyStream(listOf(url), codec, variant.bitrateInKbps)
        }
        throw IOException("Полный аудиопоток недоступен")
    }
}

internal suspend fun <T> attempt(action: suspend () -> T): T? = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
