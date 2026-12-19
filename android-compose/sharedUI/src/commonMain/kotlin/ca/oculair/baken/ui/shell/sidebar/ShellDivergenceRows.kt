package ca.oculair.baken.ui.shell.sidebar

import ca.oculair.baken.data.catalog.lineage.DivergenceBranch
import ca.oculair.baken.data.catalog.lineage.LineageDivergence
import ca.oculair.baken.data.catalog.lineage.LineageProvenance
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.chat.runtime.displayTitle

/**
 * The session tree's divergences (catalog-v1 §3.4) as conversation rows: both lines are listed, the
 * stranded one with the quiet "Diverged on … at …" line, and each row's menu opens the other line.
 * Only the catalog says what diverged; nothing here infers a lineage.
 */
internal class ShellDivergenceRows(
    private val branches: List<DivergenceBranch>,
    private val provenance: (LineageDivergence) -> String,
) {
    /**
     * [conversations] with each divergence's stranded line after the line it split from, when the
     * host does not list it yet (including in [knownIds], e.g. archived); its title names the node that wrote it.
     */
    fun withStrandedLines(
        conversations: List<ChatConversationSummary>,
        knownIds: Set<String> = emptySet(),
    ): List<ChatConversationSummary> {
        if (branches.isEmpty()) return conversations
        val listed = conversations.mapTo(knownIds.toMutableSet()) { it.id }
        val missing = branches.filter { it.branchId !in listed }.groupBy(DivergenceBranch::continuedId)
        return conversations.flatMap { conversation ->
            listOf(conversation) + missing[conversation.id].orEmpty().map { strandedLine(conversation, it) }
        }
    }

    /** [id]'s part in a divergence, or null when it is in none. */
    fun row(id: String, synthetic: Boolean = false): ShellDivergenceRow? {
        branches.firstOrNull { it.branchId == id }?.let { branch ->
            return ShellDivergenceRow(
                provenance = provenance(branch.divergence),
                otherId = branch.continuedId,
                openOtherLabel = LineageProvenance.openOther(branch.divergence, fromBranch = true),
                stranded = true,
                synthetic = synthetic,
            )
        }
        val matching = branches.filter { it.continuedId == id }
        val first = matching.firstOrNull() ?: return null
        val extras = matching.drop(1).map { it.branchId to LineageProvenance.openOther(it.divergence, fromBranch = false) }
        return ShellDivergenceRow(
            provenance = null,
            otherId = first.branchId,
            openOtherLabel = LineageProvenance.openOther(first.divergence, fromBranch = false),
            stranded = false,
            extraOtherLines = extras,
        )
    }

    private fun strandedLine(continued: ChatConversationSummary, branch: DivergenceBranch) = continued.copy(
        id = branch.branchId,
        title = LineageProvenance.branchTitle(continued.displayTitle(), branch.divergence),
        lastMessagePreview = "",
        unreadCount = 0,
    )
}
