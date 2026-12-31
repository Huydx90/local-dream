package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.AudioHostHandler
import io.github.xororz.localdream.remote.AudioUpload
import io.github.xororz.localdream.remote.PcmFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Serves the audio API from the models in [registry]. */
class AudioHostApiHandler(
    private val registry: AudioRuntimeRegistry,
    private val defaultVoice: () -> String = { KokoroRuntime.DEFAULT_VOICE },
) : AudioHostHandler {

    override fun health(): JSONObject = JSONObject()
        .put("status", "ok")
        .put("service", "local-dream-audio")
        .put("version", API_VERSION)

    override suspend fun models(): JSONObject = withContext(Dispatchers.IO) {
        registry.refresh()
        JSONObject().put("models", JSONArray(registry.specs.map { describe(it.id) }))
    }

    override suspend fun download(modelId: String): JSONObject = withContext(Dispatchers.IO) {
        registry.download(modelId)
        describe(modelId)
    }

    override suspend fun load(modelId: String): JSONObject {
        withContext(Dispatchers.IO) { registry.load(modelId) }.await()
        return describe(modelId)
    }

    override suspend fun unload(modelId: String): JSONObject {
        registry.unload(modelId).await()
        return describe(modelId)
    }

    private fun describe(modelId: String): JSONObject {
        val status = registry.status(modelId).value
        return JSONObject()
            .put("id", status.spec.id)
            .put("type", status.spec.type.wireName)
            .put("downloaded", status.downloaded)
            .put("loaded", status.loaded)
            .put("state", status.state.name.lowercase())
            .put("downloaded_bytes", status.downloadedBytes)
            .put("total_bytes", status.spec.totalBytes)
            .apply {
                if (status.spec.type == AudioModelType.TTS) {
                    put("default_voice", defaultVoice())
                    put("voices", JSONArray(registry.voices))
                }
            }
    }

    override suspend fun transcribe(upload: AudioUpload, onPartial: suspend (JSONObject) -> Unit): JSONObject {
        val rate = registry.asrSampleRate
        requireHeader("X-Audio-Format", upload.format, FLOAT32_NAMES)
        requireHeader("X-Sample-Rate", upload.sampleRate, listOf(rate.toString()))
        requireHeader("X-Channels", upload.channels, listOf("1"))
        return registry.admit(AudioModelType.ASR) {
            val bytes = upload.readBody()
            val (parts, duration) = withContext(Dispatchers.Default) {
                val samples = PcmAudioCodec.decodeFloat32(bytes)
                if (samples.size < rate / 10) throw invalid("The audio is shorter than 0.1 seconds.")
                PcmAudioCodec.split(samples, rate) to samples.size.toDouble() / rate
            }
            var text = ""
            for (part in parts) {
                text = "$text ${registry.transcribe(part)}".trim()
                onPartial(JSONObject().put("text", text))
            }
            JSONObject()
                .put("text", text)
                .put("language", registry.asrLanguage)
                .put("duration", Math.round(duration * 1000) / 1000.0)
        }
    }

    override suspend fun synthesize(readBody: suspend () -> ByteArray): ByteArray =
        registry.admit(AudioModelType.TTS) {
            val request = parseSpeech(readBody())
            val chunks = mutableListOf<ByteArray>()
            registry.synthesize(request.text, request.voice, request.speed) { chunks += PcmAudioCodec.encodePcm16(it) }
            requireAudio(chunks.isNotEmpty())
            withContext(Dispatchers.Default) { PcmAudioCodec.wav(chunks, registry.ttsSampleRate) }
        }

    override suspend fun synthesizeStream(
        readBody: suspend () -> ByteArray,
        onAudio: suspend (PcmFormat, ByteArray) -> Unit,
    ) = registry.admit(AudioModelType.TTS) {
        val request = parseSpeech(readBody())
        // The engine is not held up by a slow client: the audio of the longest
        // text allowed is a few megabytes.
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        var sent = false
        coroutineScope {
            launch {
                try {
                    registry.synthesize(request.text, request.voice, request.speed) {
                        chunks.trySend(PcmAudioCodec.encodePcm16(it))
                    }
                } finally {
                    chunks.close()
                }
            }
            for (chunk in chunks) {
                sent = true
                onAudio(PcmFormat(registry.ttsSampleRate), chunk)
            }
        }
        requireAudio(sent)
    }

    private fun requireAudio(any: Boolean) {
        if (!any) throw AudioException(AudioError.INFERENCE_ERROR, "The model produced no audio for this text.")
    }

    /** [accepted] lists the names of the one supported value, the documented one first. */
    private fun requireHeader(name: String, value: String?, accepted: List<String>) {
        val given = value?.trim().orEmpty()
        if (given.isEmpty()) throw invalid("The header $name is missing; it must be '${accepted.first()}'.")
        if (accepted.none { it.equals(given, ignoreCase = true) }) {
            throw invalid("$name must be '${accepted.first()}'.")
        }
    }

    private class SpeechRequest(val text: String, val voice: String, val speed: Float)

    private fun parseSpeech(body: ByteArray): SpeechRequest {
        val json = try {
            JSONObject(body.decodeToString())
        } catch (_: JSONException) {
            throw invalid("The body must be a JSON object.")
        }
        val text = SpeechText.clean(json.opt("text") as? String ?: throw invalid("'text' must be a string."))
        if (text.length > MAX_TEXT_CHARS) {
            throw invalid("'text' has ${text.length} characters; at most $MAX_TEXT_CHARS are allowed.")
        }
        if (!SpeechText.isSpeakable(text)) throw invalid("'text' has nothing that can be spoken in English.")

        val voice = when (val value = json.opt("voice") ?: DEFAULT_VOICE_NAME) {
            DEFAULT_VOICE_NAME, JSONObject.NULL -> defaultVoice()
            in registry.voices -> value as String
            else -> throw invalid("There is no such voice. Voices: ${registry.voices.joinToString()}.")
        }

        val speed = when (val value = json.opt("speed")) {
            null, JSONObject.NULL -> 1.0
            is Number -> value.toDouble()
            else -> throw invalid("'speed' must be a number.")
        }
        if (speed !in SPEED_RANGE) {
            throw invalid("'speed' must be between ${SPEED_RANGE.start} and ${SPEED_RANGE.endInclusive}.")
        }
        return SpeechRequest(text, voice, speed.toFloat())
    }

    private fun invalid(message: String) = AudioException(AudioError.INVALID_REQUEST, message)

    companion object {
        private const val API_VERSION = "1.0"
        private const val DEFAULT_VOICE_NAME = "default"
        private val FLOAT32_NAMES = listOf("pcm_f32le", "f32le", "float32", "pcm_float32", "pcm_float32_le", "float32le")
        const val MAX_TEXT_CHARS = 4096
        private val SPEED_RANGE = 0.5..2.0
    }
}
