package io.github.xororz.localdream.audio

import java.io.File

/**
 * An inference engine for one model. Calls block, and the registry makes them
 * one at a time on the engine's own thread, so implementations need no locking.
 */
interface AudioRuntime {
    /** Loads the model in [modelDir]. Throws if it cannot be loaded. */
    fun load(modelDir: File)

    /** Frees the model. Does nothing if none is loaded. */
    fun release()
}

interface AsrRuntime : AudioRuntime {
    /** ISO 639-1 code of the language the model transcribes. */
    val language: String

    /** Transcribes mono audio of any usual sample rate; the engine resamples. */
    fun transcribe(samples: FloatArray, sampleRate: Int): String
}

interface TtsRuntime : AudioRuntime {
    val voices: List<String>

    /** Sample rate of the audio the loaded model produces. */
    val sampleRate: Int

    /**
     * Speaks [text], handing over the audio of each sentence as it is ready.
     * Stops early once [onSamples] returns false.
     */
    fun synthesize(text: String, voice: String, speed: Float, onSamples: (FloatArray) -> Boolean)
}

/** Errors as the HTTP API reports them. */
enum class AudioError(val httpStatus: Int) {
    INVALID_REQUEST(400),
    MODEL_NOT_FOUND(404),
    MODEL_NOT_DOWNLOADED(409),
    MODEL_NOT_LOADED(409),
    MODEL_BUSY(409),
    PAYLOAD_TOO_LARGE(413),
    INFERENCE_ERROR(500),
    SERVICE_UNAVAILABLE(503),
}

/** A refused or failed operation. [message] is safe to show to any client. */
class AudioException(
    val error: AudioError,
    override val message: String,
    val retryAfterSeconds: Int? = null,
    cause: Throwable? = null,
    // For the OpenAI routes: the field at fault, and a code finer than [error].
    val param: String? = null,
    val code: String? = null,
) : Exception(message, cause)

/** Threads per engine: half the cores each, so ASR and TTS can run side by side. */
internal fun audioThreads(cores: Int = Runtime.getRuntime().availableProcessors()): Int = (cores / 2).coerceIn(1, 4)
