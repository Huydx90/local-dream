package io.github.xororz.localdream.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.xororz.localdream.audio.AudioModelState
import io.github.xororz.localdream.audio.AudioModelStatus
import io.github.xororz.localdream.audio.AudioModels
import io.github.xororz.localdream.ui.screens.AudioModelActions
import io.github.xororz.localdream.ui.screens.AudioModelsContent
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class AudioModelsPageTest {
    @get:Rule
    val compose = createComposeRule()

    private var asr by mutableStateOf(status(AudioModelState.NOT_DOWNLOADED, downloaded = false))
    private val done = mutableListOf<String>()

    private fun status(state: AudioModelState, downloaded: Boolean = true, bytes: Long = 0, error: String? = null) = AudioModelStatus(AudioModels.PARAKEET, state, downloaded, bytes, error)

    private fun button(text: String) = compose.onNode(hasText(text) and hasClickAction())

    @Before
    fun show() = compose.setContent {
        MaterialTheme {
            AudioModelsContent(
                specs = AudioModels.ALL,
                status = { spec ->
                    if (spec == AudioModels.PARAKEET) {
                        asr
                    } else {
                        AudioModelStatus(spec, AudioModelState.LOADED, downloaded = true)
                    }
                },
                path = { "/models/audio/${it.folder}" },
                actions = {
                    AudioModelActions(
                        onDownload = { thenLoad -> done += "download $thenLoad" },
                        onUpgrade = { done += "upgrade" },
                        onImport = { done += "import" },
                        onCancelDownload = { done += "cancel" },
                        onLoad = { done += "load" },
                        onUnload = { done += "unload" },
                        onDelete = { done += "delete" },
                    )
                },
                apiAddress = null,
            )
        }
    }

    @Test
    fun switchesBetweenAsrAndTts() {
        compose.onNodeWithText("Parakeet TDT 0.6B").assertIsDisplayed()
        compose.onNodeWithText("Kokoro 82M").assertDoesNotExist()
        button("TTS").performClick()
        compose.onNodeWithText("Kokoro 82M").assertIsDisplayed()
        compose.onNodeWithText("Parakeet TDT 0.6B").assertDoesNotExist()
    }

    @Test
    fun downloadsAndShowsProgress() {
        button("Load").assertDoesNotExist()
        button("Delete").assertDoesNotExist()
        button("Download").performClick()
        button("Download & load").performClick()

        asr = status(AudioModelState.DOWNLOADING, downloaded = false, bytes = 100L shl 20)
        compose.onNodeWithText("100.0 MB of 630.7 MB").assertIsDisplayed()
        button("Load").assertDoesNotExist()
        button("Cancel download").performClick()
        assertEquals(listOf("download false", "download true", "cancel"), done)
    }

    @Test
    fun importsFilesOnlyWhileTheModelIsNotThere() {
        button("Import files").performClick()
        asr = status(AudioModelState.DOWNLOADING, downloaded = false).copy(importing = true)
        compose.onNodeWithText("Importing").assertIsDisplayed()
        button("Import files").assertDoesNotExist()
        button("Cancel").performClick()
        assertEquals(listOf("import", "cancel"), done)
        asr = status(AudioModelState.DOWNLOADED)
        button("Import files").assertDoesNotExist()
    }

    @Test
    fun offersRetryAfterAFailure() {
        asr = status(AudioModelState.ERROR, downloaded = false, error = "The server answered 503")
        compose.onNodeWithText("The server answered 503").assertIsDisplayed()
        button("Retry").performClick()
        asr = status(AudioModelState.ERROR, error = "Not enough free memory")
        button("Retry").performClick()
        assertEquals(listOf("download false", "load"), done)
    }

    @Test
    fun followsTheRuntimeThroughLoadingAndUnloading() {
        // Files alone never show as loaded.
        asr = status(AudioModelState.DOWNLOADED)
        compose.onNodeWithText("Loaded").assertDoesNotExist()
        button("Load").performClick()

        asr = status(AudioModelState.LOADING)
        button("Load").assertIsNotEnabled()
        button("Delete").assertIsNotEnabled()

        asr = status(AudioModelState.LOADED)
        compose.onNodeWithText("Loaded").assertIsDisplayed()
        button("Delete").assertIsNotEnabled()
        button("Unload").performClick()

        asr = status(AudioModelState.UNLOADING)
        button("Unload").assertIsNotEnabled()
        asr = status(AudioModelState.DOWNLOADED)
        button("Load").assertIsEnabled()
        assertEquals(listOf("load", "unload"), done)
    }

    @Test
    fun asksBeforeDeleting() {
        asr = status(AudioModelState.DOWNLOADED)
        button("Delete").performClick()
        assertEquals(emptyList<String>(), done)
        compose.onAllNodesWithText("Delete")[1].performClick()
        assertEquals(listOf("delete"), done)
    }

    @Test
    fun offersTheNpuVariantBesideTheCpuOne() {
        asr = status(AudioModelState.DOWNLOADED).copy(upgrade = AudioModels.PARAKEET_NPU_SM8750, upgradeBytes = 9L shl 20)
        button("Load").assertIsEnabled()
        button("Get the NPU version (9.0 MB)").performClick()
        assertEquals(listOf("upgrade"), done)

        val npu = AudioModels.PARAKEET_NPU_SM8750
        asr = AudioModelStatus(npu, AudioModelState.DOWNLOADING, downloaded = false, downloadedBytes = 100L shl 20)
        compose.onNodeWithText("100.0 MB of 426.7 MB").assertIsDisplayed()
        asr = asr.copy(downloadedBytes = npu.downloadBytes)
        compose.onNodeWithText("Unpacking…").assertIsDisplayed()
        asr = AudioModelStatus(npu, AudioModelState.LOADED, downloaded = true)
        compose.onNodeWithText("NPU + CPU · Snapdragon 8 Elite (SM8750)").assertIsDisplayed()
    }
}
