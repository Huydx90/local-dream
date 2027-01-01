package io.github.xororz.localdream.audio

import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.utils.TempCleaner
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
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
    fun fetchesAFileFromAnAddressOfItsOwn() {
        val file = FAKE_PHONEMES.files.first()
        val elsewhere = file.copy(source = "https://example.com/releases/download/v1")
        assertEquals("http://phone/${FAKE_PHONEMES.repository}/resolve/${FAKE_PHONEMES.revision}/${file.path}", FAKE_PHONEMES.url("http://phone/", file))
        assertEquals("https://example.com/releases/download/v1/${file.path}", FAKE_PHONEMES.url("http://phone/", elsewhere))
        assertEquals("http://phone/a/b/resolve/c/${file.path}", FAKE_PHONEMES.url("http://phone/", file.copy(source = "a/b/resolve/c")))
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

    private fun half(name: String) = MockResponse().setBody(Buffer().write(CONTENTS.getValue(name)))
        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

    @Test
    fun goesOnFromWhereABrokenDownloadStopped() = runBlocking {
        files.answer = { if (it == "model.onnx") half(it) else null }
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.ERROR)
        val part = File(models, "audio/.staging/parakeet/model.onnx.part")
        val have = part.length().toInt()
        assertTrue("$have", have in 1 until CONTENTS.getValue("model.onnx").size)

        val whole = CONTENTS.getValue("model.onnx")
        files.answer = {
            if (it == "model.onnx") {
                MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $have-${whole.size - 1}/${whole.size}")
                    .setBody(Buffer().write(whole, have, whole.size - have))
            } else {
                null
            }
        }
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertTrue("bytes=$have-" in files.ranges)
        assertArrayEquals(whole, File(models, "audio/${FAKE_ASR.folder}/model.onnx").readBytes())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun startsAgainWhenTheServerIgnoresTheRange() = runBlocking {
        files.answer = { if (it == "model.onnx") half(it) else null }
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.ERROR)
        files.answer = { null }
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertArrayEquals(
            CONTENTS.getValue("model.onnx"),
            File(models, "audio/${FAKE_ASR.folder}/model.onnx").readBytes(),
        )
    }

    private fun npu(spec: AudioModelSpec = FAKE_NPU) = spec.copy(archive = spec.archive!!.copy(url = server.url("/npu.tar.bz2").toString()))

    @Test
    fun unpacksOnlyTheFilesItKnowsFromAnArchive() = runBlocking {
        val registry = fakeRegistry(models, specs = listOf(npu(), FAKE_ASR, FAKE_TTS))
        registry.download("parakeet")
        val status = registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertTrue(status.spec.npu)
        assertEquals(ARCHIVE_BYTES.size.toLong(), status.downloadedBytes)
        val all = models.walkTopDown().filter { it.isFile }.map { it.relativeTo(models).path }.toSet()
        assertEquals(CONTENTS.keys.map { "audio/asr/parakeet-npu/$it" }.toSet(), all)
        CONTENTS.forEach { (path, data) ->
            assertArrayEquals(data, File(models, "audio/asr/parakeet-npu/$path").readBytes())
        }
    }

    @Test
    fun refusesAnArchiveThatLacksAFileOrHoldsAnotherVersion() = runBlocking {
        val lacks = npu().let { it.copy(files = it.files + fakeFile("more.bin", ByteArray(3)).copy(packed = true)) }
        val other = npu().let { it.copy(files = it.files.drop(1) + it.files[0].copy(sha256 = "0".repeat(64))) }
        for (spec in listOf(lacks, other)) {
            val registry = fakeRegistry(models, specs = listOf(spec, FAKE_ASR, FAKE_TTS))
            registry.download("parakeet")
            assertFalse(registry.awaitState("parakeet", AudioModelState.ERROR).downloaded)
            assertFalse(File(models, "audio/asr/parakeet-npu").exists())
            registry.delete("parakeet")
        }
    }

    @Test
    fun fetchesOnlyWhatChangedSinceAnEarlierVersion() = runBlocking {
        // "model.onnx" is as before, "data/dict" comes from the repository now and "old.bin" is not needed any more.
        val spec = npu().let { spec -> spec.copy(files = spec.files.map { it.copy(packed = it.path == "model.onnx") }) }
        val dir = File(models, "audio/asr/parakeet-npu").apply { mkdirs() }
        File(dir, "model.onnx").writeBytes(CONTENTS.getValue("model.onnx"))
        File(dir, "old.bin").writeText("old")
        installFiles(models, FAKE_ASR)

        val registry = fakeRegistry(models, server.url("/").toString(), specs = listOf(spec, FAKE_ASR, FAKE_TTS))
        val before = registry.status("parakeet").value
        assertFalse(before.spec.npu)
        assertEquals(CONTENTS.getValue("data/dict").size.toLong(), before.upgradeBytes)
        registry.download("parakeet", upgrade = true)
        assertTrue(registry.awaitState("parakeet", AudioModelState.DOWNLOADED).spec.npu)
        assertEquals(1, server.requestCount)
        assertEquals(setOf("model.onnx", "dict"), dir.walkTopDown().filter { it.isFile }.map { it.name }.toSet())
    }

    @Test
    fun cancellingAnUpdateKeepsTheFilesThatWereThere() = runBlocking {
        val spec = npu().let { spec -> spec.copy(files = spec.files.map { it.copy(packed = it.path == "model.onnx") }) }
        val model = File(models, "audio/asr/parakeet-npu/model.onnx").apply { parentFile!!.mkdirs() }
        model.writeBytes(CONTENTS.getValue("model.onnx"))
        files.answer = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val registry = fakeRegistry(models, server.url("/").toString(), specs = listOf(spec, FAKE_ASR, FAKE_TTS))
        registry.download("parakeet")
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        registry.cancelDownload("parakeet")
        registry.awaitState("parakeet", AudioModelState.NOT_DOWNLOADED)
        assertTrue(model.exists())
    }

    private fun picked(name: String, data: ByteArray) = PickedFile(name, data.size.toLong()) { data.inputStream() }

    @Test
    fun importsPickedFilesWhateverTheirNamesWithoutTheNetwork() = runBlocking {
        registry.import("parakeet", CONTENTS.values.mapIndexed { i, data -> picked("x$i", data) } + picked("else", ByteArray(5)))
        val status = registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertTrue(status.downloaded)
        CONTENTS.forEach { (path, data) -> assertArrayEquals(data, File(models, "audio/${FAKE_ASR.folder}/$path").readBytes()) }
        assertEquals(0, server.requestCount)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun joinsThePartsOfASplitFileInTheOrderOfTheirNumbers() = runBlocking {
        val data = ByteArray(1100) { (it * 7).toByte() }
        val spec = FAKE_ASR.copy(files = listOf(fakeFile("model.bin", data)))
        val registry = fakeRegistry(models, specs = listOf(spec, FAKE_TTS))
        // part0 to part10, picked in the order of the alphabet.
        val parts = data.asList().chunked(100).mapIndexed { i, part -> picked("model.bin.part$i", part.toByteArray()) }
        registry.import("parakeet", parts.sortedBy { it.name })
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertArrayEquals(data, File(models, "audio/${spec.folder}/model.bin").readBytes())
    }

    @Test
    fun anImportThatLacksFilesIsCompletedByADownload() = runBlocking {
        registry.import("parakeet", listOf(picked("a", CONTENTS.getValue("model.onnx"))))
        val failed = registry.awaitState("parakeet", AudioModelState.ERROR)
        assertTrue(failed.error!!, "Still missing: data/dict" in failed.error!!)
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun aCancelledImportKeepsNothingOfIt() = runBlocking {
        var opened = false
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                opened = true
                Thread.sleep(5)
                return 1
            }
        }
        val big = fakeFile("z.bin", ByteArray(1_000_000))
        val spec = FAKE_ASR.copy(files = FAKE_ASR.files + big)
        val registry = fakeRegistry(models, specs = listOf(spec, FAKE_TTS))
        registry.import("parakeet", listOf(picked("a", CONTENTS.getValue("model.onnx")), PickedFile("z", big.size) { endless }))
        while (!opened) Thread.sleep(5)
        registry.cancelDownload("parakeet")
        registry.awaitState("parakeet", AudioModelState.NOT_DOWNLOADED)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun refusesPickedFilesOfAnotherModelOrVersion() = runBlocking {
        registry.import("parakeet", listOf(picked("model.onnx", ByteArray(6))))
        assertTrue("None of these" in registry.awaitState("parakeet", AudioModelState.ERROR).error!!)
        val damaged = CONTENTS.getValue("model.onnx").clone().also { it[7] = 99 }
        registry.import("parakeet", listOf(picked("model.onnx", damaged)))
        registry.status("parakeet").first { "not the version" in it.error.orEmpty() }
        assertFalse(registry.status("parakeet").value.downloaded)
        assertEquals(emptyList<String>(), leftovers())
        // Nor are they in the way of one that is there.
        installFiles(models, FAKE_ASR)
        registry.refresh()
        assertTrue(runCatching { registry.import("parakeet", emptyList()) }.exceptionOrNull() is AudioException)
    }

    @Test
    fun importTakesTheVariantThatTheFilesBelongTo() = runBlocking {
        val spec = npu()
        val cpu = FAKE_ASR.copy(files = listOf(fakeFile("cpu.onnx", ByteArray(77))))
        val registry = fakeRegistry(models, specs = listOf(spec, cpu, FAKE_TTS))
        registry.import("parakeet", listOf(picked("a", ByteArray(77))))
        val status = registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertFalse(status.spec.npu)
        assertTrue(status.canImport)
        registry.import("parakeet", listOf(picked("npu.tar.bz2", ARCHIVE_BYTES)))
        assertTrue(registry.status("parakeet").first { it.state == AudioModelState.DOWNLOADED && it.spec.npu }.downloaded)
    }

    /** Publishes "model.onnx" as parts only, and answers ranges like GitHub does. */
    private fun publishParts(parts: List<ByteArray>, answer: (String) -> MockResponse? = { null }) {
        files.answer = fun(name: String): MockResponse? {
            answer(name)?.let { return it }
            if (name == "model.onnx") return MockResponse().setResponseCode(404)
            val data = parts.getOrNull(name.substringAfter("model.onnx.part", "").toIntOrNull() ?: return null) ?: return null
            val (from, to) = files.ranges.last()?.removePrefix("bytes=")?.split("-") ?: return MockResponse().setBody(Buffer().write(data))
            val end = to.toIntOrNull() ?: data.lastIndex
            return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-$end/${data.size}")
                .setBody(Buffer().write(data, from.toInt(), end + 1 - from.toInt()))
        }
    }

    private val whole = CONTENTS.getValue("model.onnx")
    private val split = listOf(whole.copyOfRange(0, 140_000), whole.copyOfRange(140_000, 280_000), whole.copyOfRange(280_000, whole.size))
    private val installed get() = File(models, "audio/${FAKE_ASR.folder}/model.onnx")

    @Test
    fun downloadsAndJoinsAFileThatIsPublishedInParts() = runBlocking {
        publishParts(split)
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertArrayEquals(whole, installed.readBytes())
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun aMissingPartIsReportedBeforeAnythingIsFetched() = runBlocking {
        publishParts(split.take(2))
        registry.download("parakeet")
        val failed = registry.awaitState("parakeet", AudioModelState.ERROR)
        assertEquals("The server lacks model.onnx.part2", failed.error)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test
    fun goesOnWithinThePartWhereADownloadStopped() = runBlocking {
        publishParts(split)
        val part = File(models, "audio/.staging/parakeet/model.onnx.part").apply { parentFile!!.mkdirs() }
        part.writeBytes(whole.copyOfRange(0, 150_000))
        registry.download("parakeet")
        registry.awaitState("parakeet", AudioModelState.DOWNLOADED)
        assertArrayEquals(whole, installed.readBytes())
        assertTrue("bytes=10000-" in files.ranges)
        // The first part is there: only its size is asked for.
        assertEquals(listOf("bytes=150000-", "bytes=0-0", "bytes=0-0", "bytes=0-0", "bytes=10000-", null), files.ranges.take(6))
    }

    @Test
    fun refusesPartsOfAnotherVersion() = runBlocking {
        publishParts(listOf(split[0], split[1], ByteArray(split[2].size)))
        registry.download("parakeet")
        assertTrue("damaged" in registry.awaitState("parakeet", AudioModelState.ERROR).error!!)
        publishParts(listOf(whole, split[0]).map { it + 1 })
        registry.download("parakeet")
        assertTrue("not those" in registry.status("parakeet").first { "parts" in it.error.orEmpty() }.error!!)
        assertEquals(emptyList<String>(), leftovers())
    }
}
