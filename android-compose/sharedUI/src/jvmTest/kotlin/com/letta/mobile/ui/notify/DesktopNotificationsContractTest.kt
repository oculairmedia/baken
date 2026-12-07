package com.letta.mobile.ui.notify

import dev.nucleusframework.notification.AuthorizationStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun macPromptCanSucceedAfterThePassiveLookupDeadline() = runTest {
        val (authorization, decision) = openMacPrompt()

        advanceTimeBy(31_000L)
        assertFalse(authorization.isCompleted)
        decision.complete(true)
        assertTrue(authorization.await())
    }

    @Test
    fun macPassiveLookupWithoutAResponseDoesNotOpenAPermissionPrompt() = runTest {
        val authorized = resolveMacNotificationAuthorization(lookup = { awaitCancellation() }) {
            error("must not prompt without a current authorization state")
        }

        assertFalse(authorized)
    }

    @Test
    fun cancelingMacAuthorizationWhilePromptIsOpenDiscardsALateDecision() = runTest {
        val (authorization, decision) = openMacPrompt()

        authorization.cancelAndJoin()
        decision.complete(true)
        assertTrue(authorization.isCancelled)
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

    private suspend fun CoroutineScope.openMacPrompt(): PendingMacPrompt {
        val requestStarted = CompletableDeferred<Unit>()
        val decision = CompletableDeferred<Boolean>()
        val authorization = async {
            resolveMacNotificationAuthorization(lookup = { AuthorizationStatus.NOT_DETERMINED }) {
                requestStarted.complete(Unit)
                decision.await()
            }
        }
        requestStarted.await()
        return PendingMacPrompt(authorization, decision)
    }

    private data class PendingMacPrompt(
        val authorization: Deferred<Boolean>,
        val decision: CompletableDeferred<Boolean>,
    )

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
