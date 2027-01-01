package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.KtorAudioHostServer
import java.io.File
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the real engines and the real models. Needs 800 MB of downloads, so it
 * is skipped unless LOCALDREAM_AUDIO_MODELS names a models directory that has
 * them under audio/ and app/src/test/jniLibs has sherpa-onnx's JNI
 * libraries for this computer (docs/AUDIO_API.md).
 */
class AudioNativeTest {
    private val models = System.getenv("LOCALDREAM_AUDIO_MODELS")?.let(::File)
    private val port = ServerSocket(0).use { it.localPort }
    private val client = OkHttpClient.Builder().readTimeout(120, TimeUnit.SECONDS).build()

    private fun post(path: String, body: ByteArray, headers: Map<String, String> = emptyMap()): ByteArray = client.newCall(
        Request.Builder().url("http://127.0.0.1:$port$path").post(body.toRequestBody())
            .apply { headers.forEach { (name, value) -> header(name, value) } }.build(),
    ).execute().use {
        val bytes = it.body!!.bytes()
        assertEquals(bytes.decodeToString().take(200), 200, it.code)
        bytes
    }

    /** 24 kHz 16-bit WAV to 16 kHz float32. */
    private fun forAsr(wav: ByteArray): ByteArray {
        val samples = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val out = ByteBuffer.allocate(samples.remaining() * 2 / 3 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples.remaining() * 2 / 3) {
            val at = i * 1.5
            val left = samples.get(at.toInt())
            val right = samples.get(minOf(at.toInt() + 1, samples.remaining() - 1))
            out.putFloat(((left + (right - left) * (at - at.toInt())) / 32768).toFloat())
        }
        return out.array()
    }

    /** The reference, made in Python with the published models, is next to them: see docs/AUDIO_API.md. */
    @Test
    fun givesTheNumbersOfTheOriginalPhonemeModels() {
        for (spec in listOf(AudioModels.OPENPRONOUNCE, AudioModels.GLOSSO)) {
            val reference = models?.let { File(it, "reference/${spec.id}") }
            assumeTrue(reference?.exists() == true)
            val samples = PhonemeAudio.normalize(floats(File(reference, "samples.f32")))
            val runtime = Wav2Vec2Runtime(spec)
            runtime.load(File(models, "audio/${spec.folder}"))
            try {
                val outputs = spec.outputs.keys.toList()
                val start = System.nanoTime()
                val results = runtime.run(samples, outputs)
                println("${spec.id}: ${samples.size / 16_000.0} s of sound in ${(System.nanoTime() - start) / 1_000_000} ms")
                outputs.zip(results).forEach { (name, values) ->
                    assertEquals(PhonemeAudio.frames(samples.size) * spec.outputs.getValue(name), values.size)
                    assertArrayEquals(name, floats(File(reference, "$name.f32")), values, 0.01f)
                }
            } finally {
                runtime.release()
            }
        }
    }

    private fun floats(file: File): FloatArray = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        .let { buffer -> FloatArray(buffer.remaining()).also { buffer.get(it) } }

    @Test
    fun speaksAndUnderstandsItselfWithBothEnginesAtOnce() {
        assumeTrue(models != null)
        val timings = java.util.Collections.synchronizedList(mutableListOf<String>())
        val registry = AudioRuntimeRegistry(
            AudioModelStorage(OkHttpClient(), { "http://127.0.0.1:1" }) { models!! },
            ParakeetRuntime(),
            KokoroRuntime(),
            { Wav2Vec2Runtime(it) },
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            log = { timings += it },
        )
        val server = KtorAudioHostServer(port, AudioHostApiHandler(registry))
        server.start()
        try {
            listOf("parakeet", "kokoro").map { thread { post("/models/$it/load", ByteArray(0)) } }.forEach { it.join() }
            val pcm = mapOf("X-Audio-Format" to "pcm_f32le", "X-Sample-Rate" to "16000", "X-Channels" to "1")
            val say = """{"text":"The princess slept for a hundred years. Then a prince came to the castle."}"""
            val recording = forAsr(post("/tts/synthesize", say.toByteArray()))

            // Alone, then while the other engine is busy.
            val transcript = JSONObject(post("/asr/transcribe", recording, pcm).decodeToString())
            var speaking = true
            val speech = thread {
                post("/tts/synthesize", say.toByteArray())
                speaking = false
            }
            Thread.sleep(200)
            val parallel = JSONObject(post("/asr/transcribe", recording, pcm).decodeToString())
            assertTrue("the transcription waited for the speech", speaking)
            speech.join()

            for (json in listOf(transcript, parallel)) {
                val heard = json.getString("text").lowercase()
                for (word in listOf("princess", "hundred years", "prince", "castle")) assertTrue(heard, word in heard)
            }
            // Leaving early stops the engine after the sentence it is on.
            var parts = 0
            runBlocking { registry.load("kokoro").await() }
            val kokoro = KokoroRuntime().apply { load(File(models, "audio/tts/kokoro")) }
            kokoro.synthesize("One. Two. Three. Four.", "bm_george", 1f) {
                parts++
                false
            }
            kokoro.release()
            assertEquals(1, parts)
            runBlocking {
                registry.unload("parakeet").await()
                registry.unload("kokoro").await()
            }
        } finally {
            server.stop()
            println(timings.joinToString("\n"))
        }
    }
}
