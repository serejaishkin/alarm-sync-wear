package com.wakesync.app.wear

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject

internal object WearTimerNotifications {
    private const val CHANNEL_ID = "timer_finished_watch_v1"
    private const val ACTION_DISMISS = "com.wakesync.app.wear.TIMER_DISMISS_FROM_WATCH"
    private const val PATH_ACTION = "/wakesync/timer/action"

    fun show(context: Context, raw: String) {
        val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = payload.optInt("timerId", -1)
        if (id <= 0) return
        val label = payload.optString("label").ifBlank { "Таймер завершён" }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Завершение таймера", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Вибрация при завершении таймера на телефоне"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 450, 250, 450, 250, 700)
                setShowBadge(true)
            })
        }
        val dismiss = PendingIntent.getBroadcast(context, id,
            Intent(context, WearTimerActionReceiver::class.java).setAction(ACTION_DISMISS).putExtra("timer_id", id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(com.wakesync.app.R.drawable.ic_alarm)
            .setContentTitle("Таймер завершён")
            .setContentText(label)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVibrate(longArrayOf(0, 450, 250, 450, 250, 700))
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(com.wakesync.app.R.drawable.ic_alarm, "Отключить", dismiss)
            .build()
        manager.notify(id, notification)
    }

    fun clear(context: Context, raw: String) {
        val id = runCatching { JSONObject(raw).optInt("timerId", -1) }.getOrDefault(-1)
        if (id > 0) context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }

    fun sendDismiss(context: Context, timerId: Int) {
        Wearable.getNodeClient(context).connectedNodes.addOnSuccessListener { nodes ->
            val data = JSONObject().put("timerId", timerId).put("action", "DISMISS").toString().toByteArray(Charsets.UTF_8)
            nodes.forEach { node -> Wearable.getMessageClient(context).sendMessage(node.id, PATH_ACTION, data) }
        }
    }
}
