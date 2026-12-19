package com.korenskoy.yandexmusic.legacy

import android.util.Base64
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import javax.crypto.CipherInputStream

/** Native MediaPlayer reads from loopback; all requests to the audio CDN use the app's HTTPS client. */
internal class LegacyAudioRelay(
    private val transport: LegacyTransport,
    private val stream: LegacyStream,
    private val partial: LegacyPartialAudio? = null,
    private val title: String? = null
) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newFixedThreadPool(3)
    private val sockets = mutableSetOf<Socket>()
    private val calls = mutableSetOf<Call>()
    private val lock = Any()
    @Volatile private var playerPrefix: ByteArray? = if (stream.codec == "mp3") null else NO_PREFIX
    @Volatile private var knownLength = partial?.length
    @Volatile private var downloadedThrough = 0L
    private val path = "/" + Base64.encodeToString(
        LegacyEntropy.bytes(16), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    ) + "." + stream.codec
    val url: String get() = "http://127.0.0.1:${server.localPort}$path"
    val downloadFailed: Boolean get() = partial?.failed == true
    val downloadedPercent: Int?
        get() = partial?.downloadedPercent ?: knownLength?.let { (downloadedThrough.coerceAtMost(it) * 100 / it).toInt() }

    private data class AudioRequest(
        val clientFrom: Long, val from: Long, val until: Long?, val ranged: Boolean, val head: Boolean
    )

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
        val clientFrom = wanted?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val clientUntil = wanted?.groupValues?.get(2)?.toLongOrNull()
        if (clientUntil != null && clientUntil < clientFrom) {
            output.error(416, "Range Not Satisfiable")
            return
        }
        val ranged = range != null
        val head = start[0] == "HEAD"
        // Keep one representation for the lifetime of the URL, including if HEAD or a seek arrives first.
        if (head || clientFrom > 0 || clientUntil != null) choosePlayerPrefix(null)
        val shift = playerPrefix?.size?.toLong() ?: 0L
        val from = (clientFrom - shift).coerceAtLeast(0)
        val until = clientUntil?.minus(shift)
        val request = AudioRequest(clientFrom, from, until, ranged, head)
        val length = knownLength
        if (length != null) {
            if (clientFrom >= length + shift) {
                output.unsatisfiedRange(length + shift)
                return
            }
            if (until != null && until < 0) {
                output.audioHeaders(request, until, length, ranged)
                output.writePlayerPrefix(request, until)
                output.flush()
                return
            }
            if (head) {
                val end = until?.coerceAtMost(length - 1) ?: (length - 1)
                output.audioHeaders(request, end, length, ranged)
                return
            }
        }
        if (partial != null) replyFromFile(output, partial, request) else serveUpstream(output, request)
    }

    private fun serveUpstream(output: OutputStream, request: AudioRequest) {
        val from = request.from
        val aligned = if (stream.key == null) from else from - from % 16
        for (cdn in stream.urls) {
            val upstream = Request.Builder().url(transport.httpsUrl(cdn)).header("Accept-Encoding", "identity")
            if (request.ranged) {
                upstream.header("Range", "bytes=$aligned-${request.until?.toString().orEmpty()}")
            }
            if (request.head) upstream.head()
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
                    val originLength = if (it.code() == 206) originRange?.groupValues?.get(3)?.toLongOrNull() ?: knownLength
                        else it.header("Content-Length")?.toLongOrNull()
                    val originEnd = if (it.code() == 206) originRange?.groupValues?.get(2)?.toLongOrNull()
                        else originLength?.minus(1)
                    if (it.code() == 206 && (originEnd == null || originEnd < from ||
                            originLength != null && originEnd >= originLength)) return@use
                    if (originLength != null && originLength > 0) knownLength = originLength
                    reply(output, it, request, aligned, originEnd, originLength)
                    return
                }
            } finally {
                synchronized(lock) { calls.remove(call) }
            }
        }
        output.error(502, "Bad Gateway")
    }

    private fun replyFromFile(output: OutputStream, audio: LegacyPartialAudio, request: AudioRequest) {
        val length = audio.length
        if (playerPrefix == null) choosePlayerPrefix(if (request.from == 0L && length >= 4) audio.firstBytes(4) else null)
        val end = request.until?.coerceAtMost(length - 1) ?: (length - 1)
        output.audioHeaders(request, end, length, request.ranged)
        output.writePlayerPrefix(request, end)
        if (!request.head) audio.copyTo(output, request.from, end)
    }

    private fun reply(
        output: OutputStream, response: Response, request: AudioRequest, aligned: Long, end: Long?, originLength: Long?
    ) {
        val ranged = response.code() == 206
        if (request.head) {
            output.audioHeaders(request, end, originLength, ranged)
            return
        }
        val from = request.from
        responseAudio(response, from, aligned).use { audio ->
            val source = if (playerPrefix == null && from == 0L && originLength != null && originLength >= 4) {
                audio.buffered().also {
                    val first = ByteArray(4)
                    it.mark(first.size)
                    DataInputStream(it).readFully(first)
                    it.reset()
                    choosePlayerPrefix(first)
                }
            } else {
                choosePlayerPrefix(null)
                audio
            }
            val sendRange = ranged || request.ranged && playerPrefix?.isNotEmpty() == true
            val lastByte = if (sendRange && end != null && request.until != null) minOf(end, request.until) else end
            output.audioHeaders(request, lastByte, originLength, sendRange)
            output.writePlayerPrefix(request, lastByte)
            val limit = if (lastByte != null && lastByte != end) lastByte - from + 1 else Long.MAX_VALUE
            copyAudio(source, output, from, limit)
        }
        output.flush()
    }

    private fun choosePlayerPrefix(first: ByteArray?): Unit = synchronized(lock) {
        if (playerPrefix == null) {
            // An existing ID3v2 tag is kept. Only prepend to a stream starting with an MPEG audio frame.
            playerPrefix = if (first != null && isMpegAudioHeader(first)) id3TitleTag(title) else NO_PREFIX
        }
    }

    private fun responseAudio(response: Response, from: Long, aligned: Long): InputStream {
        val payload = response.body()?.byteStream() ?: throw IOException("Missing audio body")
        val audio = if (stream.key == null) payload else {
            CipherInputStream(payload, EncrawDecryptor.createCipher(stream.key, startBlock = aligned / 16))
        }
        repeat((from - aligned).toInt()) { if (audio.read() < 0) throw IOException("Truncated audio range") }
        return audio
    }

    private fun copyAudio(input: InputStream, output: OutputStream, from: Long, length: Long) {
        val buffer = ByteArray(32 * 1024)
        var offset = from
        var remaining = length
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return
            output.write(buffer, 0, count)
            synchronized(lock) {
                // A seek can fetch later bytes without filling the gap from the start.
                if (offset <= downloadedThrough) downloadedThrough = maxOf(downloadedThrough, offset + count)
            }
            offset += count
            remaining -= count
        }
    }

    override fun close() {
        synchronized(lock) {
            if (server.isClosed) return
            runCatching { server.close() }
            calls.forEach(Call::cancel)
            sockets.forEach { runCatching { it.close() } }
        }
        workers.shutdownNow()
        runCatching { partial?.close() }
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

    private fun OutputStream.audioHeaders(request: AudioRequest, end: Long?, length: Long?, ranged: Boolean) {
        val shift = playerPrefix?.size?.toLong() ?: 0L
        val from = request.clientFrom
        val clientEnd = end?.plus(shift)
        val clientLength = length?.plus(shift)
        ascii(if (ranged) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        ascii("Content-Type: ${stream.mime}\r\nConnection: close\r\nAccept-Ranges: bytes\r\n")
        if (clientEnd != null) ascii("Content-Length: ${clientEnd - from + 1}\r\n")
        if (ranged) ascii("Content-Range: bytes $from-$clientEnd/${clientLength?.toString() ?: "*"}\r\n")
        ascii("\r\n")
        flush()
    }

    private fun OutputStream.writePlayerPrefix(request: AudioRequest, end: Long?) {
        val prefix = playerPrefix ?: return
        if (request.head || request.clientFrom >= prefix.size) return
        val stop = if (end != null && end < 0) (end + prefix.size + 1).toInt() else prefix.size
        val start = request.clientFrom.toInt()
        write(prefix, start, stop - start)
    }

    private fun OutputStream.unsatisfiedRange(length: Long) {
        ascii("HTTP/1.1 416 Range Not Satisfiable\r\nConnection: close\r\n")
        ascii("Content-Range: bytes */$length\r\nContent-Length: 0\r\n\r\n")
        flush()
    }

    private fun OutputStream.error(code: Int, message: String) {
        ascii("HTTP/1.1 $code $message\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        flush()
    }

    private companion object {
        val NO_PREFIX = ByteArray(0)
        val RANGE = Regex("bytes=([0-9]{1,14})-([0-9]{0,14})")
        val CONTENT_RANGE = Regex("bytes ([0-9]{1,14})-([0-9]{1,14})/([0-9]{1,14}|\\*)")
    }
}

private fun isMpegAudioHeader(bytes: ByteArray): Boolean {
    val sync = bytes[1].toInt() and 0xff
    val format = bytes[2].toInt() and 0xff
    return (bytes[0].toInt() and 0xff) == 0xff && (sync and 0xe0) == 0xe0 &&
        (sync and 0x18) != 0x08 && (sync and 0x06) != 0 && (format and 0xf0) != 0xf0 && (format and 0x0c) != 0x0c
}

private fun id3TitleTag(title: String?): ByteArray {
    val text = title.orEmpty().replace("\u0000", "").take(96).ifBlank { "YML" }.toByteArray(Charsets.UTF_16)
    val frameSize = text.size + 1
    val tagSize = 10 + frameSize
    return ByteBuffer.allocate(10 + tagSize)
        .put("ID3".toByteArray(Charsets.US_ASCII))
        .put(3.toByte()).put(0.toByte()).put(0.toByte())
        .put(0.toByte()).put(0.toByte()).put((tagSize shr 7).toByte()).put((tagSize and 0x7f).toByte())
        .put("TIT2".toByteArray(Charsets.US_ASCII)).putInt(frameSize).putShort(0.toShort())
        .put(1.toByte()).put(text).array()
}

