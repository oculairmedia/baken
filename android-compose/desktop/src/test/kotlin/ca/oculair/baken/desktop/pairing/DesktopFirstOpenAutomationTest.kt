package ca.oculair.baken.desktop.pairing

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.desktop.pairing.DesktopFirstOpenPorts.Companion.skipsFirstOpenForAutomation
import ca.oculair.baken.data.shell.ShellRouteWalk
import ca.oculair.baken.data.smoke.NativeProbeRun
import ca.oculair.baken.data.transport.iroh.readiness.IrohReadinessProbe
import ca.oculair.baken.ui.perf.UnattendedPerfRun
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An automated launch (perf run, native smoke) skips Welcome; a real first open still lands on it. */
class DesktopFirstOpenAutomationTest {
    private val firstDevice = LettaConfig("desktop-test", LettaConfig.Mode.SELF_HOSTED, "http://127.0.0.1:8283")

    private fun unchosenPorts() = DesktopFirstOpenPorts(hasChosen = false, save = {}, firstDevice = firstDevice)

    /** Runs [block] with exactly [set] among the automation properties set, restoring every one afterwards. */
    private fun <T> withAutomation(set: Map<String, String>, block: () -> T): T {
        val names = listOf(UnattendedPerfRun.PROPERTY, NativeProbeRun.PROPERTY, ShellRouteWalk.PROPERTY, IrohReadinessProbe.PROPERTY)
        val previous = names.associateWith { System.getProperty(it) }
        names.forEach { System.clearProperty(it) }
        set.forEach { (name, value) -> System.setProperty(name, value) }
        try {
            return block()
        } finally {
            previous.forEach { (name, value) -> if (value == null) System.clearProperty(name) else System.setProperty(name, value) }
        }
    }

    private fun withProperty(name: String, value: String, block: () -> Unit) = withAutomation(mapOf(name to value), block)

    @Test
    fun `an unchosen desktop without automation opens on Welcome`() {
        withAutomation(emptyMap()) {
            assertFalse(skipsFirstOpenForAutomation())
            assertTrue(unchosenPorts().firstOpen)
        }
    }

    @Test
    fun `the perf run skips Welcome`() {
        withProperty(UnattendedPerfRun.PROPERTY, "/tmp/perf-report.txt") {
            assertTrue(skipsFirstOpenForAutomation())
            assertFalse(unchosenPorts().firstOpen)
        }
    }

    @Test
    fun `the native smoke probe launch skips Welcome`() {
        withProperty(NativeProbeRun.PROPERTY, "/tmp/probes.txt") {
            assertTrue(skipsFirstOpenForAutomation())
            assertFalse(unchosenPorts().firstOpen)
        }
    }

    @Test
    fun `a blank automation property is not automation`() {
        assertFalse(skipsFirstOpenForAutomation { if (it == UnattendedPerfRun.PROPERTY) " " else null })
    }

    @Test
    fun `a desktop that already chose never opens on Welcome`() {
        assertFalse(DesktopFirstOpenPorts(hasChosen = true, save = {}, firstDevice = firstDevice).firstOpen)
    }
}
