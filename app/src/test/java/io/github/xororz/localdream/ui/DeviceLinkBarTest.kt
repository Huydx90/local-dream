package io.github.xororz.localdream.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.xororz.localdream.ui.screens.DeviceLinkContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class DeviceLinkBarTest {
    @get:Rule
    val compose = createComposeRule()

    private var running by mutableStateOf(false)
    private var addresses by mutableStateOf(listOf("192.168.1.50"))
    private var opened = 0
    private val copied = mutableListOf<String>()

    @Test
    fun switchesAndShowsTheAddress() {
        compose.setContent {
            MaterialTheme { DeviceLinkContent(running, addresses, { running = it }, { copied += it }, { opened++ }) }
        }
        val url = "http://192.168.1.50:8808"
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText(url).assertDoesNotExist()
        compose.onNodeWithContentDescription("Open web page").assertDoesNotExist()

        compose.onNode(isToggleable()).performClick().assertIsOn()
        compose.onNodeWithText(url).assertIsDisplayed().performClick()
        assertEquals(listOf(url), copied)
        compose.onNodeWithContentDescription("Open web page").assertIsDisplayed().performClick()
        assertEquals(1, opened)

        addresses = emptyList()
        compose.onNodeWithText("No network address found. Connect to Wi-Fi first.").assertIsDisplayed()

        compose.onNode(isToggleable()).performClick().assertIsOff()
    }
}
