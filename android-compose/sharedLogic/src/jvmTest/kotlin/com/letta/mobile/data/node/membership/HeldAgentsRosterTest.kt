package com.letta.mobile.data.node.membership

import com.letta.mobile.core.ffi.CatalogHolding
import com.letta.mobile.core.ffi.Member
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.MembershipView
import com.letta.mobile.data.node.core.CoreNodeId
import com.letta.mobile.data.node.membership.MemberRowKeys as Keys
import com.letta.mobile.data.settings.SettingsRow
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * held-agents-v1 HA-11 and HA-12 against the shared fixture `held-agents/held-agents-v1.json`: the
 * core's held-agents view becomes each member's held agents, ordered by name then id, and the row
 * the members section shows for them; moving one agent moves its row.
 */
class HeldAgentsRosterTest {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "docs/reference/contracts/held-agents/held-agents-v1.json") }
        .first { it.isFile }
        .readText()
        .let { Json.parseToJsonElement(it).jsonObject }
    private val ids = fixture.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun eachMemberHoldsTheAgentsTheFixtureNamesAndShowsTheirRow() {
        val cases = fixture.getValue("roster").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val name = case.text("name")
            val roster = roster(case.getValue("members").jsonArray, case.getValue("holdings").jsonArray)
            for ((alias, want) in case.getValue("expect").jsonObject) {
                val spec = want.jsonObject
                val member = roster.members.single { it.id.hex == ids.getValue(alias) }
                assertEquals(spec.strings("agents"), member.held.map { it.id }, "$name: $alias agents")
                val row = heldRow(member)
                val title = spec.getValue("title").takeUnless { it is JsonNull }?.jsonPrimitive?.content
                assertEquals(title, row?.title, "$name: $alias title")
                val shown = row?.let { it.chips.take(it.visible).map { chip -> chip.label } }.orEmpty()
                assertEquals(spec.strings("shown"), shown, "$name: $alias shown")
                assertEquals(spec.getValue("more").jsonPrimitive.int, row?.folded ?: 0, "$name: $alias folded")
            }
        }
    }

    @Test
    fun movingOneAgentMovesItsRowToTheNewHolder() {
        val move = fixture.getValue("move").jsonObject
        val members = move.getValue("members").jsonArray
        for ((holdings, expect) in listOf("before" to "expect_before", "after" to "expect_after")) {
            val roster = roster(members, move.getValue(holdings).jsonArray)
            for ((alias, agents) in move.getValue(expect).jsonObject) {
                val member = roster.members.single { it.id.hex == ids.getValue(alias) }
                assertEquals(agents.jsonArray.map { it.jsonPrimitive.content }, member.held.map { it.id }, "$holdings: $alias")
            }
        }
    }

    @Test
    fun eachChipTargetsItsAgentAndIsKeyedByMemberAndAgent() {
        val member = ConstellationMember(
            CoreNodeId(ids.getValue("A")),
            "studio",
            MemberState.ACTIVE,
            setOf("store"),
            held = listOf(HeldAgent("agent-1", "Ada")),
        )
        val row: SettingsRow.Chips = heldRow(member) ?: error("a row")
        assertEquals(Keys.HELD + member.id.hex, row.key)
        val chip = row.chips.single()
        assertEquals("agent-1", chip.target)
        assertEquals(Keys.HELD_AGENT + member.id.hex + "-agent-1", chip.key)
        assertNull(heldRow(member.copy(held = emptyList())))
    }

    private fun roster(members: JsonArray, holdings: JsonArray): ConstellationRoster {
        val self = ids.getValue(members.first().jsonPrimitive.content)
        val view = MembershipView(
            "c0ffee",
            null,
            false,
            emptyList(),
            members.map { Member(ids.getValue(it.jsonPrimitive.content), MemberStatus.ACTIVE, null, null, listOf("store")) },
        )
        return view.toRoster(CoreNodeId(self)).withHeld(holdings.map { it.jsonObject.holding() }.toHoldings())
    }

    private fun JsonObject.holding(): CatalogHolding {
        val holder = getValue("holder").takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val epoch = getValue("epoch_n").takeUnless { it is JsonNull }?.jsonPrimitive?.long
        return CatalogHolding(text("agent_id"), text("name"), holder?.let(ids::getValue), epoch?.toULong())
    }

    private fun JsonObject.strings(field: String) = getValue(field).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content
}
