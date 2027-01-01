package io.github.xororz.localdream.audio

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import io.github.xororz.localdream.BuildConfig
import io.github.xororz.localdream.data.GenerationPreferences
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.data.RunStats
import io.github.xororz.localdream.service.AudioDownloadService
import io.github.xororz.localdream.utils.Http
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class AudioModelState { NOT_DOWNLOADED, DOWNLOADING, DOWNLOADED, LOADING, LOADED, UNLOADING, ERROR }

/** What is known about a model right now. Files and engine decide it, never the UI. */
data class AudioModelStatus(
    // The variant in use, or the one a download would get.
    val spec: AudioModelSpec,
    val state: AudioModelState,
    // Also true for a model whose files are complete but that failed to load.
    val downloaded: Boolean,
    val downloadedBytes: Long = if (downloaded) spec.downloadBytes else 0L,
    val error: String? = null,
    // A better variant that could be downloaded beside [spec].
    val upgrade: AudioModelSpec? = null,
    // What the download of [upgrade] would take.
    val upgradeBytes: Long = upgrade?.downloadBytes ?: 0L,
    // While [state] is DOWNLOADING: the files come from the device, not the network.
    val importing: Boolean = false,
) {
    val loaded: Boolean get() = state == AudioModelState.LOADED
    val canDownload: Boolean
        get() = !downloaded && (state == AudioModelState.NOT_DOWNLOADED || state == AudioModelState.ERROR)
    val canLoad: Boolean
        get() = downloaded && (state == AudioModelState.DOWNLOADED || state == AudioModelState.ERROR)
    val canUpgrade: Boolean get() = canLoad && upgrade != null
    val canImport: Boolean get() = canDownload || canUpgrade
    val canDelete: Boolean
        get() = canLoad || state == AudioModelState.ERROR
}

/**
 * The audio models and their engines: what is downloaded, what is loaded, and
 * who may use an engine when.
 *
 * The models share nothing. Each has its own state, lock, queue and thread,
 * so a transcription and a synthesis run at the same time, and loading or
 * unloading one never touches the other. Requests for the same engine run one
 * after another, up to [MAX_PENDING] of them.
 *
 * Specs with the same id are variants of one model, the preferred one first
 * and the one that runs everywhere last. Clients see one model; the registry
 * takes the first variant that works.
 */
class AudioRuntimeRegistry(
    private val storage: AudioModelStorage,
    private val asr: AsrRuntime,
    private val tts: TtsRuntime,
    private val phonemes: (AudioModelSpec) -> PhonemeRuntime,
    private val scope: CoroutineScope,
    // Runs the block unless the model files are being moved; null if they are.
    private val unlessMoving: (() -> Unit) -> Unit? = { it() },
    private val availableMemory: () -> Long = { Long.MAX_VALUE },
    private val onDownloadStarted: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val queueTimeoutMs: Long = QUEUE_TIMEOUT_MS,
    private val npuGuard: NpuGuard? = null,
    // A finished run: the model, seconds of sound heard or spoken, and the time it took.
    private val onRun: (spec: AudioModelSpec, seconds: Double, ms: Long) -> Unit = { _, _, _ -> },
    specs: List<AudioModelSpec> = AudioModels.ALL,
) {
    private val slots = specs.groupBy { it.id }.values.map { variants ->
        val runtime = when (variants.first().type) {
            AudioModelType.ASR -> asr
            AudioModelType.TTS -> tts
            AudioModelType.PHONEMES -> phonemes(variants.first())
        }
        Slot(variants, runtime)
    }

    /** One per model: the variant in use now. */
    val specs: List<AudioModelSpec> get() = slots.map { it.status.value.spec }
    val voices: List<String> get() = tts.voices
    val asrLanguage: String get() = asr.language

    /** Sample rate of the synthesized audio. Certain only while the model is loaded. */
    val ttsSampleRate: Int get() = tts.sampleRate

    fun status(id: String): StateFlow<AudioModelStatus> = slot(id).status

    /** Whether model files are in use, so they must not be moved now. */
    fun isBusy(): Boolean = slots.any {
        when (it.status.value.state) {
            AudioModelState.DOWNLOADING,
            AudioModelState.LOADING,
            AudioModelState.LOADED,
            AudioModelState.UNLOADING,
            -> true

            else -> false
        }
    }

    /** How many requests for the model are running, waiting or uploading. */
    fun pending(id: String): Int = slot(id).pending()

    /** Looks at the disk again, for files that changed behind the app's back. */
    fun refresh() = slots.forEach { it.refresh() }

    /**
     * Starts a download, or does nothing if one is running or the model is
     * there. With [upgrade] a better variant is fetched even then.
     */
    fun download(id: String, thenLoad: Boolean = false, upgrade: Boolean = false) = slot(id).download(thenLoad, upgrade)

    /** Like [download], from files on the device. Takes the variant they belong to. */
    fun import(id: String, picked: List<PickedFile>) = slot(id).import(picked)

    /** Also cancels an import. */
    fun cancelDownload(id: String) = slot(id).cancelDownload()

    /** Starts loading. Joins a load in progress, so a model is never loaded twice. */
    fun load(id: String): Deferred<Unit> = slot(id).load()

    /** Refuses new requests at once, then frees the model when the running one is done. */
    fun unload(id: String): Deferred<Unit> = slot(id).unload()

    fun delete(id: String) = slot(id).delete()

    /**
     * Holds a place in the queue of the engine of [type] while [block] runs, so
     * that a request is turned away before its body is read, not after.
     */
    suspend fun <T> admit(type: AudioModelType, block: suspend () -> T): T = slot(type).admit(block = block)

    /** Transcribes [samples]. Call within [admit]. */
    suspend fun transcribe(samples: FloatArray, sampleRate: Int): String = slot(AudioModelType.ASR).run("transcribe", { samples.size.toDouble() / sampleRate }) {
        asr.transcribe(samples, sampleRate)
    }

    /** Speaks [text], one sentence per call of [onSamples]. Call within [admit]. */
    suspend fun synthesize(text: String, voice: String, speed: Float, onSamples: (FloatArray) -> Unit) {
        val job = currentCoroutineContext().job
        var spoken = 0L
        slot(AudioModelType.TTS).run("synthesize", { spoken.toDouble() / tts.sampleRate }) {
            tts.synthesize(text, voice, speed) { samples ->
                spoken += samples.size
                onSamples(samples)
                job.isActive
            }
        }
        currentCoroutineContext().ensureActive()
    }

    /**
     * Lets [block] use the phoneme model [id]. Unlike the other models it is
     * loaded by the first request, which waits for it.
     */
    suspend fun <T> recognizePhonemes(id: String, seconds: Double, block: (PhonemeRuntime) -> T): T {
        val slot = slot(id)
        val runtime = slot.runtime as? PhonemeRuntime
            ?: throw AudioException(AudioError.MODEL_NOT_FOUND, "'$id' is not a phoneme model.")
        return slot.admit(loaded = false) {
            slot.load().await()
            slot.run("phonemes", { seconds }) { block(runtime) }
        }
    }

    private fun slot(id: String): Slot = slots.firstOrNull { it.id == id }
        ?: throw AudioException(AudioError.MODEL_NOT_FOUND, "There is no such audio model. See GET /models.")

    private fun slot(type: AudioModelType): Slot = slots.first { it.type == type }

    private inner class Slot(private val variants: List<AudioModelSpec>, val runtime: AudioRuntime) {
        val id = variants.first().id
        val type = variants.first().type

        // Did not start here; not tried again until the app restarts.
        private val failed = ConcurrentHashMap.newKeySet<AudioModelSpec>()
        val status = MutableStateFlow(onDisk())

        // Guards every change of state; held only for moments.
        private val lock = Any()

        // Held while the engine works. Fair: requests are served in order.
        private val engine = Mutex()
        private var pending = 0
        private var download: Job? = null
        private var transition: Deferred<Unit>? = null

        // The engine's own thread, let go while nothing needs it.
        private val dispatcher = Executors.newCachedThreadPool { task ->
            Thread(null, task, "audio-$id", ENGINE_STACK_BYTES).apply { isDaemon = true }
        }.asCoroutineDispatcher()

        private fun usable() = variants.filter {
            it === variants.last() || (it !in failed && (!it.npu || npuGuard?.allows() != false))
        }

        private fun onDisk(): AudioModelStatus {
            val usable = usable()
            val have = usable.firstOrNull { storage.isDownloaded(it) }
            val upgrade = usable.first().takeIf { have != null && it != have }
            return AudioModelStatus(
                have ?: usable.first(),
                if (have != null) AudioModelState.DOWNLOADED else AudioModelState.NOT_DOWNLOADED,
                downloaded = have != null,
                upgrade = upgrade,
                upgradeBytes = upgrade?.let { storage.remainingBytes(it) } ?: 0L,
            )
        }

        fun refresh() = synchronized(lock) {
            val now = status.value
            when (now.state) {
                AudioModelState.DOWNLOADED, AudioModelState.NOT_DOWNLOADED -> status.value = onDisk()

                // The error stands until it is retried, unless the files changed.
                AudioModelState.ERROR -> onDisk().let { if (it.downloaded != now.downloaded) status.value = it }

                else -> Unit
            }
        }

        fun download(thenLoad: Boolean, upgrade: Boolean) {
            var started = false
            var ready = false
            unlessMoving {
                synchronized(lock) {
                    refresh()
                    val now = status.value
                    val target = when {
                        now.canDownload -> usable().first()
                        upgrade && now.canUpgrade -> now.upgrade
                        else -> null
                    }
                    if (target != null) {
                        status.value = AudioModelStatus(target, AudioModelState.DOWNLOADING, downloaded = false)
                        download = scope.launch(start = CoroutineStart.LAZY) { runDownload(target, thenLoad, storage::download) }
                        started = true
                    } else {
                        ready = now.canLoad
                    }
                }
            } ?: throw moving()
            if (started) {
                onDownloadStarted()
                download?.start()
            } else if (ready && thenLoad) {
                load()
            }
        }

        fun import(picked: List<PickedFile>) {
            unlessMoving {
                synchronized(lock) {
                    refresh()
                    val now = status.value
                    if (!now.canImport) throw busy("The model is there already or in use.")
                    val wanted = if (now.canDownload) usable() else listOfNotNull(now.upgrade)
                    val target = wanted.firstOrNull { storage.recognizes(it, picked) } ?: wanted.first()
                    status.value = AudioModelStatus(target, AudioModelState.DOWNLOADING, downloaded = false, importing = true)
                    download = scope.launch(start = CoroutineStart.LAZY) {
                        runDownload(target, thenLoad = false) { spec, onProgress -> storage.import(spec, picked, onProgress) }
                    }
                }
            } ?: throw moving()
            onDownloadStarted()
            download?.start()
        }

        private suspend fun runDownload(
            spec: AudioModelSpec,
            thenLoad: Boolean,
            get: suspend (AudioModelSpec, (Long) -> Unit) -> Unit,
        ) {
            val start = System.nanoTime()
            val result = try {
                get(spec) { bytes ->
                    status.value = status.value.copy(downloadedBytes = bytes)
                }
                log("${spec.folder}: got ${spec.downloadBytes shr 20} MB in ${millisSince(start)} ms")
                onDisk()
            } catch (_: CancellationException) {
                log("${spec.folder}: download cancelled")
                onDisk()
            } catch (e: Exception) {
                log("${spec.folder}: download failed: $e")
                // Another variant may still be there and can be loaded.
                onDisk().copy(state = AudioModelState.ERROR, error = e.message ?: e.javaClass.simpleName)
            }
            synchronized(lock) {
                download = null
                status.value = result
            }
            // A move may have started meanwhile; the model can still be loaded by hand.
            if (thenLoad && result.downloaded) runCatching { load() }
        }

        fun cancelDownload() = synchronized(lock) { download?.cancel() ?: Unit }

        fun load(): Deferred<Unit> {
            var job: Deferred<Unit>? = null
            unlessMoving {
                synchronized(lock) {
                    refresh()
                    val now = status.value
                    job = when {
                        now.state == AudioModelState.LOADED -> DONE

                        now.state == AudioModelState.LOADING -> transition

                        now.canLoad -> {
                            status.value = now.copy(state = AudioModelState.LOADING, error = null)
                            scope.async { runLoad() }.also { transition = it }
                        }

                        now.state == AudioModelState.UNLOADING -> throw busy("The model is being unloaded.")

                        else -> throw AudioException(
                            AudioError.MODEL_NOT_DOWNLOADED,
                            "The model '$id' is not downloaded.",
                        )
                    }
                }
            } ?: throw moving()
            return job ?: DONE
        }

        private suspend fun runLoad() {
            var loaded: AudioModelSpec? = null
            var failure: Throwable? = null
            for (spec in usable().filter { storage.isDownloaded(it) }) {
                failure = tryLoad(spec)
                if (failure == null) loaded = spec
                // An AudioException, such as too little memory, says nothing against the variant.
                if (failure == null || failure is AudioException) break
                if (spec !== variants.last()) failed += spec
            }
            val disk = onDisk()
            synchronized(lock) {
                transition = null
                status.value = when {
                    loaded != null -> AudioModelStatus(loaded, AudioModelState.LOADED, downloaded = true)

                    failure == null -> disk

                    else -> disk.copy(
                        state = AudioModelState.ERROR,
                        error = listOfNotNull(
                            "The NPU version does not work here, get the CPU version.".takeIf { !disk.downloaded && failed.isNotEmpty() },
                            failure.message ?: failure.javaClass.simpleName,
                        ).joinToString(" "),
                    )
                }
            }
            if (loaded == null) {
                throw failure as? AudioException
                    ?: AudioException(AudioError.SERVICE_UNAVAILABLE, "The model could not be loaded.", cause = failure)
            }
        }

        /** Null if [spec] is loaded now, or what went wrong. */
        private suspend fun tryLoad(spec: AudioModelSpec): Throwable? {
            val start = System.nanoTime()
            val before = availableMemory()
            val failure = locked {
                try {
                    // Of several variants such a one is not even tried.
                    if (spec.npu && npuGuard?.allows() == false) {
                        throw AudioException(
                            AudioError.SERVICE_UNAVAILABLE,
                            "The NPU stopped the app twice and is not used until the next update. Get the CPU version.",
                        )
                    }
                    if (before < spec.requiredMemoryBytes) {
                        throw AudioException(
                            AudioError.SERVICE_UNAVAILABLE,
                            "Not enough free memory: '$id' needs ${spec.requiredMemoryBytes shr 20} MB, " +
                                "${before shr 20} MB is free.",
                        )
                    }
                    val guard = npuGuard?.takeIf { spec.npu }
                    guard?.starting()
                    try {
                        runtime.load(storage.directory(spec))
                    } finally {
                        guard?.finished()
                    }
                    null
                } catch (e: Throwable) {
                    // Also Errors: a missing native library or no memory must
                    // not take the image engine's process state down with it.
                    runCatching { runtime.release() }
                    e
                }
            }
            if (failure == null) {
                val used = (before - availableMemory()) shr 20
                log("${spec.folder}: loaded in ${millisSince(start)} ms, about $used MB")
            } else {
                log("${spec.folder}: load failed: $failure")
            }
            return failure
        }

        fun unload(): Deferred<Unit> = synchronized(lock) {
            val now = status.value
            when (now.state) {
                AudioModelState.LOADED -> {
                    status.value = now.copy(state = AudioModelState.UNLOADING)
                    scope.async { runUnload() }.also { transition = it }
                }

                AudioModelState.UNLOADING -> transition ?: DONE

                AudioModelState.LOADING -> throw busy("The model is still loading.")

                else -> DONE
            }
        }

        private suspend fun runUnload() {
            // Waits for the running request; those queued behind it are
            // refused as they find the state changed.
            locked { runCatching { runtime.release() }.onFailure { log("$id: release failed: $it") } }
            log("$id: unloaded")
            synchronized(lock) {
                transition = null
                status.value = onDisk()
            }
        }

        fun delete() {
            unlessMoving {
                synchronized(lock) {
                    val state = status.value.state
                    if (state != AudioModelState.NOT_DOWNLOADED && !status.value.canDelete) {
                        throw busy("The model is in use. Unload it first.")
                    }
                    try {
                        variants.forEach { storage.delete(it) }
                    } finally {
                        status.value = onDisk()
                    }
                }
            } ?: throw moving()
        }

        fun pending(): Int = synchronized(lock) { pending }

        suspend fun <T> admit(loaded: Boolean = true, block: suspend () -> T): T {
            synchronized(lock) {
                if (loaded) requireLoaded()
                if (pending >= MAX_PENDING) throw busy("Too many requests are waiting for '$id'.")
                pending++
            }
            try {
                return block()
            } finally {
                synchronized(lock) { pending-- }
            }
        }

        suspend fun <T> run(what: String, seconds: () -> Double, block: () -> T): T {
            var held = false
            withTimeoutOrNull(queueTimeoutMs) {
                engine.lock()
                held = true
            }
            // The flag, not the result: the lock may be taken just as time runs out.
            if (!held) throw busy("'$id' is still working on earlier requests.")
            try {
                synchronized(lock) { requireLoaded() }
                val start = System.nanoTime()
                val result = withContext(dispatcher) {
                    try {
                        block()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: AudioException) {
                        throw e
                    } catch (e: Throwable) {
                        log("$id: $what failed: $e")
                        throw AudioException(AudioError.INFERENCE_ERROR, "The model failed on this request.", cause = e)
                    }
                }
                val ms = millisSince(start)
                log("$id: $what took $ms ms, ${availableMemory() shr 20} MB free")
                // One that was given up halfway says nothing about the speed.
                if (currentCoroutineContext().job.isActive) onRun(status.value.spec, seconds(), ms)
                return result
            } finally {
                engine.unlock()
            }
        }

        private suspend fun <T> locked(block: () -> T): T {
            engine.lock()
            try {
                return withContext(dispatcher) { block() }
            } finally {
                engine.unlock()
            }
        }

        private fun requireLoaded() {
            if (status.value.state != AudioModelState.LOADED) {
                throw AudioException(AudioError.MODEL_NOT_LOADED, "The model '$id' is not loaded.")
            }
        }
    }

    private fun busy(message: String) = AudioException(AudioError.MODEL_BUSY, message, BUSY_RETRY_SECONDS)

    private fun moving() = AudioException(AudioError.SERVICE_UNAVAILABLE, "The models are being moved.")

    private fun millisSince(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    companion object {
        /** Requests per engine that may be running, waiting or uploading at once. */
        const val MAX_PENDING = 4
        private const val TAG = "AudioRuntime"
        private const val BUSY_RETRY_SECONDS = 5
        private const val QUEUE_TIMEOUT_MS = 120_000L
        private const val ENGINE_STACK_BYTES = 4L shl 20
        private val DONE: Deferred<Unit> = CompletableDeferred(Unit)

        @Volatile
        private var instance: AudioRuntimeRegistry? = null

        /** Whether audio models are in use. False if nothing has asked for them yet. */
        fun isAnyBusy(): Boolean = instance?.isBusy() ?: false

        fun getInstance(context: Context): AudioRuntimeRegistry = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context): AudioRuntimeRegistry {
            val preferences = GenerationPreferences(app)
            val npu = AudioNpu.libraryDir(app)
            val activityManager = app.getSystemService(ActivityManager::class.java)
            return AudioRuntimeRegistry(
                storage = AudioModelStorage(
                    client = Http.client.newBuilder().readTimeout(30, TimeUnit.SECONDS).build(),
                    baseUrl = { preferences.getBaseUrl() },
                    modelsDir = { Model.getModelsDir(app) },
                ),
                asr = ParakeetRuntime(npuLibraryDir = npu),
                tts = KokoroRuntime(),
                phonemes = { Wav2Vec2Runtime(it, npuLibraryDir = npu) },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                unlessMoving = { ModelStorage.unlessMoving(it) },
                availableMemory = {
                    ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }.availMem
                },
                onDownloadStarted = { AudioDownloadService.start(app) },
                log = { Log.i(TAG, it) },
                onRun = { spec, seconds, ms ->
                    val type = when (spec.type) {
                        AudioModelType.ASR -> RunStats.Type.ASR
                        AudioModelType.TTS -> RunStats.Type.TTS
                        AudioModelType.PHONEMES -> RunStats.Type.PHONEMES
                    }
                    RunStats.getInstance(app).add(
                        RunStats.Run(System.currentTimeMillis(), type, if (spec.npu) "${spec.id.removeSuffix("-npu")} (NPU)" else spec.id, ms, seconds),
                    )
                },
                npuGuard = NpuGuard(File(app.filesDir, "audio_npu_starting"), BuildConfig.VERSION_CODE),
                specs = AudioModels.forDevice(npu = npu != null, phonemes = BuildConfig.AUDIO_NPU),
            )
        }
    }
}
