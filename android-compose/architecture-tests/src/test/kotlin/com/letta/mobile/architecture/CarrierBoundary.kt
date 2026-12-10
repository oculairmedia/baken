package com.letta.mobile.architecture

import com.tngtech.archunit.core.domain.JavaClasses
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes

/**
 * Who may name a concrete node carrier. A shell sees only the carrier SPI in [spiPackage] (`NodeCarrier`, `NodeLink`,
 * `NodePeerLink`, `NodeCallLane`). A class there that implements one of those interfaces is a concrete carrier, and so
 * is every class in an [implementationPackages] package. Only [composition] may depend on one: the carriers themselves
 * and the node's composition, which picks the carrier. A shell that named one would know whether its node runs in this
 * process or across Iroh.
 *
 * @property composition package identifiers: `a.b` is that package alone, `a.b..` adds its subpackages.
 */
internal class CarrierBoundary(
    private val spiPackage: String,
    private val implementationPackages: List<String>,
    private val composition: List<String>,
) {
    /** The top-level names of the concrete carriers among [classes] (which must include the SPI interfaces). */
    fun concreteCarriers(classes: JavaClasses): Set<String> {
        val spi = SPI_INTERFACES.map { "$spiPackage.$it" }
        val implementing = classes.filter { cls ->
            !cls.isInterface && inPackage(cls.packageName, spiPackage) && spi.any { cls.isAssignableTo(it) }
        }
        val implementation = classes.filter { cls -> implementationPackages.any { inPackage(cls.packageName, it) } }
        return (implementing + implementation).map { it.name.substringBefore('$') }.toSet()
    }

    /**
     * Every class file in [scanned] packages (subpackages included; `""` is all of them) under the class root
     * [classesDir], outside [composition], whose constant pool names one of the [concrete] carriers or a class in an
     * implementation package, as `class -> carrier`. A class file names every class it depends on (supertypes,
     * signatures, calls, the Kotlin metadata of inferred types), so this is its dependency set; reading the bytes
     * directly keeps a scan of a whole module to seconds. Fails when it finds no class file.
     */
    fun bytecodeViolations(classesDir: Path, concrete: Set<String>, scanned: List<String> = listOf("")): List<String> {
        val files = scanned.map { classesDir.resolve(it.replace('.', '/')) }.filter { Files.isDirectory(it) }.flatMap { dir ->
            Files.walk(dir).use { walk -> walk.filter { it.isRegularFile() && it.extension == "class" }.toList() }
        }
        check(files.isNotEmpty()) { "no class files for $scanned under $classesDir; the carrier boundary would check nothing" }
        val names = concrete.map { it.replace('.', '/') }
        val packages = implementationPackages.map { it.replace('.', '/') + "/" }
        return files.flatMap { file ->
            val owner = classesDir.relativize(file).invariantSeparatorsPathString.removeSuffix(".class").replace('/', '.')
            if (mayName(owner.substringBeforeLast('.', ""))) return@flatMap emptyList()
            // Latin-1 maps each byte to one char, so an ASCII class name in the constant pool is found as text.
            val text = String(file.readBytes(), Charsets.ISO_8859_1)
            val named = names.filter { name -> namesClass(text, name) } + packages.filter { it in text }
            named.map { "${owner.substringBefore('$')} -> ${it.removeSuffix("/").replace('/', '.')}" }
        }.distinct().sorted()
    }

    /** Whether a source file or class in [packageName] may name a concrete carrier. */
    fun mayName(packageName: String): Boolean = composition.any { id ->
        if (id.endsWith("..")) inPackage(packageName, id.removeSuffix("..")) else packageName == id
    }

    /**
     * The imports in [source] that bring one of the [concrete] carriers or an implementation package into scope: by
     * name, by a member of it, or by a star import when the carrier's simple name then appears in the file.
     */
    fun importHits(source: String, concrete: Set<String>): List<String> {
        val imports = IMPORT.findAll(source).map { it.groupValues[1].replace("`", "") }.toList()
        val stars = imports.filter { it.endsWith(".*") }.map { it.removeSuffix(".*") }.toSet()
        val named = imports.filter { isConcrete(it.removeSuffix(".*"), concrete) }
        val starred = concrete.filter { name ->
            name.substringBeforeLast('.') in stars && Regex("""\b${name.substringAfterLast('.')}\b""").containsMatchIn(source)
        }
        return named + starred.map { "$it (via a star import)" }
    }

    private fun isConcrete(name: String, concrete: Set<String>): Boolean =
        concrete.any { name == it || name.startsWith("$it.") } ||
            implementationPackages.any { name == it || inPackage(name.substringBeforeLast('.'), it) }

    private companion object {
        val SPI_INTERFACES = listOf("NodeCarrier", "NodeLink", "NodePeerLink", "NodeCallLane")
        val IMPORT = Regex("""(?m)^\s*import\s+([\w`]+(?:\.[\w`]+)*(?:\.\*)?)""")

        fun inPackage(packageName: String, root: String): Boolean = packageName == root || packageName.startsWith("$root.")

        /** Whether [text] holds the internal name [name] whole: followed by a nested-class `$`, a `;` or a non-name byte. */
        fun namesClass(text: String, name: String): Boolean {
            var at = text.indexOf(name)
            while (at >= 0) {
                val next = text.getOrNull(at + name.length)
                if (next == null || !(next.isLetterOrDigit() || next == '_')) return true
                at = text.indexOf(name, at + 1)
            }
            return false
        }
    }
}
