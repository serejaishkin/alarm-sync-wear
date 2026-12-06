package com.wakesync.app.wear

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.edit
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified WearableListenerService for Wear OS sync.
 *
 * Merges WearAlarmDataListenerService and WakeSyncMessageService into a single
 * service to avoid duplicate mutation processing on /wakesync/alarm/state/.
 * Both legacy services listened on the same Data Layer path, which risked
 * applying the same alarm mutation twice.
 *
 * Handles:
 *   - MessageClient: snapshot requests (phone <-> watch) and alarm mutations
 *   - DataClient: persistent state changes (/alarms/next, /wakesync/next_alarm,
 *     /wakesync/alarm/state-star)
 */
class WearSyncListenerService : WearableListenerService() {

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Wear sync listener started")
        Wearable.getNodeClient(this).connectedNodes
            .addOnSuccessListener { nodes ->
                if (nodes.isEmpty()) {
                    Log.w(TAG, "Watch: No connected phone nodes — Data Layer will not receive")
                } else {
                    nodes.forEach { node ->
                        Log.i(TAG, "Watch: Connected phone: ${node.displayName} id=${node.id}")
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Watch: Failed to list nodes: ${e.message}", e)
            }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            WakeSyncPeerController.PATH_REQUEST_WATCH_SNAPSHOT,
            WakeSyncPeerController.PATH_REQUEST_SNAPSHOT -> WakeSyncPeerController.sendWatchSnapshot(applicationContext)
            WakeSyncPeerController.PATH_MUTATION -> applyPersistentMutation(String(messageEvent.data, Charsets.UTF_8))
            "/wakesync/timer/finished" -> WearTimerNotifications.show(applicationContext, String(messageEvent.data, Charsets.UTF_8))
            "/wakesync/timer/clear" -> WearTimerNotifications.clear(applicationContext, String(messageEvent.data, Charsets.UTF_8))
            else -> Log.d(TAG, "onMessageReceived: unhandled path=${messageEvent.path}")
        }
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        Log.d(TAG, "onDataChanged: received ${dataEvents.count} events")
        var changed = false
        dataEvents.forEach { event ->
            if (event.type != DataEvent.TYPE_CHANGED) return@forEach
            val path = event.dataItem.uri.path.orEmpty()
            Log.d(TAG, "Data event path: $path")
            val dataMap = runCatching { DataMapItem.fromDataItem(event.dataItem).dataMap }.getOrNull() ?: return@forEach
            when {
                path == WearAlarmData.PATH_NEXT_ALARM || path == WearAlarmData.PATH_LEGACY_NEXT_ALARM -> {
                    // Snapshot from phone: recovery hint only, not an authoritative delete list.
                    // Deletions must arrive as explicit DELETE mutations.
                    WearAlarmStore.save(applicationContext, WearAlarmStore.fromDataMap(dataMap))
                    val rawList = dataMap.getString(WearAlarmData.KEY_ALARM_LIST).orEmpty()
                    if (rawList.isNotBlank()) {
                        parseAlarmList(rawList).forEach { incoming ->
                            val current = WearAlarmListStore.load(applicationContext).firstOrNull { it.syncId == incoming.syncId }
                            val tombstone = WearAlarmListStore.tombstones(applicationContext).firstOrNull { it.syncId == incoming.syncId }
                            if (tombstone != null && compareVersion(incoming.revision, incoming.updatedAt, incoming.source, incoming.originDeviceId, tombstone) <= 0) {
                                return@forEach
                            }
                            if (current == null || compareVersion(incoming, current) > 0) {
                                WearAlarmListStore.upsert(applicationContext, incoming)
                            }
                        }
                    }
                    changed = true
                }
                path.startsWith(WakeSyncPeerController.PATH_ALARM_STATE + "/") -> {
                    val raw = dataMap.getString(WakeSyncPeerController.KEY_MUTATION).orEmpty()
                    if (raw.isBlank()) return@forEach
                    if (applyPersistentMutation(raw)) changed = true
                }
            }
        }
        if (changed) {
            TileService.getUpdater(applicationContext).requestUpdate(NextAlarmTileService::class.java)
            ComplicationDataSourceUpdateRequester.create(
                applicationContext,
                ComponentName(applicationContext, NextAlarmComplicationDataSourceService::class.java)
            ).requestUpdateAll()
        }
    }

    /**
     * Applies a single persistent alarm mutation received from the phone.
     * Returns true if any local state changed.
     */
    private fun applyPersistentMutation(raw: String): Boolean {
        val payload = runCatching { JSONObject(raw) }.getOrElse {
            Log.w(TAG, "applyPersistentMutation: invalid JSON: ${raw.take(100)}")
            return false
        }
        val operation = payload.optString("operation")
        val syncId = payload.optString("syncId")
        if (syncId.isBlank()) {
            Log.w(TAG, "applyPersistentMutation: blank syncId")
            return false
        }

        val incomingRevision = payload.optLong("revision", 0L)
        val incomingTimestamp = payload.optLong("timestamp", 0L)
        val currentRevision = WearAlarmListStore.revisionFor(applicationContext, syncId)
        val currentTimestamp = WearAlarmListStore.timestampFor(applicationContext, syncId)
        Log.i(TAG, "applyPersistentMutation: op=$operation syncId=$syncId incomingRev=$incomingRevision incomingTs=$incomingTimestamp currentRev=$currentRevision currentTs=$currentTimestamp")

        // Transient firing commands are not schedule state — apply them directly.
        if (operation == "RINGING" || operation == "SNOOZE" || operation == "DISMISS") {
            applyTransientAction(syncId, operation)
            return true
        }

        // Version gate: drop stale mutations that are older than what we already have.
        if (incomingTimestamp < currentTimestamp ||
            incomingTimestamp == currentTimestamp && incomingRevision <= currentRevision) {
            Log.w(TAG, "applyPersistentMutation: VERSION GATE BLOCKED op=$operation syncId=$syncId")
            return false
        }

        when (operation) {
            "CREATE", "UPDATE", "ENABLE", "DISABLE" -> {
                val current = WearAlarmListStore.load(applicationContext).firstOrNull { it.syncId == syncId }
                val enabled = when (operation) {
                    "ENABLE" -> true
                    "DISABLE" -> false
                    else -> payload.optBoolean("enabled", current?.enabled ?: true)
                }
                val repeatDays = if (payload.has("repeatDays")) {
                    buildSet {
                        val array = payload.optJSONArray("repeatDays")
                        if (array != null) for (i in 0 until array.length()) add(array.optInt(i))
                    }
                } else current?.repeatDays.orEmpty()
                val entry = WearAlarmListStore.Entry(
                    syncId = syncId,
                    label = if (operation == "ENABLE" || operation == "DISABLE") current?.label ?: payload.optString("label") else payload.optString("label", current?.label ?: ""),
                    hour = if (operation == "ENABLE" || operation == "DISABLE") current?.hour ?: payload.optInt("hour", 0) else payload.optInt("hour", current?.hour ?: 0),
                    minute = if (operation == "ENABLE" || operation == "DISABLE") current?.minute ?: payload.optInt("minute", 0) else payload.optInt("minute", current?.minute ?: 0),
                    enabled = enabled,
                    repeatDays = if (operation == "ENABLE" || operation == "DISABLE") current?.repeatDays.orEmpty() else repeatDays,
                    snoozeDurationMinutes = if (operation == "ENABLE" || operation == "DISABLE") current?.snoozeDurationMinutes ?: 10 else payload.optInt("snoozeDurationMinutes", current?.snoozeDurationMinutes ?: 10),
                    vibrationEnabled = if (operation == "ENABLE" || operation == "DISABLE") current?.vibrationEnabled ?: true else payload.optBoolean("vibrationEnabled", current?.vibrationEnabled ?: true),
                    volume = if (operation == "ENABLE" || operation == "DISABLE") current?.volume ?: 100 else payload.optInt("volume", current?.volume ?: 100),
                    revision = incomingRevision,
                    updatedAt = incomingTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    alarmToken = payload.optString("alarmToken").ifBlank { current?.alarmToken.orEmpty() },
                    source = payload.optString("source", "PHONE"),
                    originDeviceId = payload.optString("originDeviceId")
                )
                WearAlarmListStore.upsert(applicationContext, entry)
                Log.i(TAG, "applyPersistentMutation: UPSERTED syncId=$syncId op=$operation enabled=${enabled} rev=$incomingRevision")
                if (operation == "DISABLE") {
                    notifyActiveFiringActivity(syncId, WearAlarmFiringActivity.ACTION_REMOTE_DISMISS)
                }
            }
            "DELETE" -> {
                WearAlarmListStore.removeWithTombstone(
                    applicationContext,
                    syncId,
                    incomingRevision,
                    incomingTimestamp.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    payload.optString("source", "PHONE"),
                    payload.optString("originDeviceId")
                )
            }
            else -> return false
        }

        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_PAYLOAD, payload.toString())
            .putLong(KEY_RECEIVED_AT, System.currentTimeMillis())
            .apply()
        requestUiRefresh()
        return true
    }

    private fun applyTransientAction(syncId: String, operation: String) {
        val current = WearAlarmListStore.load(applicationContext).firstOrNull { it.syncId == syncId }
        if (current == null) {
            Log.w(TAG, "$operation ignored: no alarm for syncId=$syncId")
            return
        }
        when (operation) {
            "RINGING" -> if (current.enabled) {
                // WearAlarmFeedbackService posts a notification with setFullScreenIntent;
                // the system surfaces it over the lock screen. Direct startActivity()
                // from a service is blocked by Background Activity Launch on Wear OS.
                WearAlarmFeedbackService.start(applicationContext, syncId, current.label)
            }
            "SNOOZE" -> {
                WearAlarmFeedbackService.stop(applicationContext)
                WearAlarmScheduler.scheduleSnooze(applicationContext, current, current.snoozeDurationMinutes)
                notifyActiveFiringActivity(syncId, WearAlarmFiringActivity.ACTION_REMOTE_SNOOZE)
            }
            "DISMISS" -> {
                WearAlarmFeedbackService.stop(applicationContext)
                WearAlarmScheduler.rescheduleAfterDismiss(applicationContext, current)
                notifyActiveFiringActivity(syncId, WearAlarmFiringActivity.ACTION_REMOTE_DISMISS)
            }
        }
        requestUiRefresh()
    }

    private fun notifyActiveFiringActivity(syncId: String, action: String) {
        // Background activity starts are silently blocked on Wear OS, so the
        // firing screen is closed/updated via an in-app broadcast it registered.
        runCatching {
            applicationContext.sendBroadcast(
                Intent(WearAlarmFiringActivity.ACTION_CLOSE_FIRING)
                    .setPackage(applicationContext.packageName)
                    .putExtra(WearAlarmFiringActivity.EXTRA_SYNC_ID, syncId)
                    .putExtra(WearAlarmFiringActivity.EXTRA_REMOTE_ACTION, action)
            )
        }
    }

    private fun requestUiRefresh() {
        runCatching {
            TileService.getUpdater(applicationContext).requestUpdate(NextAlarmTileService::class.java)
            ComplicationDataSourceUpdateRequester.create(
                applicationContext,
                ComponentName(applicationContext, NextAlarmComplicationDataSourceService::class.java)
            ).requestUpdateAll()
        }
    }

    private fun parseDays(array: JSONArray?): Set<Int> = buildSet {
        if (array != null) for (i in 0 until array.length()) add(array.optInt(i))
    }

    private fun compareVersion(a: WearAlarmListStore.Entry, b: WearAlarmListStore.Entry): Int =
        compareVersion(a.revision, a.updatedAt, a.source, a.originDeviceId, b)

    private fun compareVersion(revision: Long, timestamp: Long, source: String, deviceId: String, b: WearAlarmListStore.Entry): Int = when {
        timestamp != b.updatedAt -> timestamp.compareTo(b.updatedAt)
        revision != b.revision -> revision.compareTo(b.revision)
        source != b.source -> sourcePriority(source).compareTo(sourcePriority(b.source))
        else -> deviceId.compareTo(b.originDeviceId)
    }

    private fun compareVersion(revision: Long, timestamp: Long, source: String, deviceId: String, b: WearAlarmListStore.Tombstone): Int = when {
        timestamp != b.timestamp -> timestamp.compareTo(b.timestamp)
        revision != b.revision -> revision.compareTo(b.revision)
        source != b.source -> sourcePriority(source).compareTo(sourcePriority(b.source))
        else -> deviceId.compareTo(b.deviceId)
    }

    private fun sourcePriority(source: String): Int = if (source == "WATCH") 2 else 1

    private fun parseAlarmList(raw: String): List<WearAlarmListStore.Entry> = runCatching {
        val array = JSONArray(raw)
        buildList(array.length()) {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                add(WearAlarmListStore.Entry(
                    syncId = o.optString("syncId"),
                    label = o.optString("label"),
                    hour = o.optInt("hour"),
                    minute = o.optInt("minute"),
                    enabled = o.optBoolean("enabled", true),
                    repeatDays = parseDays(o.optJSONArray("repeatDays")),
                    snoozeDurationMinutes = o.optInt("snoozeDurationMinutes", 10),
                    vibrationEnabled = o.optBoolean("vibrationEnabled", true),
                    volume = o.optInt("volume", 100),
                    revision = o.optLong("revision", 0L),
                    updatedAt = o.optLong("timestamp", o.optLong("updatedAt", System.currentTimeMillis())),
                    alarmToken = o.optString("alarmToken"),
                    source = o.optString("source", "PHONE"),
                    originDeviceId = o.optString("originDeviceId")
                ))
            }
        }
    }.getOrDefault(emptyList())

    companion object {
        private const val TAG = "WearSyncListener"
        private const val PREFS = "wakesync_transport"
        private const val KEY_LAST_PAYLOAD = "last_payload"
        private const val KEY_RECEIVED_AT = "received_at"
    }
}
