package com.korenskoy.yandexmusic.legacy

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WaveFallbackTest {
    @Test
    fun usesTheSavedNextTrackBeforeOtherLocalTracks() {
        val groups = mapOf(
            WaveFallback.CACHE to listOf(record("current", LegacyLibrary.Group.WAVE), record("other", LegacyLibrary.Group.PLAYBACK)),
            WaveFallback.DOWNLOADS to listOf(record("next", LegacyLibrary.Group.DOWNLOADS))
        )
        val choices = orderWaveRecordings(groups, "current", "next", WaveFallback.CACHE, emptySet())
        assertEquals(listOf("next", "other", "current"), choices.map { it.record.track.idString })
    }

    @Test
    fun shufflesUnplayedDownloadsBeforeRepeatingOne() {
        val unplayed = listOf("a", "b", "c", "d")
        val groups = mapOf(WaveFallback.DOWNLOADS to (listOf("current", "played") + unplayed)
            .map { record(it, LegacyLibrary.Group.DOWNLOADS) })
        val orders = (0..5).map { seed ->
            orderWaveRecordings(groups, "current", "played", WaveFallback.DOWNLOADS,
                setOf("current", "played"), Random(seed)).map { it.record.track.idString }
        }
        for (order in orders) {
            assertEquals(unplayed.toSet(), order.take(unplayed.size).toSet())
            assertEquals("current", order.last())
        }
        assertTrue(orders.map { it.first() }.distinct().size > 1)
    }

    @Test
    fun canRepeatTheOnlyLocalTrack() {
        val groups = mapOf(WaveFallback.DOWNLOADS to listOf(record("only", LegacyLibrary.Group.DOWNLOADS)))
        val choices = orderWaveRecordings(groups, "only", null, WaveFallback.DOWNLOADS, setOf("only"))
        assertEquals("only", choices.single().record.track.idString)
    }

    private fun record(id: String, group: LegacyLibrary.Group) =
        WaveRecording(LegacyRecording(TrackDetailsDto(JsonPrimitive(id)), "mp3", 192, "$id.mp3"), group)
}
