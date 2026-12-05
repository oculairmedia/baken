package com.letta.mobile.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ProactiveResultNotificationPublisherTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `default result is private and silent with read and listen actions`() {
        val read = action("read")
        val listen = action("listen")
        val published = ProactiveResultNotificationPublisher(context).publish(
            ProactiveResultNotification("task", 1, "Finished", "Result", read, listen),
        )

        assertTrue(published)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(listOf("Read", "Listen"), notification.actions.map { it.title.toString() })
        assertEquals(read, notification.contentIntent)
        assertEquals(read, notification.actions[0].actionIntent)
        assertEquals(listen, notification.actions[1].actionIntent)
        val channel = manager.getNotificationChannel(notification.channelId)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(null, channel.sound)
    }

    @Test
    fun `chime is opt in and retains separate actions`() {
        val read = action("read")
        val listen = action("listen")
        val published = ProactiveResultNotificationPublisher(context).publish(
            ProactiveResultNotification("task", 2, "Finished", "Result", read, listen, chime = true),
        )
        assertTrue(published)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(notification.channelId).importance)
        assertEquals(read, notification.actions[0].actionIntent)
        assertEquals(listen, notification.actions[1].actionIntent)
    }

    private fun action(name: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        name.hashCode(),
        Intent("com.letta.mobile.test.$name").setPackage(context.packageName),
        PendingIntent.FLAG_IMMUTABLE,
    )
}
