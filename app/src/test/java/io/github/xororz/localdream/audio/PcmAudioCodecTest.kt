package io.github.xororz.localdream.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmAudioCodecTest {
    private fun float32(vararg samples: Float): ByteArray = ByteBuffer.allocate(samples.size * 4)
        .order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putFloat(it) } }.array()

    @Test
    fun decodesLittleEndianFloats() {
        assertArrayEquals(floatArrayOf(0f, 0.5f, -1f), PcmAudioCodec.decodeFloat32(float32(0f, 0.5f, -1f)), 0f)
    }

    @Test
    fun refusesWhatIsNotFloat32() {
        for (bad in listOf(ByteArray(0), ByteArray(5), float32(Float.NaN), float32(Float.POSITIVE_INFINITY))) {
            assertThrows(AudioException::class.java) { PcmAudioCodec.decodeFloat32(bad) }
        }
    }

    @Test
    fun writesPlayableWav() {
        val wav = PcmAudioCodec.wav(listOf(PcmAudioCodec.encodePcm16(floatArrayOf(0f, 2f, -2f))), 24_000)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals(wav.size - 8, header.getInt(4))
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(24_000, header.getInt(24))
        assertEquals(6, header.getInt(40))
        assertEquals(listOf(0, 32767, -32767), listOf(44, 46, 48).map { header.getShort(it).toInt() })
    }

    @Test
    fun splitsLongAudioInTheSilence() {
        val rate = 1000
        // Loud, with silence from 15.0 to 15.5 s.
        val samples = FloatArray(45 * rate) { if (it in 15_000 until 15_500) 0f else 0.5f }
        val parts = PcmAudioCodec.split(samples, rate)
        assertTrue(parts[0].size in 15_000..15_500)
        assertTrue(parts.all { it.size in rate..20 * rate })
        assertArrayEquals(samples, parts.flatMap { it.toList() }.toFloatArray(), 0f)
    }

    @Test
    fun neverLeavesAScrapAtTheEnd() {
        for (extra in listOf(1, 10, 500, 999, 1000)) {
            val parts = PcmAudioCodec.split(FloatArray(20_000 + extra) { 1f }, 1000)
            assertTrue("$extra: ${parts.map { it.size }}", parts.last().size >= 1000)
        }
    }
}
