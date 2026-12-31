package io.github.xororz.localdream.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioRuntimeRegistryTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val asr = FakeAsr()
    private val tts = FakeTts()
    private val models by lazy {
        tmp.newFolder("models").also {
            installFiles(it, FAKE_ASR)
            installFiles(it, FAKE_TTS)
        }
    }
    private val registry by lazy { fakeRegistry(models, asr = asr, tts = tts) }

    private fun errorOf(block: suspend () -> Unit): AudioError = runBlocking {
        (runCatching { block() }.exceptionOrNull() as AudioException).error
    }

    private suspend fun transcribe() = registry.admit(AudioModelType.ASR) { registry.transcribe(FloatArray(10), 16_000) }

    private suspend fun speak() = registry.admit(AudioModelType.TTS) {
        registry.synthesize("Hi.", "af_heart", 1f) {}
    }

    @Test
    fun loadsAndUnloadsEachModelOnItsOwn() = runBlocking {
        // Files on disk are not a loaded model.
        assertEquals(AudioModelState.DOWNLOADED, registry.status("parakeet").value.state)
        registry.load("parakeet").await()
        assertEquals(AudioModelState.LOADED, registry.status("parakeet").value.state)
        assertEquals(AudioModelState.DOWNLOADED, registry.status("kokoro").value.state)
        registry.load("kokoro").await()
        registry.unload("parakeet").await()
        assertEquals(AudioModelState.DOWNLOADED, registry.status("parakeet").value.state)
        assertEquals(AudioModelState.LOADED, registry.status("kokoro").value.state)
        speak()
        assertEquals(1, asr.releases)
    }

    @Test
    fun loadsOnceHoweverOftenItIsAsked() = runBlocking {
        val gate = CountDownLatch(1)
        asr.onLoad = { gate.await(5, TimeUnit.SECONDS) }
        val loads = List(5) { registry.load("parakeet") }
        assertEquals(AudioModelState.LOADING, registry.status("parakeet").value.state)
        gate.countDown()
        loads.awaitAll()
        registry.load("parakeet").await()
        assertEquals(1, asr.loads)
    }

    @Test
    fun transcribesAndSpeaksAtTheSameTime() = runBlocking {
        registry.load("parakeet").await()
        registry.load("kokoro").await()
        // Each engine waits inside its call until the other one is in there too.
        val both = CyclicBarrier(2)
        asr.onTranscribe = {
            both.await(5, TimeUnit.SECONDS)
            "done"
        }
        tts.onSynthesize = { _, _, _, _ -> both.await(5, TimeUnit.SECONDS) }
        withTimeout(10_000) {
            listOf(async { transcribe() }, async { speak() }).awaitAll()
        }
        assertFalse(both.isBroken)
    }

    @Test
    fun loadingOneModelDoesNotHoldUpTheOther() = runBlocking {
        registry.load("kokoro").await()
        val gate = CountDownLatch(1)
        asr.onLoad = { gate.await(5, TimeUnit.SECONDS) }
        val load = registry.load("parakeet")
        withTimeout(2_000) { speak() }
        assertFalse(load.isCompleted)
        gate.countDown()
        load.await()
    }

    @Test
    fun oneEngineTakesOneRequestAtATimeAndFourAtMost() = runBlocking {
        registry.load("parakeet").await()
        val gate = CountDownLatch(1)
        val inside = AtomicInteger()
        val most = AtomicInteger()
        asr.onTranscribe = {
            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            gate.await(5, TimeUnit.SECONDS)
            inside.decrementAndGet()
            "ok"
        }
        val admitted = AtomicInteger()
        val accepted = List(AudioRuntimeRegistry.MAX_PENDING) {
            async(Dispatchers.Default) {
                registry.admit(AudioModelType.ASR) {
                    admitted.incrementAndGet()
                    registry.transcribe(FloatArray(1), 16_000)
                }
            }
        }
        withTimeout(5_000) { while (admitted.get() < 4) delay(5) }
        assertEquals(AudioError.MODEL_BUSY, errorOf { transcribe() })
        gate.countDown()
        accepted.awaitAll()
        assertEquals(1, most.get())
        assertEquals("ok", transcribe())
    }

    @Test
    fun waitingTooLongIsRefusedAndDoesNotBlockTheQueue() = runBlocking {
        val registry = fakeRegistry(models, asr = asr, tts = tts, queueTimeoutMs = 100)
        registry.load("parakeet").await()
        val gate = CountDownLatch(1)
        asr.onTranscribe = {
            gate.await(5, TimeUnit.SECONDS)
            "ok"
        }
        val first = async(Dispatchers.Default) { registry.transcribe(FloatArray(1), 16_000) }
        delay(50)
        assertEquals(AudioError.MODEL_BUSY, errorOf { registry.transcribe(FloatArray(1), 16_000) })
        gate.countDown()
        assertEquals("ok", first.await())
        assertEquals("ok", registry.transcribe(FloatArray(1), 16_000))
    }

    @Test
    fun unloadWaitsForTheRunningRequestAndRefusesNewOnes() = runBlocking {
        registry.load("parakeet").await()
        val running = CountDownLatch(1)
        val gate = CountDownLatch(1)
        asr.onTranscribe = {
            running.countDown()
            gate.await(5, TimeUnit.SECONDS)
            assertEquals("released under a running request", 0, asr.releases)
            "ok"
        }
        val request = async(Dispatchers.Default) { transcribe() }
        running.await()
        val unload = registry.unload("parakeet")
        assertEquals(AudioError.MODEL_NOT_LOADED, errorOf { transcribe() })
        assertFalse(unload.isCompleted)
        gate.countDown()
        assertEquals("ok", request.await())
        unload.await()
        assertEquals(1, asr.releases)
    }

    @Test
    fun failedRequestLeavesTheModelUsable() = runBlocking {
        registry.load("parakeet").await()
        asr.onTranscribe = { throw OutOfMemoryError("secret /data/path") }
        val error = runCatching { transcribe() }.exceptionOrNull() as AudioException
        assertEquals(AudioError.INFERENCE_ERROR, error.error)
        assertFalse(error.message.contains("secret"))
        asr.onTranscribe = { "ok" }
        assertEquals("ok", transcribe())
    }

    @Test
    fun failedLoadCanBeRetried() = runBlocking {
        asr.onLoad = { throw UnsatisfiedLinkError("no engine") }
        assertEquals(AudioError.SERVICE_UNAVAILABLE, errorOf { registry.load("parakeet").await() })
        val status = registry.status("parakeet").value
        assertEquals(AudioModelState.ERROR, status.state)
        assertTrue(status.downloaded && status.canLoad && status.canDelete)
        asr.onLoad = {}
        registry.load("parakeet").await()
        assertTrue(registry.status("parakeet").value.loaded)
    }

    @Test
    fun loadIsRefusedWithoutEnoughMemory() {
        val registry = fakeRegistry(models, asr = asr, tts = tts, availableMemory = { 100L shl 20 })
        assertEquals(AudioError.SERVICE_UNAVAILABLE, errorOf { registry.load("parakeet").await() })
        assertEquals(0, asr.loads)
    }

    @Test
    fun missingModelsAreRefused() {
        registry.delete("parakeet")
        assertEquals(AudioError.MODEL_NOT_DOWNLOADED, errorOf { registry.load("parakeet").await() })
        assertEquals(AudioError.MODEL_NOT_FOUND, errorOf { registry.load("../../secret").await() })
        assertEquals(AudioError.MODEL_NOT_LOADED, errorOf { transcribe() })
    }

    @Test
    fun nothingStartsWhileModelsAreMoved() {
        val registry = fakeRegistry(models, unlessMoving = { null })
        assertEquals(AudioError.SERVICE_UNAVAILABLE, errorOf { registry.load("parakeet").await() })
        assertEquals(AudioError.SERVICE_UNAVAILABLE, errorOf { registry.download("parakeet") })
        assertEquals(AudioError.SERVICE_UNAVAILABLE, errorOf { registry.delete("parakeet") })
        assertFalse(registry.isBusy())
    }

    @Test
    fun cancelledSpeechStopsTheEngine() = runBlocking {
        registry.load("kokoro").await()
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        tts.onSynthesize = { _, _, _, emit ->
            while (emit(FloatArray(1))) {
                started.countDown()
                Thread.sleep(5)
            }
            stopped.countDown()
        }
        val job = launch(Dispatchers.Default) { speak() }
        started.await(5, TimeUnit.SECONDS)
        job.cancel()
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
    }
}
