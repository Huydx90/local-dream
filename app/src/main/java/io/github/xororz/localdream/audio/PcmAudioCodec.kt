package io.github.xororz.localdream.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * Small, explicit PCM boundary for the LAN audio API.
 *
 * ASR accepts mono Float32 little-endian PCM and normalizes the sample rate to
 * Parakeet's 16 kHz input. TTS emits mono Float32 at 24 kHz and can be wrapped
 * as a standard PCM16 WAV for browser playback.
 */
object PcmAudioCodec {
    const val ASR_SAMPLE_RATE_HZ = 16_000
    const val TTS_SAMPLE_RATE_HZ = 24_000
    const val MAX_INPUT_SAMPLE_RATE_HZ = 48_000

    fun decodeFloat32Le(
        bytes: ByteArray,
        sampleRateHz: Int,
        channels: Int = 1,
    ): FloatArray {
        require(channels == 1) { "Only mono audio is supported" }
        require(sampleRateHz in 8_000..MAX_INPUT_SAMPLE_RATE_HZ) {
            "Sample rate must be between 8000 and 48000 Hz"
        }
        require(bytes.isNotEmpty() && bytes.size % Float.SIZE_BYTES == 0) {
            "Audio body must contain non-empty Float32 little-endian samples"
        }

        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val samples = FloatArray(bytes.size / Float.SIZE_BYTES)
        for (index in samples.indices) {
            val sample = buffer.float
            require(sample.isFinite() && sample in -1.0f..1.0f) {
                "PCM samples must be finite and in [-1.0, 1.0]"
            }
            samples[index] = sample
        }
        return if (sampleRateHz == ASR_SAMPLE_RATE_HZ) {
            samples
        } else {
            resampleLinear(samples, sampleRateHz, ASR_SAMPLE_RATE_HZ)
        }
    }

    fun encodeFloat32Le(samples: FloatArray): ByteArray {
        val output = ByteBuffer.allocate(samples.size * Float.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { sample ->
            require(sample.isFinite()) { "Cannot encode non-finite PCM sample" }
            output.putFloat(sample.coerceIn(-1.0f, 1.0f))
        }
        return output.array()
    }

    fun encodeWavPcm16(samples: FloatArray, sampleRateHz: Int = TTS_SAMPLE_RATE_HZ): ByteArray {
        require(samples.isNotEmpty()) { "Cannot create an empty WAV file" }
        require(sampleRateHz > 0) { "Invalid sample rate" }
        val dataSize = samples.size * 2
        val output = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray(Charsets.US_ASCII))
        output.putInt(36 + dataSize)
        output.put("WAVE".toByteArray(Charsets.US_ASCII))
        output.put("fmt ".toByteArray(Charsets.US_ASCII))
        output.putInt(16)
        output.putShort(1) // PCM
        output.putShort(1) // mono
        output.putInt(sampleRateHz)
        output.putInt(sampleRateHz * 2)
        output.putShort(2)
        output.putShort(16)
        output.put("data".toByteArray(Charsets.US_ASCII))
        output.putInt(dataSize)
        samples.forEach { sample ->
            val clamped = sample.coerceIn(-1.0f, 1.0f)
            output.putShort((clamped * 32767.0f).toInt().toShort())
        }
        return output.array()
    }

    private fun resampleLinear(input: FloatArray, inputRateHz: Int, outputRateHz: Int): FloatArray {
        if (input.isEmpty()) return FloatArray(0)
        val outputSize = (input.size.toLong() * outputRateHz / inputRateHz)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val output = FloatArray(outputSize)
        val ratio = inputRateHz.toDouble() / outputRateHz
        for (index in output.indices) {
            val sourcePosition = index * ratio
            val left = floor(sourcePosition).toInt().coerceIn(0, input.lastIndex)
            val right = (left + 1).coerceAtMost(input.lastIndex)
            val fraction = (sourcePosition - left).toFloat().coerceIn(0.0f, 1.0f)
            output[index] = input[left] + (input[right] - input[left]) * fraction
        }
        return output
    }
}
