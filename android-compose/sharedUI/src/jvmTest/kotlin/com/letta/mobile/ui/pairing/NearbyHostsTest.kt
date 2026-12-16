@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.pairing

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.pairing.PairingError
import com.letta.mobile.data.pairing.nearby.NearbyHost
import com.letta.mobile.data.pairing.nearby.NearbyHostDiscovery
import com.letta.mobile.data.pairing.nearby.NearbyHostDiscoveryEvent
import com.letta.mobile.data.pairing.nearby.NearbyHostDiscoveryPort
import com.letta.mobile.data.pairing.nearby.NearbyHostDiscoverySubscription
import kotlinx.coroutines.channels.Channel
import kotlin.test.Test
import kotlin.test.assertEquals

class NearbyHostsTest {
    @Test
    fun mismatchOffersBothRecoveryPaths() {
        assertEquals(
            "Use the selected host's pairing link, or choose Clear selection to pair with another host.",
            PairingStrings.error(PairingError.SELECTION_MISMATCH),
        )
        assertEquals(
            "The link and code name different hosts. Ask for a new pairing link.",
            PairingStrings.error(PairingError.HOST_MISMATCH),
        )
    }

    @Test
    fun completedSearchRemembersSeeingAHostWithoutKeepingItSelectable() = runComposeUiTest {
        val native = ControlledNative()
        val discovery = NearbyHostDiscovery(native)
        val host = NearbyHost(TransportPeerId("peer-12345678"), "192.0.2.1:7777")
        setContent { MaterialTheme { NearbyHostsSection(discovery) } }
        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.subscription != null }
        native.emit(NearbyHostDiscoveryEvent.Discovered(host))
        onNodeWithTag(PairingTags.nearbyHost(host)).assertExists()
        native.finish()
        waitUntil { native.closes == 1 }
        onNodeWithText("Search finished. Search again to select a host.").assertExists()
        onNodeWithTag(PairingTags.nearbyHost(host)).assertDoesNotExist()
    }

    @Test
    fun leavingDuringPendingReadClosesOnceAndReturningDoesNotRestart() = runComposeUiTest {
        val native = ControlledNative()
        val discovery = NearbyHostDiscovery(native)
        val visible = mutableStateOf(true)
        setContent { MaterialTheme { if (visible.value) NearbyHostsSection(discovery) } }
        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.reads == 1 }
        runOnIdle { visible.value = false }
        waitUntil { native.closes == 1 }
        runOnIdle { visible.value = true }
        onNodeWithTag(PairingTags.NEARBY_SEARCH).assertExists()
        assertEquals(1, native.starts)
        assertEquals(1, native.closes)
    }

    @Test
    fun searchReadsNativeEventsAndShowsEachPeerOnlyOnce() = runComposeUiTest {
        val native = ControlledNative()
        val discovery = NearbyHostDiscovery(native)
        val host = NearbyHost(TransportPeerId("peer-12345678"), "peer-12345678@192.0.2.1:7777")
        setContent { MaterialTheme { NearbyHostsSection(discovery) } }

        assertEquals(0, native.starts)
        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.subscription != null }
        native.emit(NearbyHostDiscoveryEvent.Discovered(host))
        native.emit(NearbyHostDiscoveryEvent.Discovered(host))
        waitForIdle()

        onNodeWithTag(PairingTags.nearbyHost(host)).assertExists().assertTextContains(PairingStrings.nearbyHost(host))
        onNodeWithTag(PairingTags.NEARBY_CANCEL).performClick()
        waitUntil { native.closes == 1 }
        assertEquals(1, native.starts)
    }

    @Test
    fun endOfFiniteSearchShowsUsefulEmptyMessageAndCanRetry() = runComposeUiTest {
        val native = ControlledNative()
        val discovery = NearbyHostDiscovery(native)
        setContent { MaterialTheme { NearbyHostsSection(discovery) } }

        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.subscription != null }
        native.finish()
        waitForIdle()

        onNodeWithText("No hosts found. Try again or use a pairing link.").assertExists()
        onNodeWithTag(PairingTags.NEARBY_SEARCH).assertExists()
        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.starts == 2 }
        assertEquals(2, native.starts)
    }

    @Test
    fun selectingHostKeepsItExplicitlyUnverified() = runComposeUiTest {
        val native = ControlledNative()
        val discovery = NearbyHostDiscovery(native)
        val host = NearbyHost(TransportPeerId("peer-12345678"), "peer-12345678@192.0.2.1:7777")
        setContent { MaterialTheme { NearbyHostsSection(discovery) } }

        onNodeWithTag(PairingTags.NEARBY_SEARCH).performClick()
        waitUntil { native.subscription != null }
        native.emit(NearbyHostDiscoveryEvent.Discovered(host))
        waitForIdle()
        onNodeWithTag(PairingTags.nearbyHost(host)).performClick()
        waitForIdle()

        onNodeWithText(PairingStrings.nearbySelected(host)).assertExists()
        waitUntil { native.closes == 1 }
    }

    private class ControlledNative : NearbyHostDiscoveryPort {
        var starts = 0
        var reads = 0
        var closes = 0
        var subscription: NearbyHostDiscoverySubscription? = null
        private var events = Channel<NearbyHostDiscoveryEvent>(2)

        override suspend fun startSearch(durationMs: Int): NearbyHostDiscoverySubscription {
            check(durationMs == 5_000)
            events = Channel(2)
            starts += 1
            return Subscription().also { subscription = it }
        }

        fun emit(event: NearbyHostDiscoveryEvent) {
            check(events.trySend(event).isSuccess)
        }

        fun finish() {
            events.close()
        }

        private inner class Subscription : NearbyHostDiscoverySubscription {
            private val source = events
            override suspend fun next(): NearbyHostDiscoveryEvent? {
                reads++
                return source.receiveCatching().getOrNull()
            }
            override suspend fun close() {
                source.cancel()
                closes++
            }
        }
    }
}
