package com.letta.mobile.data.voice.live

import com.letta.mobile.testing.contract.ContractSubject

/** The test speaker is the first subject; a real player joins with a one-line subclass over fake lines. */
internal class FakeAudioPlayerProgressContractSpec : AudioPlayerProgressContractSpec(
    ContractSubject(name = "fake tracking player", create = {
        val player = FakeTrackingPlayer()
        TrackedPlayerUnderTest(player, { total -> player.render(total) }, { total -> player.awaitSubmitted(total) })
    }),
)
