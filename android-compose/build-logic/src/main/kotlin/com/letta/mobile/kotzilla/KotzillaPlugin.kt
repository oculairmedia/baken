package com.letta.mobile.kotzilla

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

/**
 * `com.letta.mobile.kotzilla`: Kotzilla observability, on request only (`-Pkotzilla=true`), with the
 * runtime SDK only and without the plugin's Compose instrumentation, on every platform that uses it
 * (:app and :desktop). Without the property the module is left Kotzilla-free (release builds).
 *
 * The instrumentation is a Kotlin compiler plugin built against Kotlin 2.4, and it does not load under
 * the repo's Kotlin 2.5.0: Kotzilla 2.3.3's still registers the legacy ComponentRegistrar (removed in
 * Kotlin 2.4.21), so the compiler fails with NoClassDefFoundError: ComponentRegistrar, and 3.0.1's
 * (which splits the legacy registrar out and does load on 2.4.21) fails registering its IR extensions
 * with `NoSuchFieldError: CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY`. Its `composeInstrumentation`
 * switch cannot help: the plugin reads it while being applied and still passes the jar. So the plugin's
 * -Xplugin/-P arguments come off every Kotlin compilation of the module, after the plugin's own
 * afterEvaluate has added them; the SDK dependency, the generated `io.kotzilla.generated` config and
 * the Android ContentProvider injection stay. Remove this (and apply the Kotzilla plugin directly)
 * once Kotzilla ships a compiler plugin that supports Kotlin 2.5.
 *
 * Apply it after the platform plugins (`com.android.application`, `org.jetbrains.kotlin.jvm`).
 */
class KotzillaPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        if (project.providers.gradleProperty(PROPERTY).orNull != "true") return
        project.pluginManager.apply(KOTZILLA_PLUGIN_ID)
        project.afterEvaluate {
            tasks.withType(KotlinCompilationTask::class.java).configureEach {
                val args = compilerOptions.freeCompilerArgs
                args.set(withoutKotzillaCompilerPlugin(args.get()))
            }
        }
    }

    companion object {
        const val PROPERTY = "kotzilla"
        const val KOTZILLA_PLUGIN_ID = "io.kotzilla.kotzilla-plugin"

        /** [args] without the Kotzilla compiler plugin's `-Xplugin=` jar and its `-P plugin:io.kotzilla...` options. */
        fun withoutKotzillaCompilerPlugin(args: List<String>): List<String> {
            val kept = mutableListOf<String>()
            var index = 0
            while (index < args.size) {
                val arg = args[index]
                when {
                    arg.startsWith("-Xplugin=") && arg.contains("kotzilla-plugin") -> index += 1
                    arg == "-P" && args.getOrNull(index + 1)?.startsWith("plugin:io.kotzilla.") == true -> index += 2
                    else -> {
                        kept += arg
                        index += 1
                    }
                }
            }
            return kept
        }
    }
}
