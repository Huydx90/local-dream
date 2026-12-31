package io.github.xororz.localdream.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class KokoroRuntimeTest {
    @Test
    fun startsUnloadedWithDocumentedDefaults() {
        val runtime = KokoroRuntime()

        assertEquals(KokoroRuntime.State.UNLOADED, runtime.status.state)
        assertEquals("af_heart", KokoroRuntime.DEFAULT_VOICE)
        assertEquals(24_000, KokoroRuntime.SAMPLE_RATE_HZ)
    }

    @Test
    fun cancelAndCloseAreSafeBeforeLoad() {
        val runtime = KokoroRuntime()

        runtime.cancel()
        runtime.close()

        assertEquals(KokoroRuntime.State.UNLOADED, runtime.status.state)
    }
}
