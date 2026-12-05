package com.wakesync.app.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.time.ZonedDateTime

/** Wakes the Wear alarm engine and UI without depending on the app process. */
class WearAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WearAlarmListStore.load(context).forEach { WearAlarmScheduler.schedule(context, it) }
                return
            }
            ACTION_NOTIFICATION_SNOOZE,
            ACTION_NOTIFICATION_DISMISS -> {
                handleNotificationAction(context, intent)
                return
            }
            WearAlarmScheduler.ACTION -> Unit
            else -> return
        }

        val syncId = WearAlarmScheduler.syncId(intent)
        if (syncId.isBlank()) return
        val entry = WearAlarmListStore.load(context).firstOrNull { it.syncId == syncId } ?: return
        if (!entry.enabled) return

        // Guard against firing at the wrong local time if the watch timezone
        // was not applied yet after boot.
        val expectedHour = intent.getIntExtra(WearAlarmScheduler.EXTRA_EXPECTED_HOUR, -1)
        val expectedMinute = intent.getIntExtra(WearAlarmScheduler.EXTRA_EXPECTED_MINUTE, -1)
        val now = ZonedDateTime.now()
        if (expectedHour != -1 && expectedMinute != -1) {
            val nowMinutes = now.hour * 60 + now.minute
            val expectedMinutes = expectedHour * 60 + expectedMinute
            val diff = Math.floorMod(nowMinutes - expectedMinutes, 24 * 60)
            val lateOrEarly = if (diff > 12 * 60) 24 * 60 - diff else diff
            if (lateOrEarly > 30) {
                Log.w(TAG, "Skipping fire for $syncId: expected ${String.format("%02d:%02d", expectedHour, expectedMinute)} " +
                    "local=${now.hour}:${now.minute} — timezone likely not applied yet, rescheduling.")
                WearAlarmScheduler.schedule(context, entry)
                return
            }
        }

        // Start local alarm feedback immediately; syncing to the phone is parallel.
        runCatching { WearAlarmFeedbackService.start(context, syncId, entry.label) }
            .onFailure {
                Log.e(TAG, "Feedback service start failed for syncId=$syncId", it)
                runCatching { WearAlarmFeedbackService.postFallbackNotification(context, syncId, entry.label) }
            }
        runCatching { WakeSyncPeerController.sendMutation(context, "RINGING", syncId, null) }

        // setAlarmClock + the full-screen notification intent provide the OS
        // alarm launch exemption. This direct launch covers the unlocked case.
        val firing = Intent(context, WearAlarmFiringActivity::class.java).apply {
            putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        runCatching { context.startActivity(firing) }
            .onFailure { Log.e(TAG, "Failed to open firing screen for syncId=$syncId", it) }

        if (entry.repeatDays.isEmpty()) WearAlarmScheduler.markFired(context, syncId)
        if (!WearAlarmScheduler.isSnooze(intent)) {
            WearAlarmScheduler.rescheduleAfterDismiss(context, entry)
        }
    }

    private fun handleNotificationAction(context: Context, intent: Intent) {
        val syncId = intent.getStringExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID).orEmpty()
        if (syncId.isBlank()) return
        val entry = WearAlarmListStore.load(context).firstOrNull { it.syncId == syncId } ?: return

        WearAlarmFeedbackService.stop(context)
        if (intent.action == ACTION_NOTIFICATION_SNOOZE) {
            WearAlarmScheduler.scheduleSnooze(context, entry, entry.snoozeDurationMinutes)
            WakeSyncPeerController.sendMutation(context, "SNOOZE", entry.syncId, entry.alarmToken)
        } else {
            WearAlarmScheduler.rescheduleAfterDismiss(context, entry)
            WakeSyncPeerController.sendMutation(context, "DISMISS", entry.syncId, entry.alarmToken)
        }
        context.sendBroadcast(Intent(WearAlarmFiringActivity.ACTION_CLOSE_FIRING).apply {
            setPackage(context.packageName)
            putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
        })
    }

    companion object {
        const val ACTION_NOTIFICATION_SNOOZE = "com.wakesync.app.wear.NOTIFICATION_SNOOZE"
        const val ACTION_NOTIFICATION_DISMISS = "com.wakesync.app.wear.NOTIFICATION_DISMISS"
        private const val TAG = "WakeSyncWatch"
    }
}
