package com.letta.mobile.architecture

import java.io.File
import java.nio.file.Path
import java.util.IdentityHashMap
import kotlin.io.path.invariantSeparatorsPathString
import org.junit.jupiter.api.Test

/**
 * No shell code depends on the carrier type. A shell attaches to every node through the carrier SPI and `NodeSession`,
 * whether the node runs in this process or across Iroh. Only the carriers, the node's composition (`data.node`) and the
 * in-process node host (`data.node.embedded`), all in sharedLogic, hold, declare or name a concrete carrier.
 *
 * The JVM checks read the bytecode of sharedLogic, sharedUI and the desktop, so a carrier reached through an inferred
 * type, a property chain or a same-package reference counts. The source checks cover every module and source set,
 * including the Android-only and wasm ones no JVM class covers, by the names each file writes and the supertypes its
 * declarations name, read by the Kotlin compiler's parser.
 */
class CarrierIsolationTest {
    @Test
    fun `every concrete carrier lives in the carrier packages or the node's composition`() {
        val misplaced = PRODUCTION.misplacedCarriers(concreteCarriers, classFiles)
        check(misplaced.isEmpty()) {
            "A concrete carrier outside the carrier packages and the node's composition can be reached by shell code " +
                "unchecked; move it, or widen the boundary on purpose:\n" + misplaced.joinToString("\n")
        }
    }

    @Test
    fun `no JVM class outside the node's composition depends on a concrete carrier`() {
        val names = classFiles.map { it.name }.toSet()
        val missing = SHELL_CLASSES.filterNot { it in names }
        check(missing.isEmpty()) { "the bytecode scan must see the shells' attach paths; missing $missing" }

        val violations = PRODUCTION.bytecodeViolations(classFiles, concreteCarriers)
        check(violations.isEmpty()) {
            "Shell code must reach a node through the carrier SPI, never a concrete carrier:\n" + violations.joinToString("\n")
        }
    }

    @Test
    fun `no production source outside the node's composition names a concrete carrier`() {
        val violations = shellSources.flatMap { source ->
            PRODUCTION.sourceHits(source.file.readText(), source.parsed.imports, concreteCarriers).map { "${source.path}: names $it" }
        }.sorted()
        check(violations.isEmpty()) {
            "Shell code must reach a node through the carrier SPI, never a concrete carrier:\n" + violations.joinToString("\n")
        }
    }

    @Test
    fun `no production source outside the node's composition declares a carrier`() {
        val paths = IdentityHashMap<KotlinSource, String>().apply { shellSources.forEach { put(it.parsed, it.path) } }
        val violations = PRODUCTION.sourceImplementers(shellSources.map { it.parsed }, productionSources.map { it.parsed }, carrierTypes)
            .map { (source, what) -> "${paths.getValue(source)}: $what" }.sorted()
        check(violations.isEmpty()) {
            "Only the carrier packages and the node's composition implement the carrier SPI:\n" + violations.joinToString("\n")
        }
    }

    /** One production Kotlin file, its project-relative path, and what the Kotlin parser reads in it. */
    private class ProductionSource(val file: File, val path: String, val parsed: KotlinSource)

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

        /** The shells' attach paths, which the bytecode scan must cover: sharedLogic's, and the desktop's own node. */
        val SHELL_CLASSES = listOf(
            "com.letta.mobile.data.node.attach.NodeSessionDialer",
            "com.letta.mobile.data.node.attach.NodeSessionAppServerTransport",
            "com.letta.mobile.data.transport.iroh.IrohChannelTransport",
            "com.letta.mobile.desktop.DesktopIrohBindingsKt",
        )

        /** The shells' own modules, which the source scan must read. */
        val SHELL_MODULES = listOf("app", "desktop", "sharedUI", "web", "plugin-view")

        val projectRoot: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot"))).toAbsolutePath().normalize()

        /** Every production Kotlin source in every module, parsed once. */
        val productionSources: List<ProductionSource> by lazy {
            val files = KotlinSourcePolicy.productionSourceRoots(projectRoot).flatMap { root ->
                root.walkTopDown().filter { it.isFile && it.extension == "kt" && !KotlinSourcePolicy.isGenerated(it.toPath()) }
            }
            files.map { file ->
                val path = projectRoot.relativize(file.toPath().toAbsolutePath().normalize()).invariantSeparatorsPathString
                ProductionSource(file, path, KotlinSources.read(file.readText(), file.name))
            }.also { all ->
                val unscanned = SHELL_MODULES.filter { module -> all.none { it.path.startsWith("android-compose/$module/src/") } }
                check(unscanned.isEmpty()) { "the source scan must cover every shell module; it read nothing from $unscanned" }
            }
        }

        /**
         * The production sources outside the node's composition. The composition exemption belongs to the node's own
         * module: another module declaring a composition package is a shell.
         */
        val shellSources: List<ProductionSource> by lazy {
            productionSources.filterNot { it.path.startsWith(COMPOSITION_MODULE) && PRODUCTION.mayName(it.parsed.packageName) }
        }

        /**
         * The JVM classes of the node's module (sharedLogic: commonMain, jvmAndAndroid and jvmMain compiled) and of the
         * shells compiled for the JVM (sharedUI's JVM target and the desktop), read once for every check.
         */
        val classFiles: List<CarrierBoundary.ClassFile> by lazy {
            classRoot("android-compose/sharedLogic/build/classes/kotlin/jvm/main", inCompositionModule = true) +
                classRoot("android-compose/sharedUI/build/classes/kotlin/jvm/main", inCompositionModule = false) +
                classRoot("android-compose/desktop/build/classes/kotlin/main", inCompositionModule = false)
        }

        fun classRoot(relative: String, inCompositionModule: Boolean): List<CarrierBoundary.ClassFile> {
            val classesDir = projectRoot.resolve(relative)
            check(classesDir.toFile().isDirectory) { "Compile $relative before this check (architectureTest depends on it)" }
            return readClassFiles(classesDir, inCompositionModule = inCompositionModule)
        }

        /** The carrier types, found by ArchUnit from candidate classes alone, so it reads a few hundred classes. */
        val carrierClasses by lazy { PRODUCTION.importCarrierTypes(classFiles) }

        val carrierTypes: Set<String> by lazy { PRODUCTION.carrierTypeNames(carrierClasses) }

        val concreteCarriers: Set<String> by lazy {
            PRODUCTION.concreteCarriers(carrierClasses).also { found ->
                check(found.containsAll(KNOWN_CARRIERS)) { "the carrier scan found $found, which misses some of $KNOWN_CARRIERS" }
            }
        }
    }
}
