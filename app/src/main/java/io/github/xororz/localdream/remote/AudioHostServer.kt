package io.github.xororz.localdream.remote

import android.util.Log
import io.github.xororz.localdream.audio.PcmAudioCodec
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Dedicated binary/streaming HTTP listener for MediaPipe audio.
 *
 * This server intentionally does not share RemoteHostServer's single control
 * worker or the native image backend listener. Requests are bounded and each
 * connection is closed after one response.
 */
class AudioHostServer(
    private val port: Int,
    private val handler: Handler,
    private val canListen: () -> Boolean,
) {
    interface Handler {
        fun health(): JSONObject
        fun models(): JSONObject
        fun download(modelId: String): JSONObject
        fun load(modelId: String): JSONObject
        fun unload(modelId: String): JSONObject
        fun transcribe(samples: FloatArray): JSONObject
        fun transcribeStream(samples: FloatArray, emit: (String, JSONObject) -> Unit): JSONObject
        fun synthesize(request: JSONObject): ByteArray
        fun synthesizeStream(request: JSONObject, emit: (String, JSONObject) -> Unit): JSONObject
    }

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val origin: String?,
        val requestedHeaders: String?,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    private class HttpException(val code: Int, message: String) : IOException(message)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null

    @Throws(IOException::class)
    fun start() {
        if (!canListen()) throw IOException("Local network permission not granted")
        val socket = ServerSocket(port)
        serverSocket = socket
        running = true
        workers = ThreadPoolExecutor(
            WORKER_COUNT,
            WORKER_COUNT,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_QUEUED_CONNECTIONS),
            { runnable -> Thread(runnable, "audio-host-worker") },
            ThreadPoolExecutor.AbortPolicy(),
        )
        acceptThread = Thread({
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    if (running) Log.w(TAG, "Audio accept failed: ${e.message}")
                    break
                }
                try {
                    workers?.execute { serve(client) } ?: client.close()
                } catch (_: RejectedExecutionException) {
                    // Bound queued work so an unauthenticated LAN client cannot
                    // grow an unbounded request queue.
                    runCatching { client.close() }
                }
            }
        }, "audio-host-accept").apply { start() }
        Log.i(TAG, "Audio API listening on $port")
    }

    fun shutdown() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers?.shutdownNow()
        workers = null
        acceptThread = null
        Log.i(TAG, "Audio API stopped")
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            client.use { socket ->
                val input = BufferedInputStream(socket.getInputStream())
                val request = try {
                    parseRequest(input)
                } catch (e: HttpException) {
                    writeJson(socket, e.code, JSONObject().put("error", e.message), null)
                    return
                } ?: return
                try {
                    route(socket, request)
                } catch (e: Exception) {
                    Log.w(TAG, "Audio request failed: ${e.message}", e)
                    val code = when (e) {
                        is IllegalArgumentException -> 400
                        is IllegalStateException -> 409
                        is HttpException -> e.code
                        else -> 500
                    }
                    writeJson(socket, code, JSONObject().put("error", e.message ?: "audio request failed"), request)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio connection failed: ${e.message}")
        }
    }

    private fun parseRequest(input: InputStream): Request? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) throw HttpException(400, "bad request line")
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')

        val headers = linkedMapOf<String, String>()
        var origin: String? = null
        var requestedHeaders: String? = null
        var headerBytes = 0
        while (true) {
            val line = readLine(input) ?: throw HttpException(400, "incomplete headers")
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) throw HttpException(431, "request headers too large")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) throw HttpException(400, "bad header")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            headers[name] = value
            when (name) {
                "origin" -> origin = value
                "access-control-request-headers" -> requestedHeaders = value
            }
        }

        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            throw HttpException(411, "chunked request bodies are not supported; send Content-Length")
        }
        val contentLengthHeader = headers["content-length"]
        val contentLength = contentLengthHeader?.toLongOrNull() ?: if (contentLengthHeader == null) {
            0L
        } else {
            throw HttpException(400, "invalid Content-Length")
        }
        if (contentLength < 0L) throw HttpException(400, "invalid Content-Length")
        if (contentLength > MAX_BODY_BYTES) throw HttpException(413, "audio request exceeds the 12 MiB limit")

        val body = ByteArray(contentLength.toInt())
        var offset = 0
        while (offset < body.size) {
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw HttpException(400, "truncated request body")
            offset += count
        }
        return Request(method, path, headers, body, origin, requestedHeaders)
    }

    private fun route(socket: Socket, request: Request) {
        if (request.method == "OPTIONS") {
            writeBytes(socket, 204, "application/json", ByteArray(0), request)
            return
        }

        when {
            request.method == "GET" && request.path == "/health" ->
                writeJson(socket, 200, handler.health(), request)

            request.method == "GET" && request.path == "/models" ->
                writeJson(socket, 200, handler.models(), request)

            request.method == "POST" && request.path.matches(Regex("^/models/(parakeet|kokoro)/download$")) -> {
                val modelId = request.path.split('/')[2]
                writeJson(socket, 202, handler.download(modelId), request)
            }

            request.method == "POST" && request.path.matches(Regex("^/models/(parakeet|kokoro)/load$")) -> {
                val modelId = request.path.split('/')[2]
                writeJson(socket, 200, handler.load(modelId), request)
            }

            request.method == "POST" && request.path.matches(Regex("^/models/(parakeet|kokoro)/unload$")) -> {
                val modelId = request.path.split('/')[2]
                writeJson(socket, 200, handler.unload(modelId), request)
            }

            request.method == "POST" && request.path == "/asr/transcribe" -> {
                val samples = decodeAsrBody(request)
                writeJson(socket, 200, handler.transcribe(samples), request)
            }

            request.method == "POST" && request.path == "/asr/stream" -> {
                val samples = decodeAsrBody(request)
                writeSse(socket, request) { emit ->
                    handler.transcribeStream(samples, emit)
                }
            }

            request.method == "POST" && request.path == "/tts/synthesize" -> {
                val body = parseJsonBody(request)
                val audio = handler.synthesize(body)
                writeBytes(socket, 200, "audio/wav", audio, request)
            }

            request.method == "POST" && request.path == "/tts/stream" -> {
                val body = parseJsonBody(request)
                writeSse(socket, request) { emit ->
                    handler.synthesizeStream(body, emit)
                }
            }

            else -> writeJson(socket, 404, JSONObject().put("error", "not found"), request)
        }
    }

    private fun decodeAsrBody(request: Request): FloatArray {
        val format = request.header("x-audio-format") ?: "f32le"
        if (format != "f32le") throw HttpException(415, "X-Audio-Format must be f32le")
        val sampleRate = request.header("x-sample-rate")?.toIntOrNull()
            ?: throw HttpException(400, "X-Sample-Rate header is required")
        val channels = request.header("x-channels")?.toIntOrNull() ?: 1
        return PcmAudioCodec.decodeFloat32Le(request.body, sampleRate, channels)
    }

    private fun parseJsonBody(request: Request): JSONObject {
        if (request.body.isEmpty()) throw HttpException(400, "JSON request body is required")
        return try {
            JSONObject(String(request.body, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            throw HttpException(400, "invalid JSON request body")
        }
    }

    private fun writeSse(
        socket: Socket,
        request: Request,
        action: ((String, JSONObject) -> Unit) -> JSONObject,
    ) {
        val output = socket.getOutputStream()
        output.write(
            responseHead(
                code = 200,
                contentType = "text/event-stream; charset=utf-8",
                origin = request.origin,
                requestedHeaders = request.requestedHeaders,
                chunked = true,
            ).toByteArray(StandardCharsets.ISO_8859_1),
        )
        output.flush()

        val emit: (String, JSONObject) -> Unit = { event, data ->
            val safeEvent = event.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                .ifBlank { "message" }
            val payload = "event: $safeEvent\ndata: ${data}\n\n".toByteArray(StandardCharsets.UTF_8)
            writeChunk(output, payload)
        }

        try {
            val result = action(emit)
            emit("done", result)
        } catch (e: Exception) {
            emit("error", JSONObject().put("message", e.message ?: "stream failed"))
        } finally {
            output.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        }
    }

    private fun writeChunk(output: java.io.OutputStream, bytes: ByteArray) {
        output.write((bytes.size.toString(16) + "\r\n").toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeJson(socket: Socket, code: Int, body: JSONObject, request: Request?) {
        writeBytes(socket, code, "application/json; charset=utf-8", body.toString().toByteArray(StandardCharsets.UTF_8), request)
    }

    private fun writeBytes(
        socket: Socket,
        code: Int,
        contentType: String,
        body: ByteArray,
        request: Request?,
    ) {
        val output = socket.getOutputStream()
        output.write(
            responseHead(
                code = code,
                contentType = contentType,
                bodySize = body.size,
                origin = request?.origin,
                requestedHeaders = request?.requestedHeaders,
            ).toByteArray(StandardCharsets.ISO_8859_1),
        )
        if (code != 204) output.write(body)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buffer = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (buffer.isEmpty()) null else buffer.toString()
            if (value == '\n'.code) break
            if (value != '\r'.code) buffer.append(value.toChar())
            if (buffer.length > MAX_LINE_LENGTH) throw HttpException(431, "header line too long")
        }
        return buffer.toString()
    }

    private fun responseHead(
        code: Int,
        contentType: String,
        bodySize: Int = 0,
        origin: String? = null,
        requestedHeaders: String? = null,
        chunked: Boolean = false,
    ): String {
        val reason = when (code) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            431 -> "Request Header Fields Too Large"
            else -> "Error"
        }
        val allowOrigin = origin?.takeIf {
            it == "null" || (it.startsWith("http://") || it.startsWith("https://")) &&
                '\r' !in it && '\n' !in it
        } ?: "*"
        val extraHeaders = requestedHeaders.orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.matches(Regex("[A-Za-z0-9-]+")) }
        val allowHeaders = (listOf("Content-Type", "Authorization", "X-Audio-Format", "X-Sample-Rate", "X-Channels") + extraHeaders)
            .distinct()
            .joinToString(", ")
        return buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Access-Control-Allow-Origin: $allowOrigin\r\n")
            append("Vary: Origin, Access-Control-Request-Headers, Access-Control-Request-Private-Network\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: $allowHeaders\r\n")
            append("Access-Control-Expose-Headers: Content-Type, Content-Length, X-Audio-Format, X-Sample-Rate\r\n")
            append("Access-Control-Max-Age: 86400\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Content-Type: $contentType\r\n")
            if (chunked) {
                append("Transfer-Encoding: chunked\r\n")
            } else {
                append("Content-Length: $bodySize\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
    }

    companion object {
        private const val TAG = "AudioHostServer"
        private const val WORKER_COUNT = 4
        private const val MAX_QUEUED_CONNECTIONS = 8
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val SOCKET_TIMEOUT_MS = 120_000
        private const val MAX_BODY_BYTES = 12L * 1024L * 1024L
        private const val MAX_LINE_LENGTH = 8 * 1024
    }
}
