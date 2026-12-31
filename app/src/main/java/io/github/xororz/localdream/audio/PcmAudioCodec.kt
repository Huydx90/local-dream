package io.github.xororz.localdream.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Converts between the byte formats of the API and the samples the engines use. */
object PcmAudioCodec {
    const val WAV_HEADER_BYTES = 44
    private const val BYTES_PER_FLOAT = 4
    private const val BYTES_PER_SAMPLE = 2
    private const val PCM16_SCALE = 32768f

    /** Decodes 32-bit little-endian floats. */
    fun decodeFloat32(bytes: ByteArray): FloatArray {
        if (bytes.isEmpty()) throw invalid("The audio is empty.")
        if (bytes.size % BYTES_PER_FLOAT != 0) {
            throw invalid("The audio length is not a multiple of 4 bytes, so it is not float32 PCM.")
        }
        val samples = FloatArray(bytes.size / BYTES_PER_FLOAT)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples)
        if (samples.any { !it.isFinite() }) throw invalid("The audio contains NaN or infinite samples.")
        return samples
    }

    /** Decodes 16-bit little-endian PCM from [offset], mixing [channels] down to one. */
    fun decodePcm16(bytes: ByteArray, offset: Int, size: Int, channels: Int): FloatArray {
        val source = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(size / BYTES_PER_SAMPLE / channels) {
            var sum = 0
            repeat(channels) { sum += source.get() }
            sum / (channels * PCM16_SCALE)
        }
    }

    /** Encodes [samples] as 16-bit little-endian PCM, clipping what is out of range. */
    fun encodePcm16(samples: FloatArray): ByteArray {
        val out = ByteBuffer.allocate(samples.size * BYTES_PER_SAMPLE).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            out.putShort((sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort())
        }
        return out.array()
    }

    /** A mono 16-bit WAV file with [chunks] one after another. */
    fun wav(chunks: List<ByteArray>, sampleRate: Int): ByteArray {
        val size = chunks.sumOf { it.size }
        val out = ByteArrayOutputStream(WAV_HEADER_BYTES + size)
        out.write(wavHeader(size, sampleRate))
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun wavHeader(dataSize: Int, sampleRate: Int): ByteArray = ByteBuffer.allocate(WAV_HEADER_BYTES)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray())
        .putInt(WAV_HEADER_BYTES - 8 + dataSize)
        .put("WAVEfmt ".toByteArray())
        .putInt(16)
        .putShort(1) // PCM
        .putShort(1) // mono
        .putInt(sampleRate)
        .putInt(sampleRate * BYTES_PER_SAMPLE)
        .putShort(BYTES_PER_SAMPLE.toShort())
        .putShort((8 * BYTES_PER_SAMPLE).toShort())
        .put("data".toByteArray())
        .putInt(dataSize)
        .array()

    /**
     * Cuts [samples] at the quietest moments into parts of at most
     * [maxSeconds]. Parakeet's memory use grows with the length it is given
     * (2.7 GB for 140 s, 1.2 GB for 20 s), and the parts also give the
     * streaming endpoint something to report.
     */
    fun split(samples: FloatArray, sampleRate: Int, maxSeconds: Int = 20): List<FloatArray> {
        val max = maxSeconds * sampleRate
        val window = sampleRate / 10
        val parts = mutableListOf<FloatArray>()
        var start = 0
        while (samples.size - start > max) {
            // Leave at least a second for the last part: Parakeet makes up
            // words for a few stray milliseconds.
            val latest = minOf(start + max, samples.size - sampleRate)
            val cut = quietest(samples, start + max / 2, latest, window)
            parts += samples.copyOfRange(start, cut)
            start = cut
        }
        parts += samples.copyOfRange(start, samples.size)
        return parts
    }

    /** The middle of the [window] samples with the least energy between [from] and [to]. */
    private fun quietest(samples: FloatArray, from: Int, to: Int, window: Int): Int {
        var best = to
        var bestEnergy = Float.MAX_VALUE
        var at = from
        while (at + window <= to) {
            var energy = 0f
            for (i in at until at + window) energy += samples[i] * samples[i]
            if (energy < bestEnergy) {
                bestEnergy = energy
                best = at + window / 2
            }
            at += window / 2
        }
        return best
    }

    private fun invalid(message: String) = AudioException(AudioError.INVALID_REQUEST, message)
}
