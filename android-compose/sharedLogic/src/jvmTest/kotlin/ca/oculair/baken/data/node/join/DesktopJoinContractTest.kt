package ca.oculair.baken.data.node.join

import ca.oculair.baken.data.node.core.enrollment.DesktopReceipt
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
        assertNotEquals(joined.claim.binding, wrong.claim.binding)
        assertEquals(EnrollmentResult.INVALID_PROOF, wrong.result)
        val retired = cases.getValue("retirement")
        assertEquals(EnrollmentResult.RETIRED, retired.result)
        assertEquals(true, retired.receipt.retired)
    }

    @Test
    fun readinessExamples() {
        assertEquals(DesktopReadiness.entries.toList(), roundTrip<List<DesktopReadiness>>("readiness"))
    }
}
