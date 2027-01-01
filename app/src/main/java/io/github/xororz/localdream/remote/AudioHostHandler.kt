package io.github.xororz.localdream.remote

import org.json.JSONObject

/** Headers of an uploaded recording, and a way to read it once it was let in. */
class AudioUpload(
    val format: String?,
    val sampleRate: String?,
    val channels: String?,
    val readBody: suspend () -> ByteArray,
)

/** Format of the audio sent by /tts/stream. */
data class PcmFormat(val sampleRate: Int, val channels: Int = 1, val encoding: String = "pcm_s16le")

/** Uncompressed audio, decoded and mixed to mono. [channels] is what it was before. */
class AudioClip(val samples: FloatArray, val sampleRate: Int, val channels: Int = 1) {
    val seconds: Double get() = samples.size.toDouble() / sampleRate
}

/** A piece of a transcript; times are in seconds. */
data class TranscriptSegment(val start: Double, val end: Double, val text: String)

data class Transcript(val text: String, val language: String, val duration: Double, val segments: List<TranscriptSegment>)

/** What to say. A [voice] of null is the default one. */
data class SpeechRequest(val text: String, val voice: String?, val speed: Double)

/** What a phoneme model made of a recording. */
class PhonemeResult(val model: String, val backend: String, val tensors: List<Tensor>, val inferenceMs: Long)

/** A model as clients name it. */
data class AudioModelInfo(val id: String, val type: String)

/**
 * What the audio API does, without anything about HTTP. Every function throws
 * [io.github.xororz.localdream.audio.AudioException] to refuse a request.
 */
interface AudioHostHandler {
    fun health(): JSONObject

    suspend fun models(): JSONObject

    /** Starts a download and returns at once. */
    suspend fun download(modelId: String): JSONObject

    /** Returns when the model is loaded. */
    suspend fun load(modelId: String): JSONObject

    /** Returns when the model is unloaded. */
    suspend fun unload(modelId: String): JSONObject

    /** Transcribes a recording, reporting the text so far after each part of it. */
    suspend fun transcribe(upload: AudioUpload, onPartial: suspend (JSONObject) -> Unit = {}): JSONObject

    /** Speaks the text of a JSON request as a WAV file. */
    suspend fun synthesize(readBody: suspend () -> ByteArray): ByteArray

    /** Speaks the text of a JSON request, handing over PCM sentence by sentence. */
    suspend fun synthesizeStream(readBody: suspend () -> ByteArray, onAudio: suspend (PcmFormat, ByteArray) -> Unit)

    // The same engines for the OpenAI-compatible routes, which bring formats
    // of their own. As above, a request is let in before [read] is called.

    /** Models whose files are on the device, loaded or not. */
    suspend fun installedModels(): List<AudioModelInfo>

    /** Refuses a [name] that is not a model of [type]. Null is fine: there is one of each. */
    fun requireModel(name: String?, type: String)

    suspend fun transcribe(read: suspend () -> AudioClip): Transcript

    suspend fun speak(read: suspend () -> SpeechRequest): ByteArray

    suspend fun speakStream(read: suspend () -> SpeechRequest, onAudio: suspend (PcmFormat, ByteArray) -> Unit)

    /**
     * Runs the phoneme model [model] on a WAV [file], loading it if need be.
     * [outputs] are the names of what is wanted, or empty for the usual one.
     */
    suspend fun phonemes(model: String, outputs: List<String>, file: ByteArray): PhonemeResult
}
