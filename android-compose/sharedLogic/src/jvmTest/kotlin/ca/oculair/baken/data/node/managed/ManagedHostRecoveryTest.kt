package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.snapshot
import java.io.File
import java.net.URLClassLoader
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
internal class ManagedHostRecoveryTest {
    @TempDir lateinit var directory: File

    @BeforeEach fun requireNativeLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null)
    }

    @Test fun crashBeforeChildAndDuringRecovery() {
        val fixture = RecoveryFixture(directory)
        withPeer("before") {
            assertFailsWith<IllegalStateException> { fixture.open(false) }
        }
        withPeer("recovery") {}
        fixture.open(false).close()
    }

    @Test fun refusesLiveChildThenRecoversAfterItExits() {
        requireDedicatedScope()
        val fixture = RecoveryFixture(directory)
        var child: ProcessHandle? = null
        var identity: ManagedChildIdentity? = null
        try {
            withPeer("child") { child = ProcessHandle.of(it.toLong()).orElseThrow() }
            identity = ManagedChildIdentity.capture(checkNotNull(child).pid())
            assertTrue(checkNotNull(child).isAlive)
            assertScopeBlocker(assertFailsWith<IllegalStateException> { fixture.open(false) }.message)
        } finally {
            child?.destroyForcibly()
        }
        val recorded = checkNotNull(identity)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!recorded.isGone() && System.nanoTime() < deadline) Thread.sleep(10)
        fixture.open(false).close()
    }

    @Test fun recoversAfterChildStoppedButBeforeSeal() {
        requireDedicatedScope()
        val fixture = RecoveryFixture(directory)
        withPeer("stopping") {}
        fixture.open(false).close()
    }

    @Test fun samePidWithDifferentStartIsNotTheOldChild() {
        requireDedicatedScope()
        val fixture = RecoveryFixture(directory)
        withPeer("before") {}
        val process = ProcessBuilder("/bin/sleep", "60").start()
        try {
            val identity = ManagedChildIdentity.capture(process.pid())
            fixture.root.resolve("recovery-child-v1").writeText(identity.copy(start = identity.start + 1).encode())
            fixture.open(false).close()
            assertTrue(process.isAlive)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test fun changedPidNamespaceRefusesRecovery() {
        val fixture = RecoveryFixture(directory)
        withPeer("stopping") {}
        val record = fixture.root.resolve("recovery-child-v1")
        val saved = ManagedChildIdentity.parse(record.readText())
        record.writeText(saved.copy(namespace = "pid:[1]").encode())
        assertEquals(MANAGED_NAMESPACE_REQUIRED, assertFailsWith<IllegalStateException> {
            fixture.open(false).close()
        }.message)
    }

    @Test fun detachedDescendantBlocksRecoveryUntilItDies() {
        detachedDescendantBlocksReopen("detached")
    }

    @Test fun detachedDescendantBlocksCleanSeal() {
        detachedDescendantBlocksReopen("seal-detached")
    }

    private fun detachedDescendantBlocksReopen(stage: String) {
        requireDedicatedScope()
        var survivor: ProcessHandle? = null
        try {
            withPeer(stage) { result ->
                survivor = ProcessHandle.of(result.substringBefore(' ').toLong()).orElseThrow()
                if (stage == "seal-detached") assertScopeBlocker(result.substringAfter(' '))
            }
            assertScopeBlocker(assertFailsWith<IllegalStateException> { withRecoveryProbe() }.message)
        } finally {
            val child = checkNotNull(survivor)
            val identity = ManagedChildIdentity.capture(child.pid())
            child.destroyForcibly()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!identity.isGone() && System.nanoTime() < deadline) Thread.sleep(10)
        }
        withRecoveryProbe()
    }

    @Test fun detachedUnrelatedProcessBlocksRecovery() {
        requireDedicatedScope()
        val detached = ProcessBuilder("/usr/bin/setsid", "/bin/sleep", "60").start()
        try {
            withPeer("stopping") {}
            assertScopeBlocker(assertFailsWith<IllegalStateException> {
                withRecoveryProbe()
            }.message)
        } finally {
            detached.destroyForcibly()
            assertTrue(detached.waitFor(10, TimeUnit.SECONDS))
        }
    }

    private fun assertScopeBlocker(message: String?) {
        assertTrue(message.orEmpty().startsWith("$MANAGED_SCOPE_REQUIRED: pid="), message)
    }

    private fun withRecoveryProbe() {
        withPeer("probe") { result ->
            check(result == "locked") { result }
        }
    }

    @Test fun reopensEveryPersistedJournalPhase() {
        for (phase in JournalPhase.entries) {
            val home = directory.resolve(phase.name).apply { check(mkdir()) }
            val fixture = RecoveryFixture(home)
            withPeer("phase:${phase.name}", home) {}
            fixture.open(false).use {
                assertEquals(phase, fixture.journal().snapshot().phase)
            }
        }
    }

    @Test fun rejectsReplacedStore() {
        requireDedicatedScope()
        val fixture = RecoveryFixture(directory)
        withPeer("stopping") {}
        val db = fixture.storage.resolve("node.sqlite")
        check(db.renameTo(db.resolveSibling("old.sqlite")))
        db.writeText("replacement")
        assertRefused(fixture)
    }

    @Test fun missingCgroupIsDistinctFromUnreadableCgroup() {
        val process = directory.toPath()
        assertNull(ManagedProc.cgroup(process))
        val cgroup = Files.createFile(process.resolve("cgroup"),
            PosixFilePermissions.asFileAttribute(emptySet()))
        assumeTrue(!Files.isReadable(cgroup), "requires an unprivileged proc reader")
        assertFailsWith<AccessDeniedException> { ManagedProc.cgroup(process) }
    }

    private fun requireDedicatedScope() {
        val scope = ManagedProc.currentCgroup()
        assumeTrue(System.getenv("BAKEN_TEST_DEDICATED_SCOPE") == "1" && scope?.endsWith(".scope") == true,
            "requires the dedicated managed host cgroup v2 test scope")
    }

    private fun assertRefused(fixture: RecoveryFixture) {
        assertEquals("Managed store identity changed", assertFailsWith<IllegalStateException> {
            fixture.open(false).close()
        }.message)
    }

    private fun withPeer(stage: String, home: File = directory, action: (String) -> Unit) {
        val java = File(System.getProperty("java.home"), "bin/java")
        val native = listOf("bakenCore.libraryDir", "java.library.path", "jna.library.path").mapNotNull { key ->
            System.getProperty(key)?.let { "-D$key=$it" }
        }
        val cls = ManagedHostRecoveryPeer::class.java
        val urls = generateSequence(cls.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).absolutePath }
        val classpath = (urls + System.getProperty("java.class.path").split(File.pathSeparator).asSequence())
            .distinct().joinToString(File.pathSeparator)
        val command = listOf(java.path) + native + listOf("-cp", classpath, cls.name, home.canonicalPath, stage)
        val peer = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val line = CompletableFuture.supplyAsync { peer.inputReader().readLine() }
                .get(15, TimeUnit.SECONDS)
            action(checkNotNull(line))
        } finally {
            peer.destroyForcibly()
            assertTrue(peer.waitFor(10, TimeUnit.SECONDS))
        }
    }
}

internal object ManagedHostRecoveryPeer {
    @JvmStatic fun main(args: Array<String>) {
        val fixture = RecoveryFixture(File(args[0]))
        val stage = args[1]
        val opened = runCatching { fixture.open(stage != "recovery" && stage != "probe") }
        if (stage == "probe" && opened.isFailure) {
            println(opened.exceptionOrNull()?.message)
            return
        }
        opened.getOrThrow().use { owner ->
            owner.handoff()
            if (stage.startsWith("phase:")) {
                val journal = fixture.journal()
                journal.snapshot().copy(phase = JournalPhase.valueOf(stage.substringAfter(':'))).save(journal.file)
            }
            val result = when (stage) {
                "child", "stopping", "detached", "seal-detached" -> spawn(fixture, owner, stage)
                else -> "locked"
            }
            println(result)
            System.out.flush()
            Thread.sleep(60_000)
        }
    }

    private fun spawn(fixture: RecoveryFixture, owner: ManagedWriterRoot, stage: String): String {
        check(fixture.storage.mkdirs())
        fixture.storage.resolve("node.sqlite").writeText("test store")
        fixture.storage.resolve("genesis-v1.txt").writeText("test genesis")
        owner.checkpointStore()
        val detached = stage.endsWith("detached")
        val command = if (detached) {
            listOf("/bin/sh", "-c", "'/usr/bin/setsid' /bin/sleep 60 & printf '%s\\n' \"\$!\"; wait")
        } else listOf("/bin/sleep", "60")
        val child = ProcessBuilder(managedChildCommand(command)).start()
        owner.recordChild(child)
        child.outputStream.write("start\n".encodeToByteArray())
        child.outputStream.flush()
        val pid = if (detached) checkNotNull(child.inputReader().readLine()) else child.pid().toString()
        if (stage != "child") {
            owner.admitWork()
            child.destroyForcibly()
            check(child.waitFor(10, TimeUnit.SECONDS))
        }
        if (stage == "seal-detached") {
            val seal = runCatching { owner.sealStopped(child.toHandle()) }
            return "$pid ${seal.exceptionOrNull()?.message ?: "sealed"}"
        }
        return pid
    }
}

private class RecoveryFixture(directory: File) {
    private val key = ByteArray(32) { 7 }
    private val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
    private val owner = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
    private val bootstrap = directory.resolve("membership").apply {
        if (!exists()) writeText("${genesis.opId}\n${genesis.envelope.toHexString()}")
    }
    val root = directory.resolve("managed")
    val storage = root.resolve("core/${owner.core}")

    fun journal() = GenerationHost(root, owner, genesis, { key.copyOf() }, { 0L }, { null }) { _, _ ->
        error("Recovery status must not publish membership")
    }

    fun open(provision: Boolean): ManagedWriterRoot {
        val mode = if (provision) ManagedRootMode.PROVISION else ManagedRootMode.REOPEN
        val spec = ManagedRootSpec(root, bootstrap, owner.core, mode, ManagedPairMember.HOST)
        return ManagedWriterRoot.openHost(spec, ManagedHostAdmission(spec, owner, genesis) { key.copyOf() })
    }
}
