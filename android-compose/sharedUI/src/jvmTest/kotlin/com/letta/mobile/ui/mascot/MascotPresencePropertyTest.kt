package com.letta.mobile.ui.mascot

import com.letta.mobile.avatar.core.HeadlessAvatarRuntime
import com.letta.mobile.avatar.core.MascotDirector
import com.letta.mobile.avatar.core.model.AvatarState
import com.letta.mobile.data.presence.AgentActivityKind
import com.letta.mobile.data.presence.AgentPresence
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class MascotPresencePropertyTest {
    private val config = PropTestConfig(iterations = 500, seed = 72941L)

    @Test
    fun replyGraceDependsOnElapsedTimeNotFramePartitioning() = runBlocking<Unit> {
        checkAll(config, Arb.list(Arb.int(1, 100), 1..24), Arb.int(449, 451)) { frames, duration ->
            val feed = MascotPresenceSignals()
            val director = MascotDirector(HeadlessAvatarRuntime(), Random(1))
            val entered = mutableListOf<AvatarState>()
            director.addStateListener { _, state -> entered += state }
            feed.apply(director, AgentPresence(activity = AgentActivityKind.SPEAKING))
            var elapsed = 0
            for (step in frames + duration) {
                val millis = minOf(step, duration - elapsed)
                feed.apply(director, AgentPresence(activity = AgentActivityKind.THINKING))
                feed.advance(director, millis * 1_000_000L)
                elapsed += millis
                val expected = if (elapsed < 450) AvatarState.SPEAKING else AvatarState.THINKING
                assertEquals(expected, director.state, "elapsed=$elapsed ms")
                if (elapsed == duration) break
            }
            assertEquals(if (duration < 450) 1 else 2, entered.size)
        }
    }

    @Test
    fun urgentSignalsPreemptAnyStreamPrefix() = runBlocking<Unit> {
        checkAll(config, Arb.list(Arb.int(0, 4), 1..40), Arb.int(0, 1)) { trace, urgent ->
            val director = MascotDirector(HeadlessAvatarRuntime(), Random(2))
            val feed = MascotPresenceSignals()
            for (index in trace) {
                feed.apply(director, AgentPresence(activity = AgentActivityKind.entries[index]))
                feed.advance(director, 16_000_000L)
                director.tick(0.016f)
            }
            feed.apply(director, AgentPresence(awaitingApproval = urgent == 0, error = urgent == 1))
            assertEquals(if (urgent == 0) AvatarState.WAITING_INPUT else AvatarState.ERROR, director.state)
        }
    }
}
