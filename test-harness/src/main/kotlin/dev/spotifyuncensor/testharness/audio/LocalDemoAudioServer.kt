package dev.spotifyuncensor.testharness.audio

import dev.spotifyuncensor.testharness.bridge.DemoCatalog
import dev.spotifyuncensor.testharness.bridge.MockTrack
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight embedded loopback (`127.0.0.1`) HTTP server serving `manifest.json` (with mirror URLs
 * rewritten to this server) and extensionless RIFF/WAVE streams of exact `originalDurationMs`
 * with HTTP `Range` support for real Media3 `ExoPlayer` + `SimpleCache` verification in `MainActivity`.
 */
class LocalDemoAudioServer(
    tracks: List<MockTrack> = DemoCatalog.defaultTracks(),
    private val rawManifestJson: String = DemoCatalog.defaultManifestJson(),
    private val isNetworkAvailable: () -> Boolean = { true },
) : Closeable {

    private val durationByFilePath: Map<String, Long> = tracks
        .filter { !it.file.isNullOrBlank() }
        .associate { track ->
            track.file!!.trimStart('/') to track.originalDurationMs.coerceAtLeast(1_000L)
        }

    private val toneHzByFilePath: Map<String, Double> = tracks
        .filter { !it.file.isNullOrBlank() }
        .mapIndexed { index, track ->
            track.file!!.trimStart('/') to (330.0 + (index % 5) * 55.0)
        }
        .toMap()

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val baseUrl: String
        get() = "http://127.0.0.1:$port/"

    val manifestUrl: String
        get() = "${baseUrl}manifest.json"

    fun start(): Int {
        if (running.get()) return port
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "LocalDemoAudioServer-worker").apply { isDaemon = true }
        }
        executor = pool
        running.set(true)

        pool.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }
        return socket.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
    }

    override fun close() {
        stop()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 5_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeSimpleResponse(output, 400, "Bad Request", "text/plain", ByteArray(0))
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1].substringBefore('?')
            val path = rawTarget.trimStart('/')

            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(output, 405, "Method Not Allowed", "text/plain", ByteArray(0))
                return
            }

            if (path == "manifest.json") {
                serveManifest(output, headers, headOnly = method == "HEAD")
                return
            }

            val durationMs = durationByFilePath[path]
            if (durationMs == null) {
                writeSimpleResponse(output, 404, "Not Found", "text/plain", "Unknown path: $path".toByteArray())
                return
            }

            if (!isNetworkAvailable()) {
                writeSimpleResponse(
                    output,
                    503,
                    "Service Unavailable",
                    "text/plain",
                    "Simulated offline network".toByteArray(),
                )
                return
            }

            val toneHz = toneHzByFilePath[path] ?: 440.0
            serveWavAudio(output, headers["range"], durationMs, toneHz, headOnly = method == "HEAD")
        }
    }

    private fun serveManifest(
        output: BufferedOutputStream,
        headers: Map<String, String>,
        headOnly: Boolean,
    ) {
        if (headers["if-none-match"] == MANIFEST_ETAG) {
            val header = buildString {
                append("HTTP/1.1 304 Not Modified\r\n")
                append("ETag: $MANIFEST_ETAG\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }

        val manifestBytes = DemoCatalog.rewriteMirrors(rawManifestJson, listOf(baseUrl))
            .toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("ETag: $MANIFEST_ETAG\r\n")
            append("Content-Length: ${manifestBytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (!headOnly) {
            output.write(manifestBytes)
        }
        output.flush()
    }

    private fun serveWavAudio(
        output: BufferedOutputStream,
        rangeHeader: String?,
        durationMs: Long,
        toneHz: Double,
        headOnly: Boolean,
    ) {
        val dataBytes = ((durationMs * BYTE_RATE) / 1000L) and 1L.inv()
        val totalSize = WAV_HEADER_SIZE + dataBytes

        val range = parseRange(rangeHeader, totalSize)
        if (rangeHeader != null && range == null) {
            val header = buildString {
                append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                append("Content-Range: bytes */$totalSize\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()
            return
        }

        val start = range?.first ?: 0L
        val end = range?.last ?: (totalSize - 1L)
        val contentLength = end - start + 1L
        val isPartial = range != null

        val header = buildString {
            if (isPartial) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Range: bytes $start-$end/$totalSize\r\n")
            } else {
                append("HTTP/1.1 200 OK\r\n")
            }
            append("Accept-Ranges: bytes\r\n")
            append("Content-Type: audio/wav\r\n")
            append("Content-Length: $contentLength\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))

        if (!headOnly) {
            streamWavRange(output, start, end, dataBytes, toneHz)
        }
        output.flush()
    }

    private fun streamWavRange(
        output: BufferedOutputStream,
        startByte: Long,
        endByte: Long,
        dataBytes: Long,
        toneHz: Double,
    ) {
        var cursor = startByte
        if (cursor < WAV_HEADER_SIZE) {
            val wavHeader = buildWavHeader(dataBytes)
            val headerEnd = minOf(endByte, WAV_HEADER_SIZE - 1L).toInt()
            val len = headerEnd - cursor.toInt() + 1
            output.write(wavHeader, cursor.toInt(), len)
            cursor += len
        }

        val buffer = ByteArray(STREAM_CHUNK_BYTES)
        while (cursor <= endByte) {
            val remaining = endByte - cursor + 1L
            val chunkLen = minOf(buffer.size.toLong(), remaining).toInt()
            fillPcmChunk(buffer, chunkLen, pcmByteOffset = cursor - WAV_HEADER_SIZE, toneHz = toneHz)
            output.write(buffer, 0, chunkLen)
            cursor += chunkLen
        }
    }

    private fun fillPcmChunk(
        buffer: ByteArray,
        length: Int,
        pcmByteOffset: Long,
        toneHz: Double,
    ) {
        for (i in 0 until length) {
            val absPcmByte = pcmByteOffset + i
            val sampleIndex = absPcmByte ushr 1
            val sampleValue = (sin(2.0 * PI * toneHz * sampleIndex / SAMPLE_RATE) * TONE_AMPLITUDE)
                .toInt()
                .toShort()
            buffer[i] = if ((absPcmByte and 1L) == 0L) {
                (sampleValue.toInt() and 0xFF).toByte()
            } else {
                ((sampleValue.toInt() ushr 8) and 0xFF).toByte()
            }
        }
    }

    private fun buildWavHeader(dataBytes: Long): ByteArray {
        val buf = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt((36L + dataBytes).toInt())
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // PCM audio format
        buf.putShort(CHANNELS.toShort())
        buf.putInt(SAMPLE_RATE)
        buf.putInt(BYTE_RATE)
        buf.putShort((CHANNELS * BITS_PER_SAMPLE / 8).toShort())
        buf.putShort(BITS_PER_SAMPLE.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataBytes.toInt())
        return buf.array()
    }

    private fun parseRange(rangeHeader: String?, totalSize: Long): LongRange? {
        if (rangeHeader.isNullOrBlank()) return null
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        val start: Long
        val end: Long
        if (startStr.isEmpty()) {
            val suffixLen = endStr.toLongOrNull() ?: return null
            if (suffixLen <= 0L) return null
            start = (totalSize - suffixLen).coerceAtLeast(0L)
            end = totalSize - 1L
        } else {
            start = startStr.toLongOrNull() ?: return null
            end = if (endStr.isEmpty()) totalSize - 1L else (endStr.toLongOrNull() ?: return null)
        }
        if (start < 0L || start >= totalSize || end < start) return null
        return start..minOf(end, totalSize - 1L)
    }

    private fun writeSimpleResponse(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
    ) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (bytes.size() == 0) null else bytes.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val raw = bytes.toByteArray()
                val len = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.US_ASCII)
            }
            bytes.write(b)
        }
    }

    companion object {
        private const val WAV_HEADER_SIZE = 44
        private const val SAMPLE_RATE = 8_000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val BYTE_RATE = SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8
        private const val STREAM_CHUNK_BYTES = 8_192
        private const val TONE_AMPLITUDE = 900.0
        private const val MANIFEST_ETAG = "\"demo-v1\""
    }
}
