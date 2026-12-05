package com.wakesync.app.wear

import android.util.Log
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.Typography.BODY_LARGE
import androidx.wear.protolayout.material3.Typography.BODY_MEDIUM
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.modifiers.loadAction
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class NextAlarmTileService : TileService() {
    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(serviceJob + Dispatchers.IO)

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<Tile> =
        CallbackToFutureAdapter.getFuture { completer ->
            scope.launch {
                try {
                    val actionStatus = handleActionIfNeeded(
                        requestParams.currentState.lastClickableId,
                        WearAlarmStore.load(applicationContext)
                    )
                    completer.set(buildTile(requestParams, readLatestSnapshot(), actionStatus))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to build Wear next-alarm tile", e)
                    completer.set(buildTile(requestParams, WearAlarmStore.load(applicationContext), "Sync delayed"))
                }
            }
            "NextAlarmTileService#onTileRequest"
        }

    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> =
        CallbackToFutureAdapter.getFuture { completer ->
            completer.set(Resources.Builder().setVersion(RESOURCES_VERSION).build())
            "NextAlarmTileService#onTileResourcesRequest"
        }

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }

    private fun buildTile(
        requestParams: RequestBuilders.TileRequest,
        snapshot: WearAlarmSnapshot,
        actionStatus: String?,
    ): Tile = Tile.Builder()
        .setResourcesVersion(RESOURCES_VERSION)
        .setFreshnessIntervalMillis(60_000L)
        .setTileTimeline(
            Timeline.fromLayoutElement(
                materialScope(this, requestParams.deviceConfiguration, allowDynamicTheme = false) {
                    tileLayout(snapshot, actionStatus)
                }
            )
        )
        .build()

    private fun MaterialScope.tileLayout(
        snapshot: WearAlarmSnapshot,
        actionStatus: String?,
    ): LayoutElementBuilders.LayoutElement = primaryLayout(
        titleSlot = { text(getString(R.string.app_name).layoutString, typography = BODY_MEDIUM) },
        mainSlot = {
            if (snapshot.isFiring) {
                firingCard(snapshot)
            } else when (snapshot.page) {
                0 -> alarmCard(snapshot, actionStatus)
                else -> actionsCard(snapshot)
            }
        },
        bottomSlot = { bottomControls(snapshot) },
    )

    private fun MaterialScope.alarmCard(
        snapshot: WearAlarmSnapshot,
        actionStatus: String?,
    ): LayoutElementBuilders.LayoutElement = LayoutElementBuilders.Column.Builder()
        .addContent(text(if (snapshot.hasAlarm) getString(R.string.wear_tile_next_alarm).layoutString else getString(R.string.wear_tile_no_alarm).layoutString, typography = BODY_MEDIUM))
        .addContent(text(WearAlarmText.mainTimeLabel(snapshot, applicationContext).layoutString, typography = BODY_LARGE))
        .addContent(text(WearAlarmText.secondaryLabel(snapshot, applicationContext, actionStatus).layoutString, typography = BODY_MEDIUM))
        .build()

    private fun MaterialScope.actionsCard(snapshot: WearAlarmSnapshot): LayoutElementBuilders.LayoutElement = LayoutElementBuilders.Column.Builder()
        .addContent(text(getString(R.string.wear_tile_more_alarms).layoutString, typography = BODY_MEDIUM))
        .addContent(text(getString(R.string.wear_tile_open_phone_app).layoutString, typography = BODY_MEDIUM))
        .addContent(text((if (snapshot.hasAlarm) getString(R.string.wear_tile_current, snapshot.timeLabel.ifBlank { getString(R.string.wear_tile_no_alarm_scheduled) }) else getString(R.string.wear_tile_no_alarm_scheduled)).layoutString, typography = BODY_MEDIUM))
        .build()

    private fun MaterialScope.firingCard(snapshot: WearAlarmSnapshot): LayoutElementBuilders.LayoutElement = LayoutElementBuilders.Column.Builder()
        .addContent(text(getString(R.string.wear_tile_alarm_ringing).layoutString, typography = BODY_MEDIUM))
        .addContent(text(WearAlarmText.mainTimeLabel(snapshot, applicationContext).layoutString, typography = BODY_LARGE))
        .addContent(text((snapshot.label.takeIf { it.isNotBlank() } ?: getString(R.string.wear_tile_default_label)).layoutString, typography = BODY_MEDIUM))
        .build()

    private fun MaterialScope.bottomControls(snapshot: WearAlarmSnapshot): LayoutElementBuilders.LayoutElement {
        // Firing page: snooze/dismiss only.
        if (snapshot.isFiring) {
            return buttonGroup {
                buttonGroupItem {
                    textButton(shape = shapes.small, labelContent = { text(getString(R.string.wear_tile_snooze).layoutString) },
                        onClick = clickable(id = WearAlarmData.CLICK_SNOOZE, action = loadAction()))
                }
                buttonGroupItem {
                    textButton(shape = shapes.small, labelContent = { text(getString(R.string.wear_tile_dismiss).layoutString) },
                        onClick = clickable(id = WearAlarmData.CLICK_DISMISS, action = loadAction()))
                }
            }
        }
        // No alarm or stale: sync only.
        if (!snapshot.hasAlarm || WearAlarmText.isStale(snapshot)) {
            return textButton(
                shape = shapes.small,
                labelContent = { text(getString(R.string.wear_tile_sync).layoutString) },
                onClick = clickable(id = CLICK_REFRESH, action = loadAction()),
            )
        }
        // Normal page: disable + next-page (swipe-left emulation).
        return buttonGroup {
            buttonGroupItem {
                textButton(shape = shapes.small, labelContent = { text(getString(R.string.wear_tile_disable).layoutString) },
                    onClick = clickable(id = CLICK_DISABLE, action = loadAction()))
            }
            buttonGroupItem {
                textButton(shape = shapes.small, labelContent = { text(getString(R.string.wear_tile_next_page).layoutString) },
                    onClick = clickable(id = WearAlarmData.CLICK_NEXT_PAGE, action = loadAction()))
            }
        }
    }

    private fun readLatestSnapshot(): WearAlarmSnapshot {
        val cached = WearAlarmStore.load(applicationContext)
        if (cached.hasAlarm && !WearAlarmText.isStale(cached)) {
            return cached
        }
        val buffer = runCatching {
            Tasks.await(Wearable.getDataClient(applicationContext).dataItems, 400L, TimeUnit.MILLISECONDS)
        }.getOrNull() ?: return cached
        try {
            buffer.forEach { item ->
                if (item.uri.path == WearAlarmData.PATH_NEXT_ALARM) {
                    val snapshot = WearAlarmStore.fromDataMap(DataMapItem.fromDataItem(item).dataMap)
                    WearAlarmStore.save(applicationContext, snapshot)
                    return snapshot
                }
            }
        } finally { buffer.release() }
        return cached
    }

    private fun handleActionIfNeeded(clickableId: String, snapshot: WearAlarmSnapshot): String? {
        // Local-only: cycle the tile page (swipe-left emulation). No phone round-trip.
        if (clickableId == WearAlarmData.CLICK_NEXT_PAGE) {
            val current = WearAlarmStore.load(applicationContext)
            val nextPage = (current.page + 1) % 2
            WearAlarmStore.save(applicationContext, current.copy(page = nextPage))
            return getString(R.string.wear_tile_page, nextPage)
        }

        val path = when (clickableId) {
            WearAlarmData.CLICK_SNOOZE -> WearAlarmData.PATH_ACTION_SNOOZE
            WearAlarmData.CLICK_DISMISS -> WearAlarmData.PATH_ACTION_DISMISS
            CLICK_DISABLE -> WearAlarmData.PATH_ACTION_DISABLE
            else -> return null
        }
        if (!snapshot.hasAlarm || snapshot.alarmId <= 0L) return getString(R.string.wear_tile_phone_sync_needed)
        if (WearAlarmText.isStale(snapshot)) return getString(R.string.wear_tile_phone_sync_stale)
        val payload = DataMap().apply {
            putLong(WearAlarmData.KEY_ALARM_ID, snapshot.alarmId)
            putLong(WearAlarmData.KEY_UPDATED_AT, System.currentTimeMillis())
        }.toByteArray()

        val nodes = runCatching {
            Tasks.await(Wearable.getNodeClient(applicationContext).connectedNodes, 500L, TimeUnit.MILLISECONDS)
        }.getOrDefault(emptyList())
        if (nodes.isEmpty()) return getString(R.string.wear_tile_phone_unavailable)

        val messageClient = Wearable.getMessageClient(applicationContext)
        var queued = 0
        nodes.forEach { node ->
            if (runCatching { Tasks.await(messageClient.sendMessage(node.id, path, payload), MESSAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.isSuccess) queued++
        }
        return when {
            queued == nodes.size -> getString(R.string.wear_tile_sent_to_phone)
            queued > 0 -> getString(R.string.wear_tile_sent_to_n_of_n, queued, nodes.size)
            else -> getString(R.string.wear_tile_phone_action_failed)
        }
    }

    companion object {
        private const val TAG = "WearNextAlarmTile"
        private const val RESOURCES_VERSION = "2"
        private const val CLICK_REFRESH = "refresh"
        private const val CLICK_DISABLE = "disable"
        private const val MESSAGE_TIMEOUT_MS = 800L
    }
}
