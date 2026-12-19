package com.korenskoy.yandexmusic.legacy

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.RandomAccessFile

internal class LegacyPartialAudio(
    val recording: LegacyRecording,
    val stream: LegacyStream,
    file: File,
    val length: Long
) : Closeable {
    private val lock = java.lang.Object()
    // Keep the descriptor open when the completed file is renamed into the cache.
    private val reader = RandomAccessFile(file, "r")
    private var available = 0L
    @Volatile var failed = false
        private set
    private var closed = false
    val downloadedPercent: Int get() = synchronized(lock) {
        if (failed) 0 else (available * 100 / length).toInt()
    }

    fun publish(bytesWritten: Long) = synchronized(lock) {
        available = bytesWritten
        lock.notifyAll()
    }

    fun fail() = synchronized(lock) {
        failed = true
        lock.notifyAll()
    }

    fun firstBytes(count: Int): ByteArray = ByteArrayOutputStream(count).run {
        copyTo(this, 0, count.toLong() - 1)
        toByteArray()
    }

    fun copyTo(output: OutputStream, start: Long, end: Long) {
        val buffer = ByteArray(32 * 1024)
        var offset = start
        while (offset <= end) {
            val count = synchronized(lock) {
                while (offset >= available && !failed && !closed) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Audio read interrupted")
                    }
                }
                if (failed || closed) throw IOException("Partial audio is unavailable")
                val count = minOf(buffer.size.toLong(), available - offset, end - offset + 1).toInt()
                reader.seek(offset)
                reader.readFully(buffer, 0, count)
                count
            }
            output.write(buffer, 0, count)
            output.flush()
            offset += count
        }
    }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        lock.notifyAll()
        reader.close()
    }
}
