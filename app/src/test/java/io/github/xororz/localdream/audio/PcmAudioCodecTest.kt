package io.github.xororz.localdream.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmAudioCodecTest {
    @Test
    fun float32LittleEndianRoundTripsAtSixteenKhz() {
        val original = floatArrayOf(-1.0f, -0.25f, 0.0f, 0.75f)
        val decoded = PcmAudioCodec.decodeFloat32Le(
            PcmAudioCodec.encodeFloat32Le(original),
            PcmAudioCodec.ASR_SAMPLE_RATE_HZ,
        )

        assertTrue(original.contentEquals(decoded))
    }

    @Test
    fun resamplesMonoInputToParakeetRate() {
        val samples = FloatArray(48_000) { 0.25f }
        val decoded = PcmAudioCodec.decodeFloat32Le(
            PcmAudioCodec.encodeFloat32Le(samples),
            sampleRateHz = 48_000,
        )

        assertEquals(16_000, decoded.size)
        assertEquals(0.25f, decoded.first(), 0.0001f)
        assertEquals(0.25f, decoded.last(), 0.0001f)
    }

    @Test
    fun writesPlayableMonoPcm16WavHeader() {
        val wav = PcmAudioCodec.encodeWavPcm16(floatArrayOf(0.0f, 0.5f, -0.5f))
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals("RIFF", String(wav.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals(24_000, header.getInt(24))
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals(50, wav.size)
    }

    @Test
    fun rejectsStereoAndMalformedOrInvalidSamples() {
        assertThrows(IllegalArgumentException::class.java) {
            PcmAudioCodec.decodeFloat32Le(byteArrayOf(0, 0, 0, 0), 16_000, channels = 2)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PcmAudioCodec.decodeFloat32Le(byteArrayOf(0, 0, 0), 16_000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PcmAudioCodec.decodeFloat32Le(
                PcmAudioCodec.encodeFloat32Le(floatArrayOf(Float.NaN)),
                16_000,
            )
        }
    }
}
