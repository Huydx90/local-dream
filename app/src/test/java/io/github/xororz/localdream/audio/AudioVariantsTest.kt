package io.github.xororz.localdream.audio

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** One model in an NPU and a CPU variant. */
class AudioVariantsTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val models by lazy { tmp.newFolder("models") }
    private val guardFile by lazy { File(tmp.root, "starting") }
    private val used = mutableListOf<String>()
    private var npuWorks = true
    private val asr = FakeAsr().apply {
        onLoadDir = { dir ->
            used += dir.name
            if (!npuWorks && dir.name.endsWith("-npu")) error("no DSP")
        }
    }

    private fun registry(memory: Long = Long.MAX_VALUE, version: Int = 1) = fakeRegistry(
        models,
        asr = asr,
        availableMemory = { memory },
        npuGuard = NpuGuard(guardFile, version),
        specs = listOf(FAKE_NPU, FAKE_ASR, FAKE_TTS),
    )

    private fun AudioRuntimeRegistry.now() = status("parakeet").value

    private fun loadError(registry: AudioRuntimeRegistry) = runBlocking {
        runCatching { registry.load("parakeet").await() }.exceptionOrNull() as AudioException
    }

    @Test
    fun offersOneModelAndTheNpuVariantFirst() {
        val registry = registry()
        assertEquals(listOf("parakeet", "kokoro"), registry.specs.map { it.id })
        assertTrue(registry.now().spec.npu)
        assertTrue(registry.now().canDownload)
    }

    @Test
    fun usesTheCpuVariantThatIsThereAndOffersTheOther() = runBlocking {
        installFiles(models, FAKE_ASR)
        val registry = registry()
        assertFalse(registry.now().spec.npu)
        assertTrue(registry.now().canUpgrade)
        assertEquals(FAKE_NPU, registry.now().upgrade)
        // A client that asks for a download has what it wants.
        registry.download("parakeet")
        assertEquals(AudioModelState.DOWNLOADED, registry.now().state)
        registry.load("parakeet").await()
        assertEquals(listOf("parakeet"), used)
    }

    @Test
    fun usesTheNpuVariantWhenBothAreThere() = runBlocking {
        installFiles(models, FAKE_ASR)
        installFiles(models, FAKE_NPU)
        val registry = registry()
        registry.load("parakeet").await()
        assertEquals(listOf("parakeet-npu"), used)
        assertTrue(registry.now().spec.npu)
        assertNull(registry.now().upgrade)
        assertFalse(guardFile.exists())
        registry.unload("parakeet").await()
        registry.delete("parakeet")
        assertFalse(File(models, "audio/asr/parakeet").exists())
        assertFalse(File(models, "audio/asr/parakeet-npu").exists())
    }

    @Test
    fun fallsBackToTheCpuVariant() = runBlocking {
        installFiles(models, FAKE_ASR)
        installFiles(models, FAKE_NPU)
        npuWorks = false
        val registry = registry()
        registry.load("parakeet").await()
        assertEquals(listOf("parakeet-npu", "parakeet"), used)
        assertEquals(AudioModelState.LOADED, registry.now().state)
        assertFalse(registry.now().spec.npu)
        // Not tried again, nor offered.
        registry.unload("parakeet").await()
        registry.load("parakeet").await()
        assertEquals("parakeet", used.last())
        assertEquals(3, used.size)
        assertNull(registry.now().upgrade)
    }

    @Test
    fun offersTheCpuVariantIfTheNpuDoesNotWork() {
        installFiles(models, FAKE_NPU)
        npuWorks = false
        val registry = registry()
        assertEquals(AudioError.SERVICE_UNAVAILABLE, loadError(registry).error)
        val now = registry.now()
        assertEquals(AudioModelState.ERROR, now.state)
        assertTrue(now.error!!, now.error.contains("CPU version"))
        assertFalse(now.spec.npu)
        assertTrue(now.canDownload)
    }

    @Test
    fun tooLittleMemoryDoesNotRuleOutTheNpu() {
        installFiles(models, FAKE_NPU)
        val registry = registry(memory = 1)
        assertTrue(loadError(registry).message.contains("memory"))
        assertTrue(registry.now().spec.npu)
        assertTrue(registry.now().canLoad)
        assertEquals(emptyList<String>(), used)
    }

    @Test
    fun stopsUsingTheNpuAfterItCrashedTheAppTwice() {
        installFiles(models, FAKE_NPU)
        // What an app that dies in the driver leaves.
        NpuGuard(guardFile, 1).starting()
        assertTrue(registry().now().spec.npu)
        NpuGuard(guardFile, 1).starting()
        assertFalse(registry().now().spec.npu)
        // An update may have fixed it.
        assertTrue(registry(version = 2).now().spec.npu)
        guardFile.writeText("garbage")
        assertTrue(registry().now().spec.npu)
    }

    @Test
    fun aModelForTheNpuAloneIsRefusedAfterItCrashedTheAppTwice() {
        val spec = fakeSpec(AudioModels.OPENPRONOUNCE_NPU_SM8750)
        installFiles(models, spec)
        val registry = fakeRegistry(models, npuGuard = NpuGuard(guardFile, 1), specs = listOf(spec))
        runBlocking { registry.load(spec.id).await() }
        runBlocking { registry.unload(spec.id).await() }
        repeat(2) { NpuGuard(guardFile, 1).starting() }
        val error = runCatching { runBlocking { registry.load(spec.id).await() } }.exceptionOrNull() as AudioException
        assertEquals(AudioError.SERVICE_UNAVAILABLE, error.error)
        assertTrue(registry.status(spec.id).value.downloaded)
    }

    @Test
    fun phonemeModelsForTheNpuComeFromTheirReleases() {
        // Models of their own, so that they can be compared, in folders of their own.
        val offered = AudioModels.forDevice(npu = true).filter { it.type == AudioModelType.PHONEMES }
        val ids = listOf("openpronounce-fp16-npu", "glosso-fp16-npu", "openpronounce-fp16", "glosso-fp16")
        assertEquals(ids, offered.map { it.id })
        assertEquals(ids.map { "phonemes/$it" }, offered.map { it.folder })
        for (spec in offered.filter { it.npu }) {
            assertEquals(offered.single { it.id + "-npu" == spec.id }.outputs, spec.outputs)
            // The name that Wav2Vec2Runtime looks for.
            val file = spec.files.single()
            assertEquals("model.bin", file.path)
            assertEquals(64, file.sha256.length)
            assertTrue(spec.url("https://huggingface.co", file).startsWith("https://github.com/Huydx90/local-dream/releases/download/"))
        }
    }

    @Test
    fun npuModelIsPinnedAndHearsWhatIsSent() {
        val spec = AudioModels.PARAKEET_NPU_SM8750
        assertEquals(AudioModels.PARAKEET.id, spec.id)
        assertEquals(AudioModels.PARAKEET.version, spec.version)
        assertTrue(spec.files.all { it.sha256.length == 64 })
        assertTrue(spec.archive!!.root.endsWith("-20s-transducer"))
        // The small parts are the very files of the CPU variant.
        assertEquals(
            AudioModels.PARAKEET.files.filter { "encoder" !in it.path && it.path != "tokens.txt" },
            spec.files.filter { !it.packed },
        )
        assertEquals(AudioModels.ALL, AudioModels.forDevice(npu = false))
        assertEquals(
            listOf(spec, AudioModels.PARAKEET, AudioModels.KOKORO),
            AudioModels.forDevice(npu = true, phonemes = false),
        )
        assertEquals(listOf(AudioModels.PARAKEET, AudioModels.KOKORO), AudioModels.forDevice(npu = false, phonemes = false))
    }
}
