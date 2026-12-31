package io.github.xororz.localdream.audio

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriber.AudioTranscriberOptions
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriberResult
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import io.github.xororz.localdream.data.AudioModelStorage
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.service.AudioModelDownloadService
import java.io.File
import java.io.IOException

/**
 * Dedicated Parakeet runtime. It owns exactly one MediaPipe AudioTranscriber
 * session and never shares a LiteRT runtime/session with Kokoro or Image Engine.
 *
 * Calls are serialized because AudioTranscriber maintains stream state across
 * chunks. Use a dedicated audio worker when exposing this runtime over HTTP.
 */
class ParakeetRuntime : AutoCloseable {
    enum class State { UNLOADED, LOADING, READY, ERROR }

    enum class DelegateMode { AUTO, CPU, GPU }

    data class Snapshot(
        val state: State,
        val delegate: String? = null,
        val modelName: String? = null,
        val error: String? = null,
    )

    @Volatile
    private var transcriber: AudioTranscriber? = null

    @Volatile
    private var snapshot = Snapshot(State.UNLOADED)

    val status: Snapshot
        get() = snapshot

    @Synchronized
    @Throws(IOException::class)
    fun load(
        context: Context,
        modelFile: File = AudioModelStorage.modelFile(context, AudioModelStorage.Model.PARAKEET),
        delegateMode: DelegateMode = DelegateMode.AUTO,
        verifyChecksum: Boolean = true,
    ): Snapshot {
        if (snapshot.state == State.READY && transcriber != null) return snapshot
        snapshot = Snapshot(State.LOADING)
        closeTranscriber()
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
            throw IOException("Cannot load Parakeet while storage is moving or an audio download is active")
        }

        try {
            if (!modelFile.isFile || modelFile.length() <= 0L) {
                throw IOException("Parakeet model is missing: ${modelFile.name}")
            }
            if (modelFile.name != AudioModelStorage.Model.PARAKEET.fileName) {
                throw IOException("Keep the original Parakeet bundle filename: ${AudioModelStorage.Model.PARAKEET.fileName}")
            }
            if (verifyChecksum && !AudioModelStorage.isValid(modelFile, AudioModelStorage.Model.PARAKEET.sha256)) {
                throw IOException("Parakeet model checksum mismatch")
            }

            val candidates = when (delegateMode) {
                DelegateMode.CPU -> listOf(Delegate.CPU)
                DelegateMode.GPU -> listOf(Delegate.GPU)
                DelegateMode.AUTO -> listOf(Delegate.GPU, Delegate.CPU)
            }
            var lastError: Exception? = null
            for (delegate in candidates) {
                var candidate: AudioTranscriber? = null
                try {
                    candidate = create(context.applicationContext, modelFile, delegate)
                    candidate.prewarm()
                    transcriber = candidate
                    AudioRuntimeRegistry.setLoaded(ENGINE_ID, true)
                    snapshot = Snapshot(
                        state = State.READY,
                        delegate = delegate.name,
                        modelName = modelFile.name,
                    )
                    return snapshot
                } catch (e: Exception) {
                    lastError = e
                    runCatching { candidate?.close() }
                    Log.w(TAG, "Parakeet ${delegate.name} initialization failed", e)
                }
            }
            throw IOException("Unable to initialize Parakeet with ${candidates.joinToString()} delegate", lastError)
        } catch (e: Exception) {
            closeTranscriber()
            snapshot = Snapshot(State.ERROR, modelName = modelFile.name, error = e.message ?: e.javaClass.simpleName)
            if (e is IOException) throw e
            throw IOException("Parakeet initialization failed", e)
        }
    }

    @Synchronized
    fun transcribe(samples: FloatArray, endOfStream: Boolean = false): AudioTranscriberResult {
        require(samples.isNotEmpty()) { "Audio chunk is empty" }
        require(samples.size <= MAX_SAMPLES_PER_CALL) { "Audio chunk exceeds the 60-second limit" }
        require(samples.all { it.isFinite() && it in -1.0f..1.0f }) {
            "Audio must be finite mono Float32 PCM in [-1.0, 1.0]"
        }
        return requireReady().transcribe(samples, endOfStream)
    }

    /** Flushes buffered streaming audio and returns the final transcript segments. */
    @Synchronized
    fun finishStream(): AudioTranscriberResult = requireReady().finishStream()

    @Synchronized
    fun prewarm() {
        requireReady().prewarm()
    }

    @Synchronized
    fun unload() {
        closeTranscriber()
        snapshot = Snapshot(State.UNLOADED)
    }

    @Synchronized
    override fun close() = unload()

    private fun create(context: Context, modelFile: File, delegate: Delegate): AudioTranscriber {
        val options = AudioTranscriberOptions.builder()
            .setBaseOptions(
                BaseOptions.builder()
                    .setModelAssetPath(modelFile.absolutePath)
                    .setDelegate(delegate)
                    .build(),
            )
            .setSampleRateHz(SAMPLE_RATE_HZ.toDouble())
            .setEnableInterimResults(true)
            .setModelArchitecture(AudioTranscriber.ModelArchitecture.AUTO)
            .setCacheDirectory(File(context.cacheDir, CACHE_DIR).absolutePath)
            .build()
        return AudioTranscriber.createFromOptions(context, options)
    }

    private fun requireReady(): AudioTranscriber =
        transcriber ?: throw IllegalStateException("Parakeet runtime is not loaded")

    private fun closeTranscriber() {
        runCatching { transcriber?.close() }
        transcriber = null
        AudioRuntimeRegistry.setLoaded(ENGINE_ID, false)
    }

    companion object {
        private const val ENGINE_ID = "parakeet"

        private const val TAG = "ParakeetRuntime"
        private const val SAMPLE_RATE_HZ = 16_000
        private const val MAX_SAMPLES_PER_CALL = SAMPLE_RATE_HZ * 60
        private const val CACHE_DIR = "parakeet_litert_cache"
    }
}
