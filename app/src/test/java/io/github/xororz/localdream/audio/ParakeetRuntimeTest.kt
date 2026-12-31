package io.github.xororz.localdream.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ParakeetRuntimeTest {
    @Test
    fun startsUnloadedAndRequiresExplicitLoad() {
        val runtime = ParakeetRuntime()

        assertEquals(ParakeetRuntime.State.UNLOADED, runtime.status.state)
        assertThrows(IllegalStateException::class.java) {
            runtime.transcribe(floatArrayOf(0.0f), endOfStream = true)
        }
        assertThrows(IllegalStateException::class.java) {
            runtime.finishStream()
        }
    }

    @Test
    fun rejectsEmptyPcmChunks() {
        val runtime = ParakeetRuntime()

        assertThrows(IllegalArgumentException::class.java) {
            runtime.transcribe(floatArrayOf())
        }
    }

    @Test
    fun rejectsNonFiniteOrOutOfRangePcmSamples() {
        val runtime = ParakeetRuntime()

        assertThrows(IllegalArgumentException::class.java) {
            runtime.transcribe(floatArrayOf(Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            runtime.transcribe(floatArrayOf(1.1f))
        }
    }

    @Test
    fun unloadIsSafeBeforeFirstLoad() {
        val runtime = ParakeetRuntime()

        runtime.unload()

        assertEquals(ParakeetRuntime.State.UNLOADED, runtime.status.state)
    }
}
