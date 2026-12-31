package io.github.xororz.localdream.remote

import io.github.xororz.localdream.audio.AudioError
import io.github.xororz.localdream.audio.AudioException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestCloseHandlerKey
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.httpVersion
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * HTTP server of the audio API, apart from the control API and the native
 * image backend, on [RemoteProtocol.AUDIO_PORT]. It only translates between
 * HTTP and [handler]; stopping it leaves the models as they are.
 */
class KtorAudioHostServer(
    private val port: Int,
    private val handler: AudioHostHandler,
    private val log: (String) -> Unit = {},
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    /** Starts listening. Throws if the port is taken. Blocks briefly. */
    fun start() {
        check(server == null) { "already started" }
        val created = embeddedServer(
            CIO,
            configure = {
                connector {
                    host = "0.0.0.0"
                    port = this@KtorAudioHostServer.port
                }
                // A restart must not wait for the sockets of the last run.
                reuseAddress = true
            },
        ) { audioHostModule(handler, log) }
        try {
            created.start(wait = false)
        } catch (e: Exception) {
            runCatching { created.stop(0, 0) }
            throw e
        }
        server = created
    }

    /** Stops listening and cancels what is running. Blocks for up to a few seconds. */
    fun stop() {
        server?.stop(gracePeriodMillis = 200, timeoutMillis = 2000)
        server = null
    }
}

internal const val MAX_AUDIO_BYTES = 12 * 1024 * 1024
internal const val MAX_JSON_BYTES = 64 * 1024
internal const val BODY_TIMEOUT_MS = 60_000L
private const val DRAIN_TIMEOUT_MS = 10_000L
private const val READ_BUFFER_BYTES = 64 * 1024
private val EVENT_STREAM = ContentType("text", "event-stream")
internal val RAW_PCM = ContentType("audio", "pcm")

internal fun Application.audioHostModule(handler: AudioHostHandler, log: (String) -> Unit) {
    intercept(ApplicationCallPipeline.Plugins) {
        call.addCorsHeaders()
        if (call.request.httpMethod == HttpMethod.Options) {
            call.respondBytes(ByteArray(0), status = HttpStatusCode.NoContent)
            finish()
        }
    }
    routing {
        get("/health") { call.serve(log) { respondJson(handler.health()) } }
        get("/models") { call.serve(log) { respondJson(handler.models()) } }
        post("/models/{id}/download") {
            call.serve(log) { respondJson(handler.download(modelId()), HttpStatusCode.Accepted) }
        }
        post("/models/{id}/load") { call.serve(log) { respondJson(handler.load(modelId())) } }
        post("/models/{id}/unload") { call.serve(log) { respondJson(handler.unload(modelId())) } }
        post("/asr/transcribe") { call.serve(log) { respondJson(handler.transcribe(audioUpload())) } }
        post("/asr/stream") { call.serve(log) { streamTranscript(handler) } }
        post("/tts/synthesize") {
            call.serve(log) {
                respondBytes(handler.synthesize { readBody(MAX_JSON_BYTES) }, ContentType("audio", "wav"))
            }
        }
        post("/tts/stream") { call.serve(log) { streamSpeech(handler) } }
        openAiAudioRoutes(handler, log)
        route("{...}") {
            handle { call.respondError(HttpStatusCode.NotFound, "INVALID_REQUEST", "There is no such endpoint.") }
        }
    }
}

/** Runs one request, turning whatever goes wrong into the error format of the API it came through. */
internal suspend fun ApplicationCall.serve(
    log: (String) -> Unit,
    describe: suspend ApplicationCall.(AudioException) -> Unit = {
        respondError(HttpStatusCode.fromValue(it.error.httpStatus), it.error.name, it.message)
    },
    block: suspend ApplicationCall.() -> Unit,
) {
    val start = System.nanoTime()
    val what = "${request.httpMethod.value} ${request.path()}"
    var outcome = "ok"
    try {
        cancelOnDisconnect()
        withContext(Dispatchers.IO) { block() }
    } catch (e: CancellationException) {
        outcome = "cancelled"
        throw e
    } catch (e: AudioException) {
        outcome = e.error.name
        refuse(e, describe)
    } catch (e: Exception) {
        // Details go to the log only: they can name files or internals.
        outcome = "failed: $e"
        refuse(AudioException(AudioError.INFERENCE_ERROR, "The request failed."), describe)
    } finally {
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        log("$what: $outcome in $millis ms, ${request.contentLength() ?: 0} bytes in")
    }
}

private suspend fun ApplicationCall.refuse(
    e: AudioException,
    describe: suspend ApplicationCall.(AudioException) -> Unit,
) {
    // The response of a stream that failed midway is already on its way.
    if (response.isCommitted) return
    drainBody()
    e.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    if (e.error == AudioError.PAYLOAD_TOO_LARGE) response.header(HttpHeaders.Connection, "close")
    describe(e)
}

/**
 * Reads what is left of a refused upload, within limits: a client that is
 * still sending would see its connection reset instead of the error. One that
 * sent `Expect: 100-continue` holds the body back until it is told to go on.
 */
private suspend fun ApplicationCall.drainBody() {
    if (request.header(HttpHeaders.Expect) != null) return
    try {
        withTimeoutOrNull(DRAIN_TIMEOUT_MS) { receiveChannel().discard(4L * MAX_AUDIO_BYTES) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Read already, or broken; the response can still be sent.
    }
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, error: String, message: String) = respondJson(errorJson(error, message), status)

private fun errorJson(error: String, message: String) = JSONObject().put("error", error).put("message", message)

internal suspend fun ApplicationCall.respondJson(json: JSONObject, status: HttpStatusCode = HttpStatusCode.OK) = respondBytes(json.toString().toByteArray(), ContentType.Application.Json, status)

private fun ApplicationCall.modelId(): String = parameters["id"].orEmpty()

private fun ApplicationCall.audioUpload() = AudioUpload(
    format = request.header("X-Audio-Format"),
    sampleRate = request.header("X-Sample-Rate"),
    channels = request.header("X-Channels"),
    readBody = { readBody(MAX_AUDIO_BYTES) },
)

/** Reads the body, counting what arrives: a chunked upload does not announce its size. */
internal suspend fun ApplicationCall.readBody(limit: Int): ByteArray {
    val tooLarge = AudioException(AudioError.PAYLOAD_TOO_LARGE, "The body is larger than $limit bytes.")
    val announced = request.contentLength()
    if (announced != null && announced > limit) throw tooLarge
    return withTimeoutOrNull(BODY_TIMEOUT_MS) {
        val channel = receiveChannel()
        val out = ByteArrayOutputStream(announced?.toInt() ?: READ_BUFFER_BYTES)
        val buffer = ByteArray(READ_BUFFER_BYTES)
        while (true) {
            val n = channel.readAvailable(buffer)
            if (n < 0) break
            if (out.size() + n > limit) throw tooLarge
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    } ?: throw AudioException(AudioError.INVALID_REQUEST, "The body took too long to arrive.")
}

private suspend fun ApplicationCall.streamTranscript(handler: AudioHostHandler) {
    suspend fun ByteWriteChannel.event(name: String, data: JSONObject) {
        writeStringUtf8("event: $name\ndata: $data\n\n")
        flush()
    }
    response.header(HttpHeaders.CacheControl, "no-cache")
    streamed<Pair<String, JSONObject>>(
        contentType = { EVENT_STREAM },
        produce = { emit ->
            val result = handler.transcribe(audioUpload()) { emit("partial" to it) }
            emit("final" to result)
        },
        write = { (name, data) -> event(name, data) },
        fail = { e -> event("error", errorJson(e.error.name, e.message)) },
    )
}

private suspend fun ApplicationCall.streamSpeech(handler: AudioHostHandler) = streamPcm { onAudio -> handler.synthesizeStream({ readBody(MAX_JSON_BYTES) }, onAudio) }

internal suspend fun ApplicationCall.streamPcm(
    produce: suspend (onAudio: suspend (PcmFormat, ByteArray) -> Unit) -> Unit,
) = streamed<Pair<PcmFormat, ByteArray>>(
    contentType = { (format, _) ->
        response.header("X-Audio-Format", format.encoding)
        response.header("X-Sample-Rate", format.sampleRate.toString())
        response.header("X-Channels", format.channels.toString())
        RAW_PCM
    },
    produce = { emit -> produce { format, pcm -> emit(format to pcm) } },
    write = { (_, pcm) ->
        writeFully(pcm)
        flush()
    },
    // Raw audio has no place for a message: cut the connection, so that
    // the client can tell it from a complete answer.
    fail = { throw it },
)

/**
 * Sends items as [produce] emits them. The response starts with the first
 * item, so a request refused before that still gets a proper status code.
 */
private suspend fun <T : Any> ApplicationCall.streamed(
    contentType: (T) -> ContentType,
    produce: suspend (emit: suspend (T) -> Unit) -> Unit,
    write: suspend ByteWriteChannel.(T) -> Unit,
    fail: suspend ByteWriteChannel.(AudioException) -> Unit,
) = coroutineScope {
    val items = Channel<T>(Channel.UNLIMITED)
    var failure: Throwable? = null
    launch {
        try {
            produce { items.send(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        } finally {
            items.close()
        }
    }
    val first = items.receiveCatching().getOrNull() ?: throw failure ?: CancellationException("nothing to send")
    respondBytesWriter(contentType(first)) {
        write(first)
        for (item in items) write(item)
        failure?.let {
            fail(it as? AudioException ?: AudioException(AudioError.INFERENCE_ERROR, "The request failed."))
        }
    }
}

/**
 * Cancels the call when the client disconnects, so that nothing keeps working
 * for nobody. CIO also reports a connection as closed once it has read the last
 * request on it, so requests that announce `Connection: close` run to the end.
 */
@OptIn(InternalAPI::class)
private fun ApplicationCall.cancelOnDisconnect() {
    val connection = request.header(HttpHeaders.Connection).orEmpty().lowercase()
    if (request.httpVersion != "HTTP/1.1" || "close" in connection || "upgrade" in connection) return
    attributes.put(HttpRequestCloseHandlerKey) {
        coroutineContext.cancel(CancellationException("The client disconnected."))
    }
}

/**
 * The same rules as [responseHead] applies on the control port: any page may
 * call, also one from the Internet that reaches into the local network. This
 * decides what browsers allow and is no protection against other clients.
 */
private fun ApplicationCall.addCorsHeaders() {
    val origin = request.header(HttpHeaders.Origin)
        ?.takeIf { it == "null" || it.startsWith("http://") || it.startsWith("https://") }
    val requested = request.header(HttpHeaders.AccessControlRequestHeaders).orEmpty()
        .split(',').map { it.trim() }.filter { it.matches(Regex("[A-Za-z0-9-]+")) }
    val allowed = listOf("Authorization", "Content-Type", "Accept", "X-Audio-Format", "X-Sample-Rate", "X-Channels") + requested
    response.header(HttpHeaders.AccessControlAllowOrigin, origin ?: "*")
    response.header(HttpHeaders.Vary, HttpHeaders.Origin)
    response.header(HttpHeaders.AccessControlAllowMethods, "GET, POST, OPTIONS")
    response.header(HttpHeaders.AccessControlAllowHeaders, allowed.distinctBy { it.lowercase() }.joinToString())
    response.header(
        HttpHeaders.AccessControlExposeHeaders,
        "Retry-After, X-Audio-Format, X-Sample-Rate, X-Channels",
    )
    response.header("Access-Control-Allow-Private-Network", "true")
}
