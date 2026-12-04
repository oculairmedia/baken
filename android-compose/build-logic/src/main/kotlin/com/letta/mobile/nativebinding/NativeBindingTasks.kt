package com.letta.mobile.nativebinding

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Writes the native image's reachability metadata for the native-binding surface as a classpath
 * resource (`META-INF/native-image/<group>/<name>/reachability-metadata.json`), which native-image
 * reads from every classpath entry. Fails when first-party code uses a JNA type that no binding in
 * [NativeBindingSurface] covers, naming the class that uses it.
 */
@CacheableTask
abstract class GenerateNativeBindingMetadataTask : DefaultTask() {
    /** The runtime classpath and the module's own classes. */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** A fingerprint of the declaration, so editing it reruns the task. */
    @get:Input
    abstract val surfaceFingerprint: Property<String>

    @get:Input
    abstract val resourcePath: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val surface = NativeBindingSurface
        val index = ClassIndex.scan(classpath.files, surface::isFirstParty)
        val result = ReachabilityMetadata.compute(index, surface)
        if (result.uncovered.isNotEmpty()) {
            val lines = result.uncovered.joinToString("\n") { "  ${it.type}  (used by ${it.user})" }
            throw GradleException(
                "These JNA types are used by first-party code but no binding in build-logic's " +
                    "NativeBindingSurface covers them, so the native image would not register them:\n$lines\n" +
                    "Add them (or their package) to NativeBindingSurface.bindings.",
            )
        }
        val out = outputDirectory.get().asFile
        out.deleteRecursively()
        val file = out.resolve(resourcePath.get())
        file.parentFile.mkdirs()
        file.writeText(result.toJson())
        logger.lifecycle("Native-binding metadata: ${result.reflection.size} entries -> $file")
    }
}

/** Writes [R8KeepRules] to the committed consumer keep rules file of the module that owns the bindings. */
abstract class GenerateNativeBindingKeepRulesTask : DefaultTask() {
    @get:OutputFile
    abstract val rulesFile: RegularFileProperty

    @TaskAction
    fun generate() {
        rulesFile.get().asFile.writeText(R8KeepRules.render())
    }
}
