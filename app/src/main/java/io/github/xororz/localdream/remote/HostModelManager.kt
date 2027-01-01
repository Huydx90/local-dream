package io.github.xororz.localdream.remote

import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.xororz.localdream.audio.AudioException
import io.github.xororz.localdream.audio.AudioRuntimeRegistry
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.data.UpscalerRepository
import io.github.xororz.localdream.service.BackendService
import io.github.xororz.localdream.service.ModelDownloadService
import io.github.xororz.localdream.service.ModelDownloadService.DownloadState
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Model management for the web page that [RemoteHostServer] serves: what the
 * model screens of the app do, short of importing files. Models are named by
 * their id only, and only ids the app itself lists are accepted, so a request
 * can never point at a path.
 */
class HostModelManager(private val context: Context) {
    private class Refusal(val status: Int, val code: String, message: String) : Exception(message)

    private val repository get() = ModelRepository.getInstance(context)
    private val upscalers get() = UpscalerRepository.getInstance(context)
    private val audio get() = AudioRuntimeRegistry.getInstance(context)

    fun handle(method: String, action: String, body: JSONObject): RemoteHostServer.Response = try {
        when ("$method $action") {
            "GET models" -> ok(models())
            "GET status" -> ok(status())
            "POST download" -> change { download(body) }
            "POST cancel" -> change { cancel(body) }
            "POST delete" -> change { delete(body) }
            "POST load" -> change { audio.load(audioId(body)) }
            "POST unload" -> change { audio.unload(audioId(body)) }
            else -> refused(404, "not_found", "not found")
        }
    } catch (e: Refusal) {
        refused(e.status, e.code, e.message.orEmpty())
    } catch (e: AudioException) {
        refused(e.error.httpStatus, e.error.name.lowercase(), e.message)
    } catch (e: Exception) {
        // Details go to the log only: they can name files or internals.
        Log.e(TAG, "$method $action failed", e)
        refused(500, "failed", "The request failed.")
    }

    private fun ok(json: JSONObject) = RemoteHostServer.Response(200, json)

    private fun refused(status: Int, code: String, message: String) = RemoteHostServer.Response(status, JSONObject().put("error", message).put("code", code))

    // One change at a time, so that two requests cannot both find nothing running.
    private fun change(block: () -> Unit): RemoteHostServer.Response = synchronized(this) {
        if (ModelStorage.moveState.value is ModelStorage.MoveState.Moving) {
            throw Refusal(409, "moving", "The models are being moved.")
        }
        block()
        ok(status())
    }

    /** Everything there is, read from the disk anew. */
    private fun models(): JSONObject {
        runBlocking {
            repository.refreshAllModels()
            upscalers.ensureLoaded()
            upscalers.upscalers.forEach { upscalers.refreshUpscalerState(it.id) }
        }
        audio.refresh()
        val npu = Model.isDeviceSupported()
        return status()
            .put("free_bytes", Model.getModelsDir(context).usableSpace)
            .put(
                "image",
                JSONArray(
                    repository.models.map {
                        JSONObject()
                            .put("id", it.id)
                            .put("name", it.name)
                            .put("description", it.description)
                            .put("group", group(it))
                            .put("size", it.approximateSize)
                            .put("custom", it.isCustom)
                            .put("downloaded", it.isDownloaded)
                            .put("supported", npu || it.runOnCpu || it.isCustom)
                    },
                ),
            )
            .put(
                "upscaler",
                JSONArray(
                    upscalers.upscalers.map {
                        JSONObject()
                            .put("id", it.id)
                            .put("name", it.name)
                            .put("description", it.description)
                            .put("downloaded", it.isDownloaded)
                    },
                ),
            )
    }

    /** What can change from one second to the next; cheap enough to poll. */
    private fun status(): JSONObject {
        val download = when (val state = ModelDownloadService.downloadState.value) {
            is DownloadState.Idle -> null
            is DownloadState.Downloading -> progress(state.modelId, "downloading").put("downloaded", state.downloadedBytes).put("total", state.totalBytes)
            is DownloadState.Extracting -> progress(state.modelId, "extracting")
            is DownloadState.Success -> progress(state.modelId, "done")
            is DownloadState.Error -> progress(state.modelId, "error").put("message", state.message)
        }
        val serving = BackendService.servingModelId.value.takeIf { isBackendUp() }
        return JSONObject()
            .put("download", download ?: JSONObject.NULL)
            .put("serving", serving ?: JSONObject.NULL)
            .put(
                "audio",
                JSONArray(
                    audio.specs.map { audio.status(it.id).value }.map {
                        JSONObject()
                            .put("id", it.spec.id)
                            .put("type", it.spec.type.wireName)
                            .put("name", "${it.spec.name} ${it.spec.version}")
                            .put("description", "${it.spec.format} · ${it.spec.backend}")
                            .put("state", it.state.name.lowercase())
                            .put("downloaded", it.downloaded)
                            .put("loaded", it.loaded)
                            .put("downloaded_bytes", it.downloadedBytes)
                            .put("download_bytes", it.spec.downloadBytes)
                            .put("size_bytes", it.spec.totalBytes)
                            .put("upgrade_bytes", if (it.canUpgrade) it.upgradeBytes else 0)
                            .put("error", it.error ?: JSONObject.NULL)
                    },
                ),
            )
    }

    private fun group(model: Model) = when {
        model.isDit -> "dit"
        model.runOnCpu -> "cpu"
        else -> "npu"
    }

    private fun progress(id: String, state: String) = JSONObject().put("id", id).put("state", state)

    private fun isBackendUp() = when (BackendService.backendState.value) {
        is BackendService.BackendState.Starting, is BackendService.BackendState.Running -> true
        else -> false
    }

    private fun download(body: JSONObject) {
        when (body.optString("kind")) {
            KIND_AUDIO -> audio.download(audioId(body), upgrade = body.optBoolean("upgrade"))

            KIND_IMAGE -> {
                val model = image(body)
                if (model.isCustom || model.isDownloaded) throw Refusal(409, "downloaded", "The model is there already.")
                if (!Model.isDeviceSupported() && !model.runOnCpu) {
                    throw Refusal(409, "unsupported", "This device cannot run the model.")
                }
                start { model.startDownload(context) }
            }

            KIND_UPSCALER -> {
                val model = upscaler(body)
                if (model.isDownloaded) throw Refusal(409, "downloaded", "The model is there already.")
                start { model.startDownload(context) }
            }

            else -> throw unknownKind()
        }
    }

    // The service runs one download; a second one would end the first.
    private fun start(block: () -> Unit) {
        val state = ModelDownloadService.downloadState
        if (isDownloading()) throw Refusal(409, "download_running", "Another model is being downloaded.")
        block()
        // The service starts on the main thread, a moment later.
        runBlocking {
            withTimeoutOrNull(SERVICE_START_MS) {
                while (state.value is DownloadState.Idle) delay(20)
            }
        }
    }

    private fun isDownloading() = when (ModelDownloadService.downloadState.value) {
        is DownloadState.Downloading, is DownloadState.Extracting -> true
        else -> false
    }

    private fun cancel(body: JSONObject) {
        if (body.optString("kind") == KIND_AUDIO) {
            audio.cancelDownload(audioId(body))
        } else if (isDownloading()) {
            context.startService(
                Intent(context, ModelDownloadService::class.java)
                    .setAction(ModelDownloadService.ACTION_CANCEL_DOWNLOAD),
            )
        }
    }

    private fun delete(body: JSONObject) {
        val kind = body.optString("kind")
        if (kind == KIND_AUDIO) return audio.delete(audioId(body))
        val id = when (kind) {
            KIND_IMAGE -> image(body).id
            KIND_UPSCALER -> upscaler(body).id
            else -> throw unknownKind()
        }
        val download = ModelDownloadService.downloadState.value
        if ((download as? DownloadState.Downloading)?.modelId == id || (download as? DownloadState.Extracting)?.modelId == id) {
            throw Refusal(409, "download_running", "The model is being downloaded.")
        }
        // An upscaler runs inside the backend of any model, or in one of its own.
        val serving = BackendService.servingModelId.value
        if (isBackendUp() && (serving == id || kind == KIND_UPSCALER)) {
            throw Refusal(409, "in_use", "The model is running. Stop it first.")
        }
        val deleted = runBlocking {
            if (kind == KIND_IMAGE) {
                image(body).deleteModel(context, keepHistory = body.optBoolean("keep_history", true))
                    .also { repository.refreshAllModels() }
            } else {
                File(Model.getModelsDir(context), id).deleteRecursively()
                    .also { upscalers.refreshUpscalerState(id) }
            }
        }
        if (!deleted) throw Refusal(500, "failed", "The model could not be deleted.")
    }

    private fun image(body: JSONObject): Model {
        runBlocking { repository.ensureLoaded() }
        return repository.models.find { it.id == body.optString("id") } ?: throw unknownModel()
    }

    private fun upscaler(body: JSONObject) = runBlocking { upscalers.ensureLoaded() }.let {
        upscalers.upscalers.find { it.id == body.optString("id") } ?: throw unknownModel()
    }

    private fun audioId(body: JSONObject): String = body.optString("id").takeIf { id -> audio.specs.any { it.id == id } } ?: throw unknownModel()

    private fun unknownModel() = Refusal(404, "not_found", "There is no such model.")

    private fun unknownKind() = Refusal(400, "invalid", "'kind' must be image, upscaler or audio.")

    private companion object {
        const val TAG = "HostModelManager"
        const val KIND_IMAGE = "image"
        const val KIND_UPSCALER = "upscaler"
        const val KIND_AUDIO = "audio"
        const val SERVICE_START_MS = 2000L
    }
}
