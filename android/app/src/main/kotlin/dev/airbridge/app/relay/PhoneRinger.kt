package dev.airbridge.app.relay

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.airbridge.app.R
import dev.airbridge.app.service.AirBridgeService
import dev.airbridge.app.ui.MainActivity

/**
 * Plays a looping alarm on the alarm audio stream for Find-My-Phone and posts
 * an ongoing notification with a "Stop ringing" action. Auto-stops after 60 seconds.
 */
class PhoneRinger(private val context: Context) {
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaPlayer: MediaPlayer? = null
    private var autoStopRunnable: Runnable? = null

    fun start(onAutoStopped: () -> Unit) {
        synchronized(lock) {
            stopLocked()
            ensureChannel()
            mediaPlayer = createAndStartPlayer()
            postNotification()

            val runnable = Runnable {
                val shouldNotify = synchronized(lock) {
                    if (autoStopRunnable == null) return@synchronized false
                    stopLocked()
                    true
                }
                if (shouldNotify) onAutoStopped()
            }
            autoStopRunnable = runnable
            mainHandler.postDelayed(runnable, AUTO_STOP_DELAY_MILLIS)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
        mediaPlayer?.let { player ->
            runCatching {
                if (player.isPlaying) player.stop()
            }
            runCatching { player.release() }
        }
        mediaPlayer = null
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun createAndStartPlayer(): MediaPlayer? {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val candidates = listOfNotNull(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ).distinct()

        for (uri in candidates) {
            var player: MediaPlayer? = null
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(attributes)
                    setDataSource(context, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                return player
            } catch (error: Exception) {
                Log.w(TAG, "could not start ringtone from $uri", error)
                player?.let { runCatching { it.release() } }
            }
        }
        return null
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Find my phone",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts played when your Mac rings this phone"
            setSound(null, null)
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun postNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val contentIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            context,
            STOP_REQUEST_CODE,
            Intent(context, AirBridgeService::class.java).apply {
                action = AirBridgeService.ACTION_STOP_RING
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Finding your phone")
            .setContentText("Your Mac is ringing this phone")
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(0, "Stop ringing", stopIntent)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (error: SecurityException) {
            Log.w(TAG, "could not post find-my-phone notification", error)
        }
    }

    companion object {
        private const val TAG = "PhoneRinger"
        const val CHANNEL_ID = "airbridge_find_phone"
        const val NOTIFICATION_ID = 42
        private const val STOP_REQUEST_CODE = 4201
        private const val AUTO_STOP_DELAY_MILLIS = 60_000L
    }
}
