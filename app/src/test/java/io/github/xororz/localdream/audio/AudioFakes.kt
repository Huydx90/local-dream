package io.github.xororz.localdream.audio

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

internal fun fakeFile(path: String, content: ByteArray) = AudioModelFile(
    path,
    content.size.toLong(),
    MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) },
)

internal val CONTENTS = mapOf(
    "model.onnx" to ByteArray(300_000) { (it % 251).toByte() },
    "data/dict" to "words".toByteArray(),
)

internal fun fakeSpec(real: AudioModelSpec) = real.copy(files = CONTENTS.map { (path, data) -> fakeFile(path, data) })

internal val FAKE_ASR = fakeSpec(AudioModels.PARAKEET)
internal val FAKE_TTS = fakeSpec(AudioModels.KOKORO)

/** Serves [CONTENTS] of every model; [answer] can replace a response by file name. */
internal class ModelServer : Dispatcher() {
    @Volatile var answer: (String) -> MockResponse? = { null }
    override fun dispatch(request: RecordedRequest): MockResponse {
        val name = CONTENTS.keys.first { request.path!!.endsWith("/$it") }
        return answer(name) ?: MockResponse().setBody(Buffer().write(CONTENTS.getValue(name)))
    }
}

internal fun installFiles(modelsDir: File, spec: AudioModelSpec) = CONTENTS.forEach { (path, data) ->
    File(modelsDir, "audio/${spec.folder}/$path").apply { parentFile!!.mkdirs() }.writeBytes(data)
}

internal class FakeAsr : AsrRuntime {
    @Volatile var loads = 0

    @Volatile var releases = 0

    @Volatile var rate = 0

    @Volatile var onLoad: () -> Unit = {}

    @Volatile var onTranscribe: (FloatArray) -> String = { "hello" }
    override val language = "en"
    override fun load(modelDir: File) {
        loads++
        onLoad()
    }

    override fun release() {
        releases++
    }

    override fun transcribe(samples: FloatArray, sampleRate: Int): String {
        rate = sampleRate
        return onTranscribe(samples)
    }
}

internal class FakeTts : TtsRuntime {
    @Volatile var onSynthesize: (String, String, Float, (FloatArray) -> Boolean) -> Unit =
        { _, _, _, emit -> if (emit(FloatArray(2400) { 0.5f })) emit(FloatArray(1200) { -0.5f }) }
    override val voices = listOf("af_heart", "bm_george")
    override val sampleRate = 24_000
    override fun load(modelDir: File) = Unit
    override fun release() = Unit
    override fun synthesize(text: String, voice: String, speed: Float, onSamples: (FloatArray) -> Boolean) = onSynthesize(text, voice, speed, onSamples)
}

internal fun fakeRegistry(
    modelsDir: File,
    baseUrl: String = "http://127.0.0.1:1/",
    asr: AsrRuntime = FakeAsr(),
    tts: TtsRuntime = FakeTts(),
    availableMemory: () -> Long = { Long.MAX_VALUE },
    unlessMoving: (() -> Unit) -> Unit? = { it() },
    queueTimeoutMs: Long = 10_000,
) = AudioRuntimeRegistry(
    storage = AudioModelStorage(OkHttpClient(), { baseUrl }) { modelsDir },
    asr = asr,
    tts = tts,
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    unlessMoving = unlessMoving,
    availableMemory = availableMemory,
    queueTimeoutMs = queueTimeoutMs,
    specs = listOf(FAKE_ASR, FAKE_TTS),
)

internal suspend fun AudioRuntimeRegistry.awaitState(id: String, state: AudioModelState): AudioModelStatus = withTimeout(10_000) { status(id).first { it.state == state } }
