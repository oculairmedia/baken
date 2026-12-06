package com.letta.mobile.data.update

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopUpdateChannelTest {
    @Test
    fun stableVersionsPollLatest() {
        assertEquals("latest", DesktopReleaseFeed.channelFor("0.2.0"))
        assertEquals("latest", DesktopReleaseFeed.channelFor("1.0.15+ci-run"))
    }

    @Test
    fun alphaAndBetaKeepTheirOwnChannels() {
        assertEquals("alpha", DesktopReleaseFeed.channelFor("0.2.0-alpha.3"))
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.2.0-beta.1"))
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.2.0-Beta.1"))
    }

    @Test
    fun unsupportedPrereleaseLabelsMapToBeta() {
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.2.0-rc.1"))
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.0.0-dev"))
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.2.0-hotfix.2"))
        // Degenerate suffix still stays off the stable channel.
        assertEquals("beta", DesktopReleaseFeed.channelFor("0.2.0-1"))
    }
}
