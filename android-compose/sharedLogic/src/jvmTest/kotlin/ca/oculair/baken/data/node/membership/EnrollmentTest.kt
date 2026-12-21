package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EnrollmentTest {
    @Test
    fun pairOnceResumeOnce() = runTest {
        val trial = EnrollmentTrial()
        assertEquals(EnrollmentResult.CONSENT_REQUIRED, trial.resume(consent = null))
        trial.answer = null
        assertEquals(EnrollmentResult.PENDING, trial.resume())
        assertNull(trial.saved)
        trial.answer = "ACTIVE"
        trial.routeAvailable = false
        assertEquals(EnrollmentResult.PENDING, trial.resume())
        assertEquals(MemberState.ACTIVE, trial.saved?.state)
        assertNull(trial.route)
        trial.routeAvailable = true
        repeat(2) { assertEquals(EnrollmentResult.ACTIVE, trial.resume()) }
        assertEquals(1, trial.adds)
        assertEquals(1, trial.installs)
        assertEquals(1, trial.writes)
        trial.answer = "REVOKED"
        assertEquals(EnrollmentResult.RETIRED, trial.resume())
        assertNull(trial.route)
        trial.answer = "ACTIVE"
        assertEquals(EnrollmentResult.RETIRED, trial.resume())
        assertEquals(1, trial.adds)
        assertNull(trial.route)
    }

    @Test
    fun aLostResponseReusesTheOwnersAdd() = runTest {
        val trial = EnrollmentTrial()
        trial.current = false
        assertEquals(EnrollmentResult.PENDING, trial.resume())
        assertNull(trial.saved)
        assertNull(trial.route)
        assertEquals(1, trial.adds)
        trial.current = true
        assertEquals(EnrollmentResult.ACTIVE, trial.resume())
        assertEquals(1, trial.adds)
        assertEquals(1, trial.installs)
    }

    @Test
    fun allFrozenVectors() = runTest {
        val cases = enrollment.getValue("cases").jsonArray
        assertTrue(cases.size >= 19)
        for (element in cases) {
            val case = element.jsonObject
            val name = case.text("name")
            val trial = EnrollmentTrial(case)
            val result = trial.resume()
            assertEquals(case.text("result"), result.name, name)
            assertEquals(case.getValue("requests").jsonPrimitive.int, trial.requests.size, name)
            assertEquals(result == EnrollmentResult.ACTIVE, trial.route != null, name)
            if (result !in setOf(EnrollmentResult.ACTIVE, EnrollmentResult.RETIRED)) assertNull(trial.saved, name)
        }
    }

    @Test
    fun changedPinsCannotCreateASecondMember() = runTest {
        val trial = EnrollmentTrial()
        assertEquals(EnrollmentResult.ACTIVE, trial.resume())
        val original = checkNotNull(trial.saved)
        val consent = original.key.consent
        assertEquals(EnrollmentResult.CONFLICT, trial.resume(consent.copy(genesis = OTHER)))
        assertEquals(EnrollmentResult.CONFLICT, trial.resume(consent.copy(role = MemberRole.PHONE)))
        assertEquals(EnrollmentResult.CONFLICT, trial.resume(consent.copy(endpoint = TransportPeerId(OTHER))))
        trial.saved = original.copy(key = original.key.copy(core = CoreNodeId(OTHER)))
        assertEquals(EnrollmentResult.CONFLICT, trial.resume())
        assertEquals(1, trial.requests.size)
    }
}

class ConnectBudgetTest {
    @Test
    fun constantHandshake() = runTest {
        suspend fun trace(size: Int): List<Pair<AdmissionKey, String?>> {
            val trial = EnrollmentTrial(agentCount = size)
            repeat(2) { assertEquals(EnrollmentResult.ACTIVE, trial.resume()) }
            assertEquals(listOf(null, trial.saved?.cursor), trial.requests.map { it.second })
            return trial.requests
        }
        assertEquals(trace(1), trace(10_000))
    }
}

private val OTHER = "ab".repeat(32)
private val enrollment = fixture("node/pairing-enrollment-v1.json")
private val proofs = fixture("node.info/core-binding-vectors-v1.json").getValue("cases").jsonArray
    .associate { it.jsonObject.text("name") to it.jsonObject }

private fun fixture(name: String): JsonObject = generateSequence(File(".").absoluteFile) { it.parentFile }
    .map { it.resolve("docs/reference/contracts/$name") }.first(File::isFile)
    .readText().let { Json.parseToJsonElement(it).jsonObject }

private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content

/** Durable slot and selected owner, retained while each attempt constructs a new coordinator. */
private class EnrollmentTrial(case: JsonObject = JsonObject(emptyMap()), private val agentCount: Int = 1) : EnrollmentPort,
    ConstellationMembership {
    private val input = JsonObject(enrollment.getValue("accepted").jsonObject + case)
    private val proof = proofs.getValue(input.text("proof"))
    private val session = EnrollmentSession(
        endpoint = TransportPeerId(proof.text("session_endpoint_id")),
        info = NodeInfo(coreBinding = Json.decodeFromJsonElement(proof.getValue("core_binding"))),
        version = input.getValue("version").jsonPrimitive.intOrNull,
        native = enabled(input["native"]),
        participating = enabled(input["participating"]),
        unrestricted = enabled(input["unrestricted"]),
        agentScoped = "scope" in input,
    )
    private val receipt = input.getValue("role").jsonPrimitive.contentOrNull?.let {
        EnrollmentConsent(input.text("genesis"), session.endpoint, MemberRole.valueOf(it))
    }
    private val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
    val requests = mutableListOf<Pair<AdmissionKey, String?>>()
    var answer = if ("answer" in input) input.getValue("answer").jsonPrimitive.contentOrNull else "ACTIVE"
    private val admitted = mutableSetOf<AdmissionKey>()
    var current = enabled(input["current"])
    var routeAvailable = true
    var saved: EnrollmentRecord? = null
    var route: AdmissionKey? = null
    var installs = 0
    var writes = 0
    var adds = 0

    private fun enabled(value: JsonElement?) = value?.jsonPrimitive?.boolean ?: true

    suspend fun resume(consent: EnrollmentConsent? = receipt) = PairingEnrollment(verifier, this).resume(session, consent)

    override suspend fun previous() = saved

    override suspend fun ensure(key: AdmissionKey, cursor: String?): EnrollmentRecord? {
        requests += key to cursor
        val response = answer ?: return null
        val verified = EnrollmentRecord(key, input.text("cursor"), MemberState.ACTIVE)
        return when (response) {
            "differentGenesis" -> verified.copy(key = key.copy(consent = key.consent.copy(genesis = OTHER)))
            "differentKey" -> verified.copy(key = key.copy(core = CoreNodeId(OTHER)))
            "differentRole" -> verified.copy(key = key.copy(consent = key.consent.copy(role = MemberRole.READ_ONLY)))
            "ACTIVE" -> verified.also { if (admitted.add(key)) admit(key.core, null, key.consent.role).getOrThrow() }
            else -> verified.copy(state = MemberState.valueOf(response))
        }
    }

    override suspend fun commit(previous: EnrollmentRecord?, verified: EnrollmentRecord): Boolean {
        if (previous != saved || !current) return false
        if (saved != verified) writes++
        saved = verified
        if (verified.state != MemberState.ACTIVE) route = null
        return true
    }

    override suspend fun routeIfCurrent(active: EnrollmentRecord): Boolean {
        check(saved == active && active.state == MemberState.ACTIVE)
        if (!routeAvailable) return false
        if (route != active.key) installs++
        route = active.key
        return true
    }

    override val roster get() = error("enumerated roster with $agentCount agents")
    override suspend fun invite() = error("unexpected new invite")
    override fun readJoiner(text: String) = error("unverified identity")
    override suspend fun revoke(member: CoreNodeId) = error("unexpected revoke")
    override suspend fun admit(joiner: CoreNodeId, name: String?, role: MemberRole): Result<Unit> {
        adds++
        return Result.success(Unit)
    }
}
