package com.letta.mobile.data.shell

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

class ShellRouteWalkTest {
    @Test
    fun everyPageKindIsVisited() {
        assertEquals(ShellPageKind.entries.toSet(), ShellRouteWalk.destinations().map { it.kind }.toSet())
    }

    @Test
    fun everyLinkTheWalkOpensParsesBackToItsDestination() = runTest {
        val opened = mutableListOf<String>()
        ShellRouteWalk.walk(1.milliseconds, opened::add)

        assertEquals(ShellRouteWalk.destinations().map(ShellLink::Open), opened.map(ShellDeepLink::parse))
    }

    @Test
    fun theWalkIsOffUnlessAPositiveDwellIsSet() {
        assertNull(ShellRouteWalk.requestedDwell(null))
        assertNull(ShellRouteWalk.requestedDwell("0"))
        assertNull(ShellRouteWalk.requestedDwell("soon"))
        assertEquals(1500.milliseconds, ShellRouteWalk.requestedDwell("1500"))
    }
}
