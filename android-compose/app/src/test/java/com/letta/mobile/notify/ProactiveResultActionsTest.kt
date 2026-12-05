package com.letta.mobile.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveResultActionsTest {
    @Test
    fun `default actions are read and listen without chime`() {
        val actions = ProactiveResultActions()

        assertEquals(listOf(ProactiveResultAction.READ, ProactiveResultAction.LISTEN), actions.offered)
        assertFalse(actions.chime)
    }

    @Test
    fun `chime can be opted into without changing actions`() {
        val actions = ProactiveResultActions(chime = true)

        assertTrue(actions.chime)
        assertEquals(listOf(ProactiveResultAction.READ, ProactiveResultAction.LISTEN), actions.offered)
    }

    @Test
    fun `receiving and playing do not request a reply microphone`() {
        assertFalse(ProactiveResultEvent.RECEIVE.mayRequestReplyMicrophone())
        assertFalse(ProactiveResultEvent.PLAY.mayRequestReplyMicrophone())
        assertTrue(ProactiveResultEvent.ENABLE_LISTEN_FOR_REPLY.mayRequestReplyMicrophone())
    }
}
