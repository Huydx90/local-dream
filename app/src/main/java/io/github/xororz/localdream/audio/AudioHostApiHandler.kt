package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.AudioClip
import io.github.xororz.localdream.remote.AudioHostHandler
import io.github.xororz.localdream.remote.AudioModelInfo
import io.github.xororz.localdream.remote.AudioUpload
import io.github.xororz.localdream.remote.PcmFormat
import io.github.xororz.localdream.remote.PhonemeResult
import io.github.xororz.localdream.remote.SpeechRequest
import io.github.xororz.localdream.remote.Tensor
import io.github.xororz.localdream.remote.Transcript
import io.github.xororz.localdream.remote.TranscriptSegment
import io.github.xororz.localdream.remote.WavAudio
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
            .put("total_bytes", status.spec.downloadBytes)
            .apply {
                if (status.spec.type == AudioModelType.TTS) {
                    put("default_voice", defaultVoice())
                    put("voices", JSONArray(registry.voices))
                }
            }
    }

    override suspend fun installedModels(): List<AudioModelInfo> = withContext(Dispatchers.IO) {
        registry.refresh()
        registry.specs.filter { registry.status(it.id).value.downloaded }
            .map { AudioModelInfo(it.id, it.type.wireName) }
    }

    override fun requireModel(name: String?, type: String) {
        if (name == null) return
        val spec = registry.specs.first { it.type.wireName == type }
        if (name != spec.id && name !in spec.aliases) {
            throw AudioException(
                AudioError.MODEL_NOT_FOUND,
                "There is no $type model of that name. The model is '${spec.id}'; see GET /v1/models.",
                param = "model",
            )
        }
    }

    override suspend fun transcribe(upload: AudioUpload, onPartial: suspend (JSONObject) -> Unit): JSONObject {
        requireHeader("X-Audio-Format", upload.format, FLOAT32_NAMES)
        requireHeader("X-Sample-Rate", upload.sampleRate, listOf(PCM_SAMPLE_RATE.toString()))
        requireHeader("X-Channels", upload.channels, listOf("1"))
        val result = transcribe(
            read = {
                val bytes = upload.readBody()
                withContext(Dispatchers.Default) {
                    AudioClip(PcmAudioCodec.decodeFloat32(bytes), PCM_SAMPLE_RATE)
                }
            },
            onPartial = { onPartial(JSONObject().put("text", it)) },
        )
        return JSONObject()
            .put("text", result.text)
            .put("language", result.language)
            .put("duration", Math.round(result.duration * 1000) / 1000.0)
    }

    override suspend fun transcribe(read: suspend () -> AudioClip): Transcript = transcribe(read) {}

    private suspend fun transcribe(
        read: suspend () -> AudioClip,
        onPartial: suspend (String) -> Unit,
    ): Transcript = registry.admit(AudioModelType.ASR) {
        val clip = read()
        val rate = clip.sampleRate
        if (clip.samples.size < rate / 10) throw invalid("The audio is shorter than 0.1 seconds.")
        val parts = withContext(Dispatchers.Default) { PcmAudioCodec.split(clip.samples, rate) }
        val segments = mutableListOf<TranscriptSegment>()
        var text = ""
        var at = 0
        for (part in parts) {
            val heard = registry.transcribe(part, rate)
            val end = at + part.size
            if (heard.isNotEmpty()) segments += TranscriptSegment(at.toDouble() / rate, end.toDouble() / rate, heard)
            at = end
            text = "$text $heard".trim()
            onPartial(text)
        }
        Transcript(text, registry.asrLanguage, clip.seconds, segments)
    }

    override suspend fun synthesize(readBody: suspend () -> ByteArray): ByteArray = speak { parseSpeech(readBody()) }

    override suspend fun synthesizeStream(
        readBody: suspend () -> ByteArray,
        onAudio: suspend (PcmFormat, ByteArray) -> Unit,
    ) = speakStream({ parseSpeech(readBody()) }, onAudio)

    override suspend fun speak(read: suspend () -> SpeechRequest): ByteArray = registry.admit(AudioModelType.TTS) {
        val speech = Speech(read())
        val chunks = mutableListOf<ByteArray>()
        registry.synthesize(speech.text, speech.voice, speech.speed) { chunks += PcmAudioCodec.encodePcm16(it) }
        requireAudio(chunks.isNotEmpty())
        withContext(Dispatchers.Default) { PcmAudioCodec.wav(chunks, registry.ttsSampleRate) }
    }

    override suspend fun speakStream(
        read: suspend () -> SpeechRequest,
        onAudio: suspend (PcmFormat, ByteArray) -> Unit,
    ) = registry.admit(AudioModelType.TTS) {
        val speech = Speech(read())
        // The engine is not held up by a slow client: the audio of the longest
        // text allowed is a few megabytes.
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        var sent = false
        coroutineScope {
            launch {
                try {
                    registry.synthesize(speech.text, speech.voice, speech.speed) {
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

    override suspend fun phonemes(model: String, outputs: List<String>, file: ByteArray): PhonemeResult {
        val status = registry.specs.firstOrNull { it.type == AudioModelType.PHONEMES && it.id.equals(model, ignoreCase = true) }
            ?.let { registry.status(it.id).value }
        if (status == null || !status.downloaded) {
            throw AudioException(AudioError.MODEL_NOT_FOUND, "Điện thoại chưa tải model '$model'.", code = "model_not_found")
        }
        val spec = status.spec
        val wanted = outputs.distinct().ifEmpty { listOf(DEFAULT_OUTPUT) }
        wanted.firstOrNull { it !in spec.outputs }?.let {
            throw invalid("Model '${spec.id}' không có đầu ra '$it', chỉ có: ${spec.outputs.keys.joinToString()}.", code = "bad_output")
        }
        val samples = withContext(Dispatchers.Default) { PhonemeAudio.normalize(recording(file)) }
        return registry.recognizePhonemes(spec.id, samples.size.toDouble() / PhonemeAudio.SAMPLE_RATE) { runtime ->
            if (samples.size > runtime.maxSamples) throw tooLong(runtime.maxSamples)
            val start = System.nanoTime()
            val values = runtime.run(samples, wanted)
            val ms = (System.nanoTime() - start) / 1_000_000
            val frames = PhonemeAudio.frames(samples.size)
            val tensors = wanted.zip(values) { name, v ->
                check(v.size == frames * spec.outputs.getValue(name)) { "$name has ${v.size} numbers for $frames frames" }
                check(v.all { it.isFinite() }) { "$name has numbers that are none" }
                Tensor(name, frames, spec.outputs.getValue(name), v)
            }
            PhonemeResult(spec.id, if (runtime.onNpu) "npu" else "cpu", tensors, ms)
        }
    }

    /** The samples of a WAV [file], which has to be just what the models take. */
    private fun recording(file: ByteArray): FloatArray {
        val clip = try {
            WavAudio.decode(file)
        } catch (_: AudioException) {
            null
        }
        if (clip == null || clip.sampleRate != PhonemeAudio.SAMPLE_RATE || clip.channels != 1) {
            throw invalid("Bản ghi phải là WAV PCM 16 bit, 1 kênh, 16000 Hz.", code = "bad_audio")
        }
        if (clip.samples.size < PhonemeAudio.MIN_SAMPLES) {
            throw invalid("Bản ghi ngắn hơn 0,25 giây.", code = "audio_too_short")
        }
        if (clip.samples.size > PhonemeAudio.MAX_SAMPLES) throw tooLong(PhonemeAudio.MAX_SAMPLES)
        return clip.samples
    }

    private fun tooLong(samples: Int) = AudioException(
        AudioError.PAYLOAD_TOO_LARGE,
        "Bản ghi dài hơn ${samples / PhonemeAudio.SAMPLE_RATE} giây.",
        code = "audio_too_long",
    )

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

    /** A checked request. Both APIs go through here, so they accept the same. */
    private inner class Speech(request: SpeechRequest) {
        val text = SpeechText.clean(request.text)
        val voice = request.voice ?: defaultVoice()
        val speed = request.speed.toFloat()

        init {
            if (text.length > MAX_TEXT_CHARS) {
                throw invalid(
                    "The text has ${text.length} characters; at most $MAX_TEXT_CHARS are allowed.",
                    "input",
                    "input_too_long",
                )
            }
            if (!SpeechText.isSpeakable(text)) {
                throw invalid("The text has nothing that can be spoken in English.", "input", "invalid_input")
            }
            if (voice !in registry.voices) {
                throw invalid(
                    "There is no such voice. Voices: ${registry.voices.joinToString()}.",
                    "voice",
                    "voice_not_found",
                )
            }
            if (request.speed !in SPEED_RANGE) {
                throw invalid(
                    "'speed' must be between ${SPEED_RANGE.start} and ${SPEED_RANGE.endInclusive}.",
                    "speed",
                    "invalid_speed",
                )
            }
        }
    }

    private fun parseSpeech(body: ByteArray): SpeechRequest {
        val json = try {
            JSONObject(body.decodeToString())
        } catch (_: JSONException) {
            throw invalid("The body must be a JSON object.")
        }
        return SpeechRequest(
            text = json.opt("text") as? String ?: throw invalid("'text' must be a string."),
            voice = when (val value = json.opt("voice")) {
                null, JSONObject.NULL, DEFAULT_VOICE_NAME -> null
                is String -> value
                else -> throw invalid("'voice' must be a string.")
            },
            speed = when (val value = json.opt("speed")) {
                null, JSONObject.NULL -> 1.0
                is Number -> value.toDouble()
                else -> throw invalid("'speed' must be a number.")
            },
        )
    }

    private fun invalid(message: String, param: String? = null, code: String? = null) = AudioException(AudioError.INVALID_REQUEST, message, param = param, code = code)

    companion object {
        private const val API_VERSION = "1.0"
        private const val DEFAULT_VOICE_NAME = "default"
        private const val DEFAULT_OUTPUT = "logits"
        private val FLOAT32_NAMES = listOf("pcm_f32le", "f32le", "float32", "pcm_float32", "pcm_float32_le", "float32le")
        private const val PCM_SAMPLE_RATE = 16_000
        const val MAX_TEXT_CHARS = 4096
        private val SPEED_RANGE = 0.25..4.0
    }
}
