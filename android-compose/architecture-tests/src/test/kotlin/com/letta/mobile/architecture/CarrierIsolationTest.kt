package com.letta.mobile.architecture

import com.tngtech.archunit.core.importer.ClassFileImporter
import java.io.File
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import org.junit.jupiter.api.Test

/**
 * No shell code depends on the carrier type. A shell attaches to every node through the carrier SPI and `NodeSession`,
 * whether the node runs in this process or across Iroh. Only the carriers, the node's composition (`data.node`) and the
 * in-process node host (`data.node.embedded`), all in sharedLogic, hold or name a concrete carrier. The sharedLogic
 * checks read bytecode, so a carrier reached through an inferred type or a same-package reference counts; the source
 * check covers every module and source set by the qualified names and imports it writes.
 */
class CarrierIsolationTest {
    @Test
    fun `every concrete carrier lives in the carrier packages or the node's composition`() {
        val misplaced = PRODUCTION.misplacedCarriers(concreteCarriers)
        check(misplaced.isEmpty()) {
            "A concrete carrier outside the carrier packages and the node's composition can be reached by shell code " +
                "unchecked; move it, or widen the boundary on purpose:\n" + misplaced.joinToString("\n")
        }
    }

    @Test
    fun `no sharedLogic class outside the node's composition depends on a concrete carrier`() {
        val names = classFiles.map { it.name }.toSet()
        val missing = SHELL_CLASSES.filterNot { it in names }
        check(missing.isEmpty()) { "the bytecode scan must see the shell's attach path; missing $missing" }

        val violations = PRODUCTION.bytecodeViolations(classFiles, concreteCarriers)
        check(violations.isEmpty()) {
            "Shell code must reach a node through the carrier SPI, never a concrete carrier:\n" + violations.joinToString("\n")
        }
    }

    @Test
    fun `no production source outside the node's composition names a concrete carrier`() {
        val files = KotlinSourcePolicy.productionSourceRoots(projectRoot).flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" && !KotlinSourcePolicy.isGenerated(it.toPath()) }
        }
        val paths = files.map { projectRoot.relativize(it.toPath().toAbsolutePath().normalize()).invariantSeparatorsPathString }
        val unscanned = SHELL_MODULES.filter { module -> paths.none { it.startsWith("android-compose/$module/src/") } }
        check(unscanned.isEmpty()) { "the source scan must cover every shell module; it read nothing from $unscanned" }

        val violations = files.zip(paths).flatMap { (file, path) -> hits(file, path) }.sorted()
        check(violations.isEmpty()) {
            "Shell code must reach a node through the carrier SPI, never a concrete carrier:\n" + violations.joinToString("\n")
        }
    }

    private fun hits(file: File, path: String): List<String> {
        val text = file.readText()
        val packageName = PACKAGE.find(text)?.groupValues?.get(1).orEmpty()
        // The exemption belongs to the node's own module: another module declaring a composition package is a shell.
        if (path.startsWith(COMPOSITION_MODULE) && PRODUCTION.mayName(packageName)) return emptyList()
        return PRODUCTION.sourceHits(text, concreteCarriers).map { "$path: names $it" }
    }

    private companion object {
        const val CARRIER = "com.letta.mobile.data.node.carrier"
        const val COMPOSITION_MODULE = "android-compose/sharedLogic/src/"

        val PRODUCTION = CarrierBoundary(
            spiPackage = CARRIER,
            implementationPackages = listOf("$CARRIER.iroh"),
            composition = listOf("$CARRIER..", "com.letta.mobile.data.node", "com.letta.mobile.data.node.embedded.."),
        )

        /** Carriers the scan must find, or it checks nothing: one per package it reads them from. */
        val KNOWN_CARRIERS = setOf(
            "$CARRIER.InProcessNodeCarrier",
            "$CARRIER.iroh.IrohNodeCarrier",
            "com.letta.mobile.data.node.embedded.EmbeddedNodeHost",
        )

        /** The shell's attach path in sharedLogic, which the bytecode scan must cover. */
        val SHELL_CLASSES = listOf(
            "com.letta.mobile.data.node.attach.NodeSessionDialer",
            "com.letta.mobile.data.node.attach.NodeSessionAppServerTransport",
            "com.letta.mobile.data.transport.iroh.IrohChannelTransport",
        )

        /** The shells' own modules, which the source scan must read. */
        val SHELL_MODULES = listOf("app", "desktop", "sharedUI", "web", "plugin-view")

        val PACKAGE = Regex("""(?m)^\s*package\s+([\w.]+)""")

        val projectRoot: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot"))).toAbsolutePath().normalize()

        /** sharedLogic's JVM classes (commonMain, jvmAndAndroid and jvmMain compiled), read once for every check. */
        val classFiles: List<CarrierBoundary.ClassFile> by lazy {
            val classesDir = projectRoot.resolve("android-compose/sharedLogic/build/classes/kotlin/jvm/main")
            check(classesDir.toFile().isDirectory) { "Compile :sharedLogic:jvmMainClasses before this check" }
            readClassFiles(classesDir)
        }

        /** Found by ArchUnit from the candidate classes alone, so it reads a few hundred classes, not the module. */
        val concreteCarriers: Set<String> by lazy {
            val candidates = ClassFileImporter().importPaths(PRODUCTION.carrierCandidates(classFiles))
            PRODUCTION.concreteCarriers(candidates).also { found ->
                check(found.containsAll(KNOWN_CARRIERS)) { "the carrier scan found $found, which misses some of $KNOWN_CARRIERS" }
            }
        }
    }
}
