package com.letta.mobile.data.mailbox

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class MailboxDispatchPolicyTest {
    private val message = MailboxMessageKey("recipient", "sender", "message")

    @Test
    fun unauthorizedContextLeavesMessagePending() = testPort(MailboxWakeResult.UNAUTHORIZED) { port ->
        assertEquals(MailboxDispatchOutcome.PENDING_NO_AUTHORIZED_CONTEXT, MailboxDispatchPolicy(port).onStored(message))
        assertEquals(1, port.wakeCalls)
    }

    @Test
    fun busyContextWaitsForBoundary() = testPort(MailboxWakeResult.BUSY) { port ->
        assertEquals(MailboxDispatchOutcome.PENDING_BUSY, MailboxDispatchPolicy(port).onStored(message))
        assertEquals(1, port.wakeCalls)
    }

    @Test
    fun authorizedExistingContextWakesAtomically() = testPort(MailboxWakeResult.WOKEN) { port ->
        assertEquals(MailboxDispatchOutcome.WOKEN, MailboxDispatchPolicy(port).onStored(message))
        assertEquals(1, port.wakeCalls)
    }

    @Test
    fun duplicateNotificationIsCoalesced() = testPort(MailboxWakeResult.ALREADY_NOTIFIED) { port ->
        assertEquals(MailboxDispatchOutcome.COALESCED, MailboxDispatchPolicy(port).onStored(message))
    }

    @Test
    fun missingContextLeavesMessagePending() = testPort(MailboxWakeResult.NO_CONTEXT) { port ->
        assertEquals(MailboxDispatchOutcome.PENDING_NO_AUTHORIZED_CONTEXT, MailboxDispatchPolicy(port).onSafeBoundary(message))
    }

    private fun testPort(result: MailboxWakeResult, block: suspend (RecordingWakePort) -> Unit) {
        val port = RecordingWakePort(result)
        runTest { block(port) }
    }

    private class RecordingWakePort(
        private val result: MailboxWakeResult,
    ) : MailboxWakePort {
        var wakeCalls = 0

        override suspend fun wakeAuthorizedExistingContext(message: MailboxMessageKey): MailboxWakeResult {
            wakeCalls += 1
            return result
        }
    }
}
