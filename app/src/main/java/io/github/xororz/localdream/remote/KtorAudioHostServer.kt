package io.github.xororz.localdream.remote

import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.cors.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Ktor CIO HTTP transport for Parakeet and Kokoro.
 *
 * This listener is intentionally independent from RemoteHostServer (8808)
 * and the native image backend (8081). Inference is dispatched away from CIO
 * call threads, and request bodies are bounded before they reach the codecs.
 */
class KtorAudioHostServer(
    private val port: Int,
    private val handler: AudioHostHandler,
    private val canListen: () -> Boolean,
) {
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var embedded: EmbeddedServer<*, *>? = null

    @Throws(IOException::class)
    fun start() {
        if (!canListen()) throw IOException("Local network permission not granted")
        if (embedded != null) return

        try {
            embedded = serverScope.embeddedServer(
                factory = CIO,
                host = "0.0.0.0",
                port = port,
                parentCoroutineContext = serverScope.coroutineContext,
                module = {
                    install(CORS) {
                        anyHost()
                        allowMethod(HttpMethod.Get)
                        allowMethod(HttpMethod.Post)
                        allowMethod(HttpMethod.Options)
                        allowHeader(HttpHeaders.ContentType)
                        allowHeader(HttpHeaders.Authorization)
                        allowHeader("X-Audio-Format")
                        allowHeader("X-Sample-Rate")
                        allowHeader("X-Channels")
                        allowNonSimpleContentTypes = true
                        exposeHeader(HttpHeaders.ContentLength)
                        exposeHeader(HttpHeaders.ContentType)
                        maxAgeInSeconds = 86_400
                    }

                    // Chrome may send a Private Network Access preflight when a
                    // public page targets the phone's private LAN address.
                    install(createApplicationPlugin("PrivateNetworkCors") {
                        onCall { call ->
                            call.response.headers.append(
                                "Access-Control-Allow-Private-Network",
                                "true",
                            )
                        }
                    })

                    install(StatusPages) {
                        exception<Throwable> { call, cause ->
                            if (cause is CancellationException) throw cause
                            Log.w(TAG, "Audio request failed: ${cause.message}", cause)
                            val status = when (cause) {
                                is AudioRequestException -> cause.status
                                is IllegalArgumentException -> HttpStatusCode.BadRequest
                                is IllegalStateException -> HttpStatusCode.Conflict
                                else -> HttpStatusCode.InternalServerError
                            }
                            call.respondText(
                                JSONObject()
                                    .put("error", cause.message ?: "audio request failed")
                                    .toString(),
                                ContentType.Application.Json,
                                status,
                            )
                        }
                    }

                    routing {
                        get("/health") {
                            call.respondJson(withContext(Dispatchers.IO) { handler.health() })
                        }

                        get("/models") {
                            call.respondJson(withContext(Dispatchers.IO) { handler.models() })
                        }

                        route("/models/{modelId}") {
                            post("/download") {
                                val id = call.parameters["modelId"]
                                    ?: throw IllegalArgumentException("modelId is required")
                                call.respondJson(
                                    withContext(Dispatchers.IO) { handler.download(id) },
                                    HttpStatusCode.Accepted,
                                )
                            }
                            post("/load") {
                                val id = call.parameters["modelId"]
                                    ?: throw IllegalArgumentException("modelId is required")
                                call.respondJson(withContext(Dispatchers.IO) { handler.load(id) })
                            }
                            post("/unload") {
                                val id = call.parameters["modelId"]
                                    ?: throw IllegalArgumentException("modelId is required")
                                call.respondJson(withContext(Dispatchers.IO) { handler.unload(id) })
                            }
                        }

                        post("/asr/transcribe") {
                            val request = call.readBoundedBody(MAX_AUDIO_BODY_BYTES)
                            val samples = withContext(Dispatchers.Default) { decodeAsr(request, call.request.headers) }
                            val result = withContext(Dispatchers.IO) { handler.transcribe(samples) }
                            call.respondJson(result)
                        }

                        post("/asr/stream") {
                            val request = call.readBoundedBody(MAX_AUDIO_BODY_BYTES)
                            val samples = withContext(Dispatchers.Default) { decodeAsr(request, call.request.headers) }
                            call.respondSse { emit -> handler.transcribeStream(samples, emit) }
                        }

                        post("/tts/synthesize") {
                            val requestBytes = call.readBoundedBody(MAX_JSON_BODY_BYTES)
                            val request = parseJson(requestBytes)
                            val audio = withContext(Dispatchers.IO) { handler.synthesize(request) }
                            call.respondBytes(audio, ContentType.parse("audio/wav"))
                        }

                        post("/tts/stream") {
                            val requestBytes = call.readBoundedBody(MAX_JSON_BODY_BYTES)
                            val request = parseJson(requestBytes)
                            call.respondSse { emit -> handler.synthesizeStream(request, emit) }
                        }
                    }
                },
            ).start(wait = false)
            Log.i(TAG, "Ktor CIO audio API listening on $port")
        } catch (e: Exception) {
            embedded?.stop(0, 0)
            embedded = null
            throw IOException("Failed to start Ktor CIO audio API on $port", e)
        }
    }

    fun shutdown() {
        embedded?.stop(SHUTDOWN_GRACE_PERIOD_MS, SHUTDOWN_TIMEOUT_MS)
        embedded = null
        serverScope.cancel()
        Log.i(TAG, "Ktor CIO audio API stopped")
    }

    private suspend fun io.ktor.server.application.ApplicationCall.readBoundedBody(limit: Long): ByteArray {
        val declaredLength = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declaredLength != null && declaredLength > limit) {
            throw AudioRequestException(HttpStatusCode.PayloadTooLarge, "request body exceeds the configured limit")
        }
        if (request.headers[HttpHeaders.TransferEncoding]
                ?.contains("chunked", ignoreCase = true) == true
        ) {
            throw AudioRequestException(
                HttpStatusCode.LengthRequired,
                "chunked request bodies are not supported; send Content-Length",
            )
        }
        return withContext(Dispatchers.IO) {
            receiveStream().use { input -> input.readBounded(limit) }
        }
    }

    private fun InputStream.readBounded(limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) {
                throw AudioRequestException(
                    HttpStatusCode.PayloadTooLarge,
                    "request body exceeds the configured limit",
                )
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun decodeAsr(
        body: ByteArray,
        headers: io.ktor.http.Headers,
    ): FloatArray {
        val format = headers["X-Audio-Format"] ?: "f32le"
        if (format != "f32le") {
            throw AudioRequestException(HttpStatusCode.UnsupportedMediaType, "X-Audio-Format must be f32le")
        }
        val sampleRate = headers["X-Sample-Rate"]?.toIntOrNull()
            ?: throw IllegalArgumentException("X-Sample-Rate header is required")
        val channels = headers["X-Channels"]?.toIntOrNull() ?: 1
        return PcmAudioCodec.decodeFloat32Le(body, sampleRate, channels)
    }

    private fun parseJson(bytes: ByteArray): JSONObject {
        if (bytes.isEmpty()) throw IllegalArgumentException("JSON request body is required")
        return try {
            JSONObject(bytes.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw IllegalArgumentException("invalid JSON request body")
        }
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondJson(
        body: JSONObject,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) {
        respondText(body.toString(), ContentType.Application.Json, status)
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondSse(
        action: ((String, JSONObject) -> Unit) -> JSONObject,
    ) {
        response.headers.append(HttpHeaders.CacheControl, "no-cache")
        respondTextWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
            val writer = this
            val emit: (String, JSONObject) -> Unit = { event, data ->
                val safeEvent = event.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                    .ifBlank { "message" }
                writer.append("event: $safeEvent\ndata: $data\n\n")
                writer.flush()
            }
            try {
                val result = withContext(Dispatchers.IO) { action(emit) }
                emit("done", result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit("error", JSONObject().put("message", e.message ?: "stream failed"))
            }
        }
    }

    private class AudioRequestException(
        val status: HttpStatusCode,
        message: String,
    ) : IOException(message)

    companion object {
        private const val TAG = "AudioHostServer"
        private const val MAX_AUDIO_BODY_BYTES = 12L * 1024L * 1024L
        private const val MAX_JSON_BODY_BYTES = 64L * 1024L
        private const val SHUTDOWN_GRACE_PERIOD_MS = 1_000L
        private const val SHUTDOWN_TIMEOUT_MS = 3_000L
    }
}
