package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.membership.MemberRowKeys as Keys
import ca.oculair.baken.data.settings.SettingsDrafts
import ca.oculair.baken.data.settings.SettingsRow
import ca.oculair.baken.data.settings.SettingsTone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class ConstellationMembersSectionTest {
    private val admin = CoreNodeId("a".repeat(HEX))
    private val desktop = CoreNodeId("b".repeat(HEX))
    private val joiner = CoreNodeId("c".repeat(HEX))

    @Test
    fun theRosterIsObservedOnlyWhileTheSectionIsVisible() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin)))
        val section = ConstellationMembersSection(core, backgroundScope)
        runCurrent()
        assertEquals(0, core.view.subscriptionCount.value)

        val observer = section.model.launchIn(backgroundScope)
        runCurrent()
        assertEquals(1, core.view.subscriptionCount.value)
        assertTrue(section.hasRow(Keys.INVITE))

        observer.cancel()
        runCurrent()
        assertEquals(0, core.view.subscriptionCount.value)
        assertEquals(listOf(Keys.LOADING), section.model.value.rows.map { it.key })
    }

    @Test
    fun theSectionWaitsForTheCoresViewThenListsEveryMember() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")), ready = false)
        val section = observeSection(core)
        runCurrent()
        assertEquals(listOf(Keys.LOADING), section.model.value.rows.map { it.key })

        core.ready()
        runCurrent()
        val self = section.row<SettingsRow.Info>(Keys.MEMBER + admin.hex)
        assertEquals("home (this device)", self.title)
        assertEquals("Admin · Online", self.supporting)
        assertEquals("laptop", section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex).title)
        assertFalse(section.hasRow(Keys.REVOKE + admin.hex), "an admin never revokes itself")
        assertTrue(section.row<SettingsRow.Link>(Keys.REVOKE + desktop.hex).destructive)
        section.row<SettingsRow.Link>(Keys.INVITE)
        section.row<SettingsRow.Text>(Keys.JOINER)
    }

    @Test
    fun aDeviceThatIsNoAdminSeesTheRosterAndNothingToChange() = runTest {
        val core = FakeCore(desktop, listOf(adminRow(admin), member(desktop, "laptop")))
        val section = observeSection(core)
        runCurrent()
        val keys = section.model.value.rows.map { it.key }
        assertEquals(listOf(Keys.MEMBER + admin.hex, Keys.MEMBER + desktop.hex, Keys.NOT_ADMIN), keys)
    }

    @Test
    fun theInviteShowsTheAddressLineItsCodeAndTheIds() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin)))
        val section = observeSection(core)
        runCurrent()
        section.row<SettingsRow.Link>(Keys.INVITE).onClick()
        runCurrent()
        assertEquals(core.addressOf(admin), section.row<SettingsRow.Info>(Keys.INVITE_ADDRESS).value)
        assertEquals(admin.hex, section.row<SettingsRow.Info>(Keys.INVITE_NODE).value)
        assertEquals(CONSTELLATION, section.row<SettingsRow.Info>(Keys.INVITE_CONSTELLATION).value)
        val qr = section.row<SettingsRow.Qr>(Keys.INVITE_QR)
        assertTrue(qr.size >= MIN_QR_SIZE)
        assertTrue((0 until qr.size).any { row -> (0 until qr.size).any { col -> qr.isDark(row, col) } })
        assertFalse(section.hasRow(Keys.INVITE), "the invite replaces its button")
    }

    @Test
    fun adminTakesOnlyWhatReadsAsADeviceAndAdmitsItWithTheChosenRole() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin)))
        val section = observeSection(core)
        runCurrent()
        val admit = section.admitAction()
        assertFalse(admit.enabledFor!!(drafts(Keys.JOINER to "not a device")))
        val joinerText = core.addressOf(joiner)
        assertTrue(admit.enabledFor!!(drafts(Keys.JOINER to joinerText)))
        val field = section.row<SettingsRow.Text>(Keys.JOINER)
        assertEquals("Not a device address or node ID", field.problem!!("garbage"))
        assertNull(field.problem!!(joiner.hex))

        section.row<SettingsRow.Choice>(Keys.ROLE).onSelect(MemberRole.PHONE.name)
        runCurrent()
        section.admitAction().run(drafts(Keys.JOINER to joinerText, Keys.NAME to "  pixel  "))
        runCurrent()

        assertEquals(listOf(Admitted(joiner, "pixel", MemberRole.PHONE)), core.admitted)
        assertEquals("pixel", section.row<SettingsRow.Info>(Keys.MEMBER + joiner.hex).title)
        section.row<SettingsRow.Link>(Keys.REVOKE + joiner.hex)
        val status = section.row<SettingsRow.Note>(Keys.STATUS).status
        assertEquals(SettingsTone.Positive, status.tone)
        assertEquals("Admitted pixel", status.text)
    }

    @Test
    fun aRevokedDeviceIsMarkedAndCannotBeRevokedAgain() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")))
        val section = observeSection(core)
        runCurrent()
        val revoke = section.row<SettingsRow.Link>(Keys.REVOKE + desktop.hex)
        assertEquals("Revoke laptop?", revoke.confirm!!.title)
        revoke.onClick()
        runCurrent()

        assertEquals(listOf(desktop), core.revoked)
        val row = section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex)
        assertEquals("Revoked", row.supporting)
        assertEquals(SettingsTone.Warning, row.tone)
        assertFalse(section.hasRow(Keys.REVOKE + desktop.hex))
        assertEquals("Revoked laptop", section.row<SettingsRow.Note>(Keys.STATUS).status.text)
    }

    @Test
    fun theLastAdminIsNeverOfferedForRevokeAndAFailedChangeSaysSo() = runTest {
        val other = CoreNodeId("d".repeat(HEX))
        val roster = ConstellationRoster(CONSTELLATION, admin, listOf(adminRow(admin), adminRow(other).copy(name = "other")))
        assertTrue(roster.canRevoke(roster.members[1]), "a second admin may be revoked")
        assertFalse(roster.copy(members = listOf(adminRow(admin))).canRevoke(adminRow(admin)))
        assertFalse(roster.copy(self = desktop).canRevoke(roster.members[1]), "only an admin revokes")

        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop")), failing = true)
        val section = observeSection(core)
        runCurrent()
        section.row<SettingsRow.Link>(Keys.REVOKE + desktop.hex).onClick()
        runCurrent()
        val status = section.row<SettingsRow.Note>(Keys.STATUS).status
        assertEquals(SettingsTone.Error, status.tone)
        assertEquals("Couldn't revoke the device. Try again.", status.text)
        assertEquals(MemberState.ACTIVE, core.view.value!!.members.single { it.id == desktop }.state)
    }

    @Test
    fun eachMemberRowSaysWhetherItIsOnlineWhenItWasLastSeenOrNothing() = runTest {
        val phone = CoreNodeId("d".repeat(HEX))
        val revoked = CoreNodeId("e".repeat(HEX))
        val members = listOf(
            adminRow(admin),
            member(desktop, "laptop").copy(presence = MemberPresence.LastSeen(NOW - 3.hours)),
            member(joiner, "tablet").copy(presence = MemberPresence.LastSeen(NOW - 20.seconds)),
            member(phone, "phone"),
            member(revoked, "old").copy(state = MemberState.REVOKED, presence = MemberPresence.Unknown),
        )
        val section = ConstellationMembersSection(FakeCore(admin, members), backgroundScope) { NOW }
        section.model.launchIn(backgroundScope)
        runCurrent()

        assertEquals("Admin · Online", section.row<SettingsRow.Info>(Keys.MEMBER + admin.hex).supporting)
        assertEquals("Runs agents · Last seen 3h ago", section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex).supporting)
        assertEquals("Runs agents · Last seen just now", section.row<SettingsRow.Info>(Keys.MEMBER + joiner.hex).supporting)
        assertEquals(
            "Runs agents · Not seen since this device started",
            section.row<SettingsRow.Info>(Keys.MEMBER + phone.hex).supporting,
            "unknown is never offline",
        )
        assertEquals("Revoked", section.row<SettingsRow.Info>(Keys.MEMBER + revoked.hex).supporting)
        assertEquals(SettingsTone.Normal, section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex).tone, "offline is no warning")
    }

    @Test
    fun aPeerGoingOfflineUpdatesItsRowFromTheCoresView() = runTest {
        val core = FakeCore(admin, listOf(adminRow(admin), member(desktop, "laptop").copy(presence = MemberPresence.Online)))
        val section = ConstellationMembersSection(core, backgroundScope) { NOW }
        section.model.launchIn(backgroundScope)
        runCurrent()
        assertEquals("Runs agents · Online", section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex).supporting)

        core.presence(desktop, MemberPresence.LastSeen(NOW - 5.minutes))
        runCurrent()
        assertEquals("Runs agents · Last seen 5m ago", section.row<SettingsRow.Info>(Keys.MEMBER + desktop.hex).supporting)
    }

    private fun TestScope.observeSection(core: FakeCore) =
        ConstellationMembersSection(core, backgroundScope).also { it.model.launchIn(backgroundScope) }

    /** The drafts the form holds, field key to text. */
    private fun drafts(vararg entries: Pair<String, String>) = SettingsDrafts(mapOf(*entries))

    private fun ConstellationMembersSection.admitAction() = row<SettingsRow.Actions>(Keys.ADMIT).actions.single()

    /** The section's row keyed [key] now, which must be a [T]. */
    private inline fun <reified T : SettingsRow> ConstellationMembersSection.row(key: String): T =
        assertIs<T>(model.value.rows.singleOrNull { it.key == key }, "no row $key in ${model.value.rows.map { it.key }}")

    private fun ConstellationMembersSection.hasRow(key: String) = model.value.rows.any { it.key == key }

    private fun adminRow(id: CoreNodeId) =
        ConstellationMember(id, "home", MemberState.ACTIVE, setOf("admin.full", "store"), MemberPresence.Online)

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

        /** The core's presence view changed for [id]. */
        fun presence(id: CoreNodeId, presence: MemberPresence) {
            val current = view.value!!
            view.value = current.copy(members = current.members.map { if (it.id == id) it.copy(presence = presence) else it })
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
        val NOW = Instant.fromEpochMilliseconds(1_800_000_000_000)
    }
}
