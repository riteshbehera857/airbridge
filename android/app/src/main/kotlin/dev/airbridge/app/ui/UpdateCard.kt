package dev.airbridge.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.airbridge.app.update.AppUpdater
import dev.airbridge.app.update.UpdateUiState
import dev.airbridge.app.update.Updates
import dev.airbridge.core.UpdatePhase

/** An update the paired Mac offers (PROTOCOL §8.6). Shows nothing when there is none. */
@Composable
fun UpdateCard() {
    val context = LocalContext.current
    val updater = remember(context) { Updates.get(context) } ?: return
    val state by updater.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(updater) {
        updater.onScreen(true)
        onPauseOrDispose { updater.onScreen(false) }
    }
    UpdateContent(state, updater)
}

@Composable
private fun UpdateContent(state: UpdateUiState, updater: AppUpdater) {
    val context = LocalContext.current
    when (val phase = state.phase) {
        UpdatePhase.Idle -> Unit

        is UpdatePhase.Available -> UpdateSurface(
            title = "Update available",
            body = "Version ${phase.update.versionName}, " +
                Formatter.formatShortFileSize(context, phase.update.size) +
                if (state.connected) "." else ". Waiting for your Mac.",
            action = "Update",
            actionEnabled = state.connected,
            onAction = updater::update
        )

        is UpdatePhase.Downloading -> UpdateSurface(
            title = "Downloading update",
            body = if (phase.accepted) {
                Formatter.formatShortFileSize(context, phase.received) + " of " +
                    Formatter.formatShortFileSize(context, phase.update.size)
            } else {
                "Asking your Mac for it."
            },
            progress = phase.received.toFloat() / phase.update.size,
            secondary = "Cancel",
            onSecondary = updater::cancel
        )

        is UpdatePhase.Ready -> if (state.needsPermission) {
            UpdateSurface(
                title = "Allow AirBridge to install updates",
                body = "Android asks once. Turn on the switch, then come back here.",
                action = "Allow",
                onAction = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            )
        } else {
            UpdateSurface(
                title = "Update ready to install",
                body = phase.note?.message ?: "Version ${phase.update.versionName}.",
                action = "Install",
                onAction = updater::install
            )
        }

        is UpdatePhase.Installing -> UpdateSurface(
            title = "Installing update",
            body = "AirBridge restarts when it is done."
        )

        is UpdatePhase.Failed -> UpdateSurface(
            title = "Update failed",
            body = phase.failure.message,
            action = "Try again",
            actionEnabled = state.canRetry,
            onAction = updater::retry,
            secondary = "Dismiss",
            onSecondary = updater::dismiss
        )
    }
}

@Composable
private fun UpdateSurface(
    title: String,
    body: String,
    progress: Float? = null,
    action: String? = null,
    actionEnabled: Boolean = true,
    onAction: () -> Unit = {},
    secondary: String? = null,
    onSecondary: () -> Unit = {}
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Column(
            modifier = Modifier.padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(body, style = MaterialTheme.typography.bodyMedium)
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().padding(end = 6.dp, top = 4.dp)
                )
            }
            if (action != null || secondary != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    if (secondary != null) {
                        TextButton(onClick = onSecondary) { Text(secondary) }
                    }
                    if (action != null) {
                        FilledTonalButton(onClick = onAction, enabled = actionEnabled, shape = InlinePillShape) {
                            Text(action, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}
