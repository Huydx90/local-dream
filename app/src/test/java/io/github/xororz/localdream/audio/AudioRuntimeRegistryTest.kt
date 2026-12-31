package io.github.xororz.localdream.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRuntimeRegistryTest {
    @Test
    fun tracksParakeetAndKokoroIndependently() {
        AudioRuntimeRegistry.setLoaded("parakeet", false)
        AudioRuntimeRegistry.setLoaded("kokoro", false)

        try {
            assertFalse(AudioRuntimeRegistry.isBusy)
            AudioRuntimeRegistry.setLoaded("parakeet", true)
            assertTrue(AudioRuntimeRegistry.isBusy)
            AudioRuntimeRegistry.setLoaded("kokoro", true)
            assertTrue(AudioRuntimeRegistry.loadedEngineIds().containsAll(setOf("parakeet", "kokoro")))

            AudioRuntimeRegistry.setLoaded("parakeet", false)
            assertTrue(AudioRuntimeRegistry.isBusy)
            AudioRuntimeRegistry.setLoaded("kokoro", false)
            assertFalse(AudioRuntimeRegistry.isBusy)
        } finally {
            AudioRuntimeRegistry.setLoaded("parakeet", false)
            AudioRuntimeRegistry.setLoaded("kokoro", false)
        }
    }
}
