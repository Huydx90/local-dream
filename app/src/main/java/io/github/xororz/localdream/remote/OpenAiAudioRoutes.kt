/*
 * Copyright 2026 Google LLC
 * Licensed under the Apache License, Version 2.0; see
 * assets/licenses/audio/APACHE-2.0.txt. Based on AudioTranscriptionRoutes.kt
 * and AudioSpeechRoutes.kt of Edge Gallery; changed for Local Dream to use its
 * own engines, queues and JSON library.
 */
package io.github.xororz.localdream.remote

import io.github.xororz.localdream.audio.AudioError
import io.github.xororz.localdream.audio.AudioException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.cio.CIOMultipartDataBase
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private const val ASR = "asr"
private const val TTS = "tts"
private const val MAX_FORM_OVERHEAD_BYTES = 256L * 1024
private const val MAX_FORM_PARTS = 32
private const val COPY_BUFFER_BYTES = 64 * 1024
private val LANGUAGE = Regex("[A-Za-z]{2}")
private val TRANSCRIPT_FORMATS = setOf("json", "verbose_json", "text")
private val SPEECH_FORMATS = setOf("wav", "pcm")

/** The part of the OpenAI API that is about audio, on the same engines as the app's own routes. */
internal fun Route.openAiAudioRoutes(handler: AudioHostHandler, log: (String) -> Unit) = route("/v1") {
    get("/models") {
        call.serve(log, { respondOpenAiError(it, ASR) }) { respondJson(modelList(handler.installedModels())) }
    }
    post("/audio/transcriptions") {
        call.serve(log, { respondOpenAiError(it, ASR) }) { transcription(handler) }
    }
    post("/audio/speech") {
        call.serve(log, { respondOpenAiError(it, TTS) }) { speech(handler) }
    }
    route("{...}") {
        handle { call.respondOpenAiError(HttpStatusCode.NotFound, "There is no such endpoint.", "not_found") }
    }
}

private fun modelList(models: List<AudioModelInfo>) = JSONObject()
    .put("object", "list")
    .put(
        "data",
        JSONArray(
            models.map {
                JSONObject()
                    .put("id", it.id)
                    .put("object", "model")
                    .put("created", 0)
                    .put("owned_by", "local")
                    .put("type", it.type)
            },
        ),
    )

private class TranscriptionForm(val clip: AudioClip, val format: String)

private suspend fun ApplicationCall.transcription(handler: AudioHostHandler) {
    var format = "json"
    val result = handler.transcribe {
        val form = withTimeoutOrNull(BODY_TIMEOUT_MS) { receiveForm(handler) }
            ?: throw invalid("The upload took too long.")
        format = form.format
        form.clip
    }
    when (format) {
        "text" -> respondBytes(result.text.toByteArray(), ContentType.Text.Plain)
        "verbose_json" -> respondJson(verbose(result))
        else -> respondJson(JSONObject().put("text", result.text))
    }
}

private fun verbose(result: Transcript) = JSONObject()
    .put("task", "transcribe")
    // OpenAI names the language here instead of giving its code.
    .put("language", Locale(result.language).getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ROOT))
    .put("duration", result.duration)
    .put("text", result.text)
    .put(
        "segments",
        JSONArray(
            result.segments.mapIndexed { index, segment ->
                JSONObject()
                    .put("id", index)
                    .put("start", segment.start)
                    .put("end", segment.end)
                    .put("text", segment.text)
            },
        ),
    )

@OptIn(InternalAPI::class)
private suspend fun ApplicationCall.receiveForm(handler: AudioHostHandler): TranscriptionForm {
    if (!request.contentType().match(ContentType.MultiPart.FormData)) {
        throw invalid("The request body must be multipart/form-data.")
    }
    if ((request.contentLength() ?: 0L) > MAX_AUDIO_BYTES + MAX_FORM_OVERHEAD_BYTES) throw fileTooLarge()

    // Ktor's receiveMultipart() runs the parser as a child of the call, so that
    // a malformed form cancels the call and the client gets no response. This
    // parser fails on its own.
    val parserJob = SupervisorJob(currentCoroutineContext()[Job])
    try {
        val parser = CIOMultipartDataBase(
            coroutineContext = currentCoroutineContext() + parserJob + Dispatchers.Unconfined,
            channel = receiveChannel(),
            contentType = request.header(HttpHeaders.ContentType).orEmpty(),
            contentLength = request.contentLength(),
            formFieldLimit = 2L * MAX_AUDIO_BYTES,
        )
        return readForm(parser, handler)
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw malformedForm()
    } catch (e: AudioException) {
        throw e
    } catch (_: Exception) {
        throw malformedForm()
    } finally {
        parserJob.cancel()
    }
}

/**
 * Reads all parts before reporting the first error, because a client that is
 * still sending would see its connection reset instead of the response.
 */
private suspend fun readForm(multipart: MultiPartData, handler: AudioHostHandler): TranscriptionForm {
    var error: AudioException? = null
    var file: ByteArray? = null
    var format = "json"
    var parts = 0
    while (true) {
        val part = try {
            multipart.readPart() ?: break
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw error ?: e
        }
        if (++parts > MAX_FORM_PARTS) throw invalid("The form has too many fields.")
        try {
            when (part) {
                is PartData.FileItem -> when {
                    part.name != "file" || error != null -> part.provider().discard()

                    file != null -> {
                        part.provider().discard()
                        throw invalid("Only one file is allowed.", "file")
                    }

                    else -> file = readFile(part.provider())
                }

                is PartData.FormItem -> {
                    val value = part.value.trim()
                    when (part.name) {
                        "model" -> handler.requireModel(value.ifEmpty { null }, ASR)
                        "language" -> requireLanguage(value)
                        "response_format" -> format = transcriptFormat(value)
                    }
                }

                else -> Unit
            }
        } catch (e: AudioException) {
            error = error ?: e
        } finally {
            part.dispose()
        }
    }
    error?.let { throw it }
    val bytes = file ?: throw invalid("The 'file' field is required.", "file")
    return TranscriptionForm(withContext(Dispatchers.Default) { WavAudio.decode(bytes) }, format)
}

/** What is beyond the limit is read but not kept; see [readForm]. */
private suspend fun readFile(source: ByteReadChannel): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var total = 0L
    while (true) {
        val n = source.readAvailable(buffer)
        if (n < 0) break
        total += n
        if (total <= MAX_AUDIO_BYTES) out.write(buffer, 0, n)
    }
    if (total > MAX_AUDIO_BYTES) throw fileTooLarge()
    return out.toByteArray()
}

private fun requireLanguage(value: String) {
    if (value.isEmpty()) return
    if (!LANGUAGE.matches(value)) {
        throw invalid("'language' must be an ISO-639-1 code such as 'en'.", "language", "invalid_language")
    }
    if (!value.equals("en", ignoreCase = true)) {
        throw invalid("The model only understands English ('en').", "language", "unsupported_language")
    }
}

private fun transcriptFormat(value: String): String = value.ifEmpty { "json" }.also {
    if (it !in TRANSCRIPT_FORMATS) {
        throw invalid(
            "'response_format' must be 'json', 'verbose_json' or 'text'.",
            "response_format",
            "unsupported_response_format",
        )
    }
}

private suspend fun ApplicationCall.speech(handler: AudioHostHandler) {
    // Read before a place in the queue is taken, as the answer depends on the
    // format. The body is small.
    val body = readBody(MAX_JSON_BYTES)
    val json = try {
        JSONObject(body.decodeToString())
    } catch (_: JSONException) {
        throw invalid("The request body must be JSON.")
    }
    handler.requireModel(json.text("model"), TTS)
    val format = json.text("response_format") ?: "wav"
    if (format !in SPEECH_FORMATS) {
        throw invalid(
            "'response_format' must be 'wav' or 'pcm'; the device has no encoder for others.",
            "response_format",
            "unsupported_response_format",
        )
    }
    if ((json.text("stream_format") ?: "audio") != "audio") {
        throw invalid("'stream_format' must be 'audio'.", "stream_format")
    }
    val speed = when (val value = json.opt("speed")) {
        null, JSONObject.NULL -> 1.0
        is Number -> value.toDouble()
        else -> throw invalid("'speed' must be a number.", "speed", "invalid_speed")
    }
    val request = SpeechRequest(
        text = json.opt("input") as? String ?: throw invalid("'input' must be a string.", "input", "invalid_input"),
        voice = json.text("voice")?.takeIf { it != "default" },
        speed = speed,
    )
    if (format == "pcm") {
        streamPcm { onAudio -> handler.speakStream({ request }, onAudio) }
    } else {
        respondBytes(handler.speak { request }, ContentType("audio", "wav"))
    }
}

/** An optional text field; empty counts as missing. */
private fun JSONObject.text(name: String): String? = when (val value = opt(name)) {
    null, JSONObject.NULL -> null
    is String -> value.trim().ifEmpty { null }
    else -> throw invalid("'$name' must be a string.", name)
}

private suspend fun ApplicationCall.respondOpenAiError(e: AudioException, engine: String) {
    // OpenAI has no 409 for these: "try again later" is a 503.
    val (status, code) = when (e.error) {
        AudioError.INVALID_REQUEST -> 400 to "invalid_request"
        AudioError.MODEL_NOT_FOUND -> 404 to "model_not_found"
        AudioError.MODEL_NOT_DOWNLOADED -> 503 to "${engine}_model_not_downloaded"
        AudioError.MODEL_NOT_LOADED -> 503 to "${engine}_model_not_loaded"
        AudioError.MODEL_BUSY -> 503 to "${engine}_busy"
        AudioError.PAYLOAD_TOO_LARGE -> 413 to if (engine == ASR) "file_too_large" else "invalid_request"
        AudioError.INFERENCE_ERROR -> 500 to if (engine == ASR) "transcription_error" else "speech_error"
        AudioError.SERVICE_UNAVAILABLE -> 503 to "${engine}_unavailable"
    }
    respondOpenAiError(HttpStatusCode.fromValue(status), e.message, e.code ?: code, e.param)
}

private suspend fun ApplicationCall.respondOpenAiError(
    status: HttpStatusCode,
    message: String,
    code: String,
    param: String? = null,
) = respondJson(
    JSONObject().put(
        "error",
        JSONObject()
            .put("message", message)
            .put("type", if (status.value >= 500) "server_error" else "invalid_request_error")
            .put("param", param ?: JSONObject.NULL)
            .put("code", code),
    ),
    status,
)

private fun invalid(message: String, param: String? = null, code: String? = null) = AudioException(AudioError.INVALID_REQUEST, message, param = param, code = code)

private fun malformedForm() = invalid("The multipart form is malformed or incomplete.")

private fun fileTooLarge() = AudioException(
    AudioError.PAYLOAD_TOO_LARGE,
    "The audio file exceeds the ${MAX_AUDIO_BYTES / (1024 * 1024)} MB limit.",
    param = "file",
)
