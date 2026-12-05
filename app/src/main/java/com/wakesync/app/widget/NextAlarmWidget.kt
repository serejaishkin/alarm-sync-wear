package com.wakesync.app.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import android.text.format.DateFormat
import com.wakesync.app.AlarmClockApp
import com.wakesync.app.MainActivity
import com.wakesync.app.domain.NextAlarmCalculator
import com.wakesync.app.service.AlarmService
import com.wakesync.app.util.AlarmPublicText
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Home screen widget showing next alarm time and countdown.
 * Uses Jetpack Glance for Compose-based widget rendering.
 *
 * Reuses the app's singleton Room database via Hilt's EntryPoint API so the
 * widget and the rest of the app share one connection (avoids duplicate
 * SQLite connections that historically caused stale data and corruption risk).
 *
 * When an alarm is actively firing (tracked via [AlarmService.activeAlarmId]),
 * the widget surfaces a large firing card with Snooze / Dismiss / Skip-today
 * actions instead of the regular next-alarm card.
 */
class NextAlarmWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val alarmData = withContext(Dispatchers.IO) {
            loadNextAlarm(context)
        }

        provideContent {
            NextAlarmWidgetContent(alarmData)
        }
    }

    private suspend fun loadNextAlarm(context: Context): WidgetAlarmData? {
        return try {
            val ep = EntryPointAccessors.fromApplication(
                context.applicationContext,
                AlarmClockApp.AppEntryPoint::class.java
            )

            // If an alarm is actively firing, surface the firing card first.
            val firingId = AlarmService.activeAlarmId
            var result: WidgetAlarmData? = null
            if (firingId != -1L) {
                val alarm = ep.alarmRepository().getById(firingId)
                if (alarm != null) {
                    result = buildFiringWidgetData(alarm)
                }
            }
            if (result == null) {
                val alarm = ep.alarmRepository().getNextAlarm()
                if (alarm != null && alarm.nextTriggerTime > System.currentTimeMillis()) {
                    val hideLabel = ep.preferencesManager()
                        .getCurrentSettings()
                        .hideAlarmLabelsOnPublicSurfaces
                    val calc = ep.nextAlarmCalculator()
                    val remaining = calc.formatRemaining(alarm.nextTriggerTime)
                    val triggerInstant = Instant.ofEpochMilli(alarm.nextTriggerTime)
                    val localTime = triggerInstant.atZone(ZoneId.systemDefault()).toLocalDateTime()
                    val is24Hour = DateFormat.is24HourFormat(context)
                    val timePattern = if (is24Hour) "HH:mm" else "h:mm a"
                    val timeStr = localTime.format(DateTimeFormatter.ofPattern(timePattern))
                    val dayStr = localTime.format(DateTimeFormatter.ofPattern("EEE"))

                    result = WidgetAlarmData(
                        alarmId = alarm.id,
                        triggerTimeMs = alarm.nextTriggerTime,
                        timeFormatted = timeStr,
                        dayFormatted = dayStr,
                        remaining = remaining,
                        label = AlarmPublicText.optionalAlarmLabel(alarm.label, hideLabel),
                        fixedTimezoneId = alarm.fixedTimezoneId.takeIf { alarm.usesFixedTimezone }.orEmpty(),
                        isFiring = false,
                        snoozeDurationMinutes = alarm.snoozeDurationMinutes
                    )
                }
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun buildFiringWidgetData(alarm: com.wakesync.app.data.model.Alarm): WidgetAlarmData {
        val now = System.currentTimeMillis()
        val triggerTime = maxOf(alarm.nextTriggerTime, now)
        val localTime = Instant.ofEpochMilli(triggerTime)
            .atZone(ZoneId.systemDefault()).toLocalDateTime()
        val timePattern = "HH:mm"
        val timeStr = localTime.format(DateTimeFormatter.ofPattern(timePattern))
        val dayStr = localTime.format(DateTimeFormatter.ofPattern("EEE"))

        return WidgetAlarmData(
            alarmId = alarm.id,
            triggerTimeMs = alarm.nextTriggerTime,
            timeFormatted = timeStr,
            dayFormatted = dayStr,
            remaining = "Firing now",
            label = alarm.label.ifBlank { "Alarm" },
            fixedTimezoneId = alarm.fixedTimezoneId.takeIf { alarm.usesFixedTimezone }.orEmpty(),
            isFiring = true,
            snoozeDurationMinutes = alarm.snoozeDurationMinutes
        )
    }

    // ── firing-card actions ──────────────────────────────────────────────

    companion object {
        private val SnoozeMinutesKey = ActionParameters.Key<Int>("widget_snooze_minutes")
        private val AdjustMinutesKey = ActionParameters.Key<Int>("adjust_minutes")
    }

    // ── firing-card actions ──────────────────────────────────────────────

    class SnoozeWidgetAction : ActionCallback {
        override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
            val minutes = parameters[SnoozeMinutesKey] ?: return
            try {
                val ep = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    AlarmClockApp.AppEntryPoint::class.java
                )
                val alarm = ep.alarmRepository().getNextAlarm() ?: return
                val snoozeAt = System.currentTimeMillis() + minutes.toLong() * 60_000L
                ep.alarmScheduler().scheduleSnoozeAt(alarm, snoozeAt)
            } catch (_: Exception) {
                // Non-fatal — widget tap should never crash
            }
            NextAlarmWidget().update(context, glanceId)
        }
    }

    class DismissWidgetAction : ActionCallback {
        override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
            try {
                val ep = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    AlarmClockApp.AppEntryPoint::class.java
                )
                val alarm = ep.alarmRepository().getNextAlarm() ?: return
                ep.alarmScheduler().cancel(alarm.id)
                if (alarm.isRecurringSchedule) {
                    // Re-schedule from one minute past now so today's occurrence is skipped.
                    ep.alarmScheduler().schedule(alarm, notBeforeMillis = System.currentTimeMillis() + 60_000L)
                } else {
                    ep.alarmRepository().setEnabled(alarm.id, enabled = false, nextTrigger = 0)
                }
            } catch (_: Exception) {
                // Non-fatal
            }
            NextAlarmWidget().update(context, glanceId)
        }
    }

    class SkipTodayWidgetAction : ActionCallback {
        override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
            try {
                val ep = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    AlarmClockApp.AppEntryPoint::class.java
                )
                val alarm = ep.alarmRepository().getNextAlarm() ?: return
                ep.alarmScheduler().cancel(alarm.id)
                if (alarm.isRecurringSchedule) {
                    ep.alarmScheduler().schedule(alarm, notBeforeMillis = System.currentTimeMillis() + 60_000L)
                } else {
                    ep.alarmRepository().setEnabled(alarm.id, enabled = false, nextTrigger = 0)
                }
            } catch (_: Exception) {
                // Non-fatal
            }
            NextAlarmWidget().update(context, glanceId)
        }
    }

    // ── existing adjust action ───────────────────────────────────────────

    class AdjustAlarmAction : ActionCallback {
        override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
            val minutes = parameters[AdjustMinutesKey] ?: return
            val deltaMs = minutes.toLong() * 60_000L
            try {
                val ep = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    AlarmClockApp.AppEntryPoint::class.java
                )
                val alarm = ep.alarmRepository().getNextAlarm() ?: return
                if (alarm.nextTriggerTime <= System.currentTimeMillis()) return
                val newTrigger = alarm.nextTriggerTime + deltaMs
                if (newTrigger <= System.currentTimeMillis()) return
                ep.alarmScheduler().scheduleAt(alarm, newTrigger)
            } catch (_: Exception) {
                // Non-fatal — widget tap should never crash
            }
            NextAlarmWidget().update(context, glanceId)
        }
    }

    // ── widget colors ────────────────────────────────────────────────────

    private val WidgetBg = ComposeColor(0x0D / 255f, 0x1B / 255f, 0x2A / 255f)
    private val WidgetCardBg = ComposeColor(0x15 / 255f, 0x22 / 255f, 0x38 / 255f)
    private val WidgetAccent = ComposeColor(0x5B / 255f, 0x9E / 255f, 0xF4 / 255f)
    private val WidgetTextPrimary = ComposeColor(0xE8 / 255f, 0xEC / 255f, 0xF0 / 255f)
    private val WidgetTextSecondary = ComposeColor(0x8A / 255f, 0x9B / 255f, 0xB5 / 255f)
    private val WidgetTextMuted = ComposeColor(0x4A / 255f, 0x55 / 255f, 0x68 / 255f)
    private val WidgetFiringBg = ComposeColor(0x7A / 255f, 0x1F / 255f, 0x1F / 255f)
    private val WidgetFiringText = ComposeColor(1f, 1f, 1f)

    // ── composable ───────────────────────────────────────────────────────

    @Composable
    private fun NextAlarmWidgetContent(data: WidgetAlarmData?) {
        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(if (data?.isFiring == true) WidgetFiringBg else WidgetBg)
                .cornerRadius(16.dp)
                .padding(16.dp)
                .clickable(actionStartActivity(
                    Intent(LocalContext.current, MainActivity::class.java)
                )),
            contentAlignment = Alignment.CenterStart
        ) {
            if (data != null) {
                if (data.isFiring) {
                    FiringCard(data)
                } else {
                    NormalCard(data)
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = GlanceModifier.fillMaxWidth()
                ) {
                    Text(
                        text = "No alarms set",
                        style = TextStyle(
                            color = ColorProvider(WidgetTextMuted),
                            fontSize = 14.sp
                        )
                    )
                }
            }
        }
    }

    @Composable
    private fun FiringCard(data: WidgetAlarmData) {
        Column {
            Text(
                text = data.dayFormatted,
                style = TextStyle(
                    color = ColorProvider(WidgetAccent),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            Text(
                text = data.timeFormatted,
                style = TextStyle(
                    color = ColorProvider(WidgetFiringText),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            if (data.label.isNotBlank()) {
                Text(
                    text = data.label,
                    style = TextStyle(
                        color = ColorProvider(WidgetFiringText),
                        fontSize = 16.sp
                    )
                )
            }
            Text(
                text = data.remaining,
                style = TextStyle(
                    color = ColorProvider(WidgetFiringText),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            Spacer(modifier = GlanceModifier.height(8.dp))
            Row(horizontalAlignment = Alignment.CenterHorizontally) {
                // Snooze
                Text(
                    text = "Snooze ${data.snoozeDurationMinutes}m",
                    style = TextStyle(
                        color = ColorProvider(WidgetFiringText),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    modifier = GlanceModifier
                        .background(WidgetCardBg)
                        .cornerRadius(8.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .clickable(actionRunCallback<SnoozeWidgetAction>(
                            actionParametersOf(SnoozeMinutesKey to data.snoozeDurationMinutes)
                        ))
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
                // Dismiss
                Text(
                    text = "Dismiss",
                    style = TextStyle(
                        color = ColorProvider(WidgetFiringText),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    modifier = GlanceModifier
                        .background(WidgetCardBg)
                        .cornerRadius(8.dp)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clickable(actionRunCallback<DismissWidgetAction>())
                )
                Spacer(modifier = GlanceModifier.width(8.dp))
                // Skip today
                Text(
                    text = "Skip today",
                    style = TextStyle(
                        color = ColorProvider(WidgetFiringText),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    modifier = GlanceModifier
                        .background(WidgetCardBg)
                        .cornerRadius(8.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .clickable(actionRunCallback<SkipTodayWidgetAction>())
                )
            }
        }
    }

    @Composable
    private fun NormalCard(data: WidgetAlarmData) {
        Column {
            // Day label
            Text(
                text = data.dayFormatted,
                style = TextStyle(
                    color = ColorProvider(WidgetAccent),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            )

            // Time
            Text(
                text = data.timeFormatted,
                style = TextStyle(
                    color = ColorProvider(WidgetTextPrimary),
                    fontSize = 32.sp,
                    fontWeight = FontWeight.Normal
                )
            )

            // Label
            if (data.label.isNotBlank()) {
                Text(
                    text = data.label,
                    style = TextStyle(
                        color = ColorProvider(WidgetTextSecondary),
                        fontSize = 12.sp
                    )
                )
            }
            if (data.fixedTimezoneId.isNotBlank()) {
                Text(
                    text = data.fixedTimezoneId.replace('_', ' '),
                    style = TextStyle(
                        color = ColorProvider(WidgetAccent),
                        fontSize = 10.sp
                    )
                )
            }

            Spacer(modifier = GlanceModifier.height(4.dp))

            // Remaining
            Text(
                text = data.remaining,
                style = TextStyle(
                    color = ColorProvider(WidgetTextMuted),
                    fontSize = 11.sp
                )
            )

            if (data.isWithin24Hours) {
                Spacer(modifier = GlanceModifier.height(8.dp))
                Row(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = " -10m ",
                        style = TextStyle(
                            color = ColorProvider(WidgetAccent),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        modifier = GlanceModifier
                            .background(WidgetCardBg)
                            .cornerRadius(6.dp)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .clickable(actionRunCallback<AdjustAlarmAction>(
                                actionParametersOf(AdjustMinutesKey to -10)
                            ))
                    )
                    Spacer(modifier = GlanceModifier.width(8.dp))
                    Text(
                        text = " +10m ",
                        style = TextStyle(
                            color = ColorProvider(WidgetAccent),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        modifier = GlanceModifier
                            .background(WidgetCardBg)
                            .cornerRadius(6.dp)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .clickable(actionRunCallback<AdjustAlarmAction>(
                                actionParametersOf(AdjustMinutesKey to 10)
                            ))
                    )
                    Spacer(modifier = GlanceModifier.width(8.dp))
                    Text(
                        text = "Skip today",
                        style = TextStyle(
                            color = ColorProvider(WidgetTextSecondary),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        modifier = GlanceModifier
                            .background(WidgetCardBg)
                            .cornerRadius(6.dp)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .clickable(actionRunCallback<SkipTodayWidgetAction>())
                    )
                }
            }
        }
    }

}

// ── data class ───────────────────────────────────────────────────────────

data class WidgetAlarmData(
    val alarmId: Long,
    val triggerTimeMs: Long,
    val timeFormatted: String,
    val dayFormatted: String,
    val remaining: String,
    val label: String,
    val fixedTimezoneId: String = "",
    val isFiring: Boolean = false,
    val snoozeDurationMinutes: Int = 10
) {
    val isWithin24Hours: Boolean
        get() = triggerTimeMs - System.currentTimeMillis() in 1..24 * 60 * 60 * 1000L
}
