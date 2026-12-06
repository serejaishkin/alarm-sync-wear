package com.wakesync.app.wear

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class WearTimerActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != "com.wakesync.app.wear.TIMER_DISMISS_FROM_WATCH") return
        val id = intent.getIntExtra("timer_id", -1)
        if (id <= 0) return
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
        val pending = goAsync()
        WearTimerNotifications.sendDismiss(context.applicationContext, id)
            .addOnCompleteListener { pending.finish() }
    }
}
