package ca.oculair.baken.macrobenchmark

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.By
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsOpenBenchmark {
    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @get:Rule
    val coreNode = CoreBenchmarkRule(TARGET_PACKAGE)

    @Test
    fun coldSettings() = opening(StartupMode.COLD)

    @Test
    fun warmReturn() = opening(StartupMode.WARM)

    private fun opening(mode: StartupMode) {
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            iterations = 30,
            startupMode = mode,
            compilationMode = CompilationMode.Partial(),
            setupBlock = { pressHome() },
        ) {
            startActivityAndWait()
            check(device.wait(Until.gone(By.textStartsWith("Loading conversations")), LOADING_MS)) { "Home is still loading" }
            if (mode == StartupMode.WARM) {
                openSettings()
                device.pressBack()
                check(device.wait(Until.gone(By.text("Search settings")), WAIT_MS))
            }
            openSettings()
        }
    }

    private fun MacrobenchmarkScope.openSettings() {
        checkNotNull(device.wait(Until.findObject(By.desc("Agents and conversations")), WAIT_MS)).click()
        checkNotNull(device.wait(Until.findObject(By.text("Settings")), WAIT_MS)).click()
        check(device.wait(Until.hasObject(By.text("Search settings")), WAIT_MS))
        device.waitForIdle()
    }

    private companion object {
        const val TARGET_PACKAGE = "ca.oculair.baken.benchmark"
        const val WAIT_MS = 10_000L
        const val LOADING_MS = 60_000L
    }
}
