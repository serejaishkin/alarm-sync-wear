package com.wakesync.app.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.ZonedDateTime

/**
 * The watch schedules its own alarms. Wear Data Layer is only used to keep the
 * schedule in sync; a Bluetooth connection is never required at firing time.
 */
object WearAlarmScheduler {
    private const val ACTION_FIRE = "com.wakesync.app.wear.FIRE_ALARM"
    private const val EXTRA_SYNC_ID = "syncId"
    private const val EXTRA_ALARM_TOKEN = "alarmToken"
    private const val EXTRA_SNOOZE = "snooze"
    private const val EXTRA_TRIGGER_TIME = "triggerTime"
    internal const val EXTRA_EXPECTED_HOUR = "expectedHour"
    internal const val EXTRA_EXPECTED_MINUTE = "expectedMinute"
    private const val REQUEST_BASE = 710000

    fun schedule(context: Context, entry: WearAlarmListStore.Entry) {
        cancel(context, entry.syncId)
        if (!entry.enabled) return
        val trigger = nextTrigger(entry) ?: return
        val triggerMillis = trigger.toInstant().toEpochMilli()
        val intent = Intent(context, WearAlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_SYNC_ID, entry.syncId)
            putExtra(EXTRA_ALARM_TOKEN, entry.alarmToken)
            putExtra(EXTRA_SNOOZE, false)
            putExtra(EXTRA_TRIGGER_TIME, triggerMillis)
            putExtra(EXTRA_EXPECTED_HOUR, entry.hour.coerceIn(0, 23))
            putExtra(EXTRA_EXPECTED_MINUTE, entry.minute.coerceIn(0, 59))
        }
        scheduleAlarmClock(context, entry.syncId, triggerMillis, intent)
    }

    fun scheduleSnooze(context: Context, entry: WearAlarmListStore.Entry, minutes: Int) {
        cancel(context, entry.syncId)
        val triggerAt = System.currentTimeMillis() + minutes.coerceIn(1, 120) * 60_000L
        val intent = Intent(context, WearAlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_SYNC_ID, entry.syncId)
            putExtra(EXTRA_ALARM_TOKEN, entry.alarmToken)
            putExtra(EXTRA_SNOOZE, true)
        }
        scheduleAlarmClock(context, entry.syncId, triggerAt, intent)
    }

    /**
     * setAlarmClock is the user-visible alarm API. Unlike setExactAndAllowWhileIdle,
     * it gives the OS an explicit alarm-clock signal and the proper launch exemption
     * needed for the alarm UI to appear while the watch is locked or idle.
     */
    private fun scheduleAlarmClock(
        context: Context,
        syncId: String,
        triggerAt: Long,
        fireIntent: Intent
    ) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val showIntent = Intent(context, WearAlarmFiringActivity::class.java).apply {
            putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val showPendingIntent = PendingIntent.getActivity(
            context, requestCode(syncId) + 1, showIntent, flags
        )
        val firePendingIntent = PendingIntent.getBroadcast(
            context, requestCode(syncId), fireIntent, flags
        )
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        alarmManager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAt, showPendingIntent),
            firePendingIntent
        )
    }

    private const val FIRED_PREFS = "wakesync_wear_fired"

    /** Remember that a one-shot alarm already rang, so self-heal never revives it. */
    fun markFired(context: Context, syncId: String) {
        context.getSharedPreferences(FIRED_PREFS, Context.MODE_PRIVATE)
            .edit().putLong(syncId, System.currentTimeMillis()).apply()
    }

    private fun isArmed(context: Context, syncId: String): Boolean {
        val intent = Intent(context, WearAlarmReceiver::class.java).apply { action = ACTION_FIRE }
        return PendingIntent.getBroadcast(
            context, requestCode(syncId), intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) != null
    }

    /**
     * Re-arms enabled alarms that lost their AlarmManager entry (OS/OEM cleaner,
     * force-stop). Alarms that are still armed (including a running snooze, which
     * shares the same slot) are left untouched; one-shots that already rang are skipped.
     */
    fun healMissing(context: Context, entries: List<WearAlarmListStore.Entry>) {
        val fired = context.getSharedPreferences(FIRED_PREFS, Context.MODE_PRIVATE)
        for (entry in entries) {
            if (!entry.enabled || isArmed(context, entry.syncId)) continue
            if (entry.repeatDays.isEmpty() && fired.getLong(entry.syncId, 0L) >= entry.updatedAt) continue
            schedule(context, entry)
        }
    }

    fun cancel(context: Context, syncId: String) {
        val intent = Intent(context, WearAlarmReceiver::class.java).apply { action = ACTION_FIRE }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode(syncId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            context.getSystemService(AlarmManager::class.java).cancel(pi)
            pi.cancel()
        }
        val showIntent = Intent(context, WearAlarmFiringActivity::class.java)
        PendingIntent.getActivity(
            context,
            requestCode(syncId) + 1,
            showIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )?.cancel()
    }

    fun nextTrigger(entry: WearAlarmListStore.Entry, now: ZonedDateTime = ZonedDateTime.now()): ZonedDateTime? {
        val time = now.withHour(entry.hour.coerceIn(0, 23))
            .withMinute(entry.minute.coerceIn(0, 59))
            .withSecond(0).withNano(0)
        if (entry.repeatDays.isEmpty()) {
            return if (time.isAfter(now)) time else time.plusDays(1)
        }
        for (offset in 0..7) {
            val candidate = time.plusDays(offset.toLong())
            val day = candidate.dayOfWeek.value
            if (day in entry.repeatDays && (candidate.isAfter(now) || offset > 0)) return candidate
        }
        return null
    }

    fun rescheduleAfterDismiss(context: Context, entry: WearAlarmListStore.Entry) {
        if (entry.enabled && entry.repeatDays.isNotEmpty()) schedule(context, entry)
    }

    private fun requestCode(syncId: String): Int =
        REQUEST_BASE + (syncId.hashCode() and 0x0007FFFF)

    internal fun syncId(intent: Intent) = intent.getStringExtra(EXTRA_SYNC_ID).orEmpty()
    internal fun alarmToken(intent: Intent) = intent.getStringExtra(EXTRA_ALARM_TOKEN).orEmpty()
    internal fun isSnooze(intent: Intent) = intent.getBooleanExtra(EXTRA_SNOOZE, false)
    internal const val ACTION = ACTION_FIRE
}
