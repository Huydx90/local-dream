package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.KtorAudioHostServer
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenAiAudioRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val asr = FakeAsr()
    private val tts = FakeTts()
    private val port = ServerSocket(0).use { it.localPort }
    private val client = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()
    private val registry by lazy {
        val models = tmp.newFolder("models")
        installFiles(models, FAKE_ASR)
        installFiles(models, FAKE_TTS)
        fakeRegistry(models, asr = asr, tts = tts)
    }
    private val server by lazy { KtorAudioHostServer(port, AudioHostApiHandler(registry)) }

    @Before
    fun start() {
        server.start()
        runBlocking {
            registry.load("parakeet").await()
            registry.load("kokoro").await()
        }
    }

    @After
    fun stop() = server.stop()

    private fun post(path: String, body: RequestBody): Response = client.newCall(Request.Builder().url("http://127.0.0.1:$port$path").post(body).build()).execute()

    private fun wav(seconds: Double, rate: Int = 16_000, channels: Int = 1, bits: Int = 16): ByteArray {
        val size = (seconds * rate).toInt() * channels * bits / 8
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * bits / 8)
            .putShort((channels * bits / 8).toShort()).putShort(bits.toShort())
            .put("data".toByteArray()).putInt(size).array()
    }

    private fun transcribe(file: ByteArray?, vararg fields: Pair<String, String>): Response {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
        // OpenAI's own client sends the fields after the file.
        file?.let { form.addFormDataPart("file", "a.wav", it.toRequestBody()) }
        fields.forEach { (name, value) -> form.addFormDataPart(name, value) }
        if (file == null && fields.isEmpty()) form.addFormDataPart("model", "parakeet")
        return post("/v1/audio/transcriptions", form.build())
    }

    private fun speak(json: String) = post("/v1/audio/speech", json.toRequestBody())

    private fun assertError(status: Int, code: String, param: String?, response: Response) = response.use {
        val body = it.body!!.string()
        assertEquals(body, status, it.code)
        val error = JSONObject(body).getJSONObject("error")
        assertEquals(code, error.getString("code"))
        assertEquals(param, if (error.isNull("param")) null else error.getString("param"))
        assertEquals(if (status >= 500) "server_error" else "invalid_request_error", error.getString("type"))
        assertTrue(error.getString("message").isNotEmpty())
    }

    @Test
    fun listsModelsTheOpenAiWay() {
        val json = client.newCall(Request.Builder().url("http://127.0.0.1:$port/v1/models").build()).execute()
            .use { JSONObject(it.body!!.string()) }
        assertEquals("list", json.getString("object"))
        val models = json.getJSONArray("data")
        assertEquals(listOf("parakeet", "kokoro"), List(models.length()) { models.getJSONObject(it).getString("id") })
        assertEquals("model", models.getJSONObject(0).getString("object"))
        // Unlike /models, nothing about downloads and memory.
        assertTrue(!models.getJSONObject(0).has("state"))
    }

    @Test
    fun transcribesInEveryFormat() {
        assertEquals("""{"text":"hello"}""", transcribe(wav(1.0), "model" to "parakeet").use { it.body!!.string() })
        assertEquals("hello", transcribe(wav(1.0), "response_format" to "text").use { it.body!!.string() })

        val texts = ArrayDeque(listOf("one", "two"))
        asr.onTranscribe = { texts.removeFirst() }
        val verbose = transcribe(
            wav(30.0),
            "response_format" to "verbose_json",
            "language" to "en",
            "temperature" to "0",
            "timestamp_granularities[]" to "segment",
        ).use { JSONObject(it.body!!.string()) }
        assertEquals("one two", verbose.getString("text"))
        assertEquals("english", verbose.getString("language"))
        assertEquals(30.0, verbose.getDouble("duration"), 0.001)
        val segments = verbose.getJSONArray("segments")
        assertEquals("two", segments.getJSONObject(1).getString("text"))
        assertEquals(segments.getJSONObject(0).getDouble("end"), segments.getJSONObject(1).getDouble("start"), 0.0)
        assertEquals(30.0, segments.getJSONObject(1).getDouble("end"), 0.001)
    }

    @Test
    fun takesTheWavFilesRecordersMake() {
        for ((rate, channels) in listOf(8_000 to 1, 24_000 to 1, 44_100 to 2, 48_000 to 2)) {
            var heard = 0
            asr.onTranscribe = {
                heard = it.size
                "ok"
            }
            assertEquals(200, transcribe(wav(1.0, rate, channels)).use { it.code })
            assertEquals(rate, asr.rate)
            assertEquals(rate, heard)
        }
    }

    @Test
    fun acceptsTheNamesEdgeGalleryUses() {
        assertEquals(200, transcribe(wav(1.0), "model" to "Parakeet TDT 0.6B ASR").use { it.code })
        assertEquals(200, speak("""{"model":"Kokoro 82M (TTS)","input":"Hi","voice":"af_heart"}""").use { it.code })
    }

    @Test
    fun refusesFormsItCannotUse() {
        val file = wav(1.0)
        assertError(400, "invalid_request", "file", transcribe(null))
        assertError(400, "invalid_audio", "file", transcribe("ID3 this is an mp3".toByteArray()))
        assertError(400, "invalid_audio", "file", transcribe(file.copyOf(20_000)))
        assertError(400, "invalid_audio", "file", transcribe(wav(1.0, bits = 8)))
        assertError(400, "invalid_audio", "file", transcribe(wav(1.0, rate = 96_000)))
        assertError(400, "invalid_audio", "file", transcribe(wav(0.0)))
        assertError(404, "model_not_found", "model", transcribe(file, "model" to "whisper-1"))
        assertError(404, "model_not_found", "model", transcribe(file, "model" to "kokoro"))
        assertError(400, "unsupported_language", "language", transcribe(file, "language" to "vi"))
        assertError(400, "invalid_language", "language", transcribe(file, "language" to "english"))
        assertError(400, "unsupported_response_format", "response_format", transcribe(file, "response_format" to "srt"))
        assertError(400, "invalid_request", null, post("/v1/audio/transcriptions", "{}".toRequestBody()))
        val broken = "--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a\"\r\n\r\nabc"
        val type = "multipart/form-data; boundary=x".toMediaType()
        // The parser lets a missing end pass; the file itself then is not whole.
        assertError(400, "invalid_audio", "file", post("/v1/audio/transcriptions", broken.toRequestBody(type)))
        assertError(400, "invalid_request", "file", post("/v1/audio/transcriptions", "garbage".toRequestBody(type)))
        // None of that hurt the queue.
        assertEquals(200, transcribe(file).use { it.code })
    }

    @Test
    fun answersEvenWhenTheUploadIsFarTooLarge() {
        assertError(413, "file_too_large", "file", transcribe(ByteArray(12 * 1024 * 1024 + 2)))
        assertError(413, "file_too_large", "file", transcribe(ByteArray(20 * 1024 * 1024)))
        val most = ByteArray(12 * 1024 * 1024).also { wav(1.0).copyInto(it, 0, 0, 44) }
        ByteBuffer.wrap(most).order(ByteOrder.LITTLE_ENDIAN).putInt(40, most.size - 44)
        assertEquals(200, transcribe(most).use { it.code })
    }

    @Test
    fun speaksWavAndPcm() {
        var asked: Any? = null
        val speech = tts.onSynthesize
        tts.onSynthesize = { text, voice, speed, emit ->
            asked = listOf(text, voice, speed)
            speech(text, voice, speed, emit)
        }
        val wav = speak("""{"model":"kokoro","input":"Hi","voice":"bm_george","speed":0.25}""")
        assertEquals("audio/wav", wav.header("Content-Type"))
        assertEquals(44 + 7200, wav.use { it.body!!.bytes().size })
        assertEquals(listOf("Hi", "bm_george", 0.25f), asked)

        val pcm = speak("""{"input":"Hi","response_format":"pcm"}""")
        assertEquals("audio/pcm", pcm.header("Content-Type"))
        assertEquals("24000", pcm.header("X-Sample-Rate"))
        assertEquals(7200, pcm.use { it.body!!.bytes().size })
    }

    @Test
    fun refusesSpeechItCannotGive() {
        val cases = listOf(
            Triple("""{"input":""}""", "invalid_input", "input"),
            Triple("""{"model":"kokoro"}""", "invalid_input", "input"),
            Triple("""{"input":"${"a".repeat(5000)}"}""", "input_too_long", "input"),
            Triple("""{"input":"Hi","voice":"alloy"}""", "voice_not_found", "voice"),
            Triple("""{"input":"Hi","speed":5}""", "invalid_speed", "speed"),
            Triple("""{"input":"Hi","response_format":"mp3"}""", "unsupported_response_format", "response_format"),
            Triple("""{"input":"Hi","stream_format":"sse"}""", "invalid_request", "stream_format"),
            Triple("nope", "invalid_request", null),
        )
        for ((body, code, param) in cases) assertError(400, code, param, speak(body))
        assertError(404, "model_not_found", "model", speak("""{"input":"Hi","model":"tts-1"}"""))
        val lost = client.newCall(Request.Builder().url("http://127.0.0.1:$port/v1/chat/completions").build())
        assertError(404, "not_found", null, lost.execute())
    }

    @Test
    fun saysThatTheModelIsNotLoaded() {
        runBlocking {
            registry.unload("parakeet").await()
            registry.unload("kokoro").await()
        }
        assertError(503, "asr_model_not_loaded", null, transcribe(wav(60.0)))
        assertError(503, "tts_model_not_loaded", null, speak("""{"input":"Hi"}"""))
    }

    /** Both APIs feed the same queue: the limit is on the engine, not on the route. */
    @Test
    fun sharesTheQueueWithTheNativeApi() {
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(1)
        tts.onSynthesize = { _, _, _, emit ->
            inside.countDown()
            gate.await(10, TimeUnit.SECONDS)
            emit(FloatArray(10))
        }
        val codes = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val waiting = List(4) {
            thread {
                val native = it % 2 == 0
                codes += post(
                    if (native) "/tts/synthesize" else "/v1/audio/speech",
                    (if (native) """{"text":"Hi"}""" else """{"input":"Hi"}""").toRequestBody(),
                ).use { response -> response.code }
            }
        }
        inside.await()
        Thread.sleep(300)
        val busy = speak("""{"input":"Hi"}""")
        assertNotNull(busy.header("Retry-After"))
        assertError(503, "tts_busy", null, busy)
        assertEquals(200, transcribe(wav(1.0)).use { it.code })
        gate.countDown()
        waiting.forEach { it.join() }
        assertEquals(listOf(200, 200, 200, 200), codes)
    }

    @Test
    fun uploadCutOffMidwayFreesItsPlace() {
        repeat(6) {
            Socket("127.0.0.1", port).use { socket ->
                socket.getOutputStream().apply {
                    write(
                        (
                            "POST /v1/audio/transcriptions HTTP/1.1\r\nHost: x\r\nContent-Length: 100000\r\n" +
                                "Content-Type: multipart/form-data; boundary=x\r\n\r\n--x\r\n" +
                                "Content-Disposition: form-data; name=\"file\"; filename=\"a\"\r\n\r\nabc"
                            ).toByteArray(),
                    )
                    flush()
                }
                Thread.sleep(50)
            }
        }
        Thread.sleep(300)
        assertEquals(200, transcribe(wav(1.0)).use { it.code })
    }
}
