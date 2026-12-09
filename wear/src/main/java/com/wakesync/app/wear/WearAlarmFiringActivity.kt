package com.wakesync.app.wear

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity

/** Alarm UI on Wear OS. Audio/haptics are owned by WearAlarmFeedbackService. */
class WearAlarmFiringActivity : ComponentActivity() {
    private var syncId: String = ""
    private var touchDownAt: Long = 0L
    private var lastTouchAt: Long = 0L
    private var lastTouchDuration: Long = 0L
    private var screenOffReceiverRegistered = false
    private var palmDismissHandled = false

    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF || palmDismissHandled) return
            val now = SystemClock.elapsedRealtime()
            val recentCompletedTouch = lastTouchAt > 0L &&
                now - lastTouchAt <= PALM_GESTURE_WINDOW_MS &&
                lastTouchDuration in PALM_MIN_TOUCH_MS..PALM_MAX_TOUCH_MS
            val touchStillDown = touchDownAt > 0L &&
                now - touchDownAt in PALM_MIN_TOUCH_MS..PALM_MAX_TOUCH_MS
            if (!recentCompletedTouch && !touchStillDown) return

            val entry = WearAlarmListStore.load(this@WearAlarmFiringActivity)
                .firstOrNull { it.syncId == syncId } ?: return
            palmDismissHandled = true
            android.util.Log.i(TAG, "Palm-cover gesture detected; dismissing alarm syncId=$syncId")
            dismiss(entry)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        syncId = intent.getStringExtra(EXTRA_SYNC_ID).orEmpty()
        val entry = WearAlarmListStore.load(this).firstOrNull { it.syncId == syncId } ?: run {
            finish(); return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(16, 16, 16, 16)
        }
        WearUi.styleRoot(this, root)

        // Large time in centre
        root.addView(TextView(this).apply {
            text = String.format("%02d:%02d", entry.hour, entry.minute)
            textSize = 56f
            gravity = Gravity.CENTER
            setTextColor(resources.getColor(R.color.text_primary, theme))
            WearUi.styleHeader(this@WearAlarmFiringActivity, this)
        })

        // Label below time
        if (entry.label.isNotBlank()) root.addView(TextView(this).apply {
            text = entry.label
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(resources.getColor(R.color.text_secondary, theme))
            WearUi.styleSectionLabel(this@WearAlarmFiringActivity, this)
        })

        Spacer(root, 24)

        // Auto-silence progress + countdown
        root.addView(TextView(this).apply {
            text = String.format("%02d:%02d", entry.snoozeDurationMinutes / 60, entry.snoozeDurationMinutes % 60)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(resources.getColor(R.color.text_muted, theme))
        })

        Spacer(root, 32)

        // Bottom buttons row
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnRow.addView(Button(this).apply {
            text = getString(R.string.wear_snooze_button, entry.snoozeDurationMinutes)
            WearUi.styleActionButton(this@WearAlarmFiringActivity, this, R.color.snooze_yellow)
            setOnClickListener { snooze(entry) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { weight = 1f }
        })

        btnRow.addView(Button(this).apply {
            text = getString(R.string.wear_dismiss)
            WearUi.styleActionButton(this@WearAlarmFiringActivity, this, R.color.dismiss_green)
            setOnClickListener { dismiss(entry) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { weight = 1f }
        })

        root.addView(btnRow)
        setContentView(root)

        activeSyncId = syncId
        if (intent.action == ACTION_REMOTE_SNOOZE || intent.action == ACTION_REMOTE_DISMISS) finishAndRemoveTask()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        if (intent == null) return
        setIntent(intent)
        if (intent.action == ACTION_REMOTE_SNOOZE || intent.action == ACTION_REMOTE_DISMISS) {
            finishAndRemoveTask()
            return
        }
        // singleTop can deliver a new alarm to the existing Activity. Recreate
        // the screen so its time, label and action buttons belong to that alarm.
        val incomingSyncId = intent.getStringExtra(EXTRA_SYNC_ID).orEmpty()
        if (incomingSyncId.isNotBlank() && incomingSyncId != syncId) {
            syncId = incomingSyncId
            recreate()
        }
    }

    private fun stopFeedback() = WearAlarmFeedbackService.stop(this)

    private fun snooze(entry: WearAlarmListStore.Entry) {
        stopFeedback()
        WearAlarmScheduler.scheduleSnooze(this, entry, entry.snoozeDurationMinutes)
        WakeSyncPeerController.sendMutation(this, "SNOOZE", entry.syncId, entry.alarmToken)
        finishAndRemoveTask()
    }

    private fun dismiss(entry: WearAlarmListStore.Entry) {
        stopFeedback()
        WearAlarmScheduler.rescheduleAfterDismiss(this, entry)
        WakeSyncPeerController.sendMutation(this, "DISMISS", entry.syncId, entry.alarmToken)
        finishAndRemoveTask()
    }

    private val closeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.getStringExtra(EXTRA_SYNC_ID) == syncId) finishAndRemoveTask()
        }
    }
    private var closeReceiverRegistered = false

    override fun onStart() {
        super.onStart()
        if (!screenOffReceiverRegistered) {
            registerReceiver(screenOffReceiver, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
            screenOffReceiverRegistered = true
        }
        if (!closeReceiverRegistered) {
            androidx.core.content.ContextCompat.registerReceiver(
                this, closeReceiver, android.content.IntentFilter(ACTION_CLOSE_FIRING),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            closeReceiverRegistered = true
        }
    }

    override fun onStop() {
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        super.onStop()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        val now = SystemClock.elapsedRealtime()
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> touchDownAt = now
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                if (touchDownAt > 0L) {
                    lastTouchDuration = now - touchDownAt
                    lastTouchAt = now
                }
                touchDownAt = 0L
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        if (closeReceiverRegistered) {
            runCatching { unregisterReceiver(closeReceiver) }
            closeReceiverRegistered = false
        }
        if (activeSyncId == syncId) activeSyncId = null
        super.onDestroy()
    }

    /** Physical button press on the watch mutes sound/vibration but keeps the visual alarm on screen. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        when (keyCode) {
            android.view.KeyEvent.KEYCODE_POWER,
            android.view.KeyEvent.KEYCODE_BACK,
            android.view.KeyEvent.KEYCODE_VOLUME_UP,
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> {
                WearAlarmFeedbackService.mute(this)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Reads the currently-firing alarm's sync id from SharedPreferences, if any. */
    fun activeSyncId(): String? = activeSyncId

    companion object {
        private const val TAG = "WearAlarmFiring"
        // Palm-cover on Wear OS produces a short touch followed by screen-off.
        // Requiring a sustained touch avoids treating ordinary wrist-down/timeout as dismissal.
        private const val PALM_GESTURE_WINDOW_MS = 1_500L
        private const val PALM_MIN_TOUCH_MS = 300L
        private const val PALM_MAX_TOUCH_MS = 2_500L
        const val EXTRA_SYNC_ID = "syncId"
        const val EXTRA_REMOTE_ACTION = "remoteAction"
        const val ACTION_REMOTE_SNOOZE = "com.wakesync.app.wear.REMOTE_SNOOZE"
        const val ACTION_REMOTE_DISMISS = "com.wakesync.app.wear.REMOTE_DISMISS"
        const val ACTION_CLOSE_FIRING = "com.wakesync.app.wear.CLOSE_FIRING"
        @Volatile var activeSyncId: String? = null
    }
}

private fun Spacer(parent: LinearLayout, dp: Int) {
    val v = View(parent.context)
    val px = (dp * parent.context.resources.displayMetrics.density).toInt()
    v.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px)
    parent.addView(v)
}
