package com.wakesync.app.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import com.wakesync.app.wear.WearAlarmStore

/**
 * Owns alarm audio/haptics independently from the firing Activity.
 * The Activity is only the UI; killing/swiping it away must not stop an alarm.
 */
class WearAlarmFeedbackService : Service() {
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var syncId: String = ""
    private var dndActive: Boolean = false
    private var respectDndMode: Boolean = true

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        vibrator = getSystemService(Vibrator::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFeedback()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE_FEEDBACK -> {
                // Physical button pressed: stop sound/vibration but keep the
                // visual alarm notification on screen until the user taps
                // Snooze or Dismiss.
                stopFeedback()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                syncId = intent.getStringExtra(EXTRA_SYNC_ID).orEmpty()
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
                dndActive = isDndActive()
                respectDndMode = WearAlarmStore.load(this).respectDndMode

                // 1. Show full-screen alarm notification directly via NotificationManager.
                // On Wear OS, startForeground() shows a persistent "foreground service"
                // notification in the ongoing section — it does NOT surface as a
                // full-screen alert over the lock screen. Posting via notify() with
                // setFullScreenIntent() is the correct path for Wear OS alarm alerts.
                runCatching {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm.notify(ALARM_NOTIFICATION_ID, buildNotification(label))
                }

                // 2. Start foreground with a separate minimal notification to satisfy
                // Android's 5-second startForeground() requirement for foreground services.
                startForeground(FOREGROUND_NOTIFICATION_ID, buildForegroundNotification())

                startFeedback()
                // The notification posted above carries setFullScreenIntent, which
                // is the reliable path on Wear OS: the system surfaces it over the
                // lock screen without being blocked by Background Activity Launch
                // restrictions that would reject a direct startActivity() from a
                // service context.
            }
        }
        return START_NOT_STICKY
    }

    /** Builds a minimal foreground-service notification (keeps service alive, not shown as alarm alert). */
    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.wear_notification_title))
            .setContentText(getString(R.string.wear_notification_text_default))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    /** Returns true when DND / "Театр" mode is active — alarm should show visual only, no sound/vibration. */
    private fun isDndActive(): Boolean {
        val nm = getSystemService(NotificationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            nm.getCurrentInterruptionFilter() == NotificationManager.INTERRUPTION_FILTER_NONE
        } else {
            false
        }
    }

    /** True when sound/vibration should fire: DND not active, or user opted out of respecting DND. */
    private fun shouldFeedback(): Boolean = !respectDndMode || !dndActive

    private fun startFeedback() {
        if (!shouldFeedback()) {
            Log.d(TAG, "DND respected — skipping ringtone and vibration")
            return
        }
        ringtone?.stop()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        ringtone = RingtoneManager.getRingtone(this, uri)?.also {
            it.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            it.play()
        }
        // Weak vibration pattern — gentle pulse rather than strong buzz.
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 150), 0))
    }

    private fun stopFeedback() {
        ringtone?.stop()
        ringtone = null
        vibrator?.cancel()
    }

    private fun buildNotification(label: String): Notification {
        val fullScreenIntent = Intent(this, WearAlarmFiringActivity::class.java).apply {
            putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            syncId.hashCode(),
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(getString(R.string.wear_notification_title))
            .setContentText(label.ifBlank { getString(R.string.wear_notification_text_default) })
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .apply {
                if (shouldFeedback()) {
                    setDefaults(Notification.DEFAULT_VIBRATE)
                }
            }
            .setOnlyAlertOnce(false)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setContentIntent(fullScreenPendingIntent)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.wear_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = getString(R.string.wear_channel_description)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }

    override fun onDestroy() {
        stopFeedback()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "alarm_firing"
        private const val ALARM_NOTIFICATION_ID = 710001
        private const val FOREGROUND_NOTIFICATION_ID = 710002
        private const val CHANNEL_FALLBACK = "alarm_firing_fallback"
        const val ACTION_START = "com.wakesync.app.wear.START_FEEDBACK"
        const val ACTION_STOP = "com.wakesync.app.wear.STOP_FEEDBACK"
        const val ACTION_MUTE_FEEDBACK = "com.wakesync.app.wear.MUTE_FEEDBACK"
        const val EXTRA_SYNC_ID = "syncId"
        const val EXTRA_LABEL = "label"
        private const val TAG = "WakeSyncWatch"

        fun start(context: android.content.Context, syncId: String, label: String) {
            val intent = Intent(context, WearAlarmFeedbackService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SYNC_ID, syncId)
                putExtra(EXTRA_LABEL, label)
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        /** Last-resort alert when the foreground service cannot start. */
        fun postFallbackNotification(context: android.content.Context, syncId: String, label: String) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            val dndActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.getCurrentInterruptionFilter() == NotificationManager.INTERRUPTION_FILTER_NONE
            } else {
                false
            }
            val respectDndMode = WearAlarmStore.load(context).respectDndMode
            val shouldFeedback = !respectDndMode || !dndActive
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_FALLBACK, context.getString(R.string.wear_channel_name),
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
                )
            }
            val open = PendingIntent.getActivity(
                context, syncId.hashCode(),
                Intent(context, WearAlarmFiringActivity::class.java).apply {
                    putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                ALARM_NOTIFICATION_ID + 1,
                NotificationCompat.Builder(context, CHANNEL_FALLBACK)
                    .setSmallIcon(R.drawable.ic_alarm)
                    .setContentTitle(context.getString(R.string.wear_notification_title))
                    .setContentText(label.ifBlank { context.getString(R.string.wear_notification_text_default) })
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .apply {
                        if (shouldFeedback) {
                            setDefaults(Notification.DEFAULT_VIBRATE)
                        }
                    }
                    .setOnlyAlertOnce(false)
                    .setFullScreenIntent(open, true)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            )
        }

        fun stop(context: android.content.Context) {
            context.startService(Intent(context, WearAlarmFeedbackService::class.java).apply { action = ACTION_STOP })
        }

        /** Stop sound/vibration only — keeps the visual alarm notification on screen. */
        fun mute(context: android.content.Context) {
            context.startService(Intent(context, WearAlarmFeedbackService::class.java).apply { action = ACTION_MUTE_FEEDBACK })
        }
    }
}
