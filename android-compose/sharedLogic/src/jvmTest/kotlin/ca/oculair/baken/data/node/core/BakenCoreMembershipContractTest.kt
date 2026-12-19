package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.membership.CoreConstellationMembership
import ca.oculair.baken.data.node.membership.MemberPresence
import ca.oculair.baken.data.node.membership.MemberRole
import ca.oculair.baken.data.node.membership.MemberState
import ca.oculair.baken.core.ffi.AddMemberRequest
import ca.oculair.baken.core.ffi.AgentRuntimeSpec
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.GrantRequest
import ca.oculair.baken.core.ffi.InProcessNetwork
import ca.oculair.baken.core.ffi.MemberPreset
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.MembershipView
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.RevokeRequest
import ca.oculair.baken.core.ffi.RotateRequest
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.core.ffi.SignedMembershipOp
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signAddMemberOp
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.core.ffi.signGrant
import ca.oculair.baken.core.ffi.signRevoke
import ca.oculair.baken.core.ffi.signRotate
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohNodeIdentity
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.model.AgentId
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
import kotlin.time.Clock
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

/** A key from the membership fixtures. Give each native call its own seed buffer. */
private class FixtureKey(record: JsonObject) {
    val name = record.getValue("name").jsonPrimitive.content
    val publicKey = record.getValue("public").jsonPrimitive.content
    private val seedHex = record.getValue("seed").jsonPrimitive.content
    val seed: ByteArray get() = seedHex.hexToByteArray()
}

/** Exercises the real core through Kotlin using the same membership vectors the Rust suites consume. */
class BakenCoreMembershipContractTest {
    @TempDir
    lateinit var directory: Path

    private val membershipFixtures by lazy { contracts.resolve("membership") }
    private val vectors by lazy { read(membershipFixtures.resolve("membership-ops-v1.json")) }
    private val fixtureKeys by lazy { vectors.objects("keys").map(::FixtureKey).associateBy { it.name } }
    private val founder get() = fixtureKeys.getValue("N1")
    private val joinerKey get() = fixtureKeys.getValue("N2")
    private val operations by lazy { vectors.objects("vectors").associateBy { it.text("name") } }
    private val bootstrapCase by lazy {
        read(membershipFixtures.resolve("membership-eval-v1.json")).objects("cases").single { it.text("name") == "genesis_and_phone" }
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
        for ((name, key) in fixtureKeys) {
            assertEquals(key.publicKey, IrohNodeIdentity.nodeIdHexFromSecretBytes(key.seed), "$name Kotlin Iroh public key")
            assertEquals(key.publicKey, nodeIdOfSecretKey(key.seed), "$name Rust core public key")
        }
    }

    @Test
    fun signingAndRosterMatchTheSharedFixtures() = runBlocking {
        val descriptors = bootstrapCase.objects("ops")
        val genesis = signGenesis(descriptors.single { it.text("kind") == "genesis" })
        val add = signAdd(descriptors.single { it.text("kind") == "add" }, genesis)
        assertSignedVector(genesis, "genesis")
        assertSignedVector(add, "add")

        val membership = readMembership("bootstrap", listOf(genesis.envelope, add.envelope))
        val expected = bootstrapCase.getValue("expect").jsonObject
        assertEquals(genesis.opId, membership.constellation)
        assertEquals(listOf(add.opId), membership.heads)
        assertEquals(expected.text("label"), membership.label)
        assertEquals(expected.text("locked").toBooleanStrict(), membership.locked)
        val statuses = membership.members.associate { it.nodeId to it.status.name.lowercase() }
        assertEquals(expected.getValue("status").jsonObject.publicKeyMap(), statuses)
        assertEquals(expected.getValue("names").jsonObject.publicKeyMap(), membership.members.associate { it.nodeId to it.name })
        val capabilities = expected.getValue("caps").jsonObject.entries.associate { (name, values) ->
            fixtureKeys.getValue(name).publicKey to values.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }
        assertEquals(capabilities, membership.members.associate { it.nodeId to it.capabilities.toSet() })
        val admins = membership.members.filter { "admin.full" in it.capabilities }.map { it.nodeId }.toSet()
        assertEquals(expected.getValue("admins").jsonArray.map { fixtureKeys.getValue(it.jsonPrimitive.content).publicKey }.toSet(), admins)
    }

    @Test
    fun joinedHostReopensItsOriginalStoreWithoutTheBootstrapFile() = runBlocking {
        val source = membershipFile()
        val joined = openHost(source)
        assertEquals(constellation, joined.constellation)
        assertEquals(setOf(founder.publicKey, joinerKey.publicKey), joined.members.map { it.nodeId }.toSet())
        assertTrue(source.delete())
        assertEquals(joined, openHost(null))
        val marker = directory.resolve("host/genesis-v1.txt").toFile()
        assertEquals(listOf(constellation, operations.getValue("genesis").text("envelope")), marker.readLines())
    }

    @Test
    fun invalidExtraEnvelopeOrAbsentLocalMemberLeavesNoHostState() = runBlocking {
        val rejected = vectors.objects("invalid").single { it.text("name") == "foreign_genesis" }
        val mixed = membershipFile().apply { appendText(rejected.text("envelope") + "\n") }
        assertFailsWith<IllegalArgumentException> { openHost(mixed) }
        assertFailsWith<IllegalArgumentException> { openHost(membershipFile(), fixtureKeys.getValue("N3")) }
        val host = directory.resolve("host").toFile()
        assertFalse(host.resolve("node.sqlite").exists())
        assertFalse(host.resolve("genesis-v1.txt").exists())
        assertEquals(constellation, openHost(membershipFile()).constellation)
    }

    private fun membershipFile(): File = directory.resolve("membership.txt").toFile().apply {
        val signed = listOf("genesis", "add").map { operations.getValue(it).text("envelope") }
        writeText((listOf(constellation) + signed).joinToString("\n", postfix = "\n"))
    }

    private suspend fun CoroutineScope.openHost(source: File?, key: FixtureKey = joinerKey): MembershipView {
        val native = BakenCoreNative(
            CoreNodeSpec(NodeClass.ALWAYS_ON, "host-test", 1u, PlatformSignals(emptyFlow(), emptyFlow())),
            bindAddress = "127.0.0.1:0",
            locateLibrary = null,
            bootstrap = source,
        )
        return InProcessNetwork().use { network ->
            val folder = directory.resolve("host").toFile()
            native.create(folder, key.seed, this, Transport.InProcess(network)).use { host ->
                try {
                    assertEquals(key.publicKey, host.start())
                    host.membership()
                } finally {
                    host.stop()
                }
            }
        }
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
            fixtureKeys.getValue(grant.text("issuer")).seed,
            GrantRequest(
                constellation = constellation,
                parents = grant.parents(),
                subject = fixtureKeys.getValue(grantRequest.text("subject")).publicKey,
                capsAdd = grantRequest.getValue("caps_add").texts(),
                capsRemove = grantRequest.getValue("caps_remove").texts(),
                tsMs = grantRequest.text("ts_ms").toULong(),
            ),
        )
        val revoke = calls.getValue("sign_revoke")
        val revokeRequest = revoke.request()
        val signedRevoke = signRevoke(
            fixtureKeys.getValue(revoke.text("issuer")).seed,
            RevokeRequest(
                constellation = constellation,
                parents = revoke.parents(),
                subject = fixtureKeys.getValue(revokeRequest.text("subject")).publicKey,
                reason = revokeRequest.text("reason"),
                tsMs = revokeRequest.text("ts_ms").toULong(),
            ),
        )
        val rotate = calls.getValue("sign_rotate")
        val signedRotate = signRotate(
            fixtureKeys.getValue(rotate.text("issuer")).seed,
            fixtureKeys.getValue(rotate.text("new_key")).seed,
            RotateRequest(constellation, rotate.parents(), rotate.request().text("ts_ms").toULong()),
        )
        listOf(grant to signedGrant, revoke to signedRevoke, rotate to signedRotate).forEach { (call, signed) ->
            assertSignedVector(signed, call.text("vector"))
        }

        val earlier = listOf("genesis", "add").map { operations.getValue(it).text("envelope").hexToByteArray() }
        val membership = readMembership("signers", earlier + listOf(signedGrant.envelope, signedRevoke.envelope, signedRotate.envelope))
        val members = membership.members.associateBy { it.nodeId }
        assertEquals(listOf(signedRotate.opId), membership.heads)
        assertEquals(MemberStatus.REVOKED, members.getValue(fixtureKeys.getValue("N3").publicKey).status)
        assertEquals(MemberStatus.ROTATED, members.getValue(joinerKey.publicKey).status)
        assertEquals(fixtureKeys.getValue("N4").publicKey, members.getValue(joinerKey.publicKey).rotatedTo)
        val rotated = members.getValue(fixtureKeys.getValue("N4").publicKey).capabilities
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
        val genesis = initialGenesis()
        InProcessNetwork().use { network ->
            val admin = node(founder, genesis, network)
            val joiner = node(joinerKey, genesis, network)
            admin.use { a ->
                joiner.use { b ->
                    try {
                        joinAndRevoke(a, b, genesis)
                        assertEquals(MemberStatus.ACTIVE, a.membership().statusOf(CoreNodeId(founder.publicKey)))
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    /**
     * presence-v1 through the Kotlin roster: N1 and N2 are members on one in-process network. Once
     * N1 dials N2, N1's roster shows N2 online (and itself online); when N2 stops, N1's roster flips
     * N2 to last seen, from the core's presence stream alone.
     */
    @Test
    fun theRosterShowsAPeerOnlineAndLastSeenOnceItDisconnects(): Unit = runBlocking {
        val genesis = initialGenesis()
        InProcessNetwork().use { network ->
            node(founder, genesis, network).use { a ->
                node(joinerKey, genesis, network).use { b ->
                    try {
                        val (peer, presence) = checkPresence(a, b)
                        assertIs<MemberPresence.LastSeen>(presence, "$peer reads last seen once it disconnected")
                    } finally {
                        a.stop()
                        b.stop()
                    }
                }
            }
        }
    }

    /** Brings [b] online for [a]'s roster, stops it, and returns it with the presence [a]'s roster then gives it. */
    private suspend fun checkPresence(a: CoreNodeHandle, b: CoreNodeHandle): Pair<CoreNodeId, MemberPresence> {
        val self = CoreNodeId(a.start())
        val peer = CoreNodeId(b.start())
        val members = CoreConstellationMembership(a, FixedIrohSecretKeyStore(founder.seed))
        b.connect(a.address())
        a.connect(b.address())
        members.admit(peer, "laptop", MemberRole.DESKTOP).getOrThrow()
        val online = withTimeout(JOIN_TIMEOUT) {
            members.roster.first { roster -> roster.members.any { it.id == peer && it.presence == MemberPresence.Online } }
        }
        assertEquals(MemberPresence.Online, online.members.single { it.id == self }.presence)
        val before = Clock.System.now()

        b.stop()
        val offline = withTimeout(JOIN_TIMEOUT) {
            members.roster.first { roster -> roster.members.single { it.id == peer }.presence is MemberPresence.LastSeen }
        }
        val seen = assertIs<MemberPresence.LastSeen>(offline.members.single { it.id == peer }.presence)
        assertTrue(seen.at >= before - 1.seconds && seen.at <= Clock.System.now(), "last seen $seen around the stop")
        assertEquals(MemberState.ACTIVE, offline.members.single { it.id == peer }.state)
        return peer to seen
    }

    @Test
    fun desktopNodesReplicateAndTransferOwnershipThroughTheKotlinBridge(): Unit = runBlocking {
        val genesis = initialGenesis()
        InProcessNetwork().use { network ->
            node(founder, genesis, network, readyHost()).use { a ->
                node(joinerKey, genesis, network, readyHost()).use { b ->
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
        val members = CoreConstellationMembership(a, FixedIrohSecretKeyStore(founder.seed))
        a.connect(b.address())
        members.admit(target, "desk two", MemberRole.DESKTOP).getOrThrow()
        withTimeout(JOIN_TIMEOUT) { b.membershipViews().first { it.statusOf(target) == MemberStatus.ACTIVE } }
        a.createAgent(agent)
        assertEquals(source.hex, a.placement(agent)?.holderNodeId)
        val roster = withTimeout(JOIN_TIMEOUT) {
            members.roster.first { snapshot -> snapshot.members.any { it.id == target } }
        }
        assertEquals(source, roster.self)
        val desktop = roster.members.single { it.id == target }
        assertEquals(MemberState.ACTIVE, desktop.state)
        assertEquals("desk two", desktop.name)
        assertTrue(desktop.capabilities.containsAll(listOf("node.execute", "store")))
        withTimeout(JOIN_TIMEOUT) {
            while (b.placement(agent)?.holderNodeId != source.hex) delay(50.milliseconds)
        }
        val opened = a.moveAgent(agent, target)
        assertEquals(2uL, opened)
        a.awaitMovedGate(agent, target, opened, "not_holder")
        b.awaitMovedGate(agent, target, opened, "active")
    }

    // A signed open can arrive before the receiver has installed the files and started its runtime.
    // Do not mistake the target named by a seal for a ready writer.
    private suspend fun CoreNodeHandle.awaitMovedGate(
        agent: AgentId,
        target: CoreNodeId,
        opened: ULong,
        expectedGate: String,
    ) = withTimeout(JOIN_TIMEOUT) {
        while (true) {
            val status = checkNotNull(placement(agent))
            assertEquals(agent.value, status.agentId)
            if (expectedGate == "not_holder") assertNotEquals("active", status.gate)
            assertTrue(status.epochN <= opened)
            if (status.epochN == opened) {
                assertEquals(target.hex, status.holderNodeId)
                assertEquals(target.hex, status.epochClaimant)
                if (status.gate == expectedGate) break
                assertEquals("moving", status.gate)
            }
            delay(50.milliseconds)
        }
    }

    @Test
    fun threeDevicesConvergeOnTheThirdDevicesAdmissionAndRevocation(): Unit = runBlocking {
        val genesis = initialGenesis()
        InProcessNetwork().use { network ->
            val nodes = listOf(founder, joinerKey, fixtureKeys.getValue("N3")).map { node(it, genesis, network) }
            try {
                checkThirdDevice(nodes)
                val expected = setOf(founder.publicKey, joinerKey.publicKey)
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
        val membership = CoreConstellationMembership(admin, FixedIrohSecretKeyStore(founder.seed))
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
        val genesis = initialGenesis()
        InProcessNetwork().use { network ->
            node(founder, genesis, network).use { admin ->
                try {
                    admin.start()
                    val target = CoreNodeId(joinerKey.publicKey)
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
        val keys = FixedIrohSecretKeyStore(founder.seed)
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
        val members = CoreConstellationMembership(a, FixedIrohSecretKeyStore(founder.seed))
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
        val revoked = CoreConstellationMembership(b, FixedIrohSecretKeyStore(joinerKey.seed))
        assertIs<CoreException>(revoked.revoke(admin).exceptionOrNull())
    }

    /** A node on [network] that runs with the fixture key named [key] and holds only [genesis]. */
    private fun CoroutineScope.node(
        key: FixtureKey,
        genesis: SignedMembershipOp,
        network: InProcessNetwork,
        runtime: RuntimeHost = NoRuntimeHost(),
    ): CoreNodeHandle {
        val backend = directory.resolve("join-${key.name}").resolve("backend").toFile().apply { mkdirs() }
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
        val hooks = CorePlatformHooks(FixedIrohSecretKeyStore(key.seed), PlatformSignals(emptyFlow(), emptyFlow()), this)
        return UniffiCoreNode.create(opts, Transport.InProcess(network), runtime, hooks)
    }

    private fun MembershipView.statusOf(node: CoreNodeId): MemberStatus? = members.firstOrNull { it.nodeId == node.hex }?.status

    private fun JsonObject.request() = getValue("request").jsonObject

    private fun JsonObject.parents() =
        request().getValue("parents").jsonArray.map { operations.getValue(it.jsonPrimitive.content).text("op_id") }

    private fun JsonElement.texts() = jsonArray.map { it.jsonPrimitive.content }

    private fun initialGenesis() =
        signGenesisOp(founder.seed, GenesisRequest("desk", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))

    private fun signGenesis(op: JsonObject): SignedMembershipOp {
        assertEquals("preset:first_device", op.text("caps_add"))
        val request = GenesisRequest(
            op.text("name"), op.text("label"), op.text("catalog_root").hexToByteArray(), op.text("ts_ms").toULong(),
        )
        return signGenesisOp(fixtureKeys.getValue(op.text("issuer")).seed, request)
    }

    private fun signAdd(op: JsonObject, genesis: SignedMembershipOp): SignedMembershipOp {
        assertEquals("preset:phone", op.text("caps_add"))
        val resolved = mapOf("genesis" to genesis.opId)
        val request = AddMemberRequest(
            constellation = genesis.opId,
            parents = op.getValue("parents").jsonArray.map { resolved.getValue(it.jsonPrimitive.content) },
            subject = fixtureKeys.getValue(op.text("subject")).publicKey,
            preset = MemberPreset.Phone(execution = false),
            name = op.text("name"),
            tsMs = op.text("ts_ms").toULong(),
        )
        return signAddMemberOp(fixtureKeys.getValue(op.text("issuer")).seed, request)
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
            val hooks = CorePlatformHooks(FixedIrohSecretKeyStore(founder.seed), PlatformSignals(emptyFlow(), emptyFlow()), this)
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

    private fun JsonObject.publicKeyMap() =
        mapKeys { fixtureKeys.getValue(it.key).publicKey }.mapValues { it.value.jsonPrimitive.content }

    private fun JsonObject.text(field: String) = getValue(field).jsonPrimitive.content

    private fun JsonObject.objects(field: String) = getValue(field).jsonArray.map { it.jsonObject }

    private fun read(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject
}
