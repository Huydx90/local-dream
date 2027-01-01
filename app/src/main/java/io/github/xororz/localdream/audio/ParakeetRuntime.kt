package io.github.xororz.localdream.audio

import android.system.Os
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File

/**
 * Speech to text with Parakeet TDT on sherpa-onnx: on the CPU, or with the
 * encoder on the NPU if the model is one compiled for it.
 */
class ParakeetRuntime(
    private val threads: Int = audioThreads(),
    // See AudioNpu. Null if the NPU cannot be used.
    private val npuLibraryDir: File? = null,
) : AsrRuntime {
    private var recognizer: OfflineRecognizer? = null

    override val language = "en"

    override fun load(modelDir: File) {
        release()
        if (File(modelDir, "encoder.bin").exists()) {
            loadNpu(modelDir, checkNotNull(npuLibraryDir) { "no NPU support" })
            return
        }
        fun path(name: String) = File(modelDir, name).absolutePath
        create(
            modelDir,
            OfflineTransducerModelConfig(
                encoder = path("encoder.int8.onnx"),
                decoder = path("decoder.int8.onnx"),
                joiner = path("joiner.int8.onnx"),
            ),
            provider = "cpu",
        )
    }

    private fun loadNpu(modelDir: File, libraryDir: File) {
        // Where FastRPC finds the DSP side of the QNN libraries. Only for as
        // long as it takes: the image backend is started with this process's
        // environment, and has a directory of its own.
        Os.setenv(DSP_PATH, libraryDir.path, true)
        try {
            create(
                modelDir,
                OfflineTransducerModelConfig(
                    decoder = File(modelDir, "decoder.int8.onnx").path,
                    joiner = File(modelDir, "joiner.int8.onnx").path,
                    qnnConfig = QnnConfig(
                        backendLib = File(libraryDir, AudioNpu.BACKEND_LIB).path,
                        systemLib = File(libraryDir, AudioNpu.SYSTEM_LIB).path,
                        contextBinary = File(modelDir, "encoder.bin").path,
                    ),
                ),
                provider = "qnn",
            )
            // A model that loads may still not run. Better to know now.
            transcribe(FloatArray(WARM_UP_SAMPLES), WARM_UP_RATE)
        } finally {
            Os.unsetenv(DSP_PATH)
        }
    }

    private fun create(modelDir: File, transducer: OfflineTransducerModelConfig, provider: String) {
        recognizer = OfflineRecognizer(
            assetManager = null,
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = transducer,
                    tokens = File(modelDir, "tokens.txt").path,
                    modelType = "nemo_transducer",
                    numThreads = threads,
                    provider = provider,
                ),
            ),
        )
    }

    override fun transcribe(samples: FloatArray, sampleRate: Int): String {
        val engine = checkNotNull(recognizer) { "not loaded" }
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            engine.decode(stream)
            return engine.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    override fun release() {
        recognizer?.release()
        recognizer = null
    }

    private companion object {
        const val DSP_PATH = "DSP_LIBRARY_PATH"
        const val WARM_UP_RATE = 16_000
        const val WARM_UP_SAMPLES = WARM_UP_RATE
    }
}
