package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.model.AgentId

/** Only non-sensitive choices. The credential dialog owns the entire form. */
data class FirstAgentDraft(
    /** Current setup page. */
    val page: Page = Page.SOURCE,
    /** Provider id, or null for the local model path. */
    val provider: String? = null,
    /** Selected model before creation. */
    val model: SetUpModel? = null,
    /** Proposed agent name. */
    val name: String = "Atlas",
    /** Identity retained while chat activation is retried. */
    val created: AgentId? = null,
    /** Safe failure category, never the raw provider response. */
    val failure: Failure? = null,
    /** Whether the full catalog contains unavailable login methods. */
    val moreProviders: Boolean = false,
    /** Whether a write may have reached the server. */
    val committing: Boolean = false,
) {
    internal fun back(): FirstAgentDraft = when (page) {
        Page.PROVIDERS -> copy(page = Page.SOURCE, failure = null)
        Page.MODELS -> copy(page = if (provider == null) Page.SOURCE else Page.PROVIDERS, failure = null)
        Page.NAME -> if (created == null) copy(page = Page.MODELS, failure = null) else this
        else -> this
    }

    internal fun modelsFrom(id: String?) = copy(page = Page.MODELS, provider = id, failure = null)

    internal fun select(choice: SetUpModel): FirstAgentDraft =
        if (page == Page.MODELS && choice.state == SetUpModel.State.Ready) {
            copy(page = Page.NAME, model = choice, failure = null)
        } else {
            this
        }

    internal fun submitting(): FirstAgentDraft? = takeIf { page == Page.NAME && (model != null || created != null) && name.isNotBlank() }
        ?.copy(page = Page.CREATING, failure = null)
}
