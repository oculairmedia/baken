package ca.oculair.baken.data.voice.contract

/** The reference implementations run the reusable contract specs; a real adapter adds its own subclass beside these. */
internal class FakeVoiceDecisionModelContractTest : VoiceDecisionModelContract({ FakeVoiceDecisionModel() })

/** A model that is down still obeys every law. */
internal class DownVoiceDecisionModelContractTest : VoiceDecisionModelContract({ DownVoiceDecisionModel })

/** The reference triage policy. */
internal class ReferenceTriagePolicyContractTest : VoiceTriagePolicyContract(
    { ReferenceTriagePolicy() },
    listOf("addressed", "needs_dialogue", "needs_lookup", "timer"),
)

/** The in-memory live session. */
internal class InMemoryLiveSessionContractTest : LiveSessionContract({ InMemoryLiveSessionHarness() })
