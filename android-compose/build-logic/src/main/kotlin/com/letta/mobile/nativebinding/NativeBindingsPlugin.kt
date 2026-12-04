package com.letta.mobile.nativebinding

import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.SourceSetContainer
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * `com.letta.mobile.native-bindings`: wires [NativeBindingSurface] into a module.
 *
 * - A Kotlin Multiplatform library with an Android target (the module that owns the bindings) ships
 *   the committed [R8KeepRules] file, [CONSUMER_RULES_FILE], as its consumer keep rules, so every
 *   minified app that depends on it keeps the bindings. `generateNativeBindingKeepRules` rewrites the
 *   file; build-logic's tests fail when it is stale.
 * - A JVM application (desktop) generates the native image's reachability metadata from its runtime
 *   classpath into its resources, and fails the build when first-party code uses an uncovered JNA type.
 */
class NativeBindingsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.withPlugin("com.android.kotlin.multiplatform.library") {
            val rules = project.layout.projectDirectory.file(CONSUMER_RULES_FILE)
            project.tasks.register("generateNativeBindingKeepRules", GenerateNativeBindingKeepRulesTask::class.java) {
                group = "native bindings"
                description = "Rewrites $CONSUMER_RULES_FILE from build-logic's NativeBindingSurface."
                rulesFile.set(rules)
            }
            val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kotlin.targets.withType(KotlinMultiplatformAndroidLibraryTarget::class.java).configureEach {
                optimization.consumerKeepRules.publish = true
                optimization.consumerKeepRules.file(rules.asFile)
            }
        }
        project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
            val main = sourceSets.getByName("main")
            val generate = project.tasks.register("generateNativeBindingMetadata", GenerateNativeBindingMetadataTask::class.java) {
                group = "native bindings"
                description = "Generates the native image's reachability metadata for the native-binding surface."
                classpath.from(project.configurations.getByName(main.runtimeClasspathConfigurationName))
                classpath.from(main.output.classesDirs)
                surfaceFingerprint.set(NativeBindingSurface.fingerprint())
                resourcePath.set("META-INF/native-image/com.letta.mobile/${project.name}-native-bindings/reachability-metadata.json")
                outputDirectory.set(project.layout.buildDirectory.dir("generated/native-bindings/resources"))
            }
            main.resources.srcDir(generate)
        }
    }

    companion object {
        /** The committed consumer keep rules, relative to the owning module. */
        const val CONSUMER_RULES_FILE = "native-bindings.pro"
    }
}
