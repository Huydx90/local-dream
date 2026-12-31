package io.github.xororz.localdream.audio

import android.content.Context
import io.github.xororz.localdream.BuildConfig
import io.github.xororz.localdream.data.DitEngine
import java.io.File
import java.io.IOException

/** Speech recognition on the Hexagon NPU, for the one chip there is a model for. */
object AudioNpu {
    const val BACKEND_LIB = "libQnnHtp.so"
    const val SYSTEM_LIB = "libQnnSystem.so"

    // The models are compiled for one chip and do not run on others.
    private const val PART_NUMBER = 8750
    private val LIBS = listOf(BACKEND_LIB, SYSTEM_LIB, "libQnnHtpV79Stub.so", "libQnnHtpV79Skel.so")

    /** Where the QNN libraries are, or null if this device or this build has no NPU support. */
    fun libraryDir(context: Context): File? {
        if (!BuildConfig.AUDIO_NPU || DitEngine.partNumber() != PART_NUMBER) return null
        return File(context.applicationInfo.nativeLibraryDir).takeIf { dir -> LIBS.all { File(dir, it).exists() } }
    }
}

/**
 * Remembers in [file] that the NPU engine is being started. A driver that
 * crashes takes the app with it; after [MAX_CRASHES] of these the app stops
 * trying, until it is updated to another [version].
 */
class NpuGuard(private val file: File, private val version: Int) {
    private fun crashes(): Int = try {
        val (forVersion, count) = file.readText().split(' ')
        if (forVersion.toInt() == version) count.toInt() else 0
    } catch (_: IOException) {
        0
    } catch (_: RuntimeException) {
        0
    }

    fun allows(): Boolean = crashes() < MAX_CRASHES

    /** Counted as a crash until [finished] is called. */
    fun starting() {
        // Read before the file is opened, which empties it.
        val text = "$version ${crashes() + 1}"
        file.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
    }

    fun finished() {
        file.delete()
    }

    private companion object {
        // One may have been the system ending the app for its memory.
        const val MAX_CRASHES = 2
    }
}
