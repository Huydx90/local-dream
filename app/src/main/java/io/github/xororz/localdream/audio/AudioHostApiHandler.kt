package io.github.xororz.localdream.audio

import android.content.Context
import android.os.Build
import android.util.Base64
import com.google.mediapipe.tasks.audio.audiotranscriber.AudioTranscriberResult
import com.google.mediapipe.tasks.audio.texttospeech.AudioResult
import io.github.xororz.localdream.data.AudioModelStorage
import io.github.xororz.localdream.remote.AudioHostHandler
import io.github.xororz.localdream.service.AudioModelDownloadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Host-mode bridge between the bounded HTTP server and the independent
 * Parakeet/Kokoro task instances.
 */
class AudioHostApiHandler(
    context: Context,
    private val parakeet: ParakeetRuntime,
    private val kokoro: KokoroRuntime,
) : AudioHostHandler {
    private val appContext = context.applicationContext
    private val asrLock = Any()
    private val ttsLock = Any()

    override fun health(): JSONObject = JSONObject()
        .put("app", "localdream-audio")
        .put("protocol", PROTOCOL_VERSION)
        .put("device", Build.MODEL)
        .put("engines", JSONObject()
            .put("parakeet", parakeet.status.state.name.lowercase())
            .put("kokoro", kokoro.status.state.name.lowercase()))

    override fun models(): JSONObject {
        val models = JSONArray()
        AudioModelStorage.Model.entries.forEach { model ->
            val file = AudioModelStorage.modelFile(appContext, model)
            models.put(
                JSONObject()
                    .put("id", model.id)
                    .put("file_name", model.fileName)
                    .put("installed", file.isFile && file.length() > 0L)
                    .put("size_bytes", if (file.isFile) file.length() else 0L)
                    .put("estimated_size_bytes", model.estimatedSizeBytes)
                    .put("license", model.license),
            )
        }
        return JSONObject()
            .put("models", models)
            .put("download", downloadStateJson())
            .put("kokoro_voices", JSONArray().apply {
                kokoro.voices.forEach { voice ->
                    put(
                        JSONObject()
                            .put("id", voice.voiceId)
                            .put("name", voice.displayName)
                            .put("locale", voice.locale),
                    )
                }
            })
            .put("runtimes", JSONObject()
                .put("parakeet", snapshotJson(parakeet.status))
                .put("kokoro", snapshotJson(kokoro.status)))
    }

    override fun download(modelId: String): JSONObject {
        val model = modelByShortId(modelId)
        val installedFile = AudioModelStorage.modelFile(appContext, model)
        if (installedFile.isFile && AudioModelStorage.isValid(installedFile, model.sha256)) {
            return JSONObject().put("queued", false).put("installed", true).put("model_id", model.id)
        }
        val accepted = AudioModelDownloadService.enqueue(appContext, model)
        if (!accepted) throw IllegalStateException("Audio model download is busy or an audio runtime is loaded")
        return JSONObject().put("queued", true).put("model_id", model.id)
    }

    override fun load(modelId: String): JSONObject {
        return when (modelId) {
            "parakeet" -> {
                val file = AudioModelStorage.modelFile(appContext, AudioModelStorage.Model.PARAKEET)
                if (!file.isFile) throw IllegalStateException("Download Parakeet before loading it")
                synchronized(asrLock) {
                    val state = parakeet.load(appContext, file)
                    snapshotJson(state)
                }
            }
            "kokoro" -> {
                val file = AudioModelStorage.modelFile(appContext, AudioModelStorage.Model.KOKORO)
                if (!file.isFile) throw IllegalStateException("Download Kokoro before loading it")
                synchronized(ttsLock) {
                    runBlocking(Dispatchers.IO) {
                        snapshotJson(kokoro.load(appContext, file))
                    }
                }
            }
            else -> throw IllegalArgumentException("Unknown audio model: $modelId")
        }
    }

    override fun unload(modelId: String): JSONObject {
        return when (modelId) {
            "parakeet" -> synchronized(asrLock) {
                parakeet.unload()
                snapshotJson(parakeet.status)
            }
            "kokoro" -> synchronized(ttsLock) {
                runBlocking(Dispatchers.IO) {
                    kokoro.unload()
                    snapshotJson(kokoro.status)
                }
            }
            else -> throw IllegalArgumentException("Unknown audio model: $modelId")
        }
    }

    override fun transcribe(samples: FloatArray): JSONObject =
        synchronized(asrLock) { transcribeLocked(samples) { _, _ -> } }

    override fun transcribeStream(
        samples: FloatArray,
        emit: (String, JSONObject) -> Unit,
    ): JSONObject = synchronized(asrLock) { transcribeLocked(samples, emit) }

    private fun transcribeLocked(
        samples: FloatArray,
        emit: (String, JSONObject) -> Unit,
    ): JSONObject {
        require(samples.isNotEmpty()) { "No audio samples received" }
        ensureParakeetLoaded()

        val finalized = linkedMapOf<Long, JSONObject>()
        var latestText = ""
        try {
            var offset = 0
            while (offset < samples.size) {
                val end = (offset + ASR_CHUNK_SAMPLES).coerceAtMost(samples.size)
                val chunk = samples.copyOfRange(offset, end)
                val result = parakeet.transcribe(chunk, endOfStream = false)
                latestText = result.text
                result.segments().forEach { segment ->
                    val json = segmentJson(segment)
                    if (segment.isFinal()) {
                        finalized[segment.fromTimestampMs()] = json
                        emit("segment", json)
                    } else {
                        emit("partial", json)
                    }
                }
                offset = end
            }

            val flushed = parakeet.finishStream()
            latestText = flushed.text.ifBlank { latestText }
            flushed.segments().forEach { segment ->
                val json = segmentJson(segment)
                if (segment.isFinal()) {
                    finalized[segment.fromTimestampMs()] = json
                    emit("segment", json)
                } else {
                    emit("partial", json)
                }
            }
        } catch (e: Exception) {
            // A failed inference or a disconnected SSE client must not leave
            // partial stream state for the next independent request.
            runCatching { parakeet.unload() }
            throw e
        }

        val segments = JSONArray()
        finalized.values.forEach { segments.put(it) }
        val transcript = finalized.values
            .mapNotNull { it.optString("transcript").takeIf { it.isNotBlank() } }
            .joinToString(" ")
            .ifBlank { latestText }

        return JSONObject()
            .put("text", transcript)
            .put("segments", segments)
            .put("sample_rate_hz", PcmAudioCodec.ASR_SAMPLE_RATE_HZ)
            .put("is_final", true)
    }

    override fun synthesize(request: JSONObject): ByteArray = synchronized(ttsLock) {
        ensureKokoroLoaded()
        val text = request.optString("text")
        val voiceId = request.optString("voice_id", KokoroRuntime.DEFAULT_VOICE)
        val audio: AudioResult = runBlocking(Dispatchers.IO) {
            kokoro.synthesize(text, voiceId)
        }
        PcmAudioCodec.encodeWavPcm16(audio.samples, audio.sampleRateHz)
    }

    override fun synthesizeStream(
        request: JSONObject,
        emit: (String, JSONObject) -> Unit,
    ): JSONObject = synchronized(ttsLock) {
        ensureKokoroLoaded()
        val text = request.optString("text")
        val voiceId = request.optString("voice_id", KokoroRuntime.DEFAULT_VOICE)
        var chunks = 0
        var totalSamples = 0L
        runBlocking(Dispatchers.IO) {
            kokoro.stream(text, voiceId) { chunk ->
                val encoded = PcmAudioCodec.encodeFloat32Le(chunk.samples)
                emit(
                    "audio",
                    JSONObject()
                        .put("sample_rate_hz", chunk.sampleRateHz)
                        .put("channels", 1)
                        .put("format", "f32le")
                        .put("samples_base64", Base64.encodeToString(encoded, Base64.NO_WRAP)),
                )
                chunks += 1
                totalSamples += chunk.samples.size
            }
        }
        return JSONObject()
            .put("sample_rate_hz", PcmAudioCodec.TTS_SAMPLE_RATE_HZ)
            .put("channels", 1)
            .put("format", "f32le")
            .put("chunks", chunks)
            .put("total_samples", totalSamples)
    }

    private fun ensureParakeetLoaded() {
        if (parakeet.status.state == ParakeetRuntime.State.READY) return
        val file = AudioModelStorage.modelFile(appContext, AudioModelStorage.Model.PARAKEET)
        if (!file.isFile) throw IllegalStateException("Parakeet model is not installed; POST /models/parakeet/download")
        parakeet.load(appContext, file)
    }

    private fun ensureKokoroLoaded() {
        if (kokoro.status.state == KokoroRuntime.State.READY) return
        val file = AudioModelStorage.modelFile(appContext, AudioModelStorage.Model.KOKORO)
        if (!file.isFile) throw IllegalStateException("Kokoro model is not installed; POST /models/kokoro/download")
        runBlocking(Dispatchers.IO) { kokoro.load(appContext, file) }
    }

    private fun segmentJson(segment: AudioTranscriberResult.Segment): JSONObject =
        JSONObject()
            .put("transcript", segment.transcript())
            .put("is_final", segment.isFinal())
            .put("from_timestamp_ms", segment.fromTimestampMs())
            .put("to_timestamp_ms", segment.toTimestampMs())

    private fun snapshotJson(snapshot: ParakeetRuntime.Snapshot): JSONObject =
        JSONObject()
            .put("state", snapshot.state.name.lowercase())
            .put("delegate", snapshot.delegate)
            .put("model_name", snapshot.modelName)
            .put("error", snapshot.error)

    private fun snapshotJson(snapshot: KokoroRuntime.Snapshot): JSONObject =
        JSONObject()
            .put("state", snapshot.state.name.lowercase())
            .put("delegate", snapshot.delegate)
            .put("model_name", snapshot.modelName)
            .put("voice_count", snapshot.voiceCount)
            .put("error", snapshot.error)

    private fun downloadStateJson(): JSONObject {
        val state = AudioModelDownloadService.downloadState.value
        return when (state) {
            AudioModelDownloadService.DownloadState.Idle -> JSONObject().put("state", "idle")
            is AudioModelDownloadService.DownloadState.Queued ->
                JSONObject().put("state", "queued").put("model_id", state.modelId)
            is AudioModelDownloadService.DownloadState.Downloading ->
                JSONObject().put("state", "downloading")
                    .put("model_id", state.modelId)
                    .put("downloaded_bytes", state.downloadedBytes)
                    .put("total_bytes", state.totalBytes)
            is AudioModelDownloadService.DownloadState.Verifying ->
                JSONObject().put("state", "verifying").put("model_id", state.modelId)
            is AudioModelDownloadService.DownloadState.Installing ->
                JSONObject().put("state", "installing").put("model_id", state.modelId)
            is AudioModelDownloadService.DownloadState.Success ->
                JSONObject().put("state", "success").put("model_id", state.modelId)
            is AudioModelDownloadService.DownloadState.Error ->
                JSONObject().put("state", "error").put("model_id", state.modelId).put("message", state.message)
        }
    }

    private fun modelByShortId(id: String): AudioModelStorage.Model = when (id) {
        "parakeet" -> AudioModelStorage.Model.PARAKEET
        "kokoro" -> AudioModelStorage.Model.KOKORO
        else -> throw IllegalArgumentException("Unknown audio model: $id")
    }

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val ASR_CHUNK_SAMPLES = 8_000 // 500 ms at 16 kHz
    }
}
