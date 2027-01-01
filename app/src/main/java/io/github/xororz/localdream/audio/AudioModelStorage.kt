package io.github.xororz.localdream.audio

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.security.MessageDigest
import java.util.Enumeration
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** A file the person picked. Nothing but its contents decides what it is taken for. */
class PickedFile(val name: String, val size: Long, val open: () -> InputStream)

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
        val missing = missing(spec)
        requireSpace(staging, missing.files.sumOf { it.size - part(staging, it).length() } + missing.packed.sumOf { it.size })

        var done = spec.downloadBytes - missing.files.sumOf { it.size }
        onProgress(done)
        val base = baseUrl()
        try {
            for (file in missing.files) {
                val url = if (file.path == ARCHIVE) spec.archive!!.url else spec.url(base, file)
                fetch(url, file, staging) { onProgress(done + it) }
                done += file.size
            }
            complete(spec, missing.packed, staging, onProgress)
        } catch (e: CancellationException) {
            staging.deleteRecursively()
            throw e
        }
    }

    /** What [spec] still lacks: [files] to be fetched, its archive among them, and the [packed] ones in that. */
    private class Missing(val files: List<AudioModelFile>, val packed: List<AudioModelFile>)

    private fun missing(spec: AudioModelSpec): Missing {
        val (packed, single) = spec.files.filter { !isThere(spec, it) }.partition { it.packed }
        val archive = spec.archive?.takeIf { packed.isNotEmpty() && File(staging(spec), ARCHIVE).length() != it.size }
        return Missing(single + listOfNotNull(archive).map { AudioModelFile(ARCHIVE, it.size, it.sha256) }, packed)
    }

    private fun requireSpace(dir: File, needed: Long) {
        val free = freeSpace(dir)
        if (free < needed + SPACE_MARGIN) {
            throw IOException("Not enough space: needs ${(needed + SPACE_MARGIN) shr 20} MB, ${free shr 20} MB free")
        }
    }

    /** Unpacks the archive, if [packed] files are to come from it, and puts the complete model into place. */
    private suspend fun complete(spec: AudioModelSpec, packed: List<AudioModelFile>, staging: File, onProgress: (Long) -> Unit) {
        if (spec.archive != null && packed.isNotEmpty()) {
            // Also said when the archive was already there.
            onProgress(spec.downloadBytes)
            unpack(File(staging, ARCHIVE), spec.archive.root, packed, staging)
            File(staging, ARCHIVE).delete()
        }
        currentCoroutineContext().ensureActive()
        install(staging, directory(spec), spec.files.map { it.path })
    }

    /** What [picked] could be of [spec], going by size: each file whole, or all that is left as the parts of one. */
    private fun match(spec: AudioModelSpec, picked: List<PickedFile>): List<Pair<AudioModelFile, List<List<PickedFile>>>> {
        val files = missing(spec).files
        val whole = files.map { file -> file to picked.filter { it.size == file.size }.map { listOf(it) } }
        // In the order of their numbers: part2 before part10.
        val rest = picked.filter { p -> files.none { it.size == p.size } }
            .sortedBy { p -> p.name.replace(Regex("\\d+")) { it.value.padStart(20, '0') } }
        return whole.map { (file, same) ->
            file to if (same.isEmpty() && rest.size > 1 && rest.sumOf { it.size } == file.size) listOf(rest) else same
        }.filter { (_, sources) -> sources.isNotEmpty() }
    }

    /** Whether some of [picked] may belong to [spec], going by size. */
    fun recognizes(spec: AudioModelSpec, picked: List<PickedFile>): Boolean = match(spec, picked).isNotEmpty()

    /**
     * Takes the files of [spec] from [picked] instead of the network, each
     * checked like a downloaded one. Names do not matter, but those of the
     * parts of a split file have to be in order. What was good is kept when
     * others are still missing, for another import or for a download.
     */
    suspend fun import(spec: AudioModelSpec, picked: List<PickedFile>, onProgress: (Long) -> Unit) = withContext(Dispatchers.IO) {
        if (isDownloaded(spec)) return@withContext
        val staging = staging(spec)
        if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Cannot write to the model storage")
        val missing = missing(spec)
        val matches = match(spec, picked)
        if (matches.isEmpty()) throw IOException("None of these files belongs to this model. It needs ${describe(spec, missing.files)}")
        requireSpace(staging, matches.sumOf { (file, _) -> file.size } + missing.packed.sumOf { it.size })

        var done = spec.downloadBytes - missing.files.sumOf { it.size }
        onProgress(done)
        // Apart from what a broken download left, which stays.
        val copy = File(staging, IMPORT)
        val added = mutableListOf<File>()
        try {
            for ((file, sources) in matches) {
                if (sources.none { copyPicked(it, file, copy) { bytes -> onProgress(done + bytes) } }) {
                    throw IOException("This is not the version of ${describe(spec, listOf(file))} that the app needs, or it is damaged")
                }
                val target = File(staging, file.path)
                target.parentFile?.mkdirs()
                if (!copy.renameTo(target)) throw IOException("Cannot save ${file.path}")
                added += target
                part(staging, file).delete()
                done += file.size
            }
        } catch (e: CancellationException) {
            added.forEach { it.delete() }
            throw e
        } finally {
            copy.delete()
        }
        val left = missing(spec).files
        if (left.isNotEmpty()) throw IOException("Still missing: ${describe(spec, left)}")
        complete(spec, missing.packed, staging, onProgress)
    }

    /** Whether [parts], one after another, are [file]; then they are in [copy]. */
    private suspend fun copyPicked(parts: List<PickedFile>, file: AudioModelFile, copy: File, onProgress: (Long) -> Unit): Boolean {
        copy.delete()
        return try {
            concatenated(parts.map { it.open }).use { copyVerified(it, file, copy, onProgress) }
            true
        } catch (_: WrongContents) {
            false
        }
    }

    private fun describe(spec: AudioModelSpec, files: List<AudioModelFile>): String {
        val names = files.take(3).map { file ->
            val name = if (file.path == ARCHIVE) spec.archive!!.url.substringAfterLast('/') else file.path
            "$name (${"%,d".format(Locale.ROOT, file.size)} bytes)"
        }
        return names.joinToString() + if (files.size > 3) " and ${files.size - 3} more" else ""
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
        var call: Call? = null
        // Unblocks a read that is waiting for a stalled connection.
        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                call?.cancel()
            }
        }

        fun get(address: String, range: String?): Response {
            val request = Request.Builder().url(address)
            if (range != null) request.header("Range", "bytes=$range")
            val next = client.newCall(request.build())
            call = next
            ensureActive()
            return next.execute()
        }
        try {
            get(url, "$have-".takeIf { have > 0 }).use { response ->
                if (response.code == 404) {
                    joined(url, file, have, ::get).use { copyVerified(it, file, part, onProgress) }
                    return@use
                }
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

    /**
     * What follows the first [have] bytes of [file], published in parts:
     * `url.part0`, `url.part1` and so on. All are looked up before the first
     * is fetched, so that a missing one does not cost a long download.
     */
    private fun joined(url: String, file: AudioModelFile, have: Long, get: (String, String?) -> Response): InputStream {
        val sizes = mutableListOf<Long>()
        while (sizes.sum() < file.size) {
            val size = get("$url$PART_SUFFIX${sizes.size}", "0-0").use { response ->
                when {
                    response.code == 404 && sizes.isEmpty() -> throw IOException("The server answered 404")
                    response.code == 404 -> throw IOException("The server lacks ${file.path}$PART_SUFFIX${sizes.size}")
                    !response.isSuccessful -> throw IOException("The server answered ${response.code}")
                    response.code == 206 -> response.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                    else -> response.body?.contentLength()
                }
            }
            if (size == null || size <= 0) throw IOException("The server does not say how long the parts are")
            sizes += size
        }
        if (sizes.sum() != file.size) throw IOException("The parts of ${file.path} on the server are not those the app needs")

        var skip = have
        val rest = sizes.mapIndexedNotNull { i, size ->
            val from = skip.coerceAtMost(size)
            skip -= from
            if (from == size) null else i to from
        }
        return concatenated(
            rest.map { (i, from) ->
                {
                    val response = get("$url$PART_SUFFIX$i", "$from-".takeIf { from > 0 })
                    if (!response.isSuccessful || (from > 0 && response.code != 206)) {
                        response.close()
                        throw IOException("The server answered ${response.code}")
                    }
                    response.body?.byteStream() ?: throw IOException("The server sent nothing")
                }
            },
        )
    }

    /** One after another, each opened when its turn comes. */
    private fun concatenated(inputs: List<() -> InputStream>): InputStream {
        val left = inputs.iterator()
        return SequenceInputStream(
            object : Enumeration<InputStream> {
                override fun hasMoreElements() = left.hasNext()
                override fun nextElement() = left.next()()
            },
        )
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
            throw WrongContents("${file.path} arrived damaged")
        }
        onProgress(size)
    }

    /** Deletes the model and whatever an unfinished download left. */
    fun delete(spec: AudioModelSpec) {
        val gone = staging(spec).deleteRecursively() and directory(spec).deleteRecursively()
        if (!gone) throw IOException("Cannot delete the model")
    }

    private class WrongContents(message: String) : IOException(message)

    companion object {
        /** Name under the models directory; reserved, see ModelRepository.isReservedModelId. */
        const val FOLDER = "audio"
        private const val STAGING = ".staging"
        private const val PART_SUFFIX = ".part"
        private const val ARCHIVE = ".archive"
        private const val IMPORT = ".import"
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP = 1L shl 20
        private const val SPACE_MARGIN = 256L shl 20
    }
}
