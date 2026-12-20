package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ErrorMessage
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.runtime.TurnFailureNotices
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * letta-mobile-zrode: on the canonical route a failure notice stayed under every later reply. The
 * notice is client-written, never a durable row, so its settled overlay never drained, and only the
 * legacy reducer retired notices on a clean terminal. A successful turn now retires every earlier
 * notice; a failure after it still shows.
 */
class CanonicalTurnFailureNoticeRetirementTest {
    private val scope = TimelineScope("backend", "local-conv-517", "agent")

    private fun at(second: Int) = "2026-10-21T12:19:${second.toString().padStart(2, '0')}Z"

    private fun notice(key: String, second: Int) = ErrorMessage(
        id = turnFailureNoticeId(key),
        contentRaw = JsonPrimitive(TurnFailureNotices.GENERIC_MESSAGE),
        code = "other",
        date = at(second),
    )

    private fun TestScope.writer(): Pair<CanonicalTimelineCoordinator, CanonicalExternalTransportWriter> {
        val coordinator = CanonicalTimelineCoordinator(InMemoryTimelineStore(), StaticPageTransport { emptyList() })
        val maintenance = IndexedCanonicalTimelineMaintenance(coordinator, this, { _, _, _ -> }, { })
        return coordinator to CanonicalExternalTransportWriter(coordinator, { _, _ -> scope }, maintenance)
    }

    private suspend fun CanonicalExternalTransportWriter.turn(run: String, clean: Boolean, vararg rows: LettaMessage) {
        turnStarted(scope.agentId, scope.conversationId, run, "turn-$run")
        rows.forEach { ingestExternalTransportMessage(scope.agentId, scope.conversationId, hostStamped(it)) }
        turnEnded(scope.agentId, scope.conversationId, clean = clean)
        clearExternalTransportActive(scope.agentId, scope.conversationId)
    }

    @Test
    fun aCleanTurnRetiresEarlierNoticesAndALaterFailureStillShows() = runTest {
        val (coordinator, writer) = writer()
        val owner = coordinator.acquire(scope)
        // A screen keeps each settled overlay resident, as the open chat does.
        val screen = assertNotNull(coordinator.attach(owner))
        val engine = owner.session.engine
        fun overlayNotices(): List<String> = (engine.settling.value + listOfNotNull(engine.live.value))
            .flatMap { it.block.events }.map { it.serverId }.filter(::isTurnFailureNoticeId)

        writer.turn(
            "local-run-102", clean = false,
            UserMessage(id = "u-1", contentRaw = JsonPrimitive("hi"), date = at(1)),
            notice("turn-local-run-102", 2),
        )
        assertEquals(listOf(turnFailureNoticeId("turn-local-run-102")), overlayNotices())

        writer.turn(
            "local-run-103", clean = true,
            UserMessage(id = "u-2", contentRaw = JsonPrimitive("again"), date = at(3)),
            AssistantMessage(id = "a-2", contentRaw = JsonPrimitive("Done."), date = at(4), runId = "local-run-103"),
        )
        assertEquals(emptyList(), overlayNotices(), "the next successful turn clears the notice")

        writer.turn(
            "local-run-104", clean = false,
            UserMessage(id = "u-3", contentRaw = JsonPrimitive("once more"), date = at(5)),
            notice("turn-local-run-104", 6),
        )
        assertEquals(listOf(turnFailureNoticeId("turn-local-run-104")), overlayNotices())
        coordinator.detach(screen)
    }

    /**
     * letta-mobile-21j22: when a conversation had a historical failed turn and later received a
     * successful assistant reply on the server (without a local clean terminal on this client),
     * reopening/reconciling must retire the stale failure notice instead of leaving it at the tail,
     * while still preserving a genuine latest-turn failure whose notice is newer than all replies.
     */
    @Test
    fun reopenReconcileRetiresStaleFailureNoticeSupersededByNewerAssistantReply() = runTest {
        var serverRows: List<LettaMessage> = emptyList()
        val coordinator = CanonicalTimelineCoordinator(
            InMemoryTimelineStore(),
            StaticPageTransport { serverRows.map { TimelineRemoteRecord(TimelineMessageId(it.id), it, 0) } },
        )
        val maintenance = IndexedCanonicalTimelineMaintenance(coordinator, this, { _, _, _ -> }, { })
        val writer = CanonicalExternalTransportWriter(coordinator, { _, _ -> scope }, maintenance)
        val owner = coordinator.acquire(scope)
        val screen = assertNotNull(coordinator.attach(owner))
        val engine = owner.session.engine
        fun overlayNotices(): List<String> = (engine.settling.value + listOfNotNull(engine.live.value))
            .flatMap { it.block.events }.map { it.serverId }.filter(::isTurnFailureNoticeId)

        // Historical turn fails at t=02s and leaves a failure notice in the settled overlay.
        writer.turn(
            "local-run-201", clean = false,
            UserMessage(id = "u-1", contentRaw = JsonPrimitive("first"), date = at(1)),
            notice("turn-local-run-201", 2),
        )
        assertEquals(listOf(turnFailureNoticeId("turn-local-run-201")), overlayNotices())

        // Reconcile with only an OLDER historical assistant reply (t=00s) must keep the latest failure.
        serverRows = listOf(
            AssistantMessage(id = "a-0", contentRaw = JsonPrimitive("Earlier."), date = at(0), runId = "local-run-200"),
            UserMessage(id = "u-1", contentRaw = JsonPrimitive("first"), date = at(1)),
        )
        coordinator.reconcileRecent(owner)
        assertEquals(
            listOf(turnFailureNoticeId("turn-local-run-201")),
            overlayNotices(),
            "older historical assistant reply must not retire a genuine latest failure",
        )

        // Later turn succeeds on the server (t=04s) without a local turnEnded(clean=true) on this device.
        serverRows = serverRows + listOf(
            UserMessage(id = "u-2", contentRaw = JsonPrimitive("second"), date = at(3)),
            AssistantMessage(id = "a-2", contentRaw = JsonPrimitive("Healthy reply."), date = at(4), runId = "local-run-202"),
        )
        coordinator.reconcileRecent(owner)
        assertEquals(
            emptyList(),
            overlayNotices(),
            "reopen/reconcile committing a newer durable assistant reply must retire the stale failure notice",
        )
        coordinator.detach(screen)
    }
}
