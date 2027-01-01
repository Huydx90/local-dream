package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.KtorAudioHostServer
import io.github.xororz.localdream.remote.SafeTensors
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhonemeRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val open = FakePhonemes(FAKE_PHONEMES)
    private val port = ServerSocket(0).use { it.localPort }
    private val client = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()
    private val log = CopyOnWriteArrayList<String>()
    private val registry by lazy {
        val models = tmp.newFolder("models")
        installFiles(models, FAKE_PHONEMES)
        installFiles(models, FAKE_ASR)
        fakeRegistry(
            models,
            phonemes = { if (it.id == open.id) open else FakePhonemes(it) },
            specs = listOf(FAKE_ASR, FAKE_TTS, FAKE_PHONEMES, FAKE_PHONEMES_2),
        )
    }
    private val server by lazy { KtorAudioHostServer(port, AudioHostApiHandler(registry)) { log += it } }

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.stop()

    private fun wav(samples: Int, rate: Int = 16_000, channels: Int = 1, sample: (Int) -> Int = { (it % 200) * 100 }): ByteArray {
        val size = samples * channels * 2
        val out = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
            .putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(size)
        repeat(samples) { i -> repeat(channels) { out.putShort(sample(i).toShort()) } }
        return out.array()
    }

    private fun post(file: ByteArray?, model: String? = "openpronounce-fp16", outputs: String? = null): Response {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
        file?.let { form.addFormDataPart("file", "utterance.wav", it.toRequestBody()) }
        model?.let { form.addFormDataPart("model", it) }
        outputs?.let { form.addFormDataPart("outputs", it) }
        if (file == null && model == null) form.addFormDataPart("x", "y")
        return client.newCall(
            Request.Builder().url("http://127.0.0.1:$port/v1/audio/phonemes").header("Origin", "https://engkid.example").post(form.build()).build(),
        ).execute()
    }

    private fun assertError(status: Int, code: String, message: String, response: Response) = response.use {
        val body = it.body!!.string()
        assertEquals(body, status, it.code)
        assertEquals("https://engkid.example", it.header("Access-Control-Allow-Origin"))
        val error = JSONObject(body).getJSONObject("error")
        assertEquals(code, error.getString("code"))
        assertTrue(error.getString("message"), message in error.getString("message"))
    }

    private class Answer(val header: JSONObject, val data: ByteBuffer) {
        fun shape(name: String) = header.getJSONObject(name).getJSONArray("shape").let { a -> List(a.length()) { a.getInt(it) } }
        fun offsets(name: String) = header.getJSONObject(name).getJSONArray("data_offsets").let { a -> List(a.length()) { a.getInt(it) } }
    }

    private fun Response.tensors(): Answer = use {
        val bytes = it.body!!.bytes()
        assertEquals(bytes.decodeToString().take(300), 200, it.code)
        assertEquals("application/octet-stream", it.header("Content-Type"))
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val size = buffer.getLong().toInt()
        assertEquals(0, size % 8)
        buffer.position(8 + size)
        Answer(JSONObject(String(bytes, 8, size)), buffer.slice().order(ByteOrder.LITTLE_ENDIAN))
    }

    @Test
    fun loadsTheModelOnTheFirstRequestAndSendsWhatIsAskedFor() {
        var heard = FloatArray(0)
        open.onRun = { heard = it }
        val answer = post(wav(32_000), outputs = "logits, hidden20").tensors()
        assertEquals(1, open.loads)
        // 2 s: (32000 - 400) / 320 + 1 frames.
        assertEquals(listOf(99, 392), answer.shape("logits"))
        assertEquals(listOf(99, 1024), answer.shape("hidden20"))
        assertEquals(listOf(0, 99 * 392 * 2), answer.offsets("logits"))
        assertEquals(listOf(99 * 392 * 2, 99 * (392 + 1024) * 2), answer.offsets("hidden20"))
        assertEquals("F16", answer.header.getJSONObject("logits").getString("dtype"))
        assertEquals(99 * (392 + 1024) * 2, answer.data.remaining())
        assertEquals(0x3C00.toShort(), answer.data.getShort(0))
        assertEquals(0x4000.toShort(), answer.data.getShort(99 * 392 * 2))
        val about = answer.header.getJSONObject("__metadata__")
        assertEquals("openpronounce-fp16", about.get("model"))
        assertEquals("cpu", about.get("backend"))
        assertTrue(about.get("inference_ms") is String)

        assertEquals(32_000, heard.size)
        assertEquals(0.0, heard.average(), 1e-4)
        assertEquals(1.0, heard.sumOf { it.toDouble() * it } / heard.size, 1e-3)

        // Only the logits if nothing is said, and no second load.
        assertEquals(listOf("logits"), post(wav(4_000)).tensors().header.keys().asSequence().filter { it != "__metadata__" }.toList())
        assertEquals(1, open.loads)
    }

    @Test
    fun refusesWithTheCodesAndCorsHeadersOfTheContract() {
        val ok = wav(16_000)
        assertError(400, "bad_audio", "16000 Hz", post(wav(44_100, rate = 44_100)))
        assertError(400, "bad_audio", "1 kênh", post(wav(16_000, channels = 2)))
        assertError(400, "bad_audio", "WAV", post("ID3 not a wav".toByteArray()))
        assertError(400, "bad_audio", "bản ghi", post(null))
        assertError(400, "audio_too_short", "0,25", post(wav(3_999)))
        assertError(413, "audio_too_long", "30 giây", post(wav(480_001)))
        assertError(400, "bad_output", "hidden21", post(ok, outputs = "logits,hidden21"))
        assertError(404, "model_not_found", "whisper", post(ok, model = "whisper"))
        assertError(404, "model_not_found", "", post(ok, model = null))
        // Known, but not downloaded; and a model of another kind.
        assertError(404, "model_not_found", "glosso-fp16", post(ok, model = "glosso-fp16"))
        assertError(404, "model_not_found", "parakeet", post(ok, model = "parakeet"))
        assertEquals(0, open.loads)

        open.maxSamples = 240_000
        post(wav(240_000)).tensors()
        assertError(413, "audio_too_long", "15 giây", post(wav(240_001)))
        open.value = Float.NaN
        assertError(500, "internal", "lỗi", post(ok))
        open.onRun = { error("/data/secret") }
        assertError(500, "internal", "lỗi", post(ok))
    }

    @Test
    fun queuesRequestsAndTurnsAwayTheFifth() {
        val started = CountDownLatch(1)
        val go = CountDownLatch(1)
        open.onLoad = {
            started.countDown()
            go.await(10, TimeUnit.SECONDS)
        }
        val codes = CopyOnWriteArrayList<Int>()
        val waiting = List(AudioRuntimeRegistry.MAX_PENDING) { thread { post(wav(8_000)).use { codes += it.code } } }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        // Each has its place as soon as its form was read; give the slowest time for that.
        var fifth = post(wav(8_000), outputs = "x").use { it.code }
        assertEquals(400, fifth)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (registry.pending("openpronounce-fp16") < AudioRuntimeRegistry.MAX_PENDING && System.nanoTime() < until) Thread.sleep(10)
        assertError(503, "busy", "bận", post(wav(8_000)))
        go.countDown()
        waiting.forEach { it.join() }
        fifth = post(wav(8_000)).use { it.code }
        assertEquals(List(5) { 200 }, codes + fifth)
        assertEquals(1, open.loads)
    }

    @Test
    fun listsTheDownloadedModelsAndAnswersAnyPreflight() {
        fun call(path: String, method: String) = client.newCall(
            Request.Builder().url("http://127.0.0.1:$port$path").header("Origin", "https://engkid.example")
                .header("Access-Control-Request-Headers", "x-anything")
                .header("Access-Control-Request-Private-Network", "true").method(method, null).build(),
        ).execute()
        val data = call("/v1/models", "GET").use { JSONObject(it.body!!.string()).getJSONArray("data") }
        assertEquals(listOf("parakeet", "openpronounce-fp16"), List(data.length()) { data.getJSONObject(it).getString("id") })
        for (path in listOf("/v1/audio/phonemes", "/v1/models", "/nowhere")) {
            call(path, "OPTIONS").use {
                assertEquals(204, it.code)
                assertEquals("https://engkid.example", it.header("Access-Control-Allow-Origin"))
                assertEquals("true", it.header("Access-Control-Allow-Private-Network"))
                assertTrue("x-anything" in it.header("Access-Control-Allow-Headers")!!)
                assertTrue("POST" in it.header("Access-Control-Allow-Methods")!!)
            }
        }
    }

    @Test
    fun keepsNothingOfARecording() {
        post(wav(8_000)).tensors()
        assertTrue(tmp.root.walk().none { it.extension == "wav" || it.name.startsWith("utterance") })
        assertFalse(log.any { "utterance" in it })
    }

    @Test
    fun writesHalfFloatsAsJavaDoes() {
        val java = java.lang.Float::class.java.getMethod("floatToFloat16", Float::class.javaPrimitiveType)
        fun check(f: Float) = assertEquals("$f", java.invoke(null, f), SafeTensors.toHalf(f))
        listOf(0f, -0f, 1f, -2.5f, 65504f, 5.96e-8f, 2.98e-8f, 2.99e-8f, 6.1e-5f, 6.097e-5f, 1e-40f, 1.00048828f, 1.00146484f).forEach(::check)
        val random = Random(1)
        repeat(200_000) {
            val f = Float.fromBits(random.nextInt())
            if (f.isFinite() && f in -SafeTensors.MAX_HALF..SafeTensors.MAX_HALF) check(f)
            check(random.nextDouble(-40.0, 40.0).toFloat())
        }
        assertEquals(0x7BFF.toShort(), SafeTensors.toHalf(1e9f))
    }
}
