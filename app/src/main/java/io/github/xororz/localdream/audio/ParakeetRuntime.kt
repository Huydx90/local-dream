package io.github.xororz.localdream.audio

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/** Speech to text with Parakeet TDT on sherpa-onnx. */
class ParakeetRuntime(private val threads: Int = audioThreads()) : AsrRuntime {
    private var recognizer: OfflineRecognizer? = null

    override val sampleRate = 16_000
    override val language = "en"

    override fun load(modelDir: File) {
        release()
        fun path(name: String) = File(modelDir, name).absolutePath
        recognizer = OfflineRecognizer(
            assetManager = null,
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = path("encoder.int8.onnx"),
                        decoder = path("decoder.int8.onnx"),
                        joiner = path("joiner.int8.onnx"),
                    ),
                    tokens = path("tokens.txt"),
                    modelType = "nemo_transducer",
                    numThreads = threads,
                ),
            ),
        )
    }

    override fun transcribe(samples: FloatArray): String {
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
}
