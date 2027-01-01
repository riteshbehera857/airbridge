package dev.airbridge.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.airbridge.app.ConnectionState
import dev.airbridge.app.R
import dev.airbridge.app.TransferDirection
import dev.airbridge.app.TransferItem
import dev.airbridge.app.ui.MainActivity
import dev.airbridge.app.util.Haptics
import dev.airbridge.core.OpenUrlPayload
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages foreground service channels, throttled live transfer progress notifications,
 * and one-shot completion/failure/link notifications for [AirBridgeService].
 */
internal class TransferNotificationHelper(
    private val context: Context
) {
    private val linkNotificationId = AtomicInteger(LINK_NOTIFICATION_ID_BASE)
    private val transferNotificationId = AtomicInteger(TRANSFER_NOTIFICATION_ID_BASE)
    private val progressNotificationIds = ConcurrentHashMap<String, Int>()
    private val progressNotificationIdCounter = AtomicInteger(PROGRESS_NOTIFICATION_ID_BASE)
    private val lastProgressNotificationNanos = ConcurrentHashMap<String, Long>()
    private val notifiedCompletedTransfers = ConcurrentHashMap.newKeySet<String>()
    private val notifiedFailedTransfers = ConcurrentHashMap.newKeySet<String>()

    fun ensureNotificationChannels() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            AirBridgeService.CHANNEL_ID,
            context.getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.service_channel_description)
            setShowBadge(false)
        }
        val progressChannel = NotificationChannel(
            AirBridgeService.TRANSFER_PROGRESS_CHANNEL_ID,
            "Transfer progress",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Live progress for active AirBridge file transfers"
            setShowBadge(false)
        }
        val transfersChannel = NotificationChannel(
            AirBridgeService.TRANSFERS_CHANNEL_ID,
            "File transfers",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Completed and failed AirBridge file transfers"
        }
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(progressChannel)
        manager.createNotificationChannel(transfersChannel)
    }

    fun buildForegroundNotification(connection: ConnectionState): Notification {
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = if (connection is ConnectionState.Connected) {
            context.getString(
                R.string.service_notification_text_connected,
                connection.peerName,
                connection.transport.label
            )
        } else {
            context.getString(R.string.service_notification_text)
        }
        return NotificationCompat.Builder(context, AirBridgeService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.service_notification_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun markCompletedOnce(transferId: String): Boolean = notifiedCompletedTransfers.add(transferId)

    fun clearTransferFlags(transferId: String) {
        notifiedCompletedTransfers.remove(transferId)
        notifiedFailedTransfers.remove(transferId)
    }

    fun postProgressNotification(
        item: TransferItem,
        detailOverride: String? = null,
        force: Boolean = false
    ) {
        if (!canPostNotifications()) return
        val now = System.nanoTime()
        val last = lastProgressNotificationNanos[item.id] ?: 0L
        if (!force && now - last < PROGRESS_NOTIFICATION_THROTTLE_NANOS) return
        lastProgressNotificationNanos[item.id] = now

        val notificationId = progressNotificationIds.computeIfAbsent(item.id) {
            progressNotificationIdCounter.getAndIncrement()
        }
        val verb = if (item.direction == TransferDirection.OUTGOING) "Sending" else "Receiving"
        val title = "$verb ${item.title}"
        val indeterminate = item.totalBytes <= 0L
        val pct = if (!indeterminate) {
            ((item.bytesTransferred.toDouble() / item.totalBytes.toDouble()) * 100.0)
                .toInt()
                .coerceIn(0, 100)
        } else {
            0
        }
        val text = detailOverride ?: buildString {
            if (!indeterminate) {
                append(pct)
                append("% · ")
                append(formatTransferBytes(item.bytesTransferred))
                append(" / ")
                append(formatTransferBytes(item.totalBytes))
            } else {
                append(formatTransferBytes(item.bytesTransferred))
            }
            if (item.bytesPerSecond > 0L) {
                append(" · ")
                append(formatTransferBytes(item.bytesPerSecond))
                append("/s")
            }
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = Intent(context, AirBridgeService::class.java).apply {
            action = AirBridgeService.ACTION_CANCEL_TRANSFER
            putExtra(AirBridgeService.EXTRA_TRANSFER_ID, item.id)
        }
        val cancelPendingIntent = PendingIntent.getService(
            context,
            notificationId,
            cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AirBridgeService.TRANSFER_PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Cancel", cancelPendingIntent)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post progress notification", error)
        }
    }

    fun cancelProgressNotification(transferId: String) {
        lastProgressNotificationNanos.remove(transferId)
        val notificationId = progressNotificationIds.remove(transferId) ?: return
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId) }
    }

    fun notifyTransferFailedOnce(transferId: String, title: String, detail: String?) {
        if (!notifiedFailedTransfers.add(transferId)) return
        Haptics.error(context)
        postTransferFailedNotification(title, detail)
    }

    fun postFileSentNotification(displayName: String) {
        if (!canPostNotifications()) return
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AirBridgeService.TRANSFERS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Sent $displayName to Mac")
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post sent notification", error)
        }
    }

    fun postTransferFailedNotification(title: String, detail: String?) {
        if (!canPostNotifications()) return
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AirBridgeService.TRANSFERS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Transfer failed: $title")
            .setContentText(detail ?: "Could not complete transfer")
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post failure notification", error)
        }
    }

    fun postLinkNotification(payload: OpenUrlPayload, viewIntent: Intent) {
        if (!canPostNotifications()) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            AirBridgeService.LINKS_CHANNEL_ID,
            "Links from Mac",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Links sent from your paired Mac"
        }
        manager.createNotificationChannel(channel)

        val notificationId = linkNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AirBridgeService.LINKS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Link from Mac")
            .setContentText(payload.title ?: payload.url)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post link notification", error)
        }
    }

    fun postFileReceivedNotification(displayName: String, uri: Uri, mimeType: String) {
        if (!canPostNotifications()) {
            return
        }
        val openIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val notificationId = transferNotificationId.getAndIncrement()
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AirBridgeService.TRANSFERS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Received from Mac")
            .setContentText(displayName)
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post transfer notification", error)
        }
    }

    private fun formatTransferBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }

    companion object {
        private const val TAG = "AirBridgeService"
        private const val LINK_NOTIFICATION_ID_BASE = 100
        private const val TRANSFER_NOTIFICATION_ID_BASE = 200
        private const val PROGRESS_NOTIFICATION_ID_BASE = 1000
        private const val PROGRESS_NOTIFICATION_THROTTLE_NANOS = 400_000_000L
    }
}
