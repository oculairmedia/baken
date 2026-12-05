package com.letta.mobile.data.notify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProactiveResultActionsTest {
    @Test
    fun defaultsOfferReadAndListenSilently() {
        val actions = ProactiveResultActions()
        assertEquals(listOf(ProactiveResultAction.READ, ProactiveResultAction.LISTEN), actions.offered)
        assertFalse(actions.chime)
    }

    @Test
    fun chimeOptInPreservesActions() {
        val actions = ProactiveResultActions(chime = true)
        assertTrue(actions.chime)
        assertEquals(ProactiveResultActions().offered, actions.offered)
    }

    @Test
    fun onlyExplicitReplyMayRequestMicrophone() {
        assertFalse(ProactiveResultEvent.RECEIVE.mayRequestReplyMicrophone())
        assertFalse(ProactiveResultEvent.PLAY.mayRequestReplyMicrophone())
        assertTrue(ProactiveResultEvent.ENABLE_LISTEN_FOR_REPLY.mayRequestReplyMicrophone())
    }
}
