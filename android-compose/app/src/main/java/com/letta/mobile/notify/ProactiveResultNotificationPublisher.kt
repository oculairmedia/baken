package com.letta.mobile.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ca.oculair.meridian.R

/** An Android notification for a result whose actions are supplied by the host app. */
internal data class ProactiveResultNotification(
    val tag: String,
    val id: Int,
    val title: String,
    val text: String,
    val read: PendingIntent,
    val listen: PendingIntent,
    val chime: Boolean = false,
)

/** Posts a private result notification without accessing the microphone or starting playback. */
internal class ProactiveResultNotificationPublisher(private val context: Context) {
    fun publish(result: ProactiveResultNotification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false

        val channelId = if (result.chime) CHIME_CHANNEL else SILENT_CHANNEL
        val channel = NotificationChannel(
            channelId,
            if (result.chime) "Proactive updates with sound" else "Proactive updates",
            if (result.chime) NotificationManager.IMPORTANCE_DEFAULT else NotificationManager.IMPORTANCE_LOW,
        ).apply {
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            if (!result.chime) setSound(null, null)
        }
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(result.title)
            .setContentText(result.text)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(result.read)
            .addAction(0, "Read", result.read)
            .addAction(0, "Listen", result.listen)
            .setAutoCancel(true)
            .setSilent(!result.chime)
            .build()
        manager.notify(result.tag, result.id, notification)
        return true
    }

    private companion object {
        const val SILENT_CHANNEL = "proactive-results-silent"
        const val CHIME_CHANNEL = "proactive-results-chime"
    }
}
