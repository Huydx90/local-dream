package io.github.xororz.localdream.audio

import android.content.Context
import com.google.mediapipe.tasks.audio.texttospeech.AudioChunk
import com.google.mediapipe.tasks.audio.texttospeech.AudioResult
import com.google.mediapipe.tasks.audio.texttospeech.SynthesisOptions
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeech
import com.google.mediapipe.tasks.audio.texttospeech.TextToSpeechOptions
import com.google.mediapipe.tasks.audio.texttospeech.VoiceInfo
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import io.github.xororz.localdream.data.AudioModelStorage
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.service.AudioModelDownloadService
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Dedicated Kokoro runtime. It owns a separate MediaPipe TextToSpeech task;
 * it never shares the Parakeet transcriber or native Image Engine runtime.
 *
 * Synthesis is serialized because a single TextToSpeech instance owns mutable
 * native state. Streaming collection is back-pressured and cancellation-safe.
 */
class KokoroRuntime : AutoCloseable {
    enum class State { UNLOADED, LOADING, READY, ERROR }

    data class Snapshot(
        val state: State,
        val delegate: String? = null,
        val modelName: String? = null,
        val voiceCount: Int = 0,
        val error: String? = null,
    )

    private val inferenceMutex = Mutex()

    @Volatile
    private var engine: TextToSpeech? = null

    @Volatile
    private var availableVoices: List<VoiceInfo> = emptyList()

    @Volatile
    private var snapshot = Snapshot(State.UNLOADED)

    val status: Snapshot
        get() = snapshot

    val voices: List<VoiceInfo>
        get() = availableVoices

    suspend fun load(
        context: Context,
        modelFile: File = AudioModelStorage.modelFile(context, AudioModelStorage.Model.KOKORO),
        defaultVoiceId: String = DEFAULT_VOICE,
        speakingRate: Float = 1.0f,
        targetBucket: Int = DEFAULT_TARGET_BUCKET,
        verifyChecksum: Boolean = true,
    ): Snapshot = inferenceMutex.withLock {
        if (snapshot.state == State.READY && engine != null) return@withLock snapshot
        snapshot = Snapshot(State.LOADING)
        closeEngine()
        val reserved = ModelStorage.unlessMoving {
            if (AudioModelDownloadService.isBusy) {
                false
            } else {
                AudioRuntimeRegistry.setLoaded(ENGINE_ID, true)
                true
            }
        }
        if (reserved != true) {
            snapshot = Snapshot(State.ERROR, modelName = modelFile.name, error = "Storage is moving or an audio download is active")
            throw IOException("Cannot load Kokoro while storage is moving or an audio download is active")
        }

        try {
            if (!modelFile.isFile || modelFile.length() <= 0L) {
                throw IOException("Kokoro model is missing: ${modelFile.name}")
            }
            if (modelFile.name != AudioModelStorage.Model.KOKORO.fileName) {
                throw IOException("Keep the original Kokoro bundle filename: ${AudioModelStorage.Model.KOKORO.fileName}")
            }
            if (verifyChecksum && !AudioModelStorage.isValid(modelFile, AudioModelStorage.Model.KOKORO.sha256)) {
                throw IOException("Kokoro model checksum mismatch")
            }
            require(speakingRate > 0.0f && speakingRate <= 4.0f) { "Speaking rate must be in (0, 4]" }
            require(targetBucket == 0 || targetBucket in setOf(64, 128, 256)) {
                "Kokoro target bucket must be 0, 64, 128 or 256"
            }

            val loaded = withContext(Dispatchers.IO) {
                val options = TextToSpeechOptions(
                    baseOptions = BaseOptions.builder()
                        .setModelAssetPath(modelFile.absolutePath)
                        .setDelegate(Delegate.GPU)
                        .build(),
                    defaultVoiceId = defaultVoiceId,
                    speakingRate = speakingRate,
                    targetBucket = targetBucket,
                    cacheDir = File(context.cacheDir, CACHE_DIR).absolutePath,
                )
                TextToSpeech.create(options)
            }
            val voices = withContext(Dispatchers.IO) { loaded.listVoices() }
            if (voices.none { it.voiceId == defaultVoiceId }) {
                loaded.close()
                throw IOException("Kokoro voice is not present in this model: $defaultVoiceId")
            }
            engine = loaded
            AudioRuntimeRegistry.setLoaded(ENGINE_ID, true)
            availableVoices = voices
            snapshot = Snapshot(
                state = State.READY,
                delegate = Delegate.GPU.name,
                modelName = modelFile.name,
                voiceCount = voices.size,
            )
            snapshot
        } catch (e: Exception) {
            closeEngine()
            snapshot = Snapshot(
                state = State.ERROR,
                modelName = modelFile.name,
                error = e.message ?: e.javaClass.simpleName,
            )
            if (e is IOException) throw e
            throw IOException("Kokoro initialization failed", e)
        }
    }

    suspend fun synthesize(text: String, voiceId: String = DEFAULT_VOICE): AudioResult =
        inferenceMutex.withLock {
            validateRequest(text, voiceId)
            withContext(Dispatchers.IO) {
                requireReady().synthesize(text, SynthesisOptions(voiceId = voiceId))
            }
        }

    /**
     * Emits 24 kHz mono Float32 PCM chunks as Kokoro completes each clause.
     * The caller controls network/audio backpressure in [onChunk].
     */
    suspend fun stream(
        text: String,
        voiceId: String = DEFAULT_VOICE,
        onChunk: suspend (AudioChunk) -> Unit,
    ) = inferenceMutex.withLock {
        validateRequest(text, voiceId)
        requireReady().synthesizeStream(text, SynthesisOptions(voiceId = voiceId)).collect { chunk ->
            onChunk(chunk)
        }
    }

    /** Cancels an in-flight synthesis without waiting for the inference mutex. */
    fun cancel() {
        runCatching { engine?.cancel() }
    }

    suspend fun unload() {
        inferenceMutex.withLock {
            closeEngine()
            snapshot = Snapshot(State.UNLOADED)
        }
    }

    override fun close() {
        cancel()
        // Wait for any streaming collector to unwind before releasing native state.
        runBlocking { unload() }
    }

    private fun validateRequest(text: String, voiceId: String) {
        require(text.isNotBlank()) { "Text is empty" }
        require(text.length <= MAX_TEXT_LENGTH) { "Text exceeds the $MAX_TEXT_LENGTH character limit" }
        require(availableVoices.any { it.voiceId == voiceId }) { "Unknown Kokoro voice: $voiceId" }
    }

    private fun requireReady(): TextToSpeech =
        engine ?: throw IllegalStateException("Kokoro runtime is not loaded")

    private fun closeEngine() {
        runCatching { engine?.close() }
        engine = null
        availableVoices = emptyList()
        AudioRuntimeRegistry.setLoaded(ENGINE_ID, false)
    }

    companion object {
        private const val ENGINE_ID = "kokoro"
        const val DEFAULT_VOICE = "af_heart"
        const val DEFAULT_TARGET_BUCKET = 64
        const val SAMPLE_RATE_HZ = 24_000
        private const val MAX_TEXT_LENGTH = 5_000
        private const val CACHE_DIR = "kokoro_litert_cache"
    }
}
