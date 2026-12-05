package com.wakesync.app.wear

import android.content.Context
import androidx.core.content.edit
import com.google.android.gms.wearable.DataMap

object WearAlarmData {
    // Primary stable Data Layer path matching phone WakeSync transport
    const val PATH_NEXT_ALARM = "/alarms/next"
    const val PATH_LEGACY_NEXT_ALARM = "/wakesync/next_alarm"

    const val PATH_ACTION_SKIP = "/wakesync/action/skip"
    const val PATH_ACTION_SNOOZE = "/wakesync/action/snooze"
    const val PATH_ACTION_DISMISS = "/wakesync/action/dismiss"
    const val PATH_ACTION_DISABLE = "/wakesync/action/disable"

    const val PATH_WAKESYNC_ACTION_SKIP = "/wakesync/action/skip"
    const val PATH_WAKESYNC_ACTION_SNOOZE = "/wakesync/action/snooze"
    const val PATH_WAKESYNC_ACTION_DISMISS = "/wakesync/action/dismiss"
    const val PATH_WAKESYNC_ACTION_DISABLE = "/wakesync/action/disable"

    const val KEY_HAS_ALARM = "has_alarm"
    const val KEY_ALARM_ID = "alarm_id"
    const val KEY_LABEL = "label"
    const val KEY_TIME_LABEL = "time_label"
    const val KEY_TRIGGER_TIME = "trigger_time"
    const val KEY_IS_FIRING = "is_firing"
    const val KEY_UPDATED_AT = "updated_at"
    const val KEY_TIMEZONE_POLICY = "timezone_policy"
    const val KEY_FIXED_TIMEZONE_ID = "fixed_timezone_id"
    const val KEY_PAGE = "tile_page"
    const val KEY_RESPECT_DND = "respect_dnd"
    const val KEY_ALARM_LIST = "alarm_list"

    // Tile clickable IDs for the wrist-side actions.
    const val CLICK_SKIP = "skip"
    const val CLICK_SNOOZE = "snooze"
    const val CLICK_DISMISS = "dismiss"
    const val CLICK_DISABLE = "disable"
    const val CLICK_NEXT_PAGE = "next_page"

    /** Map a tile clickable ID to the Data Layer message path, or null if it is not an action. */
    fun actionPathForClick(clickableId: String): String? = when (clickableId) {
        CLICK_SKIP -> PATH_ACTION_SKIP
        CLICK_SNOOZE -> PATH_ACTION_SNOOZE
        CLICK_DISMISS -> PATH_ACTION_DISMISS
        CLICK_DISABLE -> PATH_ACTION_DISABLE
        else -> null
    }
}

data class WearAlarmSnapshot(
    val hasAlarm: Boolean = false,
    val alarmId: Long = -1L,
    val label: String = "",
    val timeLabel: String = "",
    val triggerTime: Long = 0L,
    val isFiring: Boolean = false,
    val updatedAt: Long = 0L,
    val timezonePolicy: String = "LOCAL",
    val fixedTimezoneId: String = "",
    val page: Int = 0,
    // Wear OS: уважать режим DND/Театр — при активном DND только визуальный алерт
    val respectDndMode: Boolean = true
)

/**
 * Pure text formatting shared by the Wear tile and complication surfaces. Kept
 * free of Android/Wear types so it can be unit tested on the JVM; [now] is
 * injectable for deterministic countdown tests.
 */
object WearAlarmText {
    const val SHORT_TITLE_LIMIT = 12
    const val STALE_AFTER_MS = 5 * 60_000L

    fun formatRemaining(triggerTime: Long, now: Long = System.currentTimeMillis()): String {
        val diff = triggerTime - now
        if (diff <= 0L) return "due now"
        val days = diff / 86_400_000L
        val hours = (diff % 86_400_000L) / 3_600_000L
        val minutes = (diff % 3_600_000L) / 60_000L
        return when {
            days > 0 -> "${days}d ${hours}h"
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m"
            else -> "<1m"
        }
    }

    fun isStale(snapshot: WearAlarmSnapshot, now: Long = System.currentTimeMillis()): Boolean =
        snapshot.hasAlarm && (snapshot.updatedAt <= 0L || now - snapshot.updatedAt > STALE_AFTER_MS)

    fun mainTimeLabel(snapshot: WearAlarmSnapshot, context: android.content.Context? = null): String = when {
        !snapshot.hasAlarm -> context?.getString(R.string.wear_text_open_phone_app) ?: "Open phone app"
        snapshot.timeLabel.isNotBlank() -> snapshot.timeLabel
        else -> context?.getString(R.string.wear_text_scheduled) ?: "Scheduled"
    }

    fun secondaryLabel(snapshot: WearAlarmSnapshot, context: android.content.Context? = null, actionStatus: String? = null, now: Long = System.currentTimeMillis()): String {
        actionStatus?.let { return it }
        if (!snapshot.hasAlarm) return context?.getString(R.string.wear_tile_waiting_for_phone_sync) ?: "Waiting for phone sync"
        if (isStale(snapshot, now)) return context?.getString(R.string.wear_tile_phone_sync_stale) ?: "Phone sync stale"
        if (snapshot.isFiring) return context?.getString(R.string.wear_tile_alarm_ringing) ?: "Alarm is ringing"
        val remaining = formatRemaining(snapshot.triggerTime, now)
        return listOf(snapshot.label, remaining, fixedZoneLabel(snapshot)).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { context?.getString(R.string.wear_tile_ready_on_phone) ?: "Ready on phone" }
    }

    fun contentDescription(snapshot: WearAlarmSnapshot, context: android.content.Context? = null): String = when {
        isStale(snapshot) -> context?.getString(R.string.wear_comp_desc_stale) ?: "WakeSync phone alarm sync is stale"
        snapshot.isFiring -> context?.getString(R.string.wear_comp_desc_ringing) ?: "WakeSync alarm is ringing"
        snapshot.hasAlarm -> context?.getString(R.string.wear_comp_desc_next, snapshot.timeLabel.ifBlank { context?.getString(R.string.wear_text_scheduled) ?: "Scheduled" }) ?: "Next WakeSync alarm ${snapshot.timeLabel.ifBlank { "scheduled" }}"
        else -> context?.getString(R.string.wear_comp_desc_none) ?: "No WakeSync alarm synced from phone"
    }

    fun complicationShortText(snapshot: WearAlarmSnapshot, context: android.content.Context? = null): String = when {
        isStale(snapshot) -> context?.getString(R.string.wear_comp_sync) ?: "Sync"
        snapshot.isFiring -> context?.getString(R.string.wear_comp_ringing) ?: "Ringing"
        snapshot.hasAlarm && snapshot.timeLabel.isNotBlank() -> snapshot.timeLabel
        snapshot.hasAlarm -> context?.getString(R.string.wear_comp_alarm) ?: "Alarm"
        else -> context?.getString(R.string.wear_comp_no_alarm) ?: "No alarm"
    }

    fun complicationShortTitle(snapshot: WearAlarmSnapshot, context: android.content.Context? = null): String = when {
        snapshot.isFiring -> context?.getString(R.string.app_name) ?: "WakeSync"
        snapshot.hasAlarm -> snapshot.label.ifBlank { context?.getString(R.string.wear_comp_next) ?: "Next" }.take(SHORT_TITLE_LIMIT)
        else -> context?.getString(R.string.app_name) ?: "WakeSync"
    }

    fun complicationLongText(snapshot: WearAlarmSnapshot, context: android.content.Context? = null, now: Long = System.currentTimeMillis()): String = when {
        isStale(snapshot, now) -> context?.getString(R.string.wear_tile_phone_sync_stale) ?: "Phone sync stale"
        snapshot.isFiring -> context?.getString(R.string.wear_tile_alarm_ringing) ?: "Alarm is ringing"
        snapshot.hasAlarm -> listOf(snapshot.timeLabel.ifBlank { context?.getString(R.string.wear_text_scheduled) ?: "Scheduled" }, snapshot.label, fixedZoneLabel(snapshot), formatRemaining(snapshot.triggerTime, now)).filter { it.isNotBlank() }.joinToString(" - ")
        else -> context?.getString(R.string.wear_comp_desc_none) ?: "No phone alarm synced"
    }

    private fun fixedZoneLabel(snapshot: WearAlarmSnapshot): String = snapshot.fixedTimezoneId.takeIf { snapshot.timezonePolicy == "FIXED" && it.isNotBlank() }?.replace('_', ' ').orEmpty()
}

object WearAlarmStore {
    private const val PREFS = "wear_alarm_snapshot"

    fun load(context: Context): WearAlarmSnapshot {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return WearAlarmSnapshot(
            hasAlarm = prefs.getBoolean(WearAlarmData.KEY_HAS_ALARM, false),
            alarmId = prefs.getLong(WearAlarmData.KEY_ALARM_ID, -1L),
            label = prefs.getString(WearAlarmData.KEY_LABEL, "").orEmpty(),
            timeLabel = prefs.getString(WearAlarmData.KEY_TIME_LABEL, "").orEmpty(),
            triggerTime = prefs.getLong(WearAlarmData.KEY_TRIGGER_TIME, 0L),
            isFiring = prefs.getBoolean(WearAlarmData.KEY_IS_FIRING, false),
            updatedAt = prefs.getLong(WearAlarmData.KEY_UPDATED_AT, 0L),
            timezonePolicy = prefs.getString(WearAlarmData.KEY_TIMEZONE_POLICY, "LOCAL").orEmpty(),
            fixedTimezoneId = prefs.getString(WearAlarmData.KEY_FIXED_TIMEZONE_ID, "").orEmpty(),
            page = prefs.getInt(WearAlarmData.KEY_PAGE, 0),
            respectDndMode = prefs.getBoolean(WearAlarmData.KEY_RESPECT_DND, true)
        )
    }

    fun save(context: Context, snapshot: WearAlarmSnapshot) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(WearAlarmData.KEY_HAS_ALARM, snapshot.hasAlarm)
            putLong(WearAlarmData.KEY_ALARM_ID, snapshot.alarmId)
            putString(WearAlarmData.KEY_LABEL, snapshot.label)
            putString(WearAlarmData.KEY_TIME_LABEL, snapshot.timeLabel)
            putLong(WearAlarmData.KEY_TRIGGER_TIME, snapshot.triggerTime)
            putBoolean(WearAlarmData.KEY_IS_FIRING, snapshot.isFiring)
            putLong(WearAlarmData.KEY_UPDATED_AT, snapshot.updatedAt)
            putString(WearAlarmData.KEY_TIMEZONE_POLICY, snapshot.timezonePolicy)
            putString(WearAlarmData.KEY_FIXED_TIMEZONE_ID, snapshot.fixedTimezoneId)
            putInt(WearAlarmData.KEY_PAGE, snapshot.page)
            putBoolean(WearAlarmData.KEY_RESPECT_DND, snapshot.respectDndMode)
        }
    }

    fun fromDataMap(dataMap: DataMap): WearAlarmSnapshot = WearAlarmSnapshot(
        hasAlarm = dataMap.getBoolean(WearAlarmData.KEY_HAS_ALARM, false),
        alarmId = dataMap.getLong(WearAlarmData.KEY_ALARM_ID, -1L),
        label = dataMap.getString(WearAlarmData.KEY_LABEL, "").orEmpty(),
        timeLabel = dataMap.getString(WearAlarmData.KEY_TIME_LABEL, "").orEmpty(),
        triggerTime = dataMap.getLong(WearAlarmData.KEY_TRIGGER_TIME, 0L),
        isFiring = dataMap.getBoolean(WearAlarmData.KEY_IS_FIRING, false),
        updatedAt = dataMap.getLong(WearAlarmData.KEY_UPDATED_AT, 0L),
        timezonePolicy = dataMap.getString(WearAlarmData.KEY_TIMEZONE_POLICY, "LOCAL").orEmpty(),
        fixedTimezoneId = dataMap.getString(WearAlarmData.KEY_FIXED_TIMEZONE_ID, "").orEmpty(),
        page = dataMap.getInt(WearAlarmData.KEY_PAGE, 0),
        respectDndMode = dataMap.getBoolean(WearAlarmData.KEY_RESPECT_DND, true)
    )
}
