package io.github.xororz.localdream.audio

import android.system.Os
import java.io.File

/** Gives, for a recording, the numbers a phoneme model puts out, as they are. */
interface PhonemeRuntime : AudioRuntime {
    /** Whether the loaded model runs on the NPU. */
    val onNpu: Boolean

    /** The longest recording the loaded model takes, in samples. */
    val maxSamples: Int

    /** For each of [outputs] its rows, one per frame, one after another. */
    fun run(samples: FloatArray, outputs: List<String>): List<FloatArray>
}

/** In the JNI library of sherpa-onnx, see tools/sherpa-onnx-qnn. */
internal object PhonemeNative {
    init {
        System.loadLibrary("sherpa-onnx-jni")
    }

    /** On the CPU if [backendLib] is null, or else a QNN context binary on the NPU. */
    external fun open(model: String, threads: Int, backendLib: String?, systemLib: String?): Long

    external fun close(model: Long)

    /** 0 if there is no limit. */
    external fun maxSamples(model: Long): Long

    external fun run(model: Long, samples: FloatArray, outputs: Array<String>): Array<FloatArray>
}

/**
 * A wav2vec2 model. On the CPU it takes a recording as it is. On the NPU it was
 * compiled for a few lengths; the native code fills a recording up with silence
 * to the next one, and cuts off what the model made of that.
 */
class Wav2Vec2Runtime(
    private val spec: AudioModelSpec,
    private val threads: Int = audioThreads(),
    // See AudioNpu. Null if the NPU cannot be used.
    private val npuLibraryDir: File? = null,
) : PhonemeRuntime {
    private var model = 0L
    override var onNpu = false
        private set
    override var maxSamples = 0
        private set

    override fun load(modelDir: File) {
        release()
        val binary = File(modelDir, NPU_MODEL)
        if (binary.exists()) {
            loadNpu(binary, checkNotNull(npuLibraryDir) { "no NPU support" })
        } else {
            val file = modelDir.walk().first { it.extension == "onnx" }
            opened(PhonemeNative.open(file.path, threads, null, null))
        }
    }

    private fun loadNpu(binary: File, libraryDir: File) {
        // As in ParakeetRuntime: the DSP side of QNN is found through this, and
        // the image backend must not inherit it.
        Os.setenv(DSP_PATH, libraryDir.path, true)
        try {
            opened(
                PhonemeNative.open(
                    binary.path,
                    threads,
                    File(libraryDir, AudioNpu.BACKEND_LIB).path,
                    File(libraryDir, AudioNpu.SYSTEM_LIB).path,
                ),
            )
            onNpu = true
            // A model that loads may still not run. Better to know now.
            run(FloatArray(PhonemeAudio.SAMPLE_RATE), spec.outputs.keys.toList())
        } finally {
            Os.unsetenv(DSP_PATH)
        }
    }

    private fun opened(handle: Long) {
        model = handle
        val limit = PhonemeNative.maxSamples(handle).toInt()
        maxSamples = if (limit > 0) minOf(limit, PhonemeAudio.MAX_SAMPLES) else PhonemeAudio.MAX_SAMPLES
    }

    override fun run(samples: FloatArray, outputs: List<String>): List<FloatArray> {
        check(model != 0L) { "not loaded" }
        return PhonemeNative.run(model, samples, outputs.toTypedArray()).asList()
    }

    override fun release() {
        if (model != 0L) PhonemeNative.close(model)
        model = 0L
        onNpu = false
    }

    private companion object {
        const val NPU_MODEL = "model.bin"
        const val DSP_PATH = "DSP_LIBRARY_PATH"
    }
}

/** What goes into a wav2vec2 model, and how much comes out. */
object PhonemeAudio {
    const val SAMPLE_RATE = 16_000
    const val MIN_SAMPLES = SAMPLE_RATE / 4
    const val MAX_SAMPLES = 30 * SAMPLE_RATE
    private const val WINDOW = 400
    private const val STRIDE = 320

    fun frames(samples: Int): Int = if (samples < WINDOW) 0 else (samples - WINDOW) / STRIDE + 1

    /** Mean 0 and variance 1, as the models were trained with. */
    fun normalize(samples: FloatArray): FloatArray {
        var sum = 0.0
        for (s in samples) sum += s
        val mean = sum / samples.size
        var squares = 0.0
        for (s in samples) squares += (s - mean) * (s - mean)
        val scale = 1 / Math.sqrt(squares / samples.size + 1e-7)
        return FloatArray(samples.size) { ((samples[it] - mean) * scale).toFloat() }
    }
}
