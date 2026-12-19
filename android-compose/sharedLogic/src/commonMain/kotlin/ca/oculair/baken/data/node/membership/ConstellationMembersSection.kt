package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.MemberCopy as Copy
import ca.oculair.baken.data.node.membership.MemberRowKeys as Keys
import ca.oculair.baken.data.settings.SettingsAction
import ca.oculair.baken.data.settings.SettingsChip
import ca.oculair.baken.data.settings.SettingsConfirmText
import ca.oculair.baken.data.settings.SettingsContribution
import ca.oculair.baken.data.settings.SettingsDrafts
import ca.oculair.baken.data.settings.SettingsGroup
import ca.oculair.baken.data.settings.SettingsOption
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsSectionModel
import ca.oculair.baken.data.settings.SettingsStatus
import ca.oculair.baken.data.settings.SettingsTone
import ca.oculair.baken.qr.PortableQrEncoder
import ca.oculair.baken.qr.QrContentTooLongException
import ca.oculair.baken.util.time.TimeLabels
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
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
 * with each member's presence and revoke, this node's invite (its address line, the code to scan,
 * its ids) and admitting a device by the address or node id it shows. Only an admin is offered the
 * invite, admit and revoke; every change goes through [membership], and the roster follows the
 * core's view. A last-seen age is read from [now] when the roster or the section changes; no timer
 * refreshes it (presence-v1 PR-10).
 */
class ConstellationMembersSection(
    private val membership: ConstellationMembership,
    private val scope: CoroutineScope,
    private val now: () -> Instant = { Clock.System.now() },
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
            supporting = describe(member, now()),
        )
        val held = heldRow(member)
        if (!roster.canRevoke(member)) return listOfNotNull(info, held)
        val revoke = SettingsRow.Link(
            key = Keys.REVOKE + member.id.hex,
            title = Copy.revoke(labelOf(member)),
            supporting = Copy.REVOKE_SUPPORTING,
            destructive = true,
            enabled = !busy,
            confirm = SettingsConfirmText(Copy.revokeTitle(labelOf(member)), Copy.REVOKE_MESSAGE, Copy.REVOKE_CONFIRM),
            onClick = { revoke(member) },
        )
        return listOfNotNull(info, held, revoke)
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
}

private const val SHORT_ID = 8

private fun shortId(id: CoreNodeId): String = id.hex.take(SHORT_ID)

private fun labelOf(member: ConstellationMember): String = member.name ?: "Device ${shortId(member.id)}"

/** [text] as a code to scan, or null when it is too long for one (the text row still shows it). */
private fun qrOf(text: String): SettingsRow.Qr? = try {
    val modules = PortableQrEncoder.encode(text)
    SettingsRow.Qr(Keys.INVITE_QR, modules.size, Copy.INVITE_QR, modules::isDark)
} catch (expected: QrContentTooLongException) {
    null
}

/**
 * The agents [member] holds as a chips row (held-agents-v1 HA-12): how many, then their names, the
 * first [HELD_AGENTS_SHOWN] shown and the rest folded; each chip targets its agent's id. Null when it
 * holds none.
 */
internal fun heldRow(member: ConstellationMember): SettingsRow.Chips? {
    if (member.held.isEmpty()) return null
    return SettingsRow.Chips(
        key = Keys.HELD + member.id.hex,
        title = Copy.holds(member.held.size),
        chips = member.held.map { SettingsChip(Keys.HELD_AGENT + member.id.hex + "-" + it.id, it.name, target = it.id) },
        visible = HELD_AGENTS_SHOWN,
    )
}

private fun describe(member: ConstellationMember, now: Instant): String = when (member.state) {
    MemberState.REVOKED -> "Revoked"
    MemberState.ROTATED -> "Moved to a new key"
    MemberState.ACTIVE -> roleOf(member) + Copy.SEPARATOR + presenceLabel(member.presence, now)
}

private fun roleOf(member: ConstellationMember): String = when {
    member.isAdmin -> "Admin"
    "node.execute" in member.capabilities -> "Runs agents"
    "store" in member.capabilities -> "Keeps a replica"
    else -> "Read-only"
}

/** What an active member's row says of [presence] at [now]; unknown is never offline (presence-v1 PR-9, PR-10). */
internal fun presenceLabel(presence: MemberPresence, now: Instant): String = when (presence) {
    MemberPresence.Online -> Copy.ONLINE
    MemberPresence.Unknown -> Copy.NOT_SEEN
    is MemberPresence.LastSeen ->
        if (now - presence.at < 1.minutes) Copy.SEEN_JUST_NOW else Copy.lastSeen(TimeLabels.age(presence.at, now))
}
