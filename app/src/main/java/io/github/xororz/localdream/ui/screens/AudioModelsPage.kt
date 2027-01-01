package io.github.xororz.localdream.ui.screens

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.xororz.localdream.R
import io.github.xororz.localdream.audio.AudioModelSpec
import io.github.xororz.localdream.audio.AudioModelState
import io.github.xororz.localdream.audio.AudioModelStatus
import io.github.xororz.localdream.audio.AudioModelStorage
import io.github.xororz.localdream.audio.AudioModelType
import io.github.xororz.localdream.audio.AudioPreferences
import io.github.xororz.localdream.audio.AudioRuntimeRegistry
import io.github.xororz.localdream.audio.PcmAudioCodec
import io.github.xororz.localdream.audio.PickedFile
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.service.RemoteHostService
import io.github.xororz.localdream.ui.components.SmoothLinearWavyProgressIndicator
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the person can do with a model. The registry checks each again. */
data class AudioModelActions(
    val onDownload: (thenLoad: Boolean) -> Unit = {},
    val onUpgrade: () -> Unit = {},
    val onImport: () -> Unit = {},
    val onCancelDownload: () -> Unit = {},
    val onLoad: () -> Unit = {},
    val onUnload: () -> Unit = {},
    val onDelete: () -> Unit = {},
)

/** The Audio Models tab. Shows what [AudioRuntimeRegistry] says and keeps no state of its own about models. */
@Composable
fun AudioModelsPage(onMessage: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hostRunning by RemoteHostService.isRunning.collectAsStateWithLifecycle()
    val moveState by ModelStorage.moveState.collectAsStateWithLifecycle()

    // Reading the state of the files is disk work, so not in composition.
    var registry by remember { mutableStateOf<AudioRuntimeRegistry?>(null) }
    LaunchedEffect(moveState is ModelStorage.MoveState.Moving) {
        registry = withContext(Dispatchers.IO) {
            AudioRuntimeRegistry.getInstance(context).also { it.refresh() }
        }
    }
    val current = registry ?: return

    // Failures of a load also end up in the model's state.
    fun act(block: suspend () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onMessage(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    // Saved: the app may be restarted while the file picker is open.
    var importInto by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val id = importInto
        if (id != null && uris.isNotEmpty()) act { current.import(id, uris.map { pickedFile(context, it) }) }
    }

    val address = remember(hostRunning) {
        if (!hostRunning) null else RemoteHostService.localIpAddresses().firstOrNull()
    }
    AudioModelsContent(
        specs = current.specs,
        status = { spec -> current.status(spec.id).collectAsStateWithLifecycle().value },
        path = { spec -> audioModelPath(context, spec) },
        actions = { spec ->
            AudioModelActions(
                onDownload = { thenLoad -> act { current.download(spec.id, thenLoad) } },
                onUpgrade = { act { current.download(spec.id, thenLoad = true, upgrade = true) } },
                onImport = {
                    importInto = spec.id
                    picker.launch(arrayOf("*/*"))
                },
                onCancelDownload = { current.cancelDownload(spec.id) },
                onLoad = { act { current.load(spec.id) } },
                onUnload = { act { current.unload(spec.id) } },
                onDelete = { act { current.delete(spec.id) } },
            )
        },
        apiAddress = address?.let { "http://$it:${RemoteProtocol.AUDIO_PORT}" },
        voiceSection = { loaded -> VoiceSection(current, loaded, onMessage) },
        modifier = modifier,
    )
}

private fun pickedFile(context: Context, uri: Uri): PickedFile {
    val resolver = context.contentResolver
    var name = uri.lastPathSegment.orEmpty()
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
        if (it.moveToFirst()) {
            name = it.getString(0) ?: name
            if (!it.isNull(1)) size = it.getLong(1)
        }
    }
    if (size < 0) size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
    if (size < 0) throw IOException("The size of $name is unknown. Save it on the device first.")
    return PickedFile(name, size) { resolver.openInputStream(uri) ?: throw IOException("Cannot read $name") }
}

private fun audioModelPath(context: Context, spec: AudioModelSpec): String = File(Model.getModelsDir(context), "${AudioModelStorage.FOLDER}/${spec.folder}").path

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioModelsContent(
    specs: List<AudioModelSpec>,
    status: @Composable (AudioModelSpec) -> AudioModelStatus,
    path: (AudioModelSpec) -> String,
    actions: (AudioModelSpec) -> AudioModelActions,
    apiAddress: String?,
    modifier: Modifier = Modifier,
    voiceSection: @Composable (loaded: Boolean) -> Unit = {},
) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val types = listOf(
        AudioModelType.ASR to stringResource(R.string.audio_asr),
        AudioModelType.TTS to stringResource(R.string.audio_tts),
        AudioModelType.PHONEMES to stringResource(R.string.audio_phonemes),
    )
    Column(modifier = modifier.fillMaxSize()) {
        SecondaryTabRow(selectedTabIndex = selected) {
            types.forEachIndexed { index, (_, title) ->
                Tab(selected = selected == index, onClick = { selected = index }, text = { Text(title) })
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val type = types[selected].first
            specs.filter { it.type == type }.forEach { spec ->
                val now = status(spec)
                AudioModelCard(now, path(now.spec), actions(spec)) {
                    if (type == AudioModelType.TTS && now.downloaded) voiceSection(now.loaded)
                }
            }
            Text(
                text = apiAddress?.let { stringResource(R.string.audio_api_running, it) }
                    ?: stringResource(R.string.audio_api_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun AudioModelCard(
    status: AudioModelStatus,
    path: String,
    actions: AudioModelActions,
    extra: @Composable () -> Unit,
) {
    val spec = status.spec
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(spec.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                StateBadge(status.state, status.importing)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Detail(R.string.audio_developer, spec.developer)
                Detail(R.string.audio_version, spec.version)
                Detail(R.string.audio_size, megabytes(spec.totalBytes))
                Detail(R.string.audio_format, spec.format)
                Detail(R.string.audio_backend, spec.backend)
                Detail(R.string.audio_license, spec.license)
                if (status.downloaded) Detail(R.string.audio_path, path)
            }

            if (status.state == AudioModelState.DOWNLOADING) {
                SmoothLinearWavyProgressIndicator(
                    progress = status.downloadedBytes.toFloat() / spec.downloadBytes,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (spec.archive != null && status.downloadedBytes >= spec.downloadBytes) {
                        stringResource(R.string.audio_unpacking)
                    } else {
                        stringResource(
                            R.string.audio_progress,
                            megabytes(status.downloadedBytes),
                            megabytes(spec.downloadBytes),
                        )
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            status.error?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            Actions(status, actions)
            extra()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(status: AudioModelStatus, actions: AudioModelActions) {
    var confirmDelete by remember { mutableStateOf(false) }
    val failed = status.state == AudioModelState.ERROR
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when {
            status.state == AudioModelState.DOWNLOADING ->
                OutlinedButton(onClick = actions.onCancelDownload) {
                    Text(stringResource(if (status.importing) R.string.cancel else R.string.audio_cancel_download))
                }

            status.canDownload -> {
                Button(onClick = { actions.onDownload(false) }) {
                    Text(stringResource(if (failed) R.string.audio_retry else R.string.download))
                }
                OutlinedButton(onClick = { actions.onDownload(true) }) {
                    Text(stringResource(R.string.audio_download_and_load))
                }
            }

            // Stays in place, disabled, while the model loads or unloads.
            status.canLoad || status.state == AudioModelState.LOADING ->
                Button(onClick = actions.onLoad, enabled = status.canLoad) {
                    Text(stringResource(if (failed) R.string.audio_retry else R.string.audio_load))
                }

            else ->
                Button(onClick = actions.onUnload, enabled = status.loaded) {
                    Text(stringResource(R.string.audio_unload))
                }
        }
        if (status.canUpgrade) {
            OutlinedButton(onClick = actions.onUpgrade) {
                Text(stringResource(R.string.audio_get_npu, megabytes(status.upgradeBytes)))
            }
        }
        if (status.canImport) {
            OutlinedButton(onClick = actions.onImport) {
                Text(stringResource(R.string.audio_import))
            }
        }
        if (status.downloaded) {
            TextButton(onClick = { confirmDelete = true }, enabled = status.canDelete) {
                Text(stringResource(R.string.delete))
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            text = {
                Text(
                    stringResource(
                        R.string.audio_delete_confirm,
                        status.spec.name,
                        megabytes(status.spec.totalBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    actions.onDelete()
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun StateBadge(state: AudioModelState, importing: Boolean) {
    val label = when (state) {
        AudioModelState.NOT_DOWNLOADED -> R.string.audio_state_not_downloaded
        AudioModelState.DOWNLOADING -> if (importing) R.string.audio_state_importing else R.string.audio_state_downloading
        AudioModelState.DOWNLOADED -> R.string.audio_state_downloaded
        AudioModelState.LOADING -> R.string.audio_state_loading
        AudioModelState.LOADED -> R.string.audio_state_loaded
        AudioModelState.UNLOADING -> R.string.audio_state_unloading
        AudioModelState.ERROR -> R.string.audio_state_error
    }
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (state) {
        AudioModelState.LOADED -> colors.primaryContainer to colors.onPrimaryContainer
        AudioModelState.ERROR -> colors.errorContainer to colors.onErrorContainer
        else -> colors.surfaceContainerHighest to colors.onSurfaceVariant
    }
    Badge(containerColor = container, contentColor = content) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(4.dp))
    }
}

@Composable
private fun Detail(label: Int, value: String) {
    Row {
        Text(
            stringResource(label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** Picks the voice requests get when they name none, and lets it be heard once the model is loaded. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceSection(registry: AudioRuntimeRegistry, loaded: Boolean, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var voice by remember { mutableStateOf(AudioPreferences.defaultVoice(context)) }
    var expanded by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Job?>(null) }
    val failed = stringResource(R.string.audio_preview_failed)

    HorizontalDivider()
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = voice,
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.audio_voice)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            registry.voices.forEach { name ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        voice = name
                        expanded = false
                        AudioPreferences.setDefaultVoice(context, name)
                    },
                )
            }
        }
    }
    OutlinedButton(
        enabled = loaded,
        onClick = {
            val running = preview
            if (running != null) {
                running.cancel()
            } else {
                preview = scope.launch {
                    try {
                        playPreview(registry, voice)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onMessage(e.message ?: failed)
                    } finally {
                        preview = null
                    }
                }
            }
        },
    ) {
        Text(stringResource(if (preview != null) R.string.audio_preview_stop else R.string.audio_preview))
    }
}

private const val PREVIEW_TEXT = "Hello! This is how I sound. It is nice to meet you."
private const val PLAYBACK_POLL_MS = 50L

/** Plays each sentence as soon as it is ready. Returns when all has been heard. */
private suspend fun playPreview(registry: AudioRuntimeRegistry, voice: String) = coroutineScope {
    val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    launch {
        try {
            registry.admit(AudioModelType.TTS) {
                registry.synthesize(PREVIEW_TEXT, voice, speed = 1f) {
                    chunks.trySend(PcmAudioCodec.encodePcm16(it))
                }
            }
        } finally {
            chunks.close()
        }
    }
    withContext(Dispatchers.IO) { play(chunks, registry.ttsSampleRate) }
}

private suspend fun play(chunks: Channel<ByteArray>, sampleRate: Int) {
    val format = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(sampleRate)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .build()
    val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setAudioFormat(format)
        .setBufferSizeInBytes(
            AudioTrack.getMinBufferSize(sampleRate, format.channelMask, format.encoding).coerceAtLeast(sampleRate / 2),
        )
        .build()
    try {
        track.play()
        var frames = 0
        for (chunk in chunks) {
            var at = 0
            while (at < chunk.size) {
                // In small steps, so that stopping takes effect at once.
                val n = track.write(chunk, at, minOf(chunk.size - at, sampleRate / 5 * 2))
                check(n >= 0) { "audio output failed ($n)" }
                at += n
                delay(1)
            }
            frames += chunk.size / 2
        }
        track.stop()
        // stop() lets the buffer play out. Do not wait for a stuck output.
        var waited = 0L
        while (track.playbackHeadPosition < frames && waited < 1000) {
            delay(PLAYBACK_POLL_MS)
            waited += PLAYBACK_POLL_MS
        }
    } finally {
        track.release()
    }
}

private fun megabytes(bytes: Long): String = "%.1f MB".format(bytes / (1024.0 * 1024.0))
