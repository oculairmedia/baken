package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.managed.ManagedHostAdmission
import ca.oculair.baken.data.node.managed.ManagedPairProvisioner
import ca.oculair.baken.data.node.managed.ManagedRootMode
import ca.oculair.baken.data.node.managed.ManagedRootSpec
import ca.oculair.baken.data.node.managed.ManagedWriterRoot
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledOnOs(OS.LINUX)
class CutoverTest {
    @TempDir
    lateinit var root: File

    @Test
    fun bootstrapAloneCannotProvision() {
        val signatures = ManagedWriterRoot.Companion::class.java.methods.filter { it.name == "open" }
        assertEquals(listOf(listOf(ManagedRootSpec::class.java, ManagedPairProvisioner.Admission::class.java)),
            signatures.map { it.parameterTypes.toList() })
    }

    @Test
    fun admissionHasNoUnverifiedConstructor() {
        val constructors = ManagedPairProvisioner.Admission::class.java.declaredConstructors.filterNot { it.isSynthetic }
        assertTrue(constructors.isNotEmpty())
        assertTrue(constructors.all { java.lang.reflect.Modifier.isPrivate(it.modifiers) })
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun legacyStartRefusesHostOnlyRoot(): Unit = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        val reopen = spec.copy(mode = ManagedRootMode.REOPEN)
        val pins = DevicePins(ca.oculair.baken.core.ffi.nodeIdOfSecretKey(pair.host.shell), spec.identity)
        val seed = pair.host.coreKey()
        try {
            val admission = ManagedHostAdmission(spec, pins, pair.invitation.authority.genesis) { seed.copyOf() }
            ManagedWriterRoot.openHost(spec, admission).use { seal(it, spec) }
            val failure = assertFailsWith<IllegalStateException> { ManagedWriterRoot.open(reopen, pair.admission(reopen)) }
            assertEquals("Managed version, identity or enrollment changed", failure.message)
        } finally {
            seed.fill(0)
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun oneWriterOrUnavailable() = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        val reopen = spec.copy(mode = ManagedRootMode.REOPEN)
        val outcomes = linkedMapOf<String, Boolean>()
        val first = pair.admission(spec)
        ManagedWriterRoot.open(spec, first).use { owner ->
            outcomes["second provision refused"] = refused(pair, spec)
            outcomes["admission replay refused"] = runCatching { ManagedWriterRoot.open(spec, first) }.isFailure
            seal(owner, spec)
        }
        ManagedWriterRoot.open(reopen, pair.admission(reopen)).use { owner ->
            outcomes["backend retained"] = owner.handoff().backend == spec.root.resolve("backend").canonicalFile
            outcomes["second reopen refused"] = refused(pair, reopen)
            outcomes["OS lock still held after local refusal"] = heldAcrossProcesses(spec.root.resolve("owner.lock"))
        }
        outcomes["unsealed start refused"] = refused(pair, reopen)
        assertTrue(outcomes.values.all { it }, outcomes.toString())
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun unrelatedIdentityRootAndEnrollmentCannotProvision() = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        val desktop = pair.desktop.spec(ManagedRootMode.PROVISION)
        val provisioner = pair.invitation.provisioner()
        assertFails { provisioner.authorize(pair.desktop.id, pair.desktop.id, spec) }
        assertFails { provisioner.authorize(pair.host.id, pair.host.id, desktop) }
        assertFails { pair.admission(desktop.copy(identity = pair.host.id)) }
        val admission = pair.admission(spec)
        val copy = spec.membership.copyTo(spec.membership.resolveSibling("other-membership"))
        assertFails { pair.admission(spec.copy(membership = copy)) }
        assertFails { ManagedWriterRoot.open(spec.copy(root = spec.root.resolveSibling("other-root")), admission) }
        spec.membership.appendText("swapped\n")
        assertFails { ManagedWriterRoot.open(spec, admission) }
        assertFalse(spec.root.exists())
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun staleAndWithdrawnBeforeHandoffRefuse() = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        val stale = pair.admission(spec)
        pair.invitation.newSession {
            assertFails { ManagedWriterRoot.open(spec, stale) }
            assertFalse(spec.root.exists())
            ManagedWriterRoot.open(spec, pair.admission(spec)).use { owner ->
                val endpoint = checkNotNull(pair.invitation.slot.load().endpoint)
                assertTrue(pair.invitation.pairing.revoke(endpoint))
                assertFails { owner.handoff() }
                assertTrue(spec.root.resolve("open-v3").isFile)
                assertFalse(spec.root.resolve("ready-v3").exists())
            }
            assertTrue(refused(pair, spec.copy(mode = ManagedRootMode.REOPEN)))
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun expiredAdmissionDoesNotCreateRoot() = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        val expired = pair.admission(spec)
        delay(31.seconds)
        pair.invitation.requireRoute()
        assertFails { ManagedWriterRoot.open(spec, expired) }
        assertFalse(spec.root.exists())
        ManagedWriterRoot.open(spec, pair.admission(spec)).use { it.handoff() }
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun forkWithoutLivePeerCannotProvision() = withAdmission { pair ->
        pair.host.requireUnauthenticatedRefusal()
        assertFalse(pair.host.managed.exists())
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun coldRestartPreservesOwners() = runBlocking {
        withTimeout(4.minutes) {
            withScratchPair { pair ->
                val members = listOf(pair.host, pair.desktop)
                pair.host.requireRefusal(pair.invitation, WorkerFault.NONE)
                val before = members.map { it.backend to it.id }
                val generations = members.map { it.workerPid }
                val persisted = members.map { it.backend.resolve("fixture-restart").apply { writeText("retained") } }
                pair.restart()
                assertEquals(before, members.map { it.backend to it.id })
                assertTrue(members.zip(generations).all { (member, previous) -> member.workerPid != previous })
                assertTrue(persisted.all { it.readText() == "retained" })
                pair.host.stopAdmissionConnection()
                pair.host.command("online ${pair.desktop.id}")
                pair.host.stopForRestart()
                pair.invitation.requireRoute()
                pair.host.requireRefusal(pair.invitation, WorkerFault.CHILD_EXITS)
                assertTrue(pair.host.dir.resolve("managed/open-v3").isFile)
                pair.host.requireRefusal(pair.invitation, WorkerFault.NONE)
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun damagedRootNeverReopens() {
        val faults = mapOf<String, (ManagedRootSpec) -> Unit>(
            "reservation lost" to { check(it.root.resolve("writer-v2").delete()) },
            "version changed" to { it.root.resolve("owner-v3").writeText("runtime-host-v2\n") },
            "enrollment missing" to { check(it.membership.delete()) },
            "enrollment changed" to { it.membership.appendText("04\n") },
            "core store lost" to { check(it.root.resolve("core/${it.identity}/node.sqlite").delete()) },
            "clean receipt lost" to { check(it.root.resolve("ready-v3").delete()) },
        )
        for ((name, damage) in faults) withAdmission { pair ->
            val spec = pair.host.spec(ManagedRootMode.PROVISION)
            ManagedWriterRoot.open(spec, pair.admission(spec)).use { seal(it, spec) }
            damage(spec)
            assertTrue(refused(pair, spec.copy(mode = ManagedRootMode.REOPEN)), name)
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "scratch.root", matches = ".+")
    fun dirtyTrialRootKeepsRefusingReopen() = withAdmission { pair ->
        val spec = pair.host.spec(ManagedRootMode.PROVISION)
        ManagedWriterRoot.open(spec, pair.admission(spec)).use { it.handoff() }
        val reopen = spec.copy(mode = ManagedRootMode.REOPEN)
        assertEquals("Previous managed generation did not stop cleanly", assertFailsWith<IllegalStateException> {
            ManagedWriterRoot.open(reopen, pair.admission(reopen)).close()
        }.message)
    }

    private fun seal(owner: ManagedWriterRoot, spec: ManagedRootSpec) {
        val writer = owner.handoff()
        owner.admitWork()
        val child = ProcessBuilder("/bin/true").start()
        val handle = child.toHandle()
        assertEquals(0, child.waitFor())
        writer.store.resolve(spec.identity).apply {
            check(mkdirs())
            resolve("node.sqlite").writeText("test artifact, not a running core")
            resolve("genesis-v1.txt").writeText("test artifact")
        }
        owner.sealStopped(handle)
    }

    private fun withAdmission(use: suspend (ScratchPair) -> Unit) = runBlocking {
        withTimeout(4.minutes) { ScratchPair().use { pair -> pair.invitation.pair { use(pair) } } }
    }

    private fun ScratchPair.admission(spec: ManagedRootSpec) = invitation.provisioner().authorize(host.id, desktop.id, spec)

    private fun heldAcrossProcesses(lock: File): Boolean {
        val classpath = listOf(CutoverLockProbe::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct().joinToString(File.pathSeparator)
        val child = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-cp", classpath, CutoverLockProbe::class.java.name, lock.path,
        ).directory(root).redirectErrorStream(true).apply { environment().clear() }.start()
        return try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, child.exitValue())
            child.inputReader().readText().trim() == "held"
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    private fun refused(pair: ScratchPair, spec: ManagedRootSpec): Boolean =
        runCatching { ManagedWriterRoot.open(spec, pair.admission(spec)).close() }.isFailure
}

internal object CutoverLockProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(Path.of(args.single()), WRITE).use { channel ->
            channel.tryLock().use { lock -> println(if (lock == null) "held" else "unlocked") }
        }
    }
}
