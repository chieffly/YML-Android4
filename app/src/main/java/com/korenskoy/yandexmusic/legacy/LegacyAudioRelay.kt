package com.korenskoy.yandexmusic.legacy

import android.util.Base64
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import javax.crypto.CipherInputStream

/** Native MediaPlayer reads from loopback; all requests to the audio CDN use the app's HTTPS client. */
internal class LegacyAudioRelay(
    private val transport: LegacyTransport,
    private val stream: LegacyStream
) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newFixedThreadPool(3)
    private val sockets = mutableSetOf<Socket>()
    private val calls = mutableSetOf<Call>()
    private val lock = Any()
    private val path = "/" + Base64.encodeToString(
        LegacyEntropy.bytes(16), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    ) + "." + stream.codec
    val url: String get() = "http://127.0.0.1:${server.localPort}$path"

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                val accepted = synchronized(lock) {
                    if (server.isClosed || sockets.size >= 6) false else sockets.add(socket)
                }
                if (!accepted) {
                    socket.close()
                    continue
                }
                try {
                    workers.execute {
                        try {
                            serve(socket)
                        } catch (_: IOException) {
                            // The decoder closes a connection when switching tracks or seeking.
                        } finally {
                            runCatching { socket.close() }
                            synchronized(lock) { sockets.remove(socket) }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    synchronized(lock) { sockets.remove(socket) }
                    socket.close()
                }
            }
        }, "yml-audio-relay").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 8_000
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream().buffered()
        val start = input.line()?.split(' ', limit = 3) ?: return
        if (start.size != 3 || start[1] != path || start[0] !in listOf("GET", "HEAD")) {
            output.error(404, "Not Found")
            return
        }
        var range: String? = null
        var headers = 0
        while (true) {
            val header = input.line() ?: return
            if (header.isEmpty()) break
            if (++headers > 24) return
            if (header.substringBefore(':').equals("Range", true)) range = header.substringAfter(':').trim()
        }
        val wanted = range?.let { RANGE.matchEntire(it) }
        if (range != null && wanted == null) {
            output.error(416, "Range Not Satisfiable")
            return
        }
        val from = wanted?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val until = wanted?.groupValues?.get(2)?.toLongOrNull()
        if (until != null && until < from) {
            output.error(416, "Range Not Satisfiable")
            return
        }

        val aligned = if (stream.key == null) from else from - from % 16
        for (cdn in stream.urls) {
            val upstream = Request.Builder().url(transport.httpsUrl(cdn)).header("Accept-Encoding", "identity")
            if (range != null) upstream.header("Range", "bytes=$aligned-${until?.toString().orEmpty()}")
            if (start[0] == "HEAD") upstream.head()
            val call = transport.files.newCall(upstream.build())
            synchronized(lock) {
                if (server.isClosed) return
                calls.add(call)
            }
            try {
                val response = try { call.execute() } catch (_: IOException) { continue }
                response.use {
                    if (it.code() == 416) {
                        output.error(416, "Range Not Satisfiable")
                        return
                    }
                    if (!it.isSuccessful || (from > 0 && it.code() != 206)) return@use
                    val originRange = it.header("Content-Range")?.let(CONTENT_RANGE::matchEntire)
                    if (it.code() == 206 && originRange?.groupValues?.get(1)?.toLongOrNull() != aligned) return@use
                    reply(output, it, originRange, from, aligned, start[0] == "HEAD")
                    return
                }
            } finally {
                synchronized(lock) { calls.remove(call) }
            }
        }
        output.error(502, "Bad Gateway")
    }

    private fun reply(
        output: OutputStream, response: Response, range: MatchResult?, from: Long, aligned: Long, head: Boolean
    ) {
        val skip = from - aligned
        val partial = response.code() == 206
        val declared = response.header("Content-Length")?.toLongOrNull()
        val streamLength = if (partial) {
            val end = range!!.groupValues[2].toLongOrNull() ?: throw IOException("Invalid byte range")
            if (end < from) throw IOException("Empty byte range")
            end - from + 1
        } else declared
        val payload = if (head) null else {
            response.body()?.byteStream() ?: throw IOException("Missing audio body")
        }
        val audio = if (payload == null || stream.key == null) payload else {
            CipherInputStream(payload, EncrawDecryptor.createCipher(stream.key, startBlock = aligned / 16))
        }
        if (audio != null) repeat(skip.toInt()) { if (audio.read() < 0) throw IOException("Truncated audio range") }

        output.ascii(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        output.ascii("Content-Type: ${stream.mime}\r\nConnection: close\r\nAccept-Ranges: bytes\r\n")
        if (streamLength != null) output.ascii("Content-Length: $streamLength\r\n")
        if (partial && range != null) output.ascii("Content-Range: bytes $from-${range.groupValues[2]}/${range.groupValues[3]}\r\n")
        output.ascii("\r\n")
        audio?.use { it.copyTo(output, 32 * 1024) }
        output.flush()
    }

    override fun close() {
        synchronized(lock) {
            if (server.isClosed) return
            runCatching { server.close() }
            calls.forEach(Call::cancel)
            sockets.forEach { runCatching { it.close() } }
        }
        workers.shutdownNow()
    }

    private fun BufferedInputStream.line(): String? {
        val line = StringBuilder()
        while (line.length < 4096) {
            val byte = read()
            if (byte == -1) return null
            if (byte == 10) return line.toString().removeSuffix("\r")
            line.append(byte.toChar())
        }
        throw IOException("Header too long")
    }

    private fun OutputStream.ascii(value: String) = write(value.toByteArray(Charsets.US_ASCII))
    private fun OutputStream.error(code: Int, message: String) {
        ascii("HTTP/1.1 $code $message\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        flush()
    }

    private companion object {
        val RANGE = Regex("bytes=([0-9]{1,14})-([0-9]{0,14})")
        val CONTENT_RANGE = Regex("bytes ([0-9]{1,14})-([0-9]{1,14})/([0-9]{1,14}|\\*)")
    }
}
