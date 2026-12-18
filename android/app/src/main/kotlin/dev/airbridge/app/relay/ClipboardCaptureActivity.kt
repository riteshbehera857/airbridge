package dev.airbridge.app.relay

import android.app.Activity
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import dev.airbridge.app.AirBridgeApplication
import dev.airbridge.app.R
import dev.airbridge.app.ServiceCommand
import dev.airbridge.app.service.AirBridgeService
import dev.airbridge.core.ClipboardSetPayload

/**
 * Invisible foreground activity used by the Quick Settings tile. Android 10+ only allows
 * clipboard reads while an app is in the foreground, so the tile briefly needs a window.
 */
class ClipboardCaptureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as AirBridgeApplication).container
        runCatching { AirBridgeService.start(this) }

        val text = try {
            val manager = getSystemService(ClipboardManager::class.java)
            manager.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (_: Exception) {
            null
        }

        if (!text.isNullOrEmpty()) {
            container.echoGuard.record(text)
            container.submit(ServiceCommand.Send(ClipboardSetPayload(text)))
            val connected = container.state.connection.value is dev.airbridge.app.ConnectionState.Connected
            val message = if (connected) R.string.clipboard_sent else R.string.connect_first
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
