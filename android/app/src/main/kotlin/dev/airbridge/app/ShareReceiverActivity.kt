package dev.airbridge.app

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import dev.airbridge.app.service.AirBridgeService
import dev.airbridge.app.util.Haptics
import dev.airbridge.app.util.truncateUtf8
import dev.airbridge.core.ClipboardSetPayload
import dev.airbridge.core.OpenUrlPayload

/** Receives Android's share sheet and hands files or text to the relay service. */
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as AirBridgeApplication).container
        runCatching { AirBridgeService.start(this) }

        val intent = intent
        if (intent == null) {
            finish()
            return
        }
        when (intent.action) {
            Intent.ACTION_SEND -> handleSend(intent, container)
            Intent.ACTION_SEND_MULTIPLE -> handleMultiple(intent, container)
        }
        finish()
    }

    private fun handleSend(intent: Intent, container: AppContainer) {
        val stream = intent.streamUri()
        if (stream != null) {
            val name = displayName(stream)
            val connected = container.state.connection.value is ConnectionState.Connected
            val message = if (connected) {
                "Sending $name to Mac…"
            } else {
                "Queued $name — connect to Mac"
            }
            Haptics.confirm(this)
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            container.submit(ServiceCommand.SendFiles(listOf(stream)))
            return
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.share_no_content, Toast.LENGTH_SHORT).show()
            return
        }
        sendText(
            container,
            text,
            intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
        )
    }

    private fun handleMultiple(intent: Intent, container: AppContainer) {
        val uris = ArrayList<Uri>()
        val streams = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
        streams?.let { uris.addAll(it) }
        if (uris.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) {
                for (index in 0 until clip.itemCount) {
                    clip.getItemAt(index).uri?.let { uris.add(it) }
                }
            }
        }
        if (uris.isEmpty()) {
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            if (!text.isNullOrBlank()) {
                sendText(
                    container,
                    text,
                    intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
                )
            } else {
                Toast.makeText(this, R.string.share_no_content, Toast.LENGTH_SHORT).show()
            }
            return
        }
        Haptics.confirm(this)
        Toast.makeText(this, "Sending ${uris.size} files to Mac…", Toast.LENGTH_SHORT).show()
        container.submit(ServiceCommand.SendFiles(uris))
    }

    private fun sendText(container: AppContainer, text: String, subject: String? = null) {
        val extractedUrl = OpenUrlPayload.extractHttpUrl(text)
        if (extractedUrl != null) {
            val title = subject?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { truncateUtf8(it, OpenUrlPayload.MAX_TITLE_BYTES) }
            val payload = runCatching {
                OpenUrlPayload(url = extractedUrl, title = title)
            }.getOrNull()
            if (payload != null) {
                container.submit(ServiceCommand.Send(payload))
                Haptics.confirm(this)
                Toast.makeText(this, "Opening link on Mac", Toast.LENGTH_SHORT).show()
                return
            }
        }
        val payload = runCatching {
            ClipboardSetPayload(truncateUtf8(text, 1_000_000))
        }.getOrNull() ?: return
        container.echoGuard.record(payload.text)
        container.submit(ServiceCommand.Send(payload))
        Haptics.confirm(this)
        Toast.makeText(this, "Sent to Mac clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun displayName(uri: Uri): String {
        val queried = if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            runCatching {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
        } else {
            uri.lastPathSegment
        }
        return queried?.trim()?.takeIf { it.isNotEmpty() } ?: "file"
    }

    private fun Intent.streamUri(): Uri? = if (Build.VERSION.SDK_INT >= 33) {
        getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(Intent.EXTRA_STREAM)
    }
}
