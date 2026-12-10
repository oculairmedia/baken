package com.letta.mobile.data.node.core

import com.letta.mobile.data.settings.SettingsDrafts
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConstellationMembersSectionTest {
    private val admin = CoreNodeId("a".repeat(HEX))
    private val desktop = CoreNodeId("b".repeat(HEX))
    private val joiner = CoreNodeId("c".repeat(HEX))

    @Test
    fun theSectionWaitsForTheCoresViewThenListsEveryMember() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")), ready = false)
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        assertEquals(listOf(ConstellationMembersSection.Keys.LOADING), section.model.value.rows.map { it.key })

        core.ready()
        runCurrent()
        val rows = section.model.value.rows
        val self = rows.info(ConstellationMembersSection.Keys.MEMBER + admin.hex)
        assertEquals("home (this device)", self.title)
        assertEquals("Admin", self.supporting)
        assertEquals("laptop", rows.info(ConstellationMembersSection.Keys.MEMBER + desktop.hex).title)
        assertNull(rows.linkOrNull(ConstellationMembersSection.Keys.REVOKE + admin.hex), "an admin never revokes itself")
        assertTrue(rows.linkOrNull(ConstellationMembersSection.Keys.REVOKE + desktop.hex)!!.destructive)
        assertNotNull(rows.linkOrNull(ConstellationMembersSection.Keys.INVITE))
        assertNotNull(rows.firstOrNull { it.key == ConstellationMembersSection.Keys.JOINER })
    }

    @Test
    fun aDeviceThatIsNoAdminSeesTheRosterAndNothingToChange() = runTest {
        val core = FakeCore(desktop, listOf(adminRow(admin), member(desktop, "laptop")))
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        val keys = section.model.value.rows.map { it.key }
        assertEquals(
            listOf(
                ConstellationMembersSection.Keys.MEMBER + admin.hex,
                ConstellationMembersSection.Keys.MEMBER + desktop.hex,
                ConstellationMembersSection.Keys.NOT_ADMIN,
            ),
            keys,
        )
    }

    @Test
    fun theInviteShowsTheAddressLineItsCodeAndTheIds() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin)))
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        section.model.value.rows.link(ConstellationMembersSection.Keys.INVITE).onClick()
        runCurrent()
        val rows = section.model.value.rows
        assertEquals(core.addressOf(admin), rows.info(ConstellationMembersSection.Keys.INVITE_ADDRESS).value)
        assertEquals(admin.hex, rows.info(ConstellationMembersSection.Keys.INVITE_NODE).value)
        assertEquals(CONSTELLATION, rows.info(ConstellationMembersSection.Keys.INVITE_CONSTELLATION).value)
        val qr = assertIs<SettingsRow.Qr>(rows.single { it.key == ConstellationMembersSection.Keys.INVITE_QR })
        assertTrue(qr.size >= MIN_QR_SIZE)
        assertTrue((0 until qr.size).any { row -> (0 until qr.size).any { col -> qr.isDark(row, col) } })
        assertNull(rows.linkOrNull(ConstellationMembersSection.Keys.INVITE), "the invite replaces its button")
    }

    @Test
    fun adminTakesOnlyWhatReadsAsADeviceAndAdmitsItWithTheChosenRole() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin)))
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        val admit = section.admitAction()
        assertFalse(admit.enabledFor!!(drafts("not a device")))
        val joinerText = core.addressOf(joiner)
        assertTrue(admit.enabledFor!!(drafts(joinerText)))
        val field = assertIs<SettingsRow.Text>(section.model.value.rows.single { it.key == ConstellationMembersSection.Keys.JOINER })
        assertEquals("Not a device address or node ID", field.problem!!("garbage"))
        assertNull(field.problem!!(joiner.hex))

        assertIs<SettingsRow.Choice>(section.model.value.rows.single { it.key == ConstellationMembersSection.Keys.ROLE })
            .onSelect(MemberRole.PHONE.name)
        runCurrent()
        section.admitAction().run(drafts(joinerText, name = "  pixel  "))
        runCurrent()

        assertEquals(listOf(Admitted(joiner, "pixel", MemberRole.PHONE)), core.admitted)
        val rows = section.model.value.rows
        assertEquals("pixel", rows.info(ConstellationMembersSection.Keys.MEMBER + joiner.hex).title)
        assertNotNull(rows.linkOrNull(ConstellationMembersSection.Keys.REVOKE + joiner.hex))
        assertEquals(SettingsTone.Positive, rows.note(ConstellationMembersSection.Keys.STATUS).status.tone)
        assertEquals("Admitted pixel", rows.note(ConstellationMembersSection.Keys.STATUS).status.text)
    }

    @Test
    fun aRevokedDeviceIsMarkedAndCannotBeRevokedAgain() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")))
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        val revoke = section.model.value.rows.link(ConstellationMembersSection.Keys.REVOKE + desktop.hex)
        assertEquals("Revoke laptop?", revoke.confirm!!.title)
        revoke.onClick()
        runCurrent()

        assertEquals(listOf(desktop), core.revoked)
        val rows = section.model.value.rows
        val row = rows.info(ConstellationMembersSection.Keys.MEMBER + desktop.hex)
        assertEquals("Revoked", row.supporting)
        assertEquals(SettingsTone.Warning, row.tone)
        assertNull(rows.linkOrNull(ConstellationMembersSection.Keys.REVOKE + desktop.hex))
        assertEquals("Revoked laptop", rows.note(ConstellationMembersSection.Keys.STATUS).status.text)
    }

    @Test
    fun theLastAdminIsNeverOfferedForRevokeAndAFailedChangeSaysSo() = runTest {
        val other = CoreNodeId("d".repeat(HEX))
        val roster = ConstellationRoster(CONSTELLATION, admin, listOf(adminRow(admin), adminRow(other).copy(name = "other")))
        assertTrue(roster.canRevoke(roster.members[1]), "a second admin may be revoked")
        assertFalse(roster.copy(members = listOf(adminRow(admin))).canRevoke(adminRow(admin)))
        assertFalse(roster.copy(self = desktop).canRevoke(roster.members[1]), "only an admin revokes")

        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")), failing = true)
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        section.model.value.rows.link(ConstellationMembersSection.Keys.REVOKE + desktop.hex).onClick()
        runCurrent()
        val status = section.model.value.rows.note(ConstellationMembersSection.Keys.STATUS).status
        assertEquals(SettingsTone.Error, status.tone)
        assertEquals("Couldn't revoke the device. Try again.", status.text)
        assertEquals(MemberState.ACTIVE, core.view.value!!.members.single { it.id == desktop }.state)
    }

    private fun drafts(joiner: String, name: String = "") = SettingsDrafts(
        mapOf(ConstellationMembersSection.Keys.JOINER to joiner, ConstellationMembersSection.Keys.NAME to name),
    )

    private fun ConstellationMembersSection.admitAction() =
        assertIs<SettingsRow.Actions>(model.value.rows.single { it.key == ConstellationMembersSection.Keys.ADMIT }).actions.single()

    private fun List<SettingsRow>.info(key: String) = assertIs<SettingsRow.Info>(single { it.key == key })

    private fun List<SettingsRow>.note(key: String) = assertIs<SettingsRow.Note>(single { it.key == key })

    private fun List<SettingsRow>.link(key: String) = assertNotNull(linkOrNull(key), "no row $key in ${map { it.key }}")

    private fun List<SettingsRow>.linkOrNull(key: String) = firstOrNull { it.key == key } as SettingsRow.Link?

    private fun adminRow(id: CoreNodeId) = ConstellationMember(id, "home", MemberState.ACTIVE, setOf("admin.full", "store"))

    private fun member(id: CoreNodeId, name: String) = ConstellationMember(id, name, MemberState.ACTIVE, setOf("store", "node.execute"))

    private data class Admitted(val id: CoreNodeId, val name: String?, val role: MemberRole)

    /**
     * The core as the section sees it: admitting adds an active member and revoking marks one
     * revoked, as the core's evaluated view would; [failing] refuses every change.
     */
    private class FakeCore(
        private val self: CoreNodeId,
        members: List<ConstellationMember>,
        ready: Boolean = true,
        private val failing: Boolean = false,
    ) : ConstellationMembership {
        val view = MutableStateFlow(ConstellationRoster(CONSTELLATION, self, members).takeIf { ready })
        private val pending = ConstellationRoster(CONSTELLATION, self, members)
        val admitted = mutableListOf<Admitted>()
        val revoked = mutableListOf<CoreNodeId>()

        fun ready() {
            view.value = pending
        }

        fun addressOf(id: CoreNodeId) = "baken-peer:v1:${id.hex}@127.0.0.1:4000"

        override val roster: Flow<ConstellationRoster> get() = view.filterNotNull()

        override suspend fun invite() = Result.success(ConstellationInvite(self, addressOf(self), CONSTELLATION))

        override fun readJoiner(text: String): CoreNodeId? {
            val trimmed = text.trim()
            val hex = trimmed.removePrefix("baken-peer:v1:").substringBefore('@')
            return CoreNodeId(hex).takeIf { hex.length == HEX && hex.all { it in "0123456789abcdef" } }
        }

        override suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole): Result<Unit> = change {
            admitted += Admitted(joiner, name, role)
            it + ConstellationMember(joiner, name, MemberState.ACTIVE, setOf("store"))
        }

        override suspend fun revoke(member: CoreNodeId): Result<Unit> = change { members ->
            revoked += member
            members.map { if (it.id == member) it.copy(state = MemberState.REVOKED, capabilities = emptySet()) else it }
        }

        private fun change(apply: (List<ConstellationMember>) -> List<ConstellationMember>): Result<Unit> {
            if (failing) return Result.failure(IllegalStateException("refused"))
            val current = view.value!!
            view.value = current.copy(members = apply(current.members))
            return Result.success(Unit)
        }
    }

    private companion object {
        const val HEX = 64
        const val MIN_QR_SIZE = 21
        const val CONSTELLATION = "c0ffee"
    }
}
