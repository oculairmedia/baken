package com.letta.mobile.channel.push

import com.letta.mobile.data.push.PushIngress
import com.letta.mobile.data.push.policy.PhoneBackgroundDelivery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LettaUnifiedPushServiceTest {
    private val content = byteArrayOf(1, 2, 3)
    private val delivery = mockk<PhoneBackgroundDelivery>()
    private val ingress = mockk<PushIngress>(relaxed = true)

    @Test
    fun coldReceiptUsesTheCurrentModeAndPermissionBeforePublishing() {
        val receiver = LettaUnifiedPushService().apply {
            backgroundDelivery = delivery
            processor = ingress
        }
        every { delivery.allowsIncomingPush() } returnsMany listOf(false, true)

        receiver.handle(content, decrypted = false, instance = "current")
        receiver.handle(content, decrypted = true, instance = "current")
        verify(exactly = 1) { ingress.handle(match { it.isEmpty() }, false, "current") }
        verify(exactly = 0) { ingress.handle(any(), true, any()) }

        receiver.handle(content, decrypted = true, instance = "current")
        verify(exactly = 1) { ingress.handle(content, true, "current") }
        verify(exactly = 2) { ingress.handle(any(), any(), any()) }
        verify(exactly = 2) { delivery.allowsIncomingPush() }
    }
}
