package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.controller.AppServerController
import com.letta.mobile.data.controller.AppServerControllerState
import com.letta.mobile.data.controller.CanonicalRuntime
import com.letta.mobile.data.controller.node.FakeAppServerController
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.appserver.AppServerPermissionMode
import com.letta.mobile.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import com.letta.mobile.runtime.ConversationId as RuntimeConversationId

class FollowedRuntimeAttacherTest {
    /** A refused start backs off: reads inside the backoff start nothing, the first read after it tries again. */
    @Test
    fun aRefusedStartIsRetriedAfterTheBackoffNotOnEveryRead() = runTest {
        val starts = AtomicInteger()
        val controller = controller(starts, refuse = true)
        var now = 1_000L
        val attacher = FollowedRuntimeAttacher(
            scope = backgroundScope, controller = controller, stillFollowed = { true }, recordedOwner = { OWNER },
            retryBackoffMs = 60_000L, nowMs = { now },
        )

        attacher.follow(null, CONVERSATION)
        runCurrent()
        repeat(5) {
            now += 10_000L
            attacher.follow(null, CONVERSATION)
            runCurrent()
        }
        assertEquals(1, starts.get(), "no retry inside the backoff")

        now += 10_001L
        attacher.follow(null, CONVERSATION)
        runCurrent()
        assertEquals(2, starts.get(), "the first read after the backoff tries again")
    }

    /** A reconnect is a fresh App Server connection: a backoff from the previous one does not hold its attachment back. */
    @Test
    fun aReconnectClearsTheBackoff() = runTest {
        val starts = AtomicInteger()
        val attacher = FollowedRuntimeAttacher(
            scope = backgroundScope, controller = controller(starts, refuse = true), stillFollowed = { true },
            recordedOwner = { OWNER }, nowMs = { 0L },
        )
        attacher.follow(null, CONVERSATION)
        runCurrent()

        attacher.onState(AppServerControllerState.Disconnected("transport"))
        attacher.onState(AppServerControllerState.Connected)
        runCurrent()

        assertEquals(2, starts.get())
    }

    /** An owner lookup that fails starts nothing. */
    @Test
    fun aFailedOwnerLookupStartsNothing() = runTest {
        val starts = AtomicInteger()
        val attacher = FollowedRuntimeAttacher(
            scope = backgroundScope, controller = controller(starts), stillFollowed = { true },
            recordedOwner = { error("conversation_retrieve failed") },
        )

        attacher.follow(AgentId("agent-named-by-the-read"), CONVERSATION)
        runCurrent()

        assertEquals(0, starts.get())
    }

    /** follow() never runs the owner lookup on the caller's thread (the registry's settle callback must not block). */
    @Test
    fun followReturnsBeforeTheOwnerIsResolved() = runTest {
        var lookups = 0
        val attacher = FollowedRuntimeAttacher(
            scope = backgroundScope, controller = controller(AtomicInteger()), stillFollowed = { true },
            recordedOwner = { lookups++; OWNER },
        )

        attacher.follow(null, CONVERSATION)
        assertEquals(0, lookups, "resolved in the launched coroutine, not inline")
        runCurrent()
        assertEquals(1, lookups)
    }

    /** A follow racing the reconnect's re-attachment of the same runtime starts it once on that generation. */
    @Test
    fun aFollowRacingAReconnectStartsTheRuntimeOnce() = runBlocking {
        val starts = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val attacher = FollowedRuntimeAttacher(
            scope = scope, controller = controller(starts), stillFollowed = { true }, recordedOwner = { OWNER },
        )
        attacher.follow(null, CONVERSATION)
        awaitStarts(starts, 1)
        try {
            repeat(ROUNDS) { round ->
                attacher.onState(AppServerControllerState.Disconnected("transport"))
                val go = CountDownLatch(1)
                val racers = listOf(
                    thread { go.await(); attacher.follow(null, CONVERSATION) },
                    thread { go.await(); attacher.onState(AppServerControllerState.Connected) },
                    thread { go.await(); attacher.follow(null, CONVERSATION) },
                )
                go.countDown()
                racers.forEach { it.join() }
                awaitStarts(starts, round + 2)
            }
            delay(SETTLE_MS)
            assertEquals(ROUNDS + 1, starts.get(), "exactly one start per generation")
        } finally {
            scope.cancel()
        }
    }

    private suspend fun awaitStarts(starts: AtomicInteger, atLeast: Int) = withTimeout(AWAIT_MS) {
        while (starts.get() < atLeast) delay(1)
    }

    private fun controller(starts: AtomicInteger, refuse: Boolean = false): AppServerController =
        object : AppServerController by FakeAppServerController() {
            override suspend fun startRuntime(
                agentId: AgentId,
                conversationId: RuntimeConversationId,
                cwd: String?,
                mode: AppServerPermissionMode?,
                recoverApprovals: Boolean,
                forceDeviceStatus: Boolean,
            ): CanonicalRuntime {
                starts.incrementAndGet()
                if (refuse) error("runtime_start refused")
                return CanonicalRuntime(AppServerRuntimeScope(agentId.value, conversationId.value))
            }
        }

    private companion object {
        val OWNER = AgentId("agent-a0000000-0000-0000-0000-00000000000a")
        val CONVERSATION = ConversationId("local-conv-race")
        const val ROUNDS = 200
        const val AWAIT_MS = 5_000L
        const val SETTLE_MS = 50L
    }
}
