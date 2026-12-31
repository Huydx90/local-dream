package io.github.xororz.localdream.audio

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File

/** Text to speech with Kokoro on sherpa-onnx. */
class KokoroRuntime(private val threads: Int = audioThreads()) : TtsRuntime {
    private var tts: OfflineTts? = null

    override val voices: List<String> get() = VOICES

    override var sampleRate = 24_000
        private set

    override fun load(modelDir: File) {
        release()
        fun path(name: String) = File(modelDir, name).absolutePath
        val engine = OfflineTts(
            assetManager = null,
            config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = path("model.int8.onnx"),
                        voices = path("voices.bin"),
                        tokens = path("tokens.txt"),
                        dataDir = path("espeak-ng-data"),
                        lexicon = path("lexicon-us-en.txt"),
                    ),
                    numThreads = threads,
                ),
                // One sentence per callback, for streaming and for stopping early.
                maxNumSentences = 1,
            ),
        )
        tts = engine
        sampleRate = engine.sampleRate()
    }

    override fun synthesize(text: String, voice: String, speed: Float, onSamples: (FloatArray) -> Boolean) {
        val engine = checkNotNull(tts) { "not loaded" }
        val speaker = VOICES.indexOf(voice)
        require(speaker >= 0) { "unknown voice" }
        val callback = SamplesCallback(onSamples)
        engine.generateWithCallback(text, speaker, speed, callback)
        callback.failure?.let { throw it }
    }

    override fun release() {
        tts?.release()
        tts = null
    }

    /**
     * A named class on purpose. The native side looks up
     * `invoke([F)Ljava/lang/Integer;`, which a Kotlin lambda, compiled to
     * invokedynamic, does not have. proguard-rules.pro keeps the method.
     */
    internal class SamplesCallback(private val onSamples: (FloatArray) -> Boolean) : (FloatArray) -> Int {
        var failure: Throwable? = null
            private set

        // Never throws: this is called from native code.
        override fun invoke(samples: FloatArray): Int = try {
            if (onSamples(samples)) CONTINUE else STOP
        } catch (e: Throwable) {
            failure = e
            STOP
        }

        private companion object {
            const val CONTINUE = 1
            const val STOP = 0
        }
    }

    companion object {
        const val DEFAULT_VOICE = "af_heart"

        // The English voices, in the order of voices.bin: the index is the
        // speaker id. The file goes on with voices for languages whose
        // dictionaries are not downloaded.
        private val VOICES = listOf(
            "af_alloy", "af_aoede", "af_bella", "af_heart", "af_jessica", "af_kore", "af_nicole",
            "af_nova", "af_river", "af_sarah", "af_sky", "am_adam", "am_echo", "am_eric",
            "am_fenrir", "am_liam", "am_michael", "am_onyx", "am_puck", "am_santa", "bf_alice",
            "bf_emma", "bf_isabella", "bf_lily", "bm_daniel", "bm_fable", "bm_george", "bm_lewis",
        )
    }
}
