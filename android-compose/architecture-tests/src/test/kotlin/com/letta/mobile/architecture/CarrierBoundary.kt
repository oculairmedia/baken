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
 * `NodePeerLink`, `NodeCallLane`). Any class that implements one of those interfaces is a concrete carrier, and so is
 * every class in an [implementationPackages] package. Only [composition] may hold or depend on one: the carriers
 * themselves and the node's composition, which picks the carrier. A shell that named one would know whether its node
 * runs in this process or across Iroh.
 *
 * @property composition package identifiers: `a.b` is that package alone, `a.b..` adds its subpackages.
 */
internal class CarrierBoundary(
    private val spiPackage: String,
    private val implementationPackages: List<String>,
    private val composition: List<String>,
) {
    /** One compiled class: its binary name, its file, and its bytes as Latin-1 text (one char per byte). */
    class ClassFile(val name: String, val path: Path, val text: String) {
        val packageName: String get() = name.substringBeforeLast('.', "")

        /** Whether the constant pool holds [internalName] whole: followed by a nested-class `$`, a `;` or a non-name byte. */
        fun names(internalName: String): Boolean {
            var at = text.indexOf(internalName)
            while (at >= 0) {
                if (text.getOrNull(at + internalName.length)?.isNamePart() != true) return true
                at = text.indexOf(internalName, at + 1)
            }
            return false
        }
    }

    /**
     * The class files that can be a concrete carrier, for ArchUnit to read: every class in an implementation package,
     * and every class anywhere whose constant pool names an SPI interface (a class names each interface it implements,
     * and the SPI interfaces name themselves). A class that extends a concrete carrier without naming the SPI is not
     * here, but it names that carrier, so [bytecodeViolations] reports it outside [composition].
     */
    fun carrierCandidates(classes: List<ClassFile>): List<Path> {
        val spi = SPI_INTERFACES.map { "$spiPackage.$it".replace('.', '/') }
        return classes.filter { cls ->
            implementationPackages.any { cls.packageName.isWithin(it) } || spi.any { cls.names(it) }
        }.map { it.path }
    }

    /** The top-level names of the concrete carriers among [classes] (which must include the SPI interfaces). */
    fun concreteCarriers(classes: JavaClasses): Set<String> {
        val spi = SPI_INTERFACES.map { "$spiPackage.$it" }
        val implementing = classes.filter { cls -> !cls.isInterface && spi.any { cls.isAssignableTo(it) } }
        val implementation = classes.filter { cls -> implementationPackages.any { cls.packageName.isWithin(it) } }
        return (implementing + implementation).map { it.name.substringBefore('$') }.toSet()
    }

    /** The [concrete] carriers that live outside [composition], where a shell could reach them unchecked. */
    fun misplacedCarriers(concrete: Set<String>): List<String> =
        concrete.filterNot { mayName(it.substringBeforeLast('.', "")) }.sorted()

    /**
     * Every class among [classes] outside [composition] whose constant pool names one of the [concrete] carriers or a
     * class in an implementation package, as `class -> carrier`. A class file names every class it depends on
     * (supertypes, signatures, calls, the Kotlin metadata of inferred types), so this is its dependency set.
     */
    fun bytecodeViolations(classes: List<ClassFile>, concrete: Set<String>): List<String> {
        val names = concrete.map { it.replace('.', '/') }
        val packages = implementationPackages.map { it.replace('.', '/') + "/" }
        return classes.flatMap { cls ->
            if (mayName(cls.packageName)) return@flatMap emptyList()
            val named = names.filter { cls.names(it) } + packages.filter { it in cls.text }
            named.map { "${cls.name.substringBefore('$')} -> ${it.removeSuffix("/").replace('/', '.')}" }
        }.distinct().sorted()
    }

    /** Whether a source file or class in [packageName] may name a concrete carrier. */
    fun mayName(packageName: String): Boolean = composition.any { id ->
        if (id.endsWith("..")) packageName.isWithin(id.removeSuffix("..")) else packageName == id
    }

    /**
     * What in [source] names one of the [concrete] carriers or the implementation packages: a fully qualified name
     * anywhere (an import, a member import, a type or call written out in full), or a star import of a carrier's package
     * when the carrier's simple name then appears in the file. SPI names never count.
     */
    fun sourceHits(source: String, concrete: Set<String>): List<String> {
        val qualified = concrete.filter { it.writtenInFull().containsMatchIn(source) }
        val implementation = implementationPackages.flatMap { pkg ->
            Regex("""(?<![\w.])${Regex.escape(pkg)}\.(\w+|\*)""").findAll(source).map { "$pkg.${it.groupValues[1]}" }
        }
        val stars = IMPORT.findAll(source).map { it.groupValues[1].replace("`", "") }
            .filter { it.endsWith(".*") }.map { it.removeSuffix(".*") }.toSet()
        val starred = (concrete - qualified.toSet()).filter { name ->
            name.substringBeforeLast('.') in stars && Regex("""\b${name.substringAfterLast('.')}\b""").containsMatchIn(source)
        }
        return (qualified + implementation + starred.map { "$it (via a star import)" }).distinct()
    }

    private companion object {
        val SPI_INTERFACES = listOf("NodeCarrier", "NodeLink", "NodePeerLink", "NodeCallLane")
        val IMPORT = Regex("""(?m)^\s*import\s+([\w`]+(?:\.[\w`]+)*(?:\.\*)?)""")

        /** This qualified name written out in full: not inside a longer name, though a member or nested class may follow. */
        fun String.writtenInFull(): Regex = Regex("""(?<![\w.])${Regex.escape(this)}(?!\w)""")
    }
}

/** Whether this package is [root] or one of its subpackages. */
private fun String.isWithin(root: String): Boolean = this == root || startsWith("$root.")

private fun Char.isNamePart(): Boolean = isLetterOrDigit() || this == '_'

/**
 * Every class file under the class root [classesDir] in the [scanned] packages (subpackages included; `""` is all of
 * them), read once. Fails when it finds none, so a moved output directory cannot pass a check by reading nothing.
 */
internal fun readClassFiles(classesDir: Path, scanned: List<String> = listOf("")): List<CarrierBoundary.ClassFile> {
    val files = scanned.map { classesDir.resolve(it.replace('.', '/')) }.filter { Files.isDirectory(it) }.flatMap { dir ->
        Files.walk(dir).use { walk -> walk.filter { it.isRegularFile() && it.extension == "class" }.toList() }
    }.distinct()
    check(files.isNotEmpty()) { "no class files for $scanned under $classesDir; the carrier boundary would check nothing" }
    return files.map { file ->
        val name = classesDir.relativize(file).invariantSeparatorsPathString.removeSuffix(".class").replace('/', '.')
        CarrierBoundary.ClassFile(name, file, String(file.readBytes(), Charsets.ISO_8859_1))
    }
}
