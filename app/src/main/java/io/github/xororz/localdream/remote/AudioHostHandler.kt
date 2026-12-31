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
}
