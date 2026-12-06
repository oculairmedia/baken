package com.letta.mobile.ui.notify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DesktopNotificationsContractTest {
    @Test
    fun nativeIdentityAndDispatcherInitializeBeforeAvailabilityAndAuthorization() = runTest {
        val native = FakeNotificationStartup()

        assertTrue(native.startNotifications())
        assertEquals(listOf("identity", "dispatcher", "available", "authorize"), native.calls)
    }

    @Test
    fun unavailableDispatcherDoesNotRequestAuthorization() = runTest {
        val native = FakeNotificationStartup(available = false)

        assertFalse(native.startNotifications())
        assertEquals(listOf("identity", "dispatcher", "available"), native.calls)
    }

    @Test
    fun deniedAuthorizationIsUnavailableEvenWithAnAvailableDispatcher() = runTest {
        val native = FakeNotificationStartup(authorized = false)

        assertFalse(native.startNotifications())
        assertEquals("authorize", native.calls.last())
    }

    @Test
    fun replyHandlerIsBoundedAndConsumedOnce() {
        val handlers = ToastReplyHandlers(limit = 2)
        val delivered = mutableListOf<String?>()
        val oldest = assertNotNull(handlers.register { delivered += it })
        val typed = assertNotNull(handlers.register { delivered += it })
        val activated = assertNotNull(handlers.register { delivered += it })

        assertNull(handlers.remove(oldest))
        assertNotNull(handlers.remove(typed)).invoke("Continue")
        assertNull(handlers.remove(typed))
        assertNotNull(handlers.remove(activated)).invoke(null)
        assertEquals(listOf("Continue", null), delivered)
    }

    @Test
    fun aPriorSessionCannotActivateTheCurrentSessionReplyHandler() {
        val first = ToastReplyHandlers(sessionId = "first")
        val previousTag = assertNotNull(first.register { })
        val current = ToastReplyHandlers(sessionId = "second")
        val currentTag = assertNotNull(current.register { })

        assertNotEquals(previousTag, currentTag)
        assertNull(current.remove(previousTag))
    }

    @Test
    fun closingTheRegistryClearsOldRepliesAndRejectsNewOnes() {
        val handlers = ToastReplyHandlers()
        val tag = assertNotNull(handlers.register { error("closed callback") })

        handlers.close()

        assertNull(handlers.remove(tag))
        assertNull(handlers.register { error("closed callback") })
    }

    private class FakeNotificationStartup(
        private val available: Boolean = true,
        private val authorized: Boolean = true,
    ) : NotificationStartup {
        val calls = mutableListOf<String>()

        override fun initializeIdentity(): Boolean = true.also { calls += "identity" }
        override fun initializeDispatcher() { calls += "dispatcher" }
        override fun isAvailable(): Boolean = available.also { calls += "available" }
        override suspend fun authorize(): Boolean = authorized.also { calls += "authorize" }
    }
}
