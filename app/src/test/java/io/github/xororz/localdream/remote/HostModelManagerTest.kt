package io.github.xororz.localdream.remote

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.xororz.localdream.audio.AudioRuntimeRegistry
import io.github.xororz.localdream.data.DeviceLoad
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.RunStats
import io.github.xororz.localdream.data.UpscalerRepository
import io.github.xororz.localdream.service.ModelDownloadService
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The web page's server and model management, over a real socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HostModelManagerTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val port = ServerSocket(0).use { it.localPort }
    private val own = "http://127.0.0.1:$port"
    private val client = OkHttpClient()
    private val server = RemoteHostServer(
        port,
        object : RemoteHostServer.Handler {
            private val models = HostModelManager(app)
            override fun info() = JSONObject().put("app", "test")
            override fun models() = JSONObject()
            override fun select(body: JSONObject) = RemoteHostServer.Response(200, JSONObject())
            override fun status() = JSONObject()
            override fun stop(body: JSONObject) = JSONObject()
            override fun page() = "<p>é</p>".toByteArray()
            override fun manage(method: String, action: String, body: JSONObject) = models.handle(method, action, body)
        },
        canListen = { true },
    )

    @Before
    fun start() {
        // They keep the folders of the test before this one.
        listOf(ModelRepository::class.java, UpscalerRepository::class.java, AudioRuntimeRegistry::class.java, RunStats::class.java).forEach {
            it.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun call(path: String, body: String? = null, origin: String? = own, host: String? = null): Pair<Int, String> {
        val request = Request.Builder().url("$own$path")
        if (body != null) request.post(body.toRequestBody("application/json".toMediaType()))
        origin?.let { request.header("Origin", it) }
        host?.let { request.header("Host", it) }
        return client.newCall(request.build()).execute().use { it.code to it.body!!.string() }
    }

    private fun named(list: JSONArray, id: String) = (0 until list.length()).map { list.getJSONObject(it) }.first { it.getString("id") == id }

    private fun install(id: String, vararg files: String): File = File(Model.getModelsDir(app), id).apply {
        mkdirs()
        files.forEach { File(this, it).writeText("x") }
    }

    @Test
    fun servesThePage() {
        client.newCall(Request.Builder().url("$own/").build()).execute().use {
            assertEquals(200, it.code)
            assertEquals("text/html; charset=utf-8", it.header("Content-Type"))
            assertEquals("<p>é</p>", it.body!!.string())
        }
    }

    @Test
    fun onlyItsOwnPageMayManageModels() {
        val dir = install("mine", "finished")
        val delete = """{"kind":"image","id":"mine"}"""
        listOf("https://evil.example", "http://127.0.0.1:1", "null").forEach {
            assertEquals(it, 403, call("/manage/delete", delete, origin = it).first)
            assertEquals(it, 403, call("/manage/models", origin = it).first)
        }
        // A name that someone made point to this device.
        assertEquals(403, call("/manage/delete", delete, origin = "http://evil.example:$port", host = "evil.example:$port").first)
        assertTrue(dir.exists())
        // The rest stays open to other pages.
        assertEquals(200, call("/info", origin = "https://evil.example").first)
        assertEquals(200, call("/manage/status", origin = null).first)
    }

    @Test
    fun listsAndDeletesModels() {
        val dir = install("mine", "finished")
        val (code, text) = call("/manage/models")
        assertEquals(text, 200, code)
        val all = JSONObject(text)
        val mine = named(all.getJSONArray("image"), "mine")
        assertTrue(mine.getBoolean("custom") && mine.getBoolean("downloaded"))
        assertFalse(named(all.getJSONArray("image"), "anythingv5cpu").getBoolean("downloaded"))
        assertEquals(2, all.getJSONArray("upscaler").length())
        assertEquals("not_downloaded", all.getJSONArray("audio").getJSONObject(0).getString("state"))

        assertEquals(200, call("/manage/delete", """{"kind":"image","id":"mine"}""").first)
        assertFalse(dir.exists())
        assertEquals(404, call("/manage/delete", """{"kind":"image","id":"mine"}""").first)
    }

    @Test
    fun acceptsOnlyIdsItKnows() {
        val outside = File(app.filesDir, "keep").apply { writeText("x") }
        listOf("image", "upscaler", "audio").forEach { kind ->
            listOf("../keep", "", ".", "..", "audio").forEach { id ->
                listOf("delete", "download").forEach { action ->
                    val body = JSONObject().put("kind", kind).put("id", id).toString()
                    assertEquals("$action $body", 404, call("/manage/$action", body).first)
                }
            }
        }
        assertEquals(400, call("/manage/delete", """{"kind":"other","id":"x"}""").first)
        assertEquals(404, call("/manage/select", "{}").first)
        assertTrue(outside.exists())
    }

    @Test
    fun startsADownload() {
        assertEquals(200, call("/manage/download", """{"kind":"image","id":"anythingv5cpu"}""").first)
        val intent = shadowOf(app).nextStartedService
        assertEquals(ModelDownloadService.ACTION_START_DOWNLOAD, intent.action)
        assertEquals("anythingv5cpu", intent.getStringExtra(ModelDownloadService.EXTRA_MODEL_ID))

        install("upscaler_anime", Model.UPSCALER_FILE_NAME)
        call("/manage/models")
        val (code, text) = call("/manage/download", """{"kind":"upscaler","id":"upscaler_anime"}""")
        assertEquals(409, code)
        assertEquals("downloaded", JSONObject(text).getString("code"))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun saysWhereModelsComeFrom() {
        val all = JSONObject(call("/manage/models").second)
        val source = named(all.getJSONArray("image"), "anythingv5cpu").getJSONArray("sources").getJSONObject(0)
        assertEquals("xororz/sd-mnn", source.getString("repository"))
        assertEquals("AnythingV5.zip", source.getJSONArray("files").getString(0))
        assertEquals("hexgrad", all.getJSONObject("audio_info").getJSONObject("kokoro").getString("developer"))
    }

    @Test
    fun recordsRunsForTheCharts() {
        fun run(id: String, ms: Int, steps: Int) = call("/manage/run", """{"kind":"image","id":"$id","ms":$ms,"steps":$steps,"step_ms":600}""").first
        assertEquals(404, run("no-such-model", 5000, 8))
        assertEquals(400, run("anythingv5cpu", -1, 8))
        assertEquals(400, run("anythingv5cpu", 5000, 0))
        assertEquals(200, run("anythingv5cpu", 5000, 8))
        DeviceLoad.sample(app)
        var stats = JSONObject()
        for (i in 1..50) {
            stats = JSONObject(call("/manage/stats").second)
            if (stats.getJSONArray("runs").length() > 0) break
            Thread.sleep(20)
        }
        val run = stats.getJSONArray("runs").getJSONObject(0)
        assertEquals("image", run.getString("type"))
        assertEquals(600, run.getInt("step_ms"))
        assertTrue(stats.getJSONArray("samples").getJSONObject(0).has("free"))
    }

    @Test
    fun idleConnectionsOfABrowserDoNotHoldUpOthers() {
        val idle = List(3) { Socket("127.0.0.1", port) }
        val start = System.nanoTime()
        assertEquals(200, call("/info").first)
        assertTrue(System.nanoTime() - start < 3_000_000_000)
        idle.forEach { it.close() }
    }
}
