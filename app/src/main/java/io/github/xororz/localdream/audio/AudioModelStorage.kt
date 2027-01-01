package io.github.xororz.localdream.audio

import java.io.ByteArrayInputStream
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
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * Keeps audio models in [FOLDER] inside the app's models directory, beside but
 * apart from the image models, so they move with them between storage
 * locations.
 *
 * A download is collected in a staging directory, each file checked against
 * its published size and SHA-256, and only a complete set is moved into place.
 * Files that an earlier version of the app put there and that are still the
 * same are kept, and only the others are downloaded.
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

    private fun staging(spec: AudioModelSpec): File = File(root(), "$STAGING/${spec.folder.substringAfter('/')}")

    /** Whether every file is there at its published size. Contents were checked when it was downloaded. */
    fun isDownloaded(spec: AudioModelSpec): Boolean {
        val dir = directory(spec)
        return spec.files.all { File(dir, it.path).length() == it.size }
    }

    private fun isThere(spec: AudioModelSpec, file: AudioModelFile) = File(directory(spec), file.path).length() == file.size ||
        File(staging(spec), file.path).length() == file.size

    /** How much of [spec] is still to be downloaded, not counting unfinished files. */
    fun remainingBytes(spec: AudioModelSpec): Long {
        val (packed, single) = spec.files.filter { !isThere(spec, it) }.partition { it.packed }
        val archive = spec.archive?.takeIf { packed.isNotEmpty() && File(staging(spec), ARCHIVE).length() != it.size }
        return single.sumOf { it.size } + (archive?.size ?: 0)
    }

    /**
     * Downloads [spec], reporting the bytes done so far, of
     * [AudioModelSpec.downloadBytes]; an archive is still to be unpacked when
     * all are done. What a failed attempt received is kept, and the next one
     * goes on from there; a cancelled download leaves nothing behind.
     */
    suspend fun download(spec: AudioModelSpec, onProgress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        if (isDownloaded(spec)) return@withContext
        val staging = staging(spec)
        if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Cannot write to the model storage")
        // Files get their final name only after their checksum matched.
        val (packed, single) = spec.files.filter { !isThere(spec, it) }.partition { it.packed }
        val archive = spec.archive?.takeIf { packed.isNotEmpty() }
        val downloads = single.map { it to { base: String -> spec.url(base, it) } } +
            listOfNotNull(archive)
                .map { AudioModelFile(ARCHIVE, it.size, it.sha256) to { _: String -> it.url } }
                .filter { (file, _) -> File(staging, ARCHIVE).length() != file.size }
        val needed = downloads.sumOf { (file, _) -> file.size - part(staging, file).length() } + packed.sumOf { it.size }
        val free = freeSpace(staging)
        if (free < needed + SPACE_MARGIN) {
            throw IOException("Not enough space: needs ${(needed + SPACE_MARGIN) shr 20} MB, ${free shr 20} MB free")
        }

        var done = spec.downloadBytes - downloads.sumOf { (file, _) -> file.size }
        onProgress(done)
        val base = baseUrl()
        try {
            for ((file, url) in downloads) {
                fetch(url(base), file, staging) { onProgress(done + it) }
                done += file.size
            }
            if (archive != null) {
                // Also said when the archive was already there.
                onProgress(spec.downloadBytes)
                unpack(File(staging, ARCHIVE), archive.root, packed, staging)
                File(staging, ARCHIVE).delete()
            }
            currentCoroutineContext().ensureActive()
            install(staging, directory(spec), spec.files.map { it.path })
        } catch (e: CancellationException) {
            staging.deleteRecursively()
            throw e
        }
    }

    private fun install(staging: File, target: File, paths: List<String>) {
        for (path in paths) {
            val from = File(staging, path)
            if (!from.exists()) continue
            val to = File(target, path)
            to.parentFile?.mkdirs()
            if (to.exists() && !to.delete()) throw IOException("Cannot replace $path")
            if (!from.renameTo(to)) throw IOException("Cannot install the model")
        }
        // What another version of the model needed.
        val wanted = paths.map { File(target, it) }.toSet()
        target.walkTopDown().filter { it.isFile && it !in wanted }.toList().forEach { it.delete() }
        staging.deleteRecursively()
    }

    private fun part(staging: File, file: AudioModelFile) = File(staging, file.path + PART_SUFFIX)

    /** Writes [wanted] of the archive to [staging], each checked like a downloaded file. */
    private suspend fun unpack(archive: File, root: String, wanted: List<AudioModelFile>, staging: File) {
        val left = wanted.associateBy { "$root/${it.path}" }.toMutableMap()
        TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered(BUFFER_BYTES))).use { tar ->
            while (left.isNotEmpty()) {
                val entry = tar.nextEntry ?: break
                // Only names from the list become paths, never those of the archive.
                val file = left.remove(entry.name.removePrefix("./")) ?: continue
                val part = part(staging, file)
                part.parentFile?.mkdirs()
                part.delete()
                copyVerified(tar, file, part) {}
                if (!part.renameTo(File(staging, file.path))) throw IOException("Cannot save ${file.path}")
            }
        }
        if (left.isNotEmpty()) throw IOException("The archive lacks ${left.values.first().path}")
    }

    private suspend fun fetch(url: String, file: AudioModelFile, staging: File, onProgress: (Long) -> Unit) = coroutineScope {
        val part = part(staging, file)
        part.parentFile?.mkdirs()
        // Longer than the file: not a part of it.
        if (part.length() > file.size) part.delete()
        val have = part.length()
        if (have == file.size) {
            // Complete, but the app was closed before the check.
            copyVerified(ByteArrayInputStream(ByteArray(0)), file, part, onProgress)
            if (!part.renameTo(File(staging, file.path))) throw IOException("Cannot save ${file.path}")
            return@coroutineScope
        }
        val request = Request.Builder().url(url)
        if (have > 0) request.header("Range", "bytes=$have-")
        val call = client.newCall(request.build())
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
                // A server may ignore the range and send the whole file.
                val resumed = response.code == 206 && response.header("Content-Range").orEmpty().startsWith("bytes $have-")
                if (!resumed) part.delete()
                copyVerified(body.byteStream(), file, part, onProgress)
            }
            if (!part.renameTo(File(staging, file.path))) throw IOException("Cannot save ${file.path}")
        } catch (e: IOException) {
            // A cancelled call fails with an IOException of its own.
            ensureActive()
            throw e
        } finally {
            watcher.cancel()
        }
    }

    /** Adds [input] to what [part] holds. If the whole is not [file], [part] is deleted. */
    private suspend fun copyVerified(
        input: InputStream,
        file: AudioModelFile,
        part: File,
        onProgress: (Long) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        var reported = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        if (part.exists()) {
            part.inputStream().use { earlier ->
                while (true) {
                    val n = earlier.read(buffer)
                    if (n < 0) break
                    currentCoroutineContext().ensureActive()
                    digest.update(buffer, 0, n)
                    size += n
                }
            }
        }
        FileOutputStream(part, true).use { output ->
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
        // Cut off: what is there is good, and the next attempt goes on from it.
        if (size < file.size) throw IOException("The connection ended early")
        if (size != file.size || sha256 != file.sha256) {
            part.delete()
            throw IOException("${file.path} arrived damaged")
        }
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
        private const val ARCHIVE = ".archive"
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP = 1L shl 20
        private const val SPACE_MARGIN = 256L shl 20
    }
}
