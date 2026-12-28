package ca.oculair.baken.data.node.managed

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.node.core.device.DevicePins
import java.io.File
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import kotlin.test.BeforeTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@EnabledOnOs(OS.LINUX)
internal class ManagedHostAdmissionTest {
    @TempDir
    lateinit var directory: File

    @BeforeTest
    fun requireNativeLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run managed host contracts")
    }

    @Test
    fun growthKeepsReservationAndSecondOwnerAndDirtyReopenFail(): Unit {
        val fixture = Fixture(directory.canonicalFile)
        val spec = fixture.provision
        val reopen = spec.copy(mode = ManagedRootMode.REOPEN)
        fixture.open(spec).use { owner ->
            val writer = owner.handoff()
            spec.membership.appendText("\n00")
            writer.verifyBackend(writer.backend)
            assertEquals("Managed root already has a local owner", assertFailsWith<IllegalStateException> {
                fixture.open(reopen)
            }.message)
        }
        assertEquals("Previous managed generation did not stop cleanly", assertFailsWith<IllegalStateException> {
            fixture.open(reopen)
        }.message)
    }

    @Test
    fun cleanReopenKeepsStoreAndRejectsLegacyReservation(): Unit {
        val fixture = Fixture(directory.canonicalFile)
        val spec = fixture.provision
        val reopen = spec.copy(mode = ManagedRootMode.REOPEN)
        fixture.open(spec).use { owner ->
            val writer = owner.handoff()
            owner.admitWork()
            writer.store.resolve(spec.identity).apply {
                check(mkdirs())
                resolve("node.sqlite").writeText("test store")
                resolve("genesis-v1.txt").writeText("test genesis marker")
            }
            val stopped = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ProcessHandle::class.java)) { _, method, _ ->
                check(method.name == "isAlive")
                false
            } as ProcessHandle
            owner.sealStopped(stopped)
        }
        val reservation = spec.root.resolve("owner-v3")
        val hostRecord = reservation.readText()
        reservation.writeText(hostRecord.replaceFirst("runtime-host-only-v1", "runtime-host-v3") + "\nlegacy-digest")
        assertEquals("Managed version, identity or enrollment changed", assertFailsWith<IllegalStateException> {
            fixture.open(reopen)
        }.message)
        reservation.writeText(hostRecord)
        fixture.open(reopen).use { owner ->
            assertEquals("test store", owner.handoff().store.resolve(spec.identity).resolve("node.sqlite").readText())
        }
    }

    @Test
    fun wrongGenesisKeyCannotAdmitHost(): Unit {
        val fixture = Fixture(directory.canonicalFile)
        assertFailsWith<IllegalStateException> {
            fixture.open(fixture.provision) { ByteArray(32) { 9 } }
        }
    }

    private class Fixture(directory: File) {
        private val key = ByteArray(32) { 7 }
        private val genesis = signGenesisOp(key, GenesisRequest(null, null, ByteArray(16), 0uL))
        private val owner = DevicePins("ab".repeat(32), nodeIdOfSecretKey(key))
        private val bootstrap = directory.resolve("membership").apply {
            writeText("${genesis.opId}\n${genesis.envelope.toHexString()}")
        }
        val provision = ManagedRootSpec(directory.resolve("managed"), bootstrap, owner.core,
            ManagedRootMode.PROVISION, ManagedPairMember.HOST)

        fun open(spec: ManagedRootSpec, loadKey: () -> ByteArray = { key.copyOf() }) =
            ManagedWriterRoot.openHost(spec, ManagedHostAdmission(spec, owner, genesis, loadKey))
    }
}
