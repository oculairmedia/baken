package com.letta.mobile.architecture

import com.tngtech.archunit.core.importer.ClassFileImporter
import java.io.File
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import org.junit.jupiter.api.Test

/**
 * No shell code depends on the carrier type. A shell attaches to every node through the carrier SPI and `NodeSession`,
 * whether the node runs in this process or across Iroh. Only the carriers, the node's composition (`data.node`) and the
 * in-process node host (`data.node.embedded`) name a concrete carrier. The sharedLogic check reads bytecode, so a
 * carrier reached through an inferred type or a same-package reference counts; the source check covers every other
 * module and source set by its imports.
 */
class CarrierIsolationTest {
    @Test
    fun `no sharedLogic class outside the node's composition depends on a concrete carrier`() {
        val missing = SHELL_CLASSES.filterNot { classesDir.resolve(it.replace('.', '/') + ".class").isRegularFile() }
        check(missing.isEmpty()) { "the bytecode scan must see the shell's attach path; missing $missing" }

        val violations = PRODUCTION.bytecodeViolations(classesDir, concreteCarriers)
        check(violations.isEmpty()) {
            "Shell code must reach a node through the carrier SPI, never a concrete carrier:\n" + violations.joinToString("\n")
        }
    }

    @Test
    fun `no production source outside the node's composition imports a concrete carrier`() {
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
        if (PRODUCTION.mayName(packageName)) return emptyList()
        return PRODUCTION.importHits(text, concreteCarriers).map { "$path: imports $it" }
    }

    private companion object {
        const val CARRIER = "com.letta.mobile.data.node.carrier"

        val PRODUCTION = CarrierBoundary(
            spiPackage = CARRIER,
            implementationPackages = listOf("$CARRIER.iroh"),
            composition = listOf("$CARRIER..", "com.letta.mobile.data.node", "com.letta.mobile.data.node.embedded.."),
        )

        /** Carriers the scan must find, or it checks nothing. */
        val KNOWN_CARRIERS = setOf("$CARRIER.InProcessNodeCarrier", "$CARRIER.iroh.IrohNodeCarrier")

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

        val classesDir: Path by lazy {
            projectRoot.resolve("android-compose/sharedLogic/build/classes/kotlin/jvm/main").also { dir ->
                check(dir.toFile().isDirectory) { "Compile :sharedLogic:jvmMainClasses before this check" }
            }
        }

        /** Found from the carrier packages' bytecode alone, so ArchUnit imports a few dozen classes, not the module. */
        val concreteCarriers: Set<String> by lazy {
            val carrierClasses = ClassFileImporter()
                .withImportOption { location -> location.contains("/${CARRIER.replace('.', '/')}/") }
                .importPaths(listOf(classesDir))
            PRODUCTION.concreteCarriers(carrierClasses).also { found ->
                check(found.containsAll(KNOWN_CARRIERS)) { "the carrier scan found $found, which misses some of $KNOWN_CARRIERS" }
            }
        }
    }
}
