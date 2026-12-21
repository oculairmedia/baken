package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.control.remote.PairedActions
import ca.oculair.baken.data.node.control.remote.PairedRoute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

/** Two authenticated test dials. The native core and child are doubles, not two-process acceptance. */
class ScratchMoveHarnessTest {
    @Test
    fun pairedRoundTripRequiresFreshAgreementInBothDirections() = pair { source, desktop ->
        val prefix = checkNotNull(source.replica)
        val opened = handoff(source.route(), desktop.route())
        assertEquals(prefix, desktop.replica)
        val continued = prefix.copy(history = prefix.history + listOf("user:continue", "assistant:scripted"))
        desktop.replica = continued
        val returned = handoff(desktop.route(), source.route())
        assertTrue(returned.n > opened.n)
        assertEquals(continued, source.replica)
        for (peer in listOf(source, desktop)) {
            assertEquals(1, peer.requests.count { it == "node.agent.move" })
            assertEquals(2, peer.requests.count { it == "node.profiles.bound" })
            assertTrue("node.move.targets" in peer.requests)
        }
    }

    @Test
    fun unansweredCheckIsNotPermissionToMove() = pair { source, desktop ->
        source.answered = false
        assertFailsWith<IllegalStateException> { handoff(source.route(), desktop.route()) }
        assertFalse("node.agent.move" in source.requests)
    }

    @Test
    fun absentDestinationBindingBlocksBeforeMove() = pair { source, desktop ->
        desktop.startupProfiles = emptyMap()
        assertFailsWith<IllegalStateException> { handoff(source.route(), desktop.route()) }
        assertTrue("node.profiles.bound" in desktop.requests)
        assertFalse("node.agent.move" in source.requests)
    }

    @Test
    fun lostAdminAtDestinationBlocksBeforeMove() = pair { source, desktop ->
        desktop.admin = false
        assertFailsWith<IllegalStateException> { handoff(source.route(), desktop.route()) }
        assertTrue("node.profiles.bound" in desktop.requests)
        assertFalse("node.agent.move" in source.requests)
    }

    @Test
    fun staleDestinationStopsAfterOneRequest() = pair { source, desktop ->
        source.staleReplica = true
        assertFailsWith<IllegalStateException> { handoff(source.route(), desktop.route()) }
        assertEquals(1, source.requests.count { it == "node.agent.move" })
        assertTrue("node.placement.get" in desktop.requests)
    }

    private fun pair(test: suspend (ScratchPeerTestDouble, ScratchPeerTestDouble) -> Unit) = runTest {
        val source = ScratchPeerTestDouble(backgroundScope, "host")
        val desktop = ScratchPeerTestDouble(backgroundScope, "desktop")
        try {
            source.connect(desktop)
            desktop.connect(source)
            source.replica = ScratchRecord()
            val adoption = PairedActions(source.route(), scratchAgent)
            adoption.input().first()
            adoption.confirm(source.id).getOrThrow()
            assertEquals(1, source.requests.count { it == "node.agent.adopt" })
            test(source, desktop)
        } finally {
            source.transport.close()
            desktop.transport.close()
        }
    }
}

/** The caller explicitly chooses a direction; there is no retry or compensating move. */
internal suspend fun handoff(origin: PairedRoute, destination: PairedRoute): ControlEpoch {
    val from = origin.host()
    val to = destination.host()
    check("check" in checkNotNull(from.boundProfiles()))
    check("check" in checkNotNull(to.boundProfiles()))
    val before = checkNotNull(from.placement(scratchAgent).placement).epoch
    val offer = from.targets(scratchAgent, before).targets.single { it.nodeId == to.core.hex }
    check(offer.online && checkNotNull(offer.check).reason == null)
    val picker = PairedActions(origin, scratchAgent)
    picker.input().first()
    picker.moveNow(scratchAgent, to.core).getOrThrow()
    val redirect = from.placement(scratchAgent)
    val opened = checkNotNull(redirect.redirectedEpoch(scratchAgent))
    check(opened.n > before.n && opened.claimant == to.core.hex)
    check(from.session.verifiedHolder(scratchAgent, to.session, opened, from.core.hex) === to.session)
    return opened
}
