package com.letta.mobile.data.voice.contract

/** The reference implementations run the reusable contract specs; a real adapter adds its own subclass beside these. */
class FakeVoiceDecisionModelContractTest : VoiceDecisionModelContract({ FakeVoiceDecisionModel() })

/** A model that is down still obeys every law. */
class DownVoiceDecisionModelContractTest : VoiceDecisionModelContract({ DownVoiceDecisionModel })

/** The reference triage policy. */
class ReferenceTriagePolicyContractTest : VoiceTriagePolicyContract(
    { ReferenceTriagePolicy() },
    listOf("addressed", "needs_dialogue", "needs_lookup", "timer"),
)

/** The in-memory live session. */
class InMemoryLiveSessionContractTest : LiveSessionContract({ InMemoryLiveSessionHarness() })
