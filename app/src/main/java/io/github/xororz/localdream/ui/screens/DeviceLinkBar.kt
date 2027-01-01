package io.github.xororz.localdream.ui.screens

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.xororz.localdream.R
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.service.RemoteHostService

/** The footer of the home screen: turns host mode on and off, and says where to reach it. */
@Composable
fun DeviceLinkBar(onMessage: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val running by RemoteHostService.isRunning.collectAsStateWithLifecycle()
    val addresses by RemoteHostService.addresses.collectAsStateWithLifecycle()
    val start = rememberLocalNetworkRequest { RemoteHostService.start(context) }
    val copied = stringResource(R.string.remote_address_copied)
    val noBrowser = stringResource(R.string.remote_no_browser)

    // As the Device link screen does: with the screen off the phone slows down.
    val view = LocalView.current
    DisposableEffect(running) {
        view.keepScreenOn = running
        onDispose { view.keepScreenOn = false }
    }
    // Not every change is announced, such as turning on the phone's own hotspot.
    LifecycleResumeEffect(running) {
        if (running) RemoteHostService.refreshAddresses()
        onPauseOrDispose { }
    }

    DeviceLinkContent(
        running = running,
        addresses = addresses,
        onToggle = { on -> if (on) start() else RemoteHostService.stop(context) },
        onCopy = { url ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(url, url))
            onMessage(copied)
        },
        onOpen = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, RemoteProtocol.LOCAL_PAGE_URL.toUri()))
            } catch (_: ActivityNotFoundException) {
                onMessage(noBrowser)
            }
        },
        modifier = modifier,
    )
}

@Composable
internal fun DeviceLinkContent(
    running: Boolean,
    addresses: List<String>,
    onToggle: (Boolean) -> Unit,
    onCopy: (String) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = stringResource(R.string.remote_link)
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Devices, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge)
                if (running && addresses.isEmpty()) {
                    Text(
                        stringResource(R.string.remote_no_network),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (running) {
                    addresses.forEach { address ->
                        val url = RemoteProtocol.pageUrl(address)
                        Text(
                            url,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clickable(onClickLabel = stringResource(R.string.remote_copy_address)) { onCopy(url) }
                                .heightIn(min = 32.dp)
                                .padding(vertical = 6.dp),
                        )
                    }
                } else {
                    Text(
                        stringResource(R.string.remote_link_off),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (running) {
                FilledTonalIconButton(onClick = onOpen, modifier = Modifier.padding(end = 12.dp)) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = stringResource(R.string.remote_open_page))
                }
            }
            Switch(
                checked = running,
                onCheckedChange = onToggle,
                modifier = Modifier.semantics { contentDescription = title },
            )
        }
    }
}
