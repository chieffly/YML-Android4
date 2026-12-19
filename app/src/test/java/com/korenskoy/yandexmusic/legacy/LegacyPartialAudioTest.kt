package com.korenskoy.yandexmusic.legacy

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class LegacyPartialAudioTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun deliversAvailableBytesBeforeTheRequestedRangeIsFullyDownloaded() {
        val file = folder.newFile()
        val worker = Executors.newSingleThreadExecutor()
        try {
            file.outputStream().use { writer ->
                partial(file).use { audio ->
                    val firstChunk = CountDownLatch(1)
                    val output = object : ByteArrayOutputStream() {
                        override fun flush() = firstChunk.countDown()
                    }
                    val read = worker.submit { audio.copyTo(output, start = 1, end = 3) }
                    writer.write(byteArrayOf(0, 1))
                    audio.publish(2)

                    assertTrue(firstChunk.await(5, SECONDS))
                    assertArrayEquals(byteArrayOf(1), output.toByteArray())
                    assertEquals(40, audio.downloadedPercent)
                    assertFalse(read.isDone)

                    writer.write(byteArrayOf(2, 3, 4))
                    audio.publish(5)
                    read.get(5, SECONDS)
                    assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
                    assertEquals(100, audio.downloadedPercent)
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun failsAnUnfinishedRangeWhenTheDownloadFails() {
        val file = folder.newFile()
        file.writeBytes(byteArrayOf(0, 1))
        val worker = Executors.newSingleThreadExecutor()
        try {
            partial(file).use { audio ->
                audio.publish(2)
                val firstChunk = CountDownLatch(1)
                val output = object : ByteArrayOutputStream() {
                    override fun flush() = firstChunk.countDown()
                }
                val read = worker.submit<Boolean> {
                    try {
                        audio.copyTo(output, start = 0, end = 4)
                        false
                    } catch (_: IOException) {
                        true
                    }
                }
                assertTrue(firstChunk.await(5, SECONDS))

                audio.fail()

                assertTrue(read.get(5, SECONDS))
                assertArrayEquals(byteArrayOf(0, 1), output.toByteArray())
                assertEquals(0, audio.downloadedPercent)
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun partial(file: File): LegacyPartialAudio {
        val recording = LegacyRecording(TrackDetailsDto(JsonPrimitive("1")), "mp3", 192, "track.mp3")
        return LegacyPartialAudio(recording, LegacyStream(emptyList(), "mp3", 192), file, length = 5)
    }
}
