package ca.oculair.baken.data.pairing.journey

import ca.oculair.baken.data.pairing.journey.agent.SetupFailure as Failure
import ca.oculair.baken.data.pairing.journey.agent.SetupPage as Page
import ca.oculair.baken.data.model.AgentId

/** Only non-sensitive choices. The credential dialog owns the entire form. */
data class FirstAgentDraft(
    val page: Page = Page.SOURCE,
    val provider: String? = null,
    val model: SetUpModel? = null,
    val name: String = "Atlas",
    val created: AgentId? = null,
    val failure: Failure? = null,
    val moreProviders: Boolean = false,
    val committing: Boolean = false,
) {
    fun back(): FirstAgentDraft = when (page) {
        Page.PROVIDERS -> copy(page = Page.SOURCE, failure = null)
        Page.MODELS -> copy(page = if (provider == null) Page.SOURCE else Page.PROVIDERS, failure = null)
        Page.NAME -> if (created == null) copy(page = Page.MODELS, failure = null) else this
        else -> this
    }

    fun modelsFrom(id: String?) = copy(page = Page.MODELS, provider = id, failure = null)

    fun select(choice: SetUpModel): FirstAgentDraft =
        if (page == Page.MODELS && choice.state == SetUpModel.State.Ready) {
            copy(page = Page.NAME, model = choice, failure = null)
        } else {
            this
        }

    fun submitting(): FirstAgentDraft? = takeIf { page == Page.NAME && (model != null || created != null) && name.isNotBlank() }
        ?.copy(page = Page.CREATING, failure = null)
}
