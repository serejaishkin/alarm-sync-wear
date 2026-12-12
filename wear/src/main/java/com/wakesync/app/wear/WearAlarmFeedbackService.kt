package com.wakesync.app.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * Owns alarm audio/haptics independently from the firing Activity.
 * The Activity is only the UI; killing/swiping it away must not stop an alarm.
 */
class WearAlarmFeedbackService : Service() {
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var syncId: String = ""
    private var alarmWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        vibrator = getSystemService(Vibrator::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MUTE -> {
                stopFeedback()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopFeedback()
                getSystemService(NotificationManager::class.java)?.apply {
                    cancel(ALARM_NOTIFICATION_ID)
                    cancel(FALLBACK_NOTIFICATION_ID)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                syncId = intent.getStringExtra(EXTRA_SYNC_ID).orEmpty()
                acquireAlarmWakeLock()
                val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
                // Keep the service alive with a quiet FGS notification. The actual
                // alarm alert must be a separate HIGH-importance notification:
                // some Wear OS builds do not launch full-screen activities from
                // the notification used to satisfy startForeground().
                startForeground(NOTIFICATION_ID, buildForegroundNotification())
                // Publish the alarm notification independently from the quiet FGS notification.
                // A channel created by an older build keeps its old importance forever, so use v2.
                postAlarmNotification(label)
                startFeedback()
            }
        }
        return START_NOT_STICKY
    }

    private fun postAlarmNotification(label: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager == null) {
            Log.e(TAG, "NotificationManager unavailable; syncId=$syncId")
            return
        }

        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val channelImportance = if (Build.VERSION.SDK_INT >= 26) {
            manager.getNotificationChannel(CHANNEL_ID)?.importance ?: -1
        } else {
            -1
        }
        val fullScreenAllowed = if (Build.VERSION.SDK_INT >= 34) {
            manager.canUseFullScreenIntent()
        } else {
            true
        }
        Log.i(TAG, "Posting alarm notification: syncId=$syncId, enabled=$notificationsEnabled, " +
            "channelImportance=$channelImportance, fullScreenAllowed=$fullScreenAllowed")

        if (!notificationsEnabled) {
            Log.e(TAG, "Notifications are disabled for WakeSync; alarm audio will continue without visual alert")
            return
        }

        try {
            manager.notify(ALARM_NOTIFICATION_ID, buildNotification(label))
            Log.i(TAG, "Alarm notification posted: syncId=$syncId")
        } catch (security: SecurityException) {
            Log.e(TAG, "Notification permission denied while posting alarm: syncId=$syncId", security)
        } catch (error: RuntimeException) {
            Log.e(TAG, "Failed to post alarm notification: syncId=$syncId", error)
            runCatching { postFallbackNotification(this, syncId, label) }
                .onFailure { Log.e(TAG, "Fallback notification also failed: syncId=$syncId", it) }
        }
    }

    /** Builds a minimal foreground-service notification (keeps service alive, not shown as alarm alert). */
    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, FOREGROUND_CHANNEL_ID)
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

    private fun startFeedback() {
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
        vibrator?.vibrate(VibrationEffect.createWaveform(ALARM_VIBRATION_PATTERN, 0))
        Log.i(TAG, "Alarm feedback started: syncId=$syncId (ringtone + repeating vibration)")
    }

    private fun acquireAlarmWakeLock() {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        val lock = alarmWakeLock ?: powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$TAG:AlarmAudio"
        ).also { alarmWakeLock = it }
        if (!lock.isHeld) {
            // Bound the lock in case the service is killed without its normal stop path.
            lock.acquire(ALARM_WAKE_LOCK_TIMEOUT_MS)
            Log.i(TAG, "Alarm partial WakeLock acquired: syncId=$syncId")
        }
    }

    private fun releaseAlarmWakeLock() {
        alarmWakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
                Log.i(TAG, "Alarm partial WakeLock released: syncId=$syncId")
            }
        }
        alarmWakeLock = null
    }

    private fun stopFeedback() {
        ringtone?.stop()
        ringtone = null
        vibrator?.cancel()
        releaseAlarmWakeLock()
        Log.i(TAG, "Alarm feedback stopped: syncId=$syncId")
    }

    private fun actionPendingIntent(action: String, requestOffset: Int): PendingIntent {
        val actionIntent = Intent(this, WearAlarmReceiver::class.java).apply {
            this.action = action
            putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
        }
        return PendingIntent.getBroadcast(
            this,
            syncId.hashCode() xor requestOffset,
            actionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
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
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setContentIntent(fullScreenPendingIntent)
            .addAction(
                R.drawable.ic_alarm,
                getString(R.string.wear_snooze_button,  syncDurationMinutes()),
                actionPendingIntent(WearAlarmReceiver.ACTION_NOTIFICATION_SNOOZE, 1)
            )
            .addAction(
                R.drawable.ic_alarm,
                getString(R.string.wear_dismiss),
                actionPendingIntent(WearAlarmReceiver.ACTION_NOTIFICATION_DISMISS, 2)
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun syncDurationMinutes(): Int =
        WearAlarmListStore.load(this).firstOrNull { it.syncId == syncId }?.snoozeDurationMinutes ?: 10

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.wear_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    // Repeating haptics are driven by this service alongside ringtone.
                    // Avoid a second, overlapping one-shot notification vibration.
                    enableVibration(false)
                    description = getString(R.string.wear_channel_description)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(FOREGROUND_CHANNEL_ID, getString(R.string.wear_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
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
        // A new ID is required because Android keeps channel settings immutable.
        private const val CHANNEL_ID = "alarm_firing_v3"
        private val ALARM_VIBRATION_PATTERN = longArrayOf(0, 500, 400, 500, 400, 900)
        private const val FOREGROUND_CHANNEL_ID = "alarm_firing_foreground"
        private const val NOTIFICATION_ID = 710001
        private const val ALARM_NOTIFICATION_ID = 710002
        private const val FALLBACK_NOTIFICATION_ID = 710003
        private const val CHANNEL_FALLBACK = "alarm_firing_fallback_v2"
        private const val TAG = "WearAlarmFeedback"
        private const val ALARM_WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        const val ACTION_MUTE = "com.wakesync.app.wear.MUTE_FEEDBACK"
        const val ACTION_START = "com.wakesync.app.wear.START_FEEDBACK"
        const val ACTION_STOP = "com.wakesync.app.wear.STOP_FEEDBACK"
        const val EXTRA_SYNC_ID = "syncId"
        const val EXTRA_LABEL = "label"

        fun mute(context: android.content.Context) {
            context.startService(Intent(context, WearAlarmFeedbackService::class.java).apply {
                action = ACTION_MUTE
            })
        }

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
            val snoozeMinutes = WearAlarmListStore.load(context)
                .firstOrNull { it.syncId == syncId }?.snoozeDurationMinutes ?: 10
            val snooze = PendingIntent.getBroadcast(
                context, syncId.hashCode() xor 1,
                Intent(context, WearAlarmReceiver::class.java).apply {
                    action = WearAlarmReceiver.ACTION_NOTIFICATION_SNOOZE
                    putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val dismiss = PendingIntent.getBroadcast(
                context, syncId.hashCode() xor 2,
                Intent(context, WearAlarmReceiver::class.java).apply {
                    action = WearAlarmReceiver.ACTION_NOTIFICATION_DISMISS
                    putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                FALLBACK_NOTIFICATION_ID,
                NotificationCompat.Builder(context, CHANNEL_FALLBACK)
                    .setSmallIcon(R.drawable.ic_alarm)
                    .setContentTitle(context.getString(R.string.wear_notification_title))
                    .setContentText(label.ifBlank { context.getString(R.string.wear_notification_text_default) })
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setFullScreenIntent(open, true)
                    .setContentIntent(open)
                    .addAction(R.drawable.ic_alarm, context.getString(R.string.wear_snooze_button, snoozeMinutes), snooze)
                    .addAction(R.drawable.ic_alarm, context.getString(R.string.wear_dismiss), dismiss)
                    .setAutoCancel(false)
                    .setOngoing(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            )
        }

        fun stop(context: android.content.Context) {
            // Stop the service itself: onDestroy() synchronously releases ringtone and vibration.
            // Do not rely on a queued ACTION_STOP while the alarm is actively firing.
            context.getSystemService(NotificationManager::class.java)?.apply {
                cancel(ALARM_NOTIFICATION_ID)
                cancel(FALLBACK_NOTIFICATION_ID)
            }
            context.stopService(Intent(context, WearAlarmFeedbackService::class.java))
        }
    }
}
