package com.letta.mobile.macrobenchmark

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** Optional -Pandroid.testInstrumentationRunnerArguments.bakenCore=on|off, outside measured iterations. */
class CoreBenchmarkRule(private val targetPackage: String) : TestRule {
    override fun apply(base: Statement, description: Description): Statement {
        val argument = InstrumentationRegistry.getArguments().getString("bakenCore") ?: return base
        require(argument == "on" || argument == "off") { "bakenCore must be on or off" }
        return object : Statement() {
            override fun evaluate() {
                val previous = configure(null)
                try {
                    configure(argument == "on")
                    base.evaluate()
                } finally {
                    configure(previous)
                }
            }
        }
    }

    private fun configure(enabled: Boolean?): Boolean {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val extra = enabled?.let { " --ez enabled $it" }.orEmpty()
        val response = device.executeShellCommand(
            "am broadcast --include-stopped-packages -n $targetPackage/com.letta.mobile.probes.CoreBenchmarkReceiver$extra",
        )
        val actual = when (Regex("""result=(\d+)""").find(response)?.groupValues?.get(1)) {
            "100" -> false
            "101" -> true
            else -> error("Core node setup failed. Check the target ABI and -PbakenCoreJniLibs. $response")
        }
        check(enabled == null || actual == enabled) { "Core node switch did not take effect" }
        if (enabled != null) device.executeShellCommand("am force-stop $targetPackage")
        return actual
    }
}
