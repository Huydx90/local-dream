/*
 * Copyright 2026 Google LLC
 * Licensed under the Apache License, Version 2.0; see
 * assets/licenses/audio/APACHE-2.0.txt. Changed for Local Dream: reads from
 * memory, and takes any usual sample rate, and stereo.
 */
package io.github.xororz.localdream.remote

import io.github.xororz.localdream.audio.AudioError
import io.github.xororz.localdream.audio.AudioException
import io.github.xororz.localdream.audio.PcmAudioCodec

/** Reads uploaded WAV files. */
internal object WavAudio {
    private const val BITS_PER_SAMPLE = 16
    private const val FORMAT_PCM = 0x0001
    private const val FORMAT_EXTENSIBLE = 0xFFFE
    private const val RIFF_HEADER_SIZE = 12
    private const val CHUNK_HEADER_SIZE = 8
    private const val MIN_FMT_SIZE = 16
    private const val EXTENSIBLE_FMT_SIZE = 40
    private const val SUBFORMAT_OFFSET = 24
    private const val UNKNOWN_SIZE = 0xFFFFFFFFL
    private val SAMPLE_RATES = 8_000..48_000

    private class Format(val channels: Int, val sampleRate: Int)

    /** Decodes a 16-bit PCM WAV file, walking its chunks to find the samples. */
    fun decode(file: ByteArray): AudioClip {
        if (file.size < RIFF_HEADER_SIZE || file.id(0) != "RIFF" || file.id(8) != "WAVE") {
            throw invalid("It is not a WAV file. Convert MP3, M4A, WebM and the like to 16-bit PCM WAV first.")
        }
        var format: Format? = null
        var position = RIFF_HEADER_SIZE.toLong()
        while (position + CHUNK_HEADER_SIZE <= file.size) {
            val size = file.uint32(position.toInt() + 4)
            val body = position + CHUNK_HEADER_SIZE
            when (file.id(position.toInt())) {
                "fmt " -> format = readFormat(file, body.toInt(), size)

                "data" -> return readSamples(
                    file,
                    body.toInt(),
                    size,
                    format ?: throw invalid("It has no format header."),
                )
            }
            position = body + size + (size and 1L) // Chunks are padded to an even size.
        }
        throw invalid(if (format == null) "It has no format header." else "It contains no audio.")
    }

    private fun readFormat(file: ByteArray, at: Int, size: Long): Format {
        if (size < MIN_FMT_SIZE || at + minOf(size, EXTENSIBLE_FMT_SIZE.toLong()) > file.size) {
            throw invalid("Its format header is malformed.")
        }
        val tag = file.uint16(at)
        // An extensible header names the real encoding further on.
        val encoding = if (tag == FORMAT_EXTENSIBLE && size >= EXTENSIBLE_FMT_SIZE) {
            file.uint16(at + SUBFORMAT_OFFSET)
        } else {
            tag
        }
        val channels = file.uint16(at + 2)
        val sampleRate = file.uint32(at + 4)
        val bits = file.uint16(at + 14)
        if (encoding != FORMAT_PCM || bits != BITS_PER_SAMPLE) {
            throw invalid("It must be 16-bit PCM, not $bits-bit with format tag $encoding.")
        }
        if (channels !in 1..2) throw invalid("It has $channels channels; mono or stereo is required.")
        if (sampleRate !in SAMPLE_RATES.first.toLong()..SAMPLE_RATES.last) {
            throw invalid("Its sample rate is $sampleRate Hz; $SAMPLE_RATES Hz is supported.")
        }
        if (file.uint16(at + 12) != channels * 2) throw invalid("Its format header is malformed.")
        return Format(channels, sampleRate.toInt())
    }

    private fun readSamples(file: ByteArray, at: Int, declared: Long, format: Format): AudioClip {
        val available = file.size - at
        // Encoders that write to a pipe cannot go back to fill in the size.
        val streamed = declared == UNKNOWN_SIZE || (declared == 0L && available > 0)
        if (!streamed && declared > available) throw invalid("It is cut off.")
        val frame = format.channels * 2
        val size = (if (streamed) available else declared.toInt()).let { it - it % frame }
        if (size == 0) throw invalid("It contains no audio.")
        return AudioClip(PcmAudioCodec.decodePcm16(file, at, size, format.channels), format.sampleRate, format.channels)
    }

    private fun invalid(message: String) = AudioException(
        AudioError.INVALID_REQUEST,
        "Invalid audio file. $message",
        param = "file",
        code = "invalid_audio",
    )

    private fun ByteArray.id(at: Int) = String(this, at, 4, Charsets.ISO_8859_1)

    private fun ByteArray.uint16(at: Int): Int = (this[at].toInt() and 0xFF) or ((this[at + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.uint32(at: Int): Long = uint16(at).toLong() or (uint16(at + 2).toLong() shl 16)
}
