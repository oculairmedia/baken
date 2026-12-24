package ca.oculair.baken.data.node.join

import ca.oculair.baken.data.node.core.enrollment.DesktopReceipt
import ca.oculair.baken.data.node.core.enrollment.DesktopSessionEpoch
import ca.oculair.baken.data.node.membership.EnrollmentResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class DesktopJoinContractTest {
    @Serializable
    private data class Example(
        val claim: DesktopClaim,
        val result: EnrollmentResult,
        val receipt: DesktopReceipt,
        val bootstrap: DesktopBootstrap? = null,
        val ack: DesktopAck? = null,
        val confirmation: DesktopAck? = null,
    )

    private inline fun <reified T> roundTrip(name: String): T {
        val resource = checkNotNull(javaClass.getResource("/contracts/desktop.join/$name.json"))
        val text = resource.readText()
        val decoded = Json.decodeFromString<T>(text)
        assertEquals(Json.parseToJsonElement(text), Json.parseToJsonElement(Json.encodeToString(decoded)))
        return decoded
    }

    @Test
    fun admissionExamples() {
        val cases = roundTrip<Map<String, Example>>("admission")
        val joined = cases.getValue("join")
        val resumed = cases.getValue("resume")
        assertEquals(EnrollmentResult.ACTIVE, joined.result)
        assertEquals(joined.result, resumed.result)
        assertEquals(joined.receipt, resumed.receipt)
        assertEquals(checkNotNull(joined.receipt.add).id, resumed.claim.cursor)
        assertEquals(EnrollmentResult.CONFLICT, cases.getValue("replay").result)
        val wrong = cases.getValue("wrongSigner")
        assertNotEquals(joined.claim.peer.binding, wrong.claim.peer.binding)
        assertEquals(EnrollmentResult.INVALID_PROOF, wrong.result)
        val retired = cases.getValue("retirement")
        assertEquals(EnrollmentResult.RETIRED, retired.result)
        assertEquals(true, retired.receipt.retired)
    }

    @Test
    fun freshSessionAndDurableAcknowledgement() {
        val cases = roundTrip<Map<String, Example>>("admission")
        assertNotEquals(cases.getValue("join").claim.session, cases.getValue("resume").claim.session)
        for (name in listOf("join", "resume")) {
            val example = cases.getValue(name)
            val bootstrap = checkNotNull(example.bootstrap)
            val ack = checkNotNull(example.ack)
            assertEquals(example.claim.session, bootstrap.session)
            assertEquals(bootstrap.session, ack.session)
            assertEquals(example.claim.genesis, bootstrap.chain.first().id)
            assertEquals(bootstrap.add, ack.add)
            assertEquals(example.confirmation, ack)
        }
    }

    @Test
    fun withdrawnEpochCannotPublishOrAdmit() {
        val epoch = DesktopSessionEpoch()
        assertEquals(true, epoch.admit { true })
        epoch.end()
        epoch.end()
        assertEquals(true, epoch.ended.value)
        assertEquals(null, epoch.admit<Unit> { error("withdrawn") })
    }

    @Test
    fun readinessExamples() {
        assertEquals(DesktopReadiness.entries.toList(), roundTrip<List<DesktopReadiness>>("readiness"))
    }
}
