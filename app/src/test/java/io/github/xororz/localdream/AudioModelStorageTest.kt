package io.github.xororz.localdream

import io.github.xororz.localdream.data.AudioModelStorage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioModelStorageTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun computesSha256ForModelFile() {
        val file = File(temp.root, "model.litertlm").apply { writeText("abc") }

        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            AudioModelStorage.sha256(file),
        )
    }

    @Test
    fun rejectsEmptyOrMismatchedModelFiles() {
        val empty = File(temp.root, "empty.litertlm").apply { createNewFile() }
        val wrong = File(temp.root, "wrong.litertlm").apply { writeText("not the model") }

        assertFalse(AudioModelStorage.isValid(empty, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
        assertFalse(AudioModelStorage.isValid(wrong, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"))
    }

    @Test
    fun acceptsFileOnlyWhenChecksumMatches() {
        val file = File(temp.root, "model.litertlm").apply { writeText("abc") }

        assertTrue(
            AudioModelStorage.isValid(
                file,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
        )
    }

    @Test
    fun modelSpecsKeepUpstreamBundleNamesAndAttribution() {
        assertEquals(
            "parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            AudioModelStorage.Model.PARAKEET.fileName,
        )
        assertEquals("CC-BY-4.0", AudioModelStorage.Model.PARAKEET.license)
        assertEquals(615L * 1024L * 1024L, AudioModelStorage.Model.PARAKEET.estimatedSizeBytes)
        assertEquals("kokoro_int8_gpu_fp16.litertlm", AudioModelStorage.Model.KOKORO.fileName)
        assertEquals("Apache-2.0", AudioModelStorage.Model.KOKORO.license)
        assertEquals(295L * 1024L * 1024L, AudioModelStorage.Model.KOKORO.estimatedSizeBytes)
    }
}
