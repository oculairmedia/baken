package ca.oculair.baken.docs

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

/** Compiler-derived public signatures for every module included in API documentation. */
class ApiContractPlugin : Plugin<Project> {
    @OptIn(ExperimentalAbiValidation::class)
    override fun apply(project: Project) {
        listOf("org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.jvm").forEach { plugin ->
            project.pluginManager.withPlugin(plugin) {
                val abi = project.extensions.getByType(KotlinBaseExtension::class.java).abiValidation
                abi.referenceDumpDir.set(project.layout.projectDirectory.dir("api"))
                if (plugin == "org.jetbrains.kotlin.multiplatform") {
                    val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
                    kotlin.targets.matching { it.name == "hostNative" }.configureEach {
                        // Both consumers use the same generated dump; only its target labels change.
                        val moduleName = project.name
                        project.tasks.matching { it.name == "internalDumpKotlinAbi" }.configureEach {
                            doLast {
                                outputs.files.singleFile.resolve("$moduleName.klib.api").takeIf { it.isFile }?.let { file ->
                                    val original = file.readText()
                                    val normalized = normalizeHostNativeLabels(original)
                                    if (normalized != original) file.writeText(normalized)
                                }
                            }
                        }
                    }
                }
                project.tasks.register("apiCheck") {
                    group = "verification"
                    description = "Compare public API with the reviewed, checked-in compiler dump."
                    dependsOn(abi.checkTaskProvider)
                }
                project.tasks.register("apiDump") {
                    group = "documentation"
                    description = "Update public API dumps for review alongside package overviews."
                    dependsOn(abi.updateTaskProvider)
                }
            }
        }
    }
}

private val hostNativeTarget = Regex("\\b(?:linuxX64|mingwX64|macosArm64)\\.hostNative\\b")

internal fun normalizeHostNativeLabels(dump: String): String =
    Regex("(?m)^// Targets: \\[.*?]").replace(dump) { labels ->
        hostNativeTarget.replace(labels.value, "linuxX64.hostNative")
    }
