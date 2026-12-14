package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.membership.CoreConstellationMembership
import com.letta.mobile.data.node.membership.MemberRole
import com.letta.mobile.data.node.membership.MemberState
import com.letta.mobile.core.ffi.AddMemberRequest
import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.GrantRequest
import com.letta.mobile.core.ffi.InProcessNetwork
import com.letta.mobile.core.ffi.MemberPreset
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.MembershipView
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.RevokeRequest
import com.letta.mobile.core.ffi.RotateRequest
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.core.ffi.SignedMembershipOp
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.core.ffi.signAddMemberOp
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.core.ffi.signGrant
import com.letta.mobile.core.ffi.signRevoke
import com.letta.mobile.core.ffi.signRotate
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.IrohNodeIdentity
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.model.AgentId
import java.io.File
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

private const val CATALOG_ROOT_BYTES = 16
private val JOIN_TIMEOUT = 20.seconds

/** Exercises the real core through Kotlin using the same membership vectors the Rust suites consume. */
class BakenCoreMembershipContractTest {
    @TempDir
    lateinit var directory: Path

    private val vectors by lazy { fixture("membership-ops-v1.json") }
    private val keys by lazy { vectors.objects("keys").associateBy { it.text("name") } }
    private val operations by lazy { vectors.objects("vectors").associateBy { it.text("name") } }
    private val bootstrapCase by lazy {
        fixture("membership-eval-v1.json").objects("cases").single { it.text("name") == "genesis_and_phone" }
    }
    private val constellation by lazy { vectors.text("constellation") }
    private val contracts: File by lazy {
        generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "scripts/ci/check-wire-contracts.py").isFile }
            .resolve("docs/reference/contracts")
    }

    @BeforeTest
    fun requireLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi with the ffi-release profile")
    }

    @AfterTest
    fun removeStoppedNodeDirectories(): Unit = runBlocking {
        // The Rust runtime finishes shutdown in the background. Windows can hold its files
        // briefly after stop() and close(), so wait for release before @TempDir deletes the root.
        val root = directory.toFile()
        val released = withTimeoutOrNull(5.seconds) {
            while (root.listFiles().orEmpty().any { !it.deleteRecursively() }) {
                delay(50.milliseconds)
            }
            true
        }
        assertTrue(released == true, "the stopped core still holds its test store")
    }

    @Test
    fun bothIrohLibrariesDeriveTheFixturePublicKeys() {
        for ((name, key) in keys) {
            val seed = key.text("seed").hexToByteArray()
            val expected = key.text("public")
            assertEquals(expected, IrohNodeIdentity.nodeIdHexFromSecretBytes(seed), "$name Kotlin Iroh public key")
            assertEquals(expected, nodeIdOfSecretKey(seed), "$name Rust core public key")
        }
    }

    @Test
    fun signingAndRosterMatchTheSharedFixtures() = runBlocking {
        val descriptors = bootstrapCase.objects("ops")
        val genesis = signGenesis(descriptors.single { it.text("kind") == "genesis" })
        val add = signAdd(descriptors.single { it.text("kind") == "add" }, genesis.opId)
        assertSignedVector(genesis, "genesis")
        assertSignedVector(add, "add")

        val membership = readMembership("bootstrap", listOf(genesis.envelope, add.envelope))
        val expected = bootstrapCase.getValue("expect").jsonObject
        assertEquals(genesis.opId, membership.constellation)
        assertEquals(listOf(add.opId), membership.heads)
        assertEquals(expected.text("label"), membership.label)
        assertEquals(expected.text("locked").toBooleanStrict(), membership.locked)
        assertEquals(expected.publicKeyMap("status"), membership.members.associate { it.nodeId to it.status.name.lowercase() })
        assertEquals(expected.publicKeyMap("names"), membership.members.associate { it.nodeId to it.name })
        val capabilities = expected.getValue("caps").jsonObject.entries.associate { (name, values) ->
            publicKey(name) to values.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }
        assertEquals(capabilities, membership.members.associate { it.nodeId to it.capabilities.toSet() })
        val admins = membership.members.filter { "admin.full" in it.capabilities }.map { it.nodeId }.toSet()
        assertEquals(expected.getValue("admins").jsonArray.map { publicKey(it.jsonPrimitive.content) }.toSet(), admins)
    }

    @Test
    fun invalidMembershipEnvelopesCannotChangeTheRoster() = runBlocking {
        val all = operations.values.map { it.text("envelope").hexToByteArray() }
        val baseline = readMembership("base", all)
        for (vector in vectors.objects("invalid")) {
            val name = vector.text("name")
            val ops = all + listOf(vector.text("envelope").hexToByteArray())
            when (val stage = vector.text("stage")) {
                "decode" -> assertFailsWith<CoreException.InvalidArgument>(name) {
                    readMembership(name, ops)
                }
                "insert" -> assertEquals(baseline, readMembership(name, ops), name)
                "authorize" -> {
                    // It joined the DAG with its complete ancestry, but cannot mutate the effective roster.
                    val actual = readMembership(name, ops)
                    assertNotEquals(baseline.heads, actual.heads, name)
                    assertEquals(baseline, actual.copy(heads = baseline.heads), name)
                }
                else -> error("Unexpected invalid fixture stage: $stage")
            }
        }
    }

    /**
     * The revoke, grant and rotate signers, called through the Kotlin bindings as ffi-v1's signer
     * fixture describes, reproduce the shared vectors exactly; a core holding the five ops
     * evaluates every one of them.
     */
    @Test
    fun theRevokeGrantAndRotateSignersReproduceTheSharedVectors() = runBlocking {
        val calls = read(contracts.resolve("ffi/ffi-v1-signers.json")).objects("calls").associateBy { it.text("signer") }
        val grant = calls.getValue("sign_grant")
        val grantRequest = grant.request()
        val signedGrant = signGrant(
            seed(grant.text("issuer")),
            GrantRequest(
                constellation = constellation,
                parents = grant.parents(),
                subject = publicKey(grantRequest.text("subject")),
                capsAdd = grantRequest.getValue("caps_add").texts(),
                capsRemove = grantRequest.getValue("caps_remove").texts(),
                tsMs = grantRequest.text("ts_ms").toULong(),
            ),
        )
        val revoke = calls.getValue("sign_revoke")
        val revokeRequest = revoke.request()
        val signedRevoke = signRevoke(
            seed(revoke.text("issuer")),
            RevokeRequest(
                constellation = constellation,
                parents = revoke.parents(),
                subject = publicKey(revokeRequest.text("subject")),
                reason = revokeRequest.text("reason"),
                tsMs = revokeRequest.text("ts_ms").toULong(),
            ),
        )
        val rotate = calls.getValue("sign_rotate")
        val signedRotate = signRotate(
            seed(rotate.text("issuer")),
            seed(rotate.text("new_key")),
            RotateRequest(constellation, rotate.parents(), rotate.request().text("ts_ms").toULong()),
        )
        listOf(grant to signedGrant, revoke to signedRevoke, rotate to signedRotate).forEach { (call, signed) ->
            assertSignedVector(signed, call.text("vector"))
        }

        val earlier = listOf("genesis", "add").map { operations.getValue(it).text("envelope").hexToByteArray() }
        val membership = readMembership("signers", earlier + listOf(signedGrant.envelope, signedRevoke.envelope, signedRotate.envelope))
        val members = membership.members.associateBy { it.nodeId }
        assertEquals(listOf(signedRotate.opId), membership.heads)
        assertEquals(MemberStatus.REVOKED, members.getValue(publicKey("N3")).status)
        assertEquals(MemberStatus.ROTATED, members.getValue(publicKey("N2")).status)
        assertEquals(publicKey("N4"), members.getValue(publicKey("N2")).rotatedTo)
        val rotated = members.getValue(publicKey("N4")).capabilities
        assertTrue("node.execute" in rotated && "approve" !in rotated, rotated.toString())
    }

    /**
     * The join flow over the real core: N1 founds the constellation alone, and N2, holding only its
     * genesis, dials N1's invite address. N1 connects back to the address N2 shares and admits it
     * through [CoreConstellationMembership]. N1 then revokes N2: N1's roster marks
     * it revoked and no longer offers it, N2 learns its own revocation, and N2 can revoke no one.
     */
    @Test
    fun anAdminAdmitsAJoinerByItsAddressAndRevokesIt(): Unit = runBlocking {
        val genesis = signGenesisOp(seed("N1"), GenesisRequest("desk", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        InProcessNetwork().use { network ->
            val admin = node("N1", genesis, network)
            val joiner = node("N2", genesis, network)
            admin.use { a ->
                joiner.use { b ->
                    try {
                        joinAndRevoke(a, b, genesis)
                        assertEquals(MemberStatus.ACTIVE, a.membership().statusOf(CoreNodeId(publicKey("N1"))))
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    @Test
    fun desktopNodesReplicateAndTransferOwnershipThroughTheKotlinBridge(): Unit = runBlocking {
        val genesis = signGenesisOp(seed("N1"), GenesisRequest("desk", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        InProcessNetwork().use { network ->
            node("N1", genesis, network, readyHost()).use { a ->
                node("N2", genesis, network, readyHost()).use { b ->
                    try {
                        val agent = AgentId("agent-multinode")
                        createAndMove(a, b, agent)
                        assertEquals("active", b.placement(agent)?.gate)
                        assertEquals("not_holder", a.placement(agent)?.gate)
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    private fun readyHost(): RuntimeHost = object : RuntimeHost by NoRuntimeHost() {
        override fun info() = RuntimeInfo("0.34.98", listOf("lcp-memory-lf"), null, null, emptyList(), null)
        override suspend fun start(spec: AgentRuntimeSpec): String = "ws://127.0.0.1:0"
    }

    private suspend fun createAndMove(a: CoreNodeHandle, b: CoreNodeHandle, agent: AgentId) {
        val source = CoreNodeId(a.start())
        val target = CoreNodeId(b.start())
        val members = CoreConstellationMembership(a, FixedIrohSecretKeyStore(seed("N1")))
        a.connect(b.address())
        members.admit(target, "desk two", MemberRole.DESKTOP).getOrThrow()
        withTimeout(JOIN_TIMEOUT) { b.membershipViews().first { it.statusOf(target) == MemberStatus.ACTIVE } }
        a.createAgent(agent)
        assertEquals(source.hex, a.placement(agent)?.holderNodeId)
        withTimeout(JOIN_TIMEOUT) {
            while (b.placement(agent)?.holderNodeId != source.hex) delay(50.milliseconds)
        }
        a.moveAgent(agent, target)
        for (node in listOf(a, b)) {
            withTimeout(JOIN_TIMEOUT) {
                while (node.placement(agent)?.holderNodeId != target.hex) delay(50.milliseconds)
            }
        }
    }

    @Test
    fun threeDevicesConvergeOnTheThirdDevicesAdmissionAndRevocation(): Unit = runBlocking {
        val genesis = signGenesisOp(seed("N1"), GenesisRequest("desk", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        InProcessNetwork().use { network ->
            val nodes = listOf("N1", "N2", "N3").map { node(it, genesis, network) }
            try {
                checkThirdDevice(nodes)
                val expected = setOf(publicKey("N1"), publicKey("N2"))
                for (node in nodes) {
                    val members = node.membership().members.filter { it.status == MemberStatus.ACTIVE }
                    assertEquals(expected, members.map { it.nodeId }.toSet())
                }
            } finally {
                nodes.forEach { it.stop() }
                nodes.forEach { it.close() }
            }
        }
    }

    private suspend fun checkThirdDevice(nodes: List<CoreNodeHandle>) {
        val admin = nodes.first()
        val ids = nodes.map { CoreNodeId(it.start()) }
        val membership = CoreConstellationMembership(admin, FixedIrohSecretKeyStore(seed("N1")))
        for (index in 1..nodes.lastIndex) {
            val peer = nodes[index]
            peer.connect(admin.address())
            admin.connect(peer.address())
            membership.admit(ids[index], "device $index", MemberRole.PHONE).getOrThrow()
            withTimeout(JOIN_TIMEOUT) { peer.membershipViews().first { it.statusOf(ids[index]) == MemberStatus.ACTIVE } }
        }
        val third = ids.last()
        for (node in nodes) {
            withTimeout(JOIN_TIMEOUT) {
                node.membershipViews().first { view -> ids.all { view.statusOf(it) == MemberStatus.ACTIVE } }
            }
        }
        membership.revoke(third).getOrThrow()
        for (node in nodes) {
            val view = withTimeout(JOIN_TIMEOUT) { node.membershipViews().first { it.statusOf(third) == MemberStatus.REVOKED } }
            assertEquals(MemberStatus.ACTIVE, view.statusOf(ids[1]))
        }
    }

    @Test
    fun aConcurrentAdmissionCannotConfirmOurRequestedRole(): Unit = runBlocking {
        val genesis = signGenesisOp(seed("N1"), GenesisRequest("desk", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        InProcessNetwork().use { network ->
            node("N1", genesis, network).use { admin ->
                try {
                    admin.start()
                    val target = CoreNodeId(publicKey("N2"))
                    val unreadable = IrohSecretKeyStore { throw IllegalArgumentException("invalid vault") }
                    val invalid = CoreConstellationMembership(admin, unreadable)
                    assertIs<CoreException.Refused>(invalid.admit(target, null, MemberRole.PHONE).exceptionOrNull())
                    assertNull(admin.membership().statusOf(target))
                    val result = raceAdmission(admin, target)
                    assertIs<CoreException.Refused>(result.exceptionOrNull())
                    assertEquals(MemberStatus.ACTIVE, admin.membership().statusOf(target))
                } finally {
                    admin.stop()
                }
            }
        }
    }

    private suspend fun raceAdmission(admin: CoreNodeHandle, target: CoreNodeId): Result<Unit> {
        val keys = FixedIrohSecretKeyStore(seed("N1"))
        val other = CoreConstellationMembership(admin, keys)
        val interleaved = object : CoreNodeHandle by admin {
            override suspend fun addMembershipOps(envelopes: List<ByteArray>): Boolean {
                other.admit(target, "desktop", MemberRole.DESKTOP).getOrThrow()
                return admin.addMembershipOps(envelopes)
            }
        }
        return CoreConstellationMembership(interleaved, keys).admit(target, "reader", MemberRole.READ_ONLY)
    }

    private suspend fun joinAndRevoke(a: CoreNodeHandle, b: CoreNodeHandle, genesis: SignedMembershipOp) {
        val admin = CoreNodeId(a.start())
        val joiner = CoreNodeId(b.start())
        val members = CoreConstellationMembership(a, FixedIrohSecretKeyStore(seed("N1")))
        val invite = members.invite().getOrThrow()
        assertEquals(admin, invite.nodeId)
        assertEquals(genesis.opId, invite.constellation)
        assertEquals(a.address(), parsePeerAddress(invite.addressText))
        val joinerAddress = b.address().toShareText()
        assertEquals(joiner, members.readJoiner(joinerAddress))
        assertEquals(joiner, members.readJoiner("  ${joiner.hex}  "))
        assertNull(members.readJoiner("baken-peer:v1:not-a-node"))

        b.connect(parsePeerAddress(invite.addressText))
        // Register the push target before signing. The inbound dial may still be awaiting admission.
        a.connect(parsePeerAddress(joinerAddress))
        assertNull(a.membership().statusOf(joiner))
        assertNull(b.membership().statusOf(joiner))
        members.admit(joiner, "phone", MemberRole.PHONE).getOrThrow()
        withTimeout(JOIN_TIMEOUT) { b.membershipViews().first { it.statusOf(joiner) == MemberStatus.ACTIVE } }

        val heads = a.membershipHeads()
        val repeated = members.admit(joiner, "renamed", MemberRole.DESKTOP)
        assertIs<CoreException.Refused>(repeated.exceptionOrNull())
        assertEquals(heads, a.membershipHeads(), "an existing member must not generate another add")

        members.revoke(joiner).getOrThrow()
        val roster = withTimeout(JOIN_TIMEOUT) {
            members.roster.first { current -> current.members.any { it.id == joiner && it.state == MemberState.REVOKED } }
        }
        assertFalse(roster.canRevoke(roster.members.single { it.id == joiner }))
        withTimeout(JOIN_TIMEOUT) { b.membershipViews().first { it.statusOf(joiner) == MemberStatus.REVOKED } }
        val revoked = CoreConstellationMembership(b, FixedIrohSecretKeyStore(seed("N2")))
        assertIs<CoreException>(revoked.revoke(admin).exceptionOrNull())
    }

    /** A node on [network] that runs with the fixture key named [key] and holds only [genesis]. */
    private fun CoroutineScope.node(
        key: String,
        genesis: SignedMembershipOp,
        network: InProcessNetwork,
        runtime: RuntimeHost = NoRuntimeHost(),
    ): CoreNodeHandle {
        val backend = directory.resolve("join-$key").resolve("backend").toFile().apply { mkdirs() }
        val opts = NodeOptions(
            backendDir = backend.path,
            dataDir = backend.parentFile.resolve("node").path,
            `class` = NodeClass.DESKTOP,
            appVersion = "contract-test",
            workerThreads = 1u,
            constellation = genesis.opId,
            membershipOps = listOf(genesis.envelope),
            tickMs = 200uL,
            watchDebounceMs = 50uL,
        )
        val hooks = CorePlatformHooks(FixedIrohSecretKeyStore(seed(key)), PlatformSignals(emptyFlow(), emptyFlow()), this)
        return UniffiCoreNode.create(opts, Transport.InProcess(network), runtime, hooks)
    }

    private fun MembershipView.statusOf(node: CoreNodeId): MemberStatus? = members.firstOrNull { it.nodeId == node.hex }?.status

    private fun JsonObject.request() = getValue("request").jsonObject

    private fun JsonObject.parents() =
        request().getValue("parents").jsonArray.map { operations.getValue(it.jsonPrimitive.content).text("op_id") }

    private fun JsonElement.texts() = jsonArray.map { it.jsonPrimitive.content }

    private fun signGenesis(op: JsonObject): SignedMembershipOp {
        assertEquals("preset:first_device", op.text("caps_add"))
        val request = GenesisRequest(
            op.text("name"), op.text("label"), op.text("catalog_root").hexToByteArray(), op.text("ts_ms").toULong(),
        )
        return signGenesisOp(seed(op.text("issuer")), request)
    }

    private fun signAdd(op: JsonObject, genesisId: String): SignedMembershipOp {
        assertEquals("preset:phone", op.text("caps_add"))
        val resolved = mapOf("genesis" to genesisId)
        val request = AddMemberRequest(
            constellation = genesisId,
            parents = op.getValue("parents").jsonArray.map { resolved.getValue(it.jsonPrimitive.content) },
            subject = publicKey(op.text("subject")),
            preset = MemberPreset.Phone(execution = false),
            name = op.text("name"),
            tsMs = op.text("ts_ms").toULong(),
        )
        return signAddMemberOp(seed(op.text("issuer")), request)
    }

    private fun assertSignedVector(actual: SignedMembershipOp, name: String) {
        val expected = operations.getValue(name)
        assertEquals(expected.text("op_id"), actual.opId, name)
        assertContentEquals(expected.text("envelope").hexToByteArray(), actual.envelope, name)
    }

    private suspend fun CoroutineScope.readMembership(name: String, ops: List<ByteArray>): MembershipView {
        val backend = directory.resolve(name).resolve("backend").toFile().apply { mkdirs() }
        val opts = NodeOptions(
            backendDir = backend.path,
            dataDir = backend.parentFile.resolve("node").path,
            `class` = NodeClass.DESKTOP,
            appVersion = "contract-test",
            workerThreads = 1u,
            constellation = constellation,
            membershipOps = ops,
            tickMs = 1_000uL,
            watchDebounceMs = 250uL,
        )
        return InProcessNetwork().use { network ->
            val hooks = CorePlatformHooks(FixedIrohSecretKeyStore(seed("N1")), PlatformSignals(emptyFlow(), emptyFlow()), this)
            UniffiCoreNode.create(opts, Transport.InProcess(network), NoRuntimeHost(), hooks).use { node ->
                try {
                    node.start()
                    node.membership()
                } finally {
                    node.stop()
                }
            }
        }
    }

    private fun seed(name: String) = keys.getValue(name).text("seed").hexToByteArray()

    private fun publicKey(name: String) = keys.getValue(name).text("public")

    private fun JsonObject.publicKeyMap(field: String) =
        getValue(field).jsonObject.mapKeys { publicKey(it.key) }.mapValues { it.value.jsonPrimitive.content }

    private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content

    private fun JsonObject.objects(field: String) = getValue(field).jsonArray.map { it.jsonObject }

    private fun fixture(name: String): JsonObject = read(contracts.resolve("membership/$name"))

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject
}
