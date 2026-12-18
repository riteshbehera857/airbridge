package dev.airbridge.app.relay

import android.app.PendingIntent
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** One-tap Android -> Mac clipboard send from the Quick Settings shade. */
class SendClipboardTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = getString(dev.airbridge.app.R.string.tile_send_clipboard)
            if (Build.VERSION.SDK_INT >= 29) {
                subtitle = getString(dev.airbridge.app.R.string.service_notification_title)
            }
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated") // The Intent overload is used below 34.
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, ClipboardCaptureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(
                        this,
                        0,
                        intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {
            // The shade may be closing; the capture is best effort.
        }
    }
}
