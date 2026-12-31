package io.github.xororz.localdream.audio

import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.utils.TempCleaner
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioModelStorageTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val files = ModelServer()
    private val server = MockWebServer().apply { dispatcher = files }
    private val models by lazy { tmp.newFolder("models") }
    private val registry by lazy { fakeRegistry(models, server.url("/").toString()) }

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.shutdown()

    private fun leftovers() = File(models, "audio/.staging").walkTopDown().filter { it.isFile }.map { it.name }.toList()

    @Test
    fun downloadsBothModelsAndVerifiesThem() = runBlocking {
        for (spec in listOf(FAKE_ASR, FAKE_TTS)) {
            registry.download(spec.id)
            val status = registry.awaitState(spec.id, AudioModelState.DOWNLOADED)
            assertTrue(status.downloaded)
            CONTENTS.forEach { (path, data) ->
                assertArrayEquals(data, File(models, "audio/${spec.folder}/$path").readBytes())
            }
        }
        assertEquals(emptyList<String>(), leftovers())
        val path = server.takeRequest().path!!
        assertTrue(path, path.startsWith("/${FAKE_ASR.repository}/resolve/${FAKE_ASR.revision}/"))
    }

    @Test
    fun downloadDoesNotLoad() = runBlocking {
        val asr = FakeAsr()
        val registry = fakeRegistry(models, server.url("/").toString(), asr)
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertEquals(0, asr.loads)
        registry.delete("parakeet")
        registry.download("parakeet", thenLoad = true)
        registry.awaitState("parakeet", AudioModelState.LOADED)
        assertEquals(1, asr.loads)
    }

    @Test
    fun cancelLeavesNothingBehindEvenWhenTheServerStalls() = runBlocking {
        files.answer = { name ->
            // Half a file, then silence.
            if (name != "model.onnx") {
                null
            } else {
                MockResponse().setBody(Buffer().write(CONTENTS.getValue(name)))
                    .setSocketPolicy(SocketPolicy.STALL_SOCKET_AT_START)
            }
        }
        registry.download("parakeet")
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        assertEquals(AudioModelState.DOWNLOADING, registry.status("parakeet").value.state)
        registry.cancelDownload("parakeet")
        assertFalse(registry.awaitState("parakeet", AudioModelState.NOT_DOWNLOADED).downloaded)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun failedDownloadIsReportedAndRetrySkipsFinishedFiles() = runBlocking {
        files.answer = { if (it == "data/dict") MockResponse().setResponseCode(503) else null }
        registry.download("parakeet")
        val failed = registry.awaitState("parakeet", AudioModelState.ERROR)
        assertFalse(failed.downloaded)
        assertTrue(failed.error!!.contains("503"))
        assertEquals(listOf("model.onnx"), leftovers())

        files.answer = { null }
        val before = server.requestCount
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertEquals(1, server.requestCount - before)
    }

    @Test
    fun damagedFileNeverCountsAsDownloaded() = runBlocking {
        val damaged = CONTENTS.getValue("model.onnx").clone().also { it[7] = 99 }
        files.answer = { if (it == "model.onnx") MockResponse().setBody(Buffer().write(damaged)) else null }
        registry.download("parakeet")
        assertFalse(registry.awaitState("parakeet", AudioModelState.ERROR).downloaded)
        assertFalse(leftovers().any { it.startsWith("model.onnx") })
    }

    @Test
    fun tooLittleSpaceFailsBeforeAnythingIsFetched() = runBlocking {
        val storage = AudioModelStorage(okhttp3.OkHttpClient(), { server.url("/").toString() }, { 1000L }) { models }
        val error = runCatching { storage.download(FAKE_ASR) {} }.exceptionOrNull()
        assertTrue(error!!.message!!, error.message!!.startsWith("Not enough space"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun incompleteModelIsNotDownloaded() {
        installFiles(models, FAKE_ASR)
        registry.refresh()
        assertTrue(registry.status("parakeet").value.downloaded)
        File(models, "audio/${FAKE_ASR.folder}/data/dict").delete()
        registry.refresh()
        assertEquals(AudioModelState.NOT_DOWNLOADED, registry.status("parakeet").value.state)
    }

    @Test
    fun deletesOnlyTheUnloadedModel() = runBlocking {
        installFiles(models, FAKE_ASR)
        installFiles(models, FAKE_TTS)
        val image = File(models, "anythingv5/unet.bin").apply { parentFile!!.mkdirs() }.apply { writeText("x") }
        registry.load("parakeet").await()

        val refused = runCatching { registry.delete("parakeet") }.exceptionOrNull() as AudioException
        assertEquals(AudioError.MODEL_BUSY, refused.error)
        assertTrue(File(models, "audio/${FAKE_ASR.folder}/model.onnx").exists())

        registry.unload("parakeet").await()
        registry.delete("parakeet")
        assertFalse(File(models, "audio/${FAKE_ASR.folder}").exists())
        assertTrue(File(models, "audio/${FAKE_TTS.folder}/model.onnx").exists())
        assertTrue(image.exists())
    }

    @Test
    fun audioFolderIsNeitherCleanedUpNorOfferedToImports() {
        installFiles(models, FAKE_ASR)
        assertTrue(TempCleaner.isRecognizedModelEntry(File(models, "audio")))
        assertTrue(ModelRepository.isReservedModelId("audio"))
        assertTrue(ModelRepository.isReservedModelId("Audio", ignoreCase = true))
        assertFalse(ModelRepository.isReservedModelId("audio2"))
    }
}
