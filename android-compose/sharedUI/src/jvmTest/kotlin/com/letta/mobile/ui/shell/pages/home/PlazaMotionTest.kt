package com.letta.mobile.ui.shell.pages.home

import androidx.compose.ui.unit.dp
import com.letta.mobile.data.home.greeting.GreetingActor
import com.letta.mobile.data.home.greeting.GreetingGesture
import com.letta.mobile.data.home.greeting.GreetingMood
import com.letta.mobile.data.home.greeting.GreetingState
import com.letta.mobile.data.home.greeting.GreetingTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlazaMotionTest {
    @Test
    fun crowdSharesTheLiveBudgetWithInteractingAgentsFirst() {
        val crowd = List(33) { GreetingActor("idle-$it") } + listOf(
            GreetingActor("working", mood = GreetingMood.WORKING),
            GreetingActor("hello", gesture = GreetingGesture.WAVE),
            GreetingActor("hover"),
        )
        val state = GreetingState(actors = crowd, pointer = GreetingTarget.Actor("hover"))
        assertEquals(setOf("hover", "hello", "working"), state.plazaLiveIds(plazaLiveCount(360.dp)))
        assertEquals(8, state.plazaLiveIds(plazaLiveCount(1200.dp)).size)
        assertTrue(state.copy(reducedMotion = true).plazaLiveIds(8).isEmpty())
        assertTrue(plazaHeight(36) > plazaHeight(3))
        assertTrue(plazaHeight(36) <= 162.dp)
    }
}
