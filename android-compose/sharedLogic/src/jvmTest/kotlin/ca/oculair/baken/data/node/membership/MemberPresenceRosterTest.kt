package ca.oculair.baken.data.node.membership

import ca.oculair.baken.core.ffi.Member
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.PeerPresence
import ca.oculair.baken.data.node.core.CoreNodeId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * presence-v1 PR-8 to PR-10 against the shared fixture `presence/presence-v1.json`: the core's
 * membership and presence views become each member's [MemberPresence] (online, last seen, unknown),
 * and the members section's label for it.
 */
class MemberPresenceRosterTest {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "docs/reference/contracts/presence/presence-v1.json") }
        .first { it.isFile }
        .readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val ids = fixture.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun theRosterCarriesEachMembersPresenceAsTheFixtureSays() {
        val cases = fixture.getValue("roster").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val name = case.text("name")
            val self = CoreNodeId(ids.getValue(case.text("self")))
            val now = Instant.fromEpochMilliseconds(case.getValue("now_ms").jsonPrimitive.long)
            val roster = membership(case).toRoster(self, presence(case))
            val expected = case.getValue("expect").jsonObject
            assertEquals(expected.keys.map(ids::getValue).toSet(), roster.members.map { it.id.hex }.toSet(), name)
            for ((alias, want) in expected) {
                val member = roster.members.single { it.id.hex == ids.getValue(alias) }
                val spec = want.jsonObject
                assertEquals(spec.presence(), member.presence, "$name: $alias")
                val label = spec.getValue("label").takeUnless { it is JsonNull }?.jsonPrimitive?.content
                val shown = presenceLabel(member.presence, now).takeIf { member.state == MemberState.ACTIVE }
                assertEquals(label, shown, "$name: $alias label")
            }
        }
    }

    @Test
    fun withoutAPresenceViewOnlyThisNodeIsOnline() {
        val self = CoreNodeId(ids.getValue("A"))
        val other = ids.getValue("B")
        val view = MembershipView("c0ffee", null, false, emptyList(), listOf(active(self.hex), active(other)))
        val roster = view.toRoster(self)
        assertEquals(MemberPresence.Online, roster.members.single { it.id == self }.presence)
        assertEquals(MemberPresence.Unknown, roster.members.single { it.id.hex == other }.presence)
    }

    private fun membership(case: JsonObject): MembershipView {
        val members = case.getValue("members").jsonObject.map { (alias, state) ->
            val status = MemberStatus.valueOf(state.jsonPrimitive.content.uppercase())
            Member(ids.getValue(alias), status, null, alias, if (status == MemberStatus.ACTIVE) listOf("store") else emptyList())
        }
        return MembershipView("c0ffee", null, false, emptyList(), members.sortedBy { it.nodeId })
    }

    private fun presence(case: JsonObject): List<PeerPresence> = case.getValue("presence").jsonArray.map { row ->
        val peer = row.jsonObject
        PeerPresence(
            ids.getValue(peer.text("peer")),
            peer.getValue("online").jsonPrimitive.content.toBooleanStrict(),
            peer.getValue("last_seen_ms").jsonPrimitive.long.toULong(),
        )
    }

    private fun JsonObject.presence(): MemberPresence = when (val kind = text("kind")) {
        "online" -> MemberPresence.Online
        "unknown" -> MemberPresence.Unknown
        "last_seen" -> MemberPresence.LastSeen(Instant.fromEpochMilliseconds(getValue("at_ms").jsonPrimitive.long))
        else -> error("unknown kind $kind")
    }

    private fun active(id: String) = Member(id, MemberStatus.ACTIVE, null, null, listOf("store"))

    private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content
}
