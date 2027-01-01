package io.github.xororz.localdream.audio

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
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
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream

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
internal val FAKE_PHONEMES = fakeSpec(AudioModels.OPENPRONOUNCE)
internal val FAKE_PHONEMES_2 = fakeSpec(AudioModels.GLOSSO)

/** The NPU variant, in an archive that also holds a file nobody asked for. */
internal val ARCHIVE_BYTES = tarBz2(CONTENTS.mapKeys { "root/${it.key}" } + mapOf("../evil" to "x".toByteArray()))
internal val FAKE_NPU = fakeSpec(AudioModels.PARAKEET_NPU_SM8750).let { spec ->
    val file = fakeFile("a", ARCHIVE_BYTES)
    spec.copy(files = spec.files.map { it.copy(packed = true) }, archive = AudioModelArchive("set by the test", file.size, file.sha256, "root"))
}

internal fun tarBz2(entries: Map<String, ByteArray>): ByteArray {
    val bytes = ByteArrayOutputStream()
    TarArchiveOutputStream(BZip2CompressorOutputStream(bytes)).use { tar ->
        entries.forEach { (name, data) ->
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = data.size.toLong() })
            tar.write(data)
            tar.closeArchiveEntry()
        }
    }
    return bytes.toByteArray()
}

/** Serves [CONTENTS] of every model; [answer] can replace a response by file name. */
internal class ModelServer : Dispatcher() {
    @Volatile var answer: (String) -> MockResponse? = { null }
    val ranges = CopyOnWriteArrayList<String?>()
    override fun dispatch(request: RecordedRequest): MockResponse {
        ranges += request.getHeader("Range")
        if (request.path == "/npu.tar.bz2") {
            return answer("npu.tar.bz2") ?: MockResponse().setBody(Buffer().write(ARCHIVE_BYTES))
        }
        val name = CONTENTS.keys.firstOrNull { request.path!!.endsWith("/$it") } ?: request.path!!.substringAfterLast('/')
        answer(name)?.let { return it }
        return CONTENTS[name]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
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

    @Volatile var onLoadDir: (File) -> Unit = {}
    override fun load(modelDir: File) {
        loads++
        onLoadDir(modelDir)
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

/** Answers with the number of the output, and remembers what it was given. */
internal class FakePhonemes(private val spec: AudioModelSpec) : PhonemeRuntime {
    val id = spec.id

    @Volatile var loads = 0

    @Volatile var onLoad: () -> Unit = {}

    @Volatile var onRun: (FloatArray) -> Unit = {}

    @Volatile var value: Float? = null
    override var onNpu = false
    override var maxSamples = PhonemeAudio.MAX_SAMPLES
    override fun load(modelDir: File) {
        loads++
        onLoad()
    }

    override fun release() = Unit
    override fun run(samples: FloatArray, outputs: List<String>): List<FloatArray> {
        onRun(samples)
        return outputs.mapIndexed { i, name ->
            FloatArray(PhonemeAudio.frames(samples.size) * spec.outputs.getValue(name)) { value ?: (i + 1f) }
        }
    }
}

internal fun fakeRegistry(
    modelsDir: File,
    baseUrl: String = "http://127.0.0.1:1/",
    asr: AsrRuntime = FakeAsr(),
    tts: TtsRuntime = FakeTts(),
    phonemes: (AudioModelSpec) -> PhonemeRuntime = ::FakePhonemes,
    availableMemory: () -> Long = { Long.MAX_VALUE },
    unlessMoving: (() -> Unit) -> Unit? = { it() },
    queueTimeoutMs: Long = 10_000,
    npuGuard: NpuGuard? = null,
    specs: List<AudioModelSpec> = listOf(FAKE_ASR, FAKE_TTS),
) = AudioRuntimeRegistry(
    storage = AudioModelStorage(OkHttpClient(), { baseUrl }) { modelsDir },
    asr = asr,
    tts = tts,
    phonemes = phonemes,
    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    unlessMoving = unlessMoving,
    availableMemory = availableMemory,
    queueTimeoutMs = queueTimeoutMs,
    npuGuard = npuGuard,
    specs = specs,
)

internal suspend fun AudioRuntimeRegistry.awaitState(id: String, state: AudioModelState): AudioModelStatus = withTimeout(10_000) { status(id).first { it.state == state } }
