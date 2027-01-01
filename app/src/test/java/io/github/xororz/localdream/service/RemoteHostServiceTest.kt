package io.github.xororz.localdream.service

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import io.github.xororz.localdream.remote.RemoteProtocol
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteHostServiceTest {
    @Test
    fun servesThePageAndCanBeStoppedFromTheNotification() {
        val service = Robolectric.buildService(RemoteHostService::class.java).create().startCommand(0, 1)
        try {
            assertTrue(RemoteHostService.isRunning.value)
            val page = URL("http://127.0.0.1:${RemoteProtocol.CONTROL_PORT}/").readText()
            assertTrue(page.startsWith("<!DOCTYPE html>"))

            val app = ApplicationProvider.getApplicationContext<Application>()
            val notification = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
            val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            RemoteHostService.addresses.value.forEach { assertTrue(text, RemoteProtocol.pageUrl(it) in text) }

            val (open, stop) = notification.actions.map { shadowOf(it.actionIntent) }
            assertEquals("http://127.0.0.1:8808", open.savedIntent.dataString)
            assertTrue(stop.isServiceIntent)
            assertEquals(RemoteHostService.ACTION_STOP, stop.savedIntent.action)
            service.get().onStartCommand(stop.savedIntent, 0, 2)
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
        } finally {
            service.destroy()
        }
        assertFalse(RemoteHostService.isRunning.value)
    }
}
