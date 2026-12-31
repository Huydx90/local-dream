package io.github.xororz.localdream.audio

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Keeps audio models in [FOLDER] inside the app's models directory, beside but
 * apart from the image models, so they move with them between storage
 * locations.
 *
 * A download is collected in a staging directory, each file checked against
 * its published size and SHA-256, and only a complete set is renamed into
 * place. A model directory is therefore either whole or not there.
 */
class AudioModelStorage(
    private val client: OkHttpClient,
    private val baseUrl: suspend () -> String,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    // Asked every time: the models can be moved while the app runs.
    private val modelsDir: () -> File,
) {
    private fun root() = File(modelsDir(), FOLDER)

    fun directory(spec: AudioModelSpec): File = File(root(), spec.folder)

    private fun staging(spec: AudioModelSpec): File = File(root(), "$STAGING/${spec.id}")

    /** Whether every file is there at its published size. Contents were checked when it was downloaded. */
    fun isDownloaded(spec: AudioModelSpec): Boolean {
        val dir = directory(spec)
        return spec.files.all { File(dir, it.path).length() == it.size }
    }

    /**
     * Downloads [spec], reporting the bytes done so far. Files a failed attempt
     * finished are kept, and skipped by the next one; a cancelled download
     * leaves nothing behind.
     */
    suspend fun download(spec: AudioModelSpec, onProgress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        if (isDownloaded(spec)) return@withContext
        val staging = staging(spec)
        if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Cannot write to the model storage")
        // Left by a process that was killed: these are never resumed.
        staging.walkTopDown().filter { it.name.endsWith(PART_SUFFIX) }.toList().forEach { it.delete() }

        // Files get their final name only after their checksum matched.
        val (finished, missing) = spec.files.partition { File(staging, it.path).length() == it.size }
        val needed = missing.sumOf { it.size }
        val free = freeSpace(staging)
        if (free < needed + SPACE_MARGIN) {
            throw IOException("Not enough space: needs ${(needed + SPACE_MARGIN) shr 20} MB, ${free shr 20} MB free")
        }

        var done = finished.sumOf { it.size }
        onProgress(done)
        val base = baseUrl()
        try {
            for (file in missing) {
                fetch(spec.url(base, file), file, File(staging, file.path)) { onProgress(done + it) }
                done += file.size
            }
            currentCoroutineContext().ensureActive()
            install(staging, directory(spec))
        } catch (e: CancellationException) {
            staging.deleteRecursively()
            throw e
        }
    }

    private fun install(staging: File, target: File) {
        // Incomplete, or download() would have returned at once.
        if (target.exists() && !target.deleteRecursively()) throw IOException("Cannot replace the incomplete model")
        target.parentFile?.mkdirs()
        if (!staging.renameTo(target)) throw IOException("Cannot install the model")
    }

    private suspend fun fetch(url: String, file: AudioModelFile, target: File, onProgress: (Long) -> Unit) =
        coroutineScope {
            val part = File(target.path + PART_SUFFIX)
            part.parentFile?.mkdirs()
            val call = client.newCall(Request.Builder().url(url).build())
            // Unblocks a read that is waiting for a stalled connection.
            val watcher = launch {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw IOException("The server answered ${response.code}")
                    val body = response.body ?: throw IOException("The server sent nothing")
                    copyVerified(body.byteStream(), file, part, onProgress)
                }
                if (!part.renameTo(target)) throw IOException("Cannot save ${file.path}")
            } catch (e: IOException) {
                // A cancelled call fails with an IOException of its own.
                ensureActive()
                throw e
            } finally {
                part.delete()
                watcher.cancel()
            }
        }

    private suspend fun copyVerified(
        input: InputStream,
        file: AudioModelFile,
        part: File,
        onProgress: (Long) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var reported = 0L
        FileOutputStream(part).use { output ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                currentCoroutineContext().ensureActive()
                size += n
                if (size > file.size) break
                output.write(buffer, 0, n)
                digest.update(buffer, 0, n)
                if (size - reported >= PROGRESS_STEP) {
                    reported = size
                    onProgress(size)
                }
            }
            // On disk before it can count as downloaded.
            output.fd.sync()
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (size != file.size || sha256 != file.sha256) throw IOException("${file.path} arrived damaged")
        onProgress(size)
    }

    /** Deletes the model and whatever an unfinished download left. */
    fun delete(spec: AudioModelSpec) {
        val gone = staging(spec).deleteRecursively() and directory(spec).deleteRecursively()
        if (!gone) throw IOException("Cannot delete the model")
    }

    companion object {
        /** Name under the models directory; reserved, see ModelRepository.isReservedModelId. */
        const val FOLDER = "audio"
        private const val STAGING = ".staging"
        private const val PART_SUFFIX = ".part"
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP = 1L shl 20
        private const val SPACE_MARGIN = 256L shl 20
    }
}
