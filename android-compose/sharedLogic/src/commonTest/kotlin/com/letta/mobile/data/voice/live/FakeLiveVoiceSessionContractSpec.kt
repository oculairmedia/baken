package com.letta.mobile.data.voice.live

/** The scripted host is the first subject of the live session contract. */
internal class FakeLiveVoiceSessionContractSpec : LiveVoiceSessionContractSpec(liveHostSubject("fake host") { FakeLiveHost() })
