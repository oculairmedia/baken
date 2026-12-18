package com.letta.mobile.ui.shell.sidebar

import com.letta.mobile.data.catalog.lineage.DivergenceBranch
import com.letta.mobile.data.catalog.lineage.LineageDivergence
import com.letta.mobile.data.catalog.lineage.LineageProvenance
import com.letta.mobile.data.chat.runtime.ChatConversationSummary
import com.letta.mobile.data.chat.runtime.displayTitle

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
     * host does not list it yet; its title names the node that wrote it.
     */
    fun withStrandedLines(conversations: List<ChatConversationSummary>): List<ChatConversationSummary> {
        if (branches.isEmpty()) return conversations
        val listed = conversations.mapTo(mutableSetOf()) { it.id }
        val missing = branches.filter { it.branchId !in listed }.groupBy(DivergenceBranch::continuedId)
        return conversations.flatMap { conversation ->
            listOf(conversation) + missing[conversation.id].orEmpty().map { strandedLine(conversation, it) }
        }
    }

    /** [id]'s part in a divergence, or null when it is in none. */
    fun row(id: String): ShellDivergenceRow? {
        branches.firstOrNull { it.branchId == id }?.let { branch ->
            return ShellDivergenceRow(
                provenance = provenance(branch.divergence),
                otherId = branch.continuedId,
                openOtherLabel = LineageProvenance.openOther(branch.divergence, fromBranch = true),
                stranded = true,
            )
        }
        val branch = branches.firstOrNull { it.continuedId == id } ?: return null
        return ShellDivergenceRow(
            provenance = null,
            otherId = branch.branchId,
            openOtherLabel = LineageProvenance.openOther(branch.divergence, fromBranch = false),
            stranded = false,
        )
    }

    private fun strandedLine(continued: ChatConversationSummary, branch: DivergenceBranch) = continued.copy(
        id = branch.branchId,
        title = LineageProvenance.branchTitle(continued.displayTitle(), branch.divergence),
        lastMessagePreview = "",
        unreadCount = 0,
    )
}
