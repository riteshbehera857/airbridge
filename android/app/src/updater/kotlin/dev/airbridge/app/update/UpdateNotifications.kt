package dev.airbridge.app.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.airbridge.app.R
import dev.airbridge.app.ui.MainActivity

/** The one update notification: something is available, or a tap is needed. */
internal class UpdateNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Opens [target], by default the app's home screen, when tapped. */
    fun show(title: String, text: String, target: Intent = Intent(context, MainActivity::class.java)) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            target,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // Without the notification permission this does nothing; the home screen card still shows.
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel() = manager.cancel(NOTIFICATION_ID)

    private companion object {
        const val CHANNEL_ID = "airbridge_updates"
        const val NOTIFICATION_ID = 42
    }
}
