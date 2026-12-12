package com.letta.mobile.data.node.core

import com.letta.mobile.data.settings.SettingsAction
import com.letta.mobile.data.settings.SettingsConfirmText
import com.letta.mobile.data.settings.SettingsContribution
import com.letta.mobile.data.settings.SettingsDrafts
import com.letta.mobile.data.settings.SettingsGroup
import com.letta.mobile.data.settings.SettingsOption
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import com.letta.mobile.data.settings.SettingsStatus
import com.letta.mobile.data.settings.SettingsTone
import com.letta.mobile.qr.PortableQrEncoder
import com.letta.mobile.qr.QrContentTooLongException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The join flow as one Settings section, which the shell's members view mounts too: the roster
 * with revoke, this node's invite (its address line, the code to scan, its ids) and admitting a
 * device by the address or node id it shows. Only an admin is offered the invite, admit and revoke;
 * every change goes through [membership], and the roster follows the core's view.
 */
class ConstellationMembersSection(
    private val membership: ConstellationMembership,
    private val scope: CoroutineScope,
) {
    private val flow = MutableStateFlow(JoinFlowState())
    private val state: JoinFlowState get() = flow.value

    /** The section as it is now. */
    val model: StateFlow<SettingsSectionModel> = combine(
        membership.roster.map<ConstellationRoster, ConstellationRoster?> { it }.onStart { emit(null) },
        flow,
    ) { roster, state -> build(roster, state) }
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), build(null, JoinFlowState()))

    /** The section on the Settings page, with the backend it serves. */
    val contribution: SettingsContribution = SettingsContribution.of(SettingsGroup.Backend, model)

    private fun build(roster: ConstellationRoster?, state: JoinFlowState): SettingsSectionModel {
        val rows = buildList {
            if (roster == null) {
                add(SettingsRow.Note(Keys.LOADING, SettingsStatus(Copy.LOADING)))
            } else {
                roster.members.forEach { addAll(memberRows(roster, it, state.busy)) }
                if (roster.selfIsAdmin) {
                    addAll(inviteRows(state))
                    addAll(admitRows(state))
                } else {
                    add(SettingsRow.Note(Keys.NOT_ADMIN, SettingsStatus(Copy.NOT_ADMIN)))
                }
            }
            state.status?.let { add(SettingsRow.Note(Keys.STATUS, it)) }
        }
        return SettingsSectionModel(Keys.SECTION, Copy.TITLE, rows, supporting = Copy.SUPPORTING)
    }

    private fun memberRows(roster: ConstellationRoster, member: ConstellationMember, busy: Boolean): List<SettingsRow> {
        val label = labelOf(member) + if (member.id == roster.self) Copy.THIS_DEVICE else ""
        val info = SettingsRow.Info(
            key = Keys.MEMBER + member.id.hex,
            title = label,
            value = member.id.hex,
            tone = if (member.state == MemberState.ACTIVE) SettingsTone.Normal else SettingsTone.Warning,
            supporting = describe(member),
        )
        if (!roster.canRevoke(member)) return listOf(info)
        val revoke = SettingsRow.Link(
            key = Keys.REVOKE + member.id.hex,
            title = Copy.revoke(labelOf(member)),
            supporting = Copy.REVOKE_SUPPORTING,
            destructive = true,
            enabled = !busy,
            confirm = SettingsConfirmText(Copy.revokeTitle(labelOf(member)), Copy.REVOKE_MESSAGE, Copy.REVOKE_CONFIRM),
            onClick = { revoke(member) },
        )
        return listOf(info, revoke)
    }

    private fun inviteRows(state: JoinFlowState): List<SettingsRow> {
        val invite = state.invite ?: return listOf(
            SettingsRow.Link(
                key = Keys.INVITE,
                title = Copy.INVITE,
                supporting = Copy.INVITE_SUPPORTING,
                enabled = !state.busy,
                onClick = ::createInvite,
            ),
        )
        return listOfNotNull(
            SettingsRow.Info(
                Keys.INVITE_ADDRESS,
                Copy.INVITE_ADDRESS,
                invite.addressText,
                supporting = Copy.INVITE_ADDRESS_SUPPORTING,
            ),
            state.inviteQr,
            SettingsRow.Info(Keys.INVITE_NODE, Copy.NODE_ID, invite.nodeId.hex),
            SettingsRow.Info(Keys.INVITE_CONSTELLATION, Copy.CONSTELLATION_ID, invite.constellation),
        )
    }

    private fun admitRows(state: JoinFlowState): List<SettingsRow> = listOf(
        SettingsRow.Text(
            key = Keys.JOINER,
            title = Copy.JOINER,
            placeholder = Copy.JOINER_PLACEHOLDER,
            supporting = Copy.JOINER_SUPPORTING,
            problem = { text -> Copy.JOINER_PROBLEM.takeIf { text.isNotBlank() && membership.readJoiner(text) == null } },
        ),
        SettingsRow.Text(key = Keys.NAME, title = Copy.NAME, placeholder = Copy.NAME_PLACEHOLDER),
        SettingsRow.Choice(
            key = Keys.ROLE,
            title = Copy.ROLE,
            options = MemberRole.entries.map { SettingsOption(it.name, it.label, it.description) },
            selected = state.role.name,
            onSelect = ::selectRole,
        ),
        SettingsRow.Actions(
            Keys.ADMIT,
            listOf(
                SettingsAction(
                    key = Keys.ADMIT,
                    label = Copy.ADMIT,
                    primary = true,
                    enabled = !state.busy,
                    enabledFor = { drafts -> membership.readJoiner(drafts[Keys.JOINER]) != null },
                    run = ::admit,
                ),
            ),
        ),
    )

    private fun selectRole(key: String) {
        val role = MemberRole.entries.firstOrNull { it.name == key } ?: return
        flow.update { it.copy(role = role) }
    }

    private fun createInvite() = act(failure = Copy.INVITE_FAILED) {
        membership.invite().map { invite -> flow.update { it.copy(invite = invite, inviteQr = qrOf(invite.addressText)) } }
    }

    private fun admit(drafts: SettingsDrafts) {
        val joiner = membership.readJoiner(drafts[Keys.JOINER]) ?: return
        val name = drafts.trimmedOrNull(Keys.NAME)
        val role = state.role
        act(success = Copy.admitted(name ?: shortId(joiner)), failure = Copy.ADMIT_FAILED) {
            membership.admit(joiner, name, role)
        }
    }

    private fun revoke(member: ConstellationMember) =
        act(success = Copy.revoked(labelOf(member)), failure = Copy.REVOKE_FAILED) { membership.revoke(member.id) }

    /** Runs one change at a time; its outcome becomes the section's status line. */
    private fun act(failure: String, success: String? = null, change: suspend () -> Result<Unit>) {
        if (state.busy) return
        flow.update { it.copy(busy = true, status = null) }
        scope.launch {
            val outcome = change()
            val status = outcome.fold(
                onSuccess = { success?.let { SettingsStatus(it, SettingsTone.Positive) } },
                onFailure = { SettingsStatus(failure, SettingsTone.Error) },
            )
            flow.update { it.copy(busy = false, status = status) }
        }
    }

    /** What the person has done in the section so far. */
    private data class JoinFlowState(
        val invite: ConstellationInvite? = null,
        val inviteQr: SettingsRow.Qr? = null,
        val role: MemberRole = MemberRole.DESKTOP,
        val busy: Boolean = false,
        val status: SettingsStatus? = null,
    )

    /** Row keys, which tag the rows for tests. */
    object Keys {
        const val SECTION = "constellation-members"
        const val LOADING = "members-loading"
        const val NOT_ADMIN = "members-not-admin"
        const val STATUS = "members-status"
        const val MEMBER = "member-"
        const val REVOKE = "member-revoke-"
        const val INVITE = "members-invite"
        const val INVITE_ADDRESS = "members-invite-address"
        const val INVITE_QR = "members-invite-qr"
        const val INVITE_NODE = "members-invite-node"
        const val INVITE_CONSTELLATION = "members-invite-constellation"
        const val JOINER = "members-joiner"
        const val NAME = "members-joiner-name"
        const val ROLE = "members-joiner-role"
        const val ADMIT = "members-admit"
    }
}

private const val SHORT_ID = 8

private fun shortId(id: CoreNodeId): String = id.hex.take(SHORT_ID)

private fun labelOf(member: ConstellationMember): String = member.name ?: "Device ${shortId(member.id)}"

/** [text] as a code to scan, or null when it is too long for one (the text row still shows it). */
private fun qrOf(text: String): SettingsRow.Qr? = try {
    val modules = PortableQrEncoder.encode(text)
    SettingsRow.Qr(ConstellationMembersSection.Keys.INVITE_QR, modules.size, Copy.INVITE_QR, modules::isDark)
} catch (expected: QrContentTooLongException) {
    null
}

private fun describe(member: ConstellationMember): String = when (member.state) {
    MemberState.REVOKED -> "Revoked"
    MemberState.ROTATED -> "Moved to a new key"
    MemberState.ACTIVE -> when {
        member.isAdmin -> "Admin"
        "node.execute" in member.capabilities -> "Runs agents"
        "store" in member.capabilities -> "Keeps a replica"
        else -> "Read-only"
    }
}

/** The section's words. */
private object Copy {
    const val TITLE = "Devices"
    const val SUPPORTING = "The devices in this constellation, as this device's core sees them."
    const val LOADING = "Reading the constellation's members…"
    const val NOT_ADMIN = "Only an admin can invite, admit or revoke devices."
    const val THIS_DEVICE = " (this device)"
    const val INVITE = "Invite a device"
    const val INVITE_SUPPORTING = "Show this device's address for the new device to join"
    const val INVITE_ADDRESS = "This device's address"
    const val INVITE_ADDRESS_SUPPORTING = "Copy it to the new device, or scan the code below"
    const val INVITE_QR = "Code with this device's address"
    const val INVITE_FAILED = "Couldn't read this device's address. Try again."
    const val NODE_ID = "Node ID"
    const val CONSTELLATION_ID = "Constellation ID"
    const val JOINER = "New device's address or node ID"
    const val JOINER_PLACEHOLDER = "baken-peer:v1:…"
    const val JOINER_SUPPORTING = "Paste what the new device shows"
    const val JOINER_PROBLEM = "Not a device address or node ID"
    const val NAME = "Its name"
    const val NAME_PLACEHOLDER = "Optional"
    const val ROLE = "Role"
    const val ADMIT = "Admit"
    const val ADMIT_FAILED = "Couldn't admit the device. Check its address and try again."
    const val REVOKE_SUPPORTING = "Refused from its next connect; it can rejoin only with a new key"
    const val REVOKE_MESSAGE = "It is refused from its next connect and can never rejoin with this key. This can't be undone."
    const val REVOKE_CONFIRM = "Revoke"
    const val REVOKE_FAILED = "Couldn't revoke the device. Try again."

    fun revoke(label: String) = "Revoke $label"
    fun revokeTitle(label: String) = "Revoke $label?"
    fun admitted(label: String) = "Admitted $label"
    fun revoked(label: String) = "Revoked $label"
}
