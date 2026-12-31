package io.github.xororz.localdream.data

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Filesystem boundary for MediaPipe audio bundles.
 *
 * Audio models deliberately live outside [ModelStorage.modelsDir] because that
 * directory is scanned by the native image backend. Keep the upstream bundle
 * filenames intact: MediaPipe uses them to identify the LiteRT-LM task/model.
 */
object AudioModelStorage {
    enum class Model(
        val id: String,
        val fileName: String,
        val downloadUrl: String,
        val sha256: String,
        val estimatedSizeBytes: Long,
        val license: String,
    ) {
        PARAKEET(
            id = "parakeet_tdt_v3",
            fileName = "parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/parakeet-tdt-0.6b-v3/resolve/main/parakeet_tdt_0.6b_v3_5s_i8_stateful.litertlm",
            sha256 = "66c5a74cf6c2c1d2b990901f6cece5bb53e3214dbceafa0989900a6f0eeb3504",
            estimatedSizeBytes = 615L * 1024L * 1024L,
            license = "CC-BY-4.0",
        ),
        KOKORO(
            id = "kokoro_82m_gpu",
            fileName = "kokoro_int8_gpu_fp16.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Kokoro-82M/resolve/bf1c2405642aa310bd210205c22d3ae1abc253fb/kokoro_int8_gpu_fp16.litertlm",
            sha256 = "1ef178b127ec48c737daf17eabb4cea5f6b3ffbc510aced270fe5c267bbeac52",
            estimatedSizeBytes = 295L * 1024L * 1024L,
            license = "Apache-2.0",
        ),
    }

    fun directory(context: Context): File = ModelStorage.audioModelsDir(context)

    fun modelFile(context: Context, model: Model): File = File(directory(context), model.fileName)

    fun partialFile(context: Context, model: Model): File =
        File(directory(context), "${model.fileName}.part")

    fun isInstalled(context: Context, model: Model): Boolean =
        isValid(modelFile(context, model), model.sha256)

    /**
     * Validates a completed download before it can become visible to a loader.
     * A temporary file is renamed atomically where possible; a failed copy
     * leaves the existing installed bundle untouched.
     */
    fun install(context: Context, model: Model, downloadedFile: File): File {
        if (!isValid(downloadedFile, model.sha256)) {
            throw IOException("Invalid or incomplete audio model: ${model.fileName}")
        }
        return installVerified(context, model, downloadedFile)
    }

    /** Installs a file only after the caller has verified its model checksum. */
    internal fun installVerified(context: Context, model: Model, downloadedFile: File): File {
        if (!downloadedFile.isFile || downloadedFile.length() <= 0L) {
            throw IOException("Audio model download is missing or empty: ${model.fileName}")
        }
        val target = modelFile(context, model)
        val staged = File(target.parentFile, "${target.name}.installing")
        target.parentFile?.let {
            if (!it.exists() && !it.mkdirs()) throw IOException("Cannot create audio model directory")
        }
        if (downloadedFile.canonicalFile.parentFile == target.parentFile?.canonicalFile) {
            // The downloader writes beside the final file, so a same-volume
            // move avoids a second ~600 MB copy and preserves the old target
            // until the checksum has passed.
            try {
                Files.move(downloadedFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                throw IOException("Cannot install audio model: ${model.fileName}", e)
            }
            return target
        }
        staged.delete()
        try {
            downloadedFile.copyTo(staged, overwrite = true)
            if (!isValid(staged, model.sha256)) {
                throw IOException("Audio model verification failed after staging")
            }
            try {
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                throw IOException("Cannot install audio model: ${model.fileName}", e)
            }
            return target
        } finally {
            staged.delete()
        }
    }

    fun isValid(file: File, expectedSha256: String): Boolean =
        file.isFile && file.length() > 0L &&
            runCatching { sha256(file).equals(expectedSha256, ignoreCase = true) }.getOrDefault(false)

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
