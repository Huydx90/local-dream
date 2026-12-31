package io.github.xororz.localdream.audio

import io.github.xororz.localdream.remote.KtorAudioHostServer
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Talks to the real server over a real socket; only the engines are fakes. */
class KtorAudioHostServerTest {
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
    fun start() = server.start()

    @After
    fun stop() = server.stop()

    private fun loadAll() = runBlocking {
        registry.load("parakeet").await()
        registry.load("kokoro").await()
    }

    private fun send(
        method: String,
        path: String,
        body: RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
    ): Response = client.newCall(
        Request.Builder().url("http://127.0.0.1:$port$path")
            .method(method, body ?: if (method == "POST") ByteArray(0).toRequestBody() else null)
            .apply { headers.forEach { (name, value) -> header(name, value) } }
            .build(),
    ).execute()

    private val pcm = mapOf("X-Audio-Format" to "pcm_f32le", "X-Sample-Rate" to "16000", "X-Channels" to "1")

    private fun audio(seconds: Double) = ByteBuffer.allocate((seconds * 16_000).toInt() * 4)
        .order(ByteOrder.LITTLE_ENDIAN).apply { while (hasRemaining()) putFloat(0.1f) }.array()
        .toRequestBody("application/octet-stream".toMediaType())

    private fun speech(text: String = "Hello.", extra: String = "") =
        """{"text":"$text"$extra}""".toRequestBody("application/json".toMediaType())

    private fun Response.json() = use { JSONObject(it.body!!.string()) }

    private fun assertError(status: Int, error: String, response: Response) {
        assertEquals(status, response.code)
        val json = response.json()
        assertEquals(error, json.getString("error"))
        assertTrue(json.getString("message").isNotEmpty())
        assertEquals(setOf("error", "message"), json.keys().asSequence().toSet())
    }

    @Test
    fun reportsHealthWithoutModels() {
        val json = send("GET", "/health").json()
        assertEquals(
            mapOf("status" to "ok", "service" to "local-dream-audio", "version" to "1.0"),
            json.keys().asSequence().associateWith { json.getString(it) },
        )
    }

    @Test
    fun listsModelsAndControlsThem() {
        fun model(at: Int) = send("GET", "/models").json().getJSONArray("models").getJSONObject(at)
        assertEquals("parakeet", model(0).getString("id"))
        assertEquals("asr", model(0).getString("type"))
        assertEquals("downloaded", model(0).getString("state"))
        assertFalse(model(0).getBoolean("loaded"))

        assertEquals("loaded", send("POST", "/models/parakeet/load").json().getString("state"))
        assertTrue(model(0).getBoolean("loaded"))
        assertFalse(model(1).getBoolean("loaded"))
        assertEquals("downloaded", send("POST", "/models/parakeet/unload").json().getString("state"))

        // Already there: nothing to fetch.
        val download = send("POST", "/models/kokoro/download")
        assertEquals(202, download.code)
        assertTrue(download.json().getBoolean("downloaded"))
        assertError(404, "MODEL_NOT_FOUND", send("POST", "/models/..%2Fsecret/load"))
        assertError(404, "INVALID_REQUEST", send("GET", "/nothing"))
    }

    @Test
    fun transcribes() {
        loadAll()
        val json = send("POST", "/asr/transcribe", audio(3.2), pcm).json()
        assertEquals("hello", json.getString("text"))
        assertEquals("en", json.getString("language"))
        assertEquals(3.2, json.getDouble("duration"), 0.001)
    }

    @Test
    fun streamsTranscriptAsEvents() {
        loadAll()
        val texts = ArrayDeque(listOf("one", "two"))
        asr.onTranscribe = { texts.removeFirst() }
        val response = send("POST", "/asr/stream", audio(30.0), pcm)
        assertTrue(response.header("Content-Type")!!.startsWith("text/event-stream"))
        val events = response.use { it.body!!.string() }.trim().split("\n\n").map { event ->
            val (name, data) = event.split("\n")
            name to JSONObject(data.removePrefix("data: ")).getString("text")
        }
        assertEquals(
            listOf("event: partial" to "one", "event: partial" to "one two", "event: final" to "one two"),
            events,
        )
    }

    @Test
    fun streamFailingMidwayEndsWithAnErrorEvent() {
        loadAll()
        var calls = 0
        asr.onTranscribe = { if (calls++ == 0) "one" else error("secret") }
        val body = send("POST", "/asr/stream", audio(30.0), pcm).use { it.body!!.string() }
        assertTrue(body, body.contains("event: error\ndata: ") && body.contains("INFERENCE_ERROR"))
        assertFalse(body.contains("secret"))
        // Failing before the first event is an ordinary error.
        assertError(500, "INFERENCE_ERROR", send("POST", "/asr/stream", audio(1.0), pcm))
    }

    @Test
    fun speaksAsWav() {
        loadAll()
        var asked: Any? = null
        val speak = tts.onSynthesize
        tts.onSynthesize = { text, voice, speed, emit ->
            asked = listOf(text, voice, speed)
            speak(text, voice, speed, emit)
        }
        val response = send("POST", "/tts/synthesize", speech("Hi 🎉 there", ""","voice":"default","speed":1.5"""))
        assertEquals("audio/wav", response.header("Content-Type"))
        val wav = response.use { it.body!!.bytes() }
        assertEquals(44 + 3600 * 2, wav.size)
        assertEquals(listOf("Hi  there", "af_heart", 1.5f), asked)
    }

    @Test
    fun streamsSpeechBeforeItIsFinished() {
        loadAll()
        val heard = CountDownLatch(1)
        tts.onSynthesize = { _, _, _, emit ->
            emit(FloatArray(100))
            // Goes on only once the client has the first part in hand.
            assertTrue(heard.await(5, TimeUnit.SECONDS))
            emit(FloatArray(50))
        }
        send("POST", "/tts/stream", speech()).use { response ->
            assertEquals("pcm_s16le", response.header("X-Audio-Format"))
            assertEquals("24000", response.header("X-Sample-Rate"))
            val source = response.body!!.source()
            source.skip(200)
            heard.countDown()
            assertEquals(100, source.readByteArray().size)
        }
    }

    @Test
    fun transcribesAndSpeaksInParallel() {
        loadAll()
        val both = CyclicBarrier(2)
        asr.onTranscribe = {
            both.await(5, TimeUnit.SECONDS)
            "hello"
        }
        val speak = tts.onSynthesize
        tts.onSynthesize = { text, voice, speed, emit ->
            both.await(5, TimeUnit.SECONDS)
            speak(text, voice, speed, emit)
        }
        var spoken = 0
        val speaking = thread { spoken = send("POST", "/tts/synthesize", speech()).use { it.code } }
        assertEquals("hello", send("POST", "/asr/transcribe", audio(1.0), pcm).json().getString("text"))
        speaking.join()
        assertEquals(200, spoken)
    }

    @Test
    fun refusesModelsThatAreNotLoaded() {
        assertError(409, "MODEL_NOT_LOADED", send("POST", "/asr/transcribe", audio(1.0), pcm))
        assertError(409, "MODEL_NOT_LOADED", send("POST", "/asr/stream", audio(1.0), pcm))
        assertError(409, "MODEL_NOT_LOADED", send("POST", "/tts/synthesize", speech()))
        assertError(409, "MODEL_NOT_LOADED", send("POST", "/tts/stream", speech()))
    }

    @Test
    fun refusesAudioItWasNotToldTheFormatOf() {
        loadAll()
        for (name in pcm.keys) {
            assertError(400, "INVALID_REQUEST", send("POST", "/asr/transcribe", audio(1.0), pcm - name))
        }
        val others = mapOf("X-Audio-Format" to "pcm_s16le", "X-Sample-Rate" to "44100", "X-Channels" to "2")
        for (other in others) {
            assertError(400, "INVALID_REQUEST", send("POST", "/asr/transcribe", audio(1.0), pcm + other.toPair()))
        }
        assertError(400, "INVALID_REQUEST", send("POST", "/asr/transcribe", audio(0.0), pcm))
        assertError(400, "INVALID_REQUEST", send("POST", "/asr/transcribe", audio(0.05), pcm))
    }

    @Test
    fun refusesSpeechRequestsThatMakeNoSense() {
        loadAll()
        val bad = listOf(
            "not json".toRequestBody(),
            "{}".toRequestBody(),
            """{"text":5}""".toRequestBody(),
            speech("  🎉 "),
            speech("a".repeat(5000)),
            speech(extra = ""","voice":"../x""""),
            speech(extra = ""","speed":9"""),
            speech(extra = ""","speed":"fast""""),
        )
        for (body in bad) assertError(400, "INVALID_REQUEST", send("POST", "/tts/synthesize", body))
    }

    @Test
    fun refusesOversizedBodies() {
        loadAll()
        // The connection is closed on purpose, and may be reset while still sending.
        fun chunked(size: Int) = object : RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) {
                val block = ByteArray(8192)
                repeat(size / block.size) { sink.write(block) }
            }
        }
        val limit = 12 * 1024 * 1024
        for (body in listOf(ByteArray(limit + 4).toRequestBody(), chunked(limit + 8192))) {
            assertError(413, "PAYLOAD_TOO_LARGE", send("POST", "/asr/transcribe", body, pcm))
        }
        for (body in listOf(ByteArray(65 * 1024).toRequestBody(), chunked(72 * 1024))) {
            assertError(413, "PAYLOAD_TOO_LARGE", send("POST", "/tts/synthesize", body))
        }
        // Exactly the limit is fine.
        assertEquals(200, send("POST", "/asr/transcribe", ByteArray(limit).toRequestBody(), pcm).use { it.code })
        assertEquals(200, send("POST", "/asr/transcribe", chunked(limit), pcm).use { it.code })
    }

    @Test
    fun stopsWorkingWhenTheClientLeaves() {
        loadAll()
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        tts.onSynthesize = { _, _, _, emit ->
            while (emit(FloatArray(10))) {
                started.countDown()
                Thread.sleep(5)
            }
            stopped.countDown()
        }
        val call = client.newCall(
            Request.Builder().url("http://127.0.0.1:$port/tts/synthesize").post(speech()).build(),
        )
        thread { runCatching { call.execute() } }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        call.cancel()
        assertTrue("the engine kept working", stopped.await(5, TimeUnit.SECONDS))
        tts.onSynthesize = { _, _, _, emit -> emit(FloatArray(10)) }
        assertEquals(200, send("POST", "/tts/synthesize", speech()).use { it.code })
    }

    @Test
    fun saysWhenToComeBack() {
        loadAll()
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(1)
        asr.onTranscribe = {
            inside.countDown()
            gate.await(10, TimeUnit.SECONDS)
            "ok"
        }
        val codes = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val waiting = List(AudioRuntimeRegistry.MAX_PENDING) {
            thread { codes += send("POST", "/asr/transcribe", audio(1.0), pcm).use { it.code } }
        }
        inside.await()
        // Gives the other three time to get in, and shows that speech does not wait for them.
        repeat(20) {
            assertEquals("TTS must not wait for ASR", 200, send("POST", "/tts/synthesize", speech()).use { it.code })
            Thread.sleep(10)
        }
        val refused = send("POST", "/asr/transcribe", audio(1.0), pcm)
        assertNotNull(refused.header("Retry-After"))
        assertError(409, "MODEL_BUSY", refused)
        gate.countDown()
        waiting.forEach { it.join() }
        assertEquals(listOf(200, 200, 200, 200), codes)
    }

    @Test
    fun answersBrowserPreflights() {
        val response = send(
            "OPTIONS",
            "/asr/transcribe",
            headers = mapOf(
                "Origin" to "http://192.168.1.5:3000",
                "Access-Control-Request-Method" to "POST",
                "Access-Control-Request-Headers" to "x-audio-format, x-sample-rate, x-custom",
                "Access-Control-Request-Private-Network" to "true",
            ),
        )
        assertEquals(204, response.code)
        assertEquals("http://192.168.1.5:3000", response.header("Access-Control-Allow-Origin"))
        assertEquals("true", response.header("Access-Control-Allow-Private-Network"))
        assertTrue(response.header("Access-Control-Allow-Headers")!!.contains("X-Audio-Format"))
        assertTrue(response.header("Access-Control-Allow-Headers")!!.contains("x-custom"))
        // Errors need the headers too, or a page cannot read them.
        assertEquals("*", send("GET", "/nothing").header("Access-Control-Allow-Origin"))
    }

    @Test
    fun restartsOnTheSamePortAndKeepsTheModels() {
        loadAll()
        repeat(3) {
            server.stop()
            assertTrue(runCatching { send("GET", "/health").close() }.isFailure)
            server.start()
            assertEquals(200, send("GET", "/health").use { it.code })
        }
        assertEquals("hello", send("POST", "/asr/transcribe", audio(1.0), pcm).json().getString("text"))
        assertEquals(1, asr.loads)
    }

    @Test
    fun startFailsCleanlyWhenThePortIsTaken() {
        val second = KtorAudioHostServer(port, AudioHostApiHandler(registry))
        assertTrue(runCatching { second.start() }.isFailure)
        second.stop()
        assertEquals(200, send("GET", "/health").use { it.code })
    }
}
