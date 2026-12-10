package com.letta.mobile.architecture

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes

/**
 * Who may name a concrete node carrier. A shell sees only the carrier SPI in [spiPackage] (`NodeCarrier`, `NodeLink`,
 * `NodePeerLink`, `NodeCallLane`). Any class that implements one of those interfaces, directly or through other types,
 * is a concrete carrier, and so is every class in an [implementationPackages] package. Only [composition] may hold or
 * depend on one: the carriers themselves and the node's composition, which picks the carrier. A shell that named one
 * would know whether its node runs in this process or across Iroh.
 *
 * @property composition package identifiers: `a.b` is that package alone, `a.b..` adds its subpackages.
 */
internal class CarrierBoundary(
    private val spiPackage: String,
    private val implementationPackages: List<String>,
    private val composition: List<String>,
) {
    /**
     * One compiled class: its binary name, its file, its bytes as Latin-1 text (one char per byte), and whether it was
     * compiled from the node's own module, the only one where the [composition] packages are the composition.
     */
    class ClassFile(val name: String, val path: Path, val text: String, val inCompositionModule: Boolean = true) {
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

    private val spi = SPI_INTERFACES.map { "$spiPackage.$it" }

    /**
     * The carrier types among [classes], read by ArchUnit: the SPI interfaces and every class or interface that
     * implements or extends one, through any chain of types. ArchUnit reads only candidates: the implementation
     * packages and every class whose constant pool names a carrier type found so far, starting from the SPI. A subtype
     * names each of its direct supertypes, so repeating until no new carrier type turns up finds them all without
     * reading the whole module.
     */
    fun importCarrierTypes(classes: List<ClassFile>): JavaClasses {
        var known = spi.toSet()
        while (true) {
            val imported = importCandidates(classes, known)
            val found = carrierTypeNames(imported)
            if (found == known) return imported
            known = found
        }
    }

    private fun importCandidates(classes: List<ClassFile>, types: Set<String>): JavaClasses {
        val internal = types.map { it.replace('.', '/') }
        val candidates = classes.filter { cls ->
            implementationPackages.any { cls.packageName.isWithin(it) } || internal.any { cls.names(it) }
        }
        return ClassFileImporter().importPaths(candidates.map { it.path })
    }

    /** The top-level names of every carrier type in [imported]: the SPI and everything assignable to it. */
    fun carrierTypeNames(imported: JavaClasses): Set<String> =
        imported.filter { cls -> spi.any { cls.isAssignableTo(it) } }.map { it.name.substringBefore('$') }.toSet()

    /** The top-level names of the concrete carriers in [imported]: implementing classes and the implementation packages. */
    fun concreteCarriers(imported: JavaClasses): Set<String> {
        val implementing = imported.filter { cls -> !cls.isInterface && spi.any { cls.isAssignableTo(it) } }
        val implementation = imported.filter { cls -> implementationPackages.any { cls.packageName.isWithin(it) } }
        return (implementing + implementation).map { it.name.substringBefore('$') }.toSet()
    }

    /**
     * The [concrete] carriers that live outside [composition], or that another module than the node's declares (in
     * [classes]) whatever its package, where a shell could reach them unchecked.
     */
    fun misplacedCarriers(concrete: Set<String>, classes: List<ClassFile>): List<String> {
        val foreign = classes.filterNot { it.inCompositionModule }.map { it.name.substringBefore('$') }.toSet()
        return concrete.filter { it in foreign || !mayName(it.substringBeforeLast('.', "")) }.sorted()
    }

    /**
     * Every class among [classes] outside [composition] whose constant pool names one of the [concrete] carriers or a
     * class in an implementation package, as `class -> carrier`. A class file names every class it depends on
     * (supertypes, signatures, calls, the Kotlin metadata of inferred types), so this is its dependency set. Only a
     * class compiled from the node's own module is exempt by its package: another module cannot opt out by declaring a
     * composition package.
     */
    fun bytecodeViolations(classes: List<ClassFile>, concrete: Set<String>): List<String> {
        val names = concrete.map { it.replace('.', '/') }
        val packages = implementationPackages.map { it.replace('.', '/') + "/" }
        return classes.flatMap { cls ->
            if (cls.inCompositionModule && mayName(cls.packageName)) return@flatMap emptyList()
            val named = names.filter { cls.names(it) } + packages.filter { it in cls.text }
            named.map { "${cls.name.substringBefore('$')} -> ${it.removeSuffix("/").replace('/', '.')}" }
        }.distinct().sorted()
    }

    /** Whether a source file or class in [packageName] may name a concrete carrier. */
    fun mayName(packageName: String): Boolean = composition.any { id ->
        if (id.endsWith("..")) packageName.isWithin(id.removeSuffix("..")) else packageName == id
    }

    /**
     * What a source file with [text] and the parsed [imports] names of the [concrete] carriers or the implementation
     * packages: a fully qualified name anywhere (an import under any alias, a member import, a type or call written out
     * in full, backticks or not), or a star import of a carrier's package when the carrier's simple name then appears in
     * the file. SPI names never count.
     */
    fun sourceHits(text: String, imports: List<KotlinImport>, concrete: Set<String>): List<String> {
        val code = text.replace("`", "")
        val qualified = concrete.filter { it.writtenInFull().containsMatchIn(code) }
        val implementation = implementationPackages.flatMap { pkg ->
            Regex("""(?<![\w.])${Regex.escape(pkg)}\.(\w+|\*)""").findAll(code).map { "$pkg.${it.groupValues[1]}" }
        }
        val stars = imports.filter { it.allUnder }.map { it.name }.toSet()
        val starred = (concrete - qualified.toSet()).filter { name ->
            name.substringBeforeLast('.') in stars && Regex("""\b${name.substringAfterLast('.')}\b""").containsMatchIn(code)
        }
        return (qualified + implementation + starred.map { "$it (via a star import)" }).distinct()
    }

    /**
     * The classes and objects declared in [shell], named or anonymous, that implement one of the carrier [types] (simple
     * names compared), with what each is. A class or interface declared in [shell] that implements a carrier type is a
     * carrier type too, and so is a type alias of one declared anywhere in [all], so a carrier reached through a shell's
     * own interface, superclass or alias is found. The caller passes as [shell] the sources outside [composition]: a
     * carrier declared there is a carrier a shell owns.
     */
    fun sourceImplementers(shell: List<KotlinSource>, all: List<KotlinSource>, types: Set<String>): List<Pair<KotlinSource, String>> {
        val carriers = types.map { it.substringAfterLast('.') }.toMutableSet()
        val declarations = shell.flatMap { it.declarations }.filter { it.name.isNotEmpty() }
        val aliases = all.flatMap { it.typeAliases }
        do {
            val found = declarations.filter { it.extendsAny(carriers) }.map { it.name } +
                aliases.filter { it.target in carriers }.map { it.name }
        } while (carriers.addAll(found))
        return shell.flatMap { source ->
            source.declarations.filter { !it.isInterface && it.extendsAny(carriers) }.map { declaration ->
                source to declaration.name.ifEmpty { "an object implementing ${declaration.supertypes.first { it in carriers }}" }
            }
        }
    }

    private companion object {
        val SPI_INTERFACES = listOf("NodeCarrier", "NodeLink", "NodePeerLink", "NodeCallLane")

        fun KotlinDeclaration.extendsAny(types: Set<String>): Boolean = supertypes.any { it in types }

        /** This qualified name written out in full: not inside a longer name, though a member or nested class may follow. */
        fun String.writtenInFull(): Regex = Regex("""(?<![\w.])${Regex.escape(this)}(?!\w)""")
    }
}

/** Whether this package is [root] or one of its subpackages. */
private fun String.isWithin(root: String): Boolean = this == root || startsWith("$root.")

private fun Char.isNamePart(): Boolean = isLetterOrDigit() || this == '_'

/**
 * Every class file under the class root [classesDir] in the [scanned] packages (subpackages included; `""` is all of
 * them), read once, marked as compiled from the node's own module when [inCompositionModule]. Fails when it finds none,
 * so a moved output directory cannot pass a check by reading nothing.
 */
internal fun readClassFiles(
    classesDir: Path,
    scanned: List<String> = listOf(""),
    inCompositionModule: Boolean = true,
): List<CarrierBoundary.ClassFile> {
    val files = scanned.map { classesDir.resolve(it.replace('.', '/')) }.filter { Files.isDirectory(it) }.flatMap { dir ->
        Files.walk(dir).use { walk -> walk.filter { it.isRegularFile() && it.extension == "class" }.toList() }
    }.distinct()
    check(files.isNotEmpty()) { "no class files for $scanned under $classesDir; the carrier boundary would check nothing" }
    return files.map { file ->
        val name = classesDir.relativize(file).invariantSeparatorsPathString.removeSuffix(".class").replace('/', '.')
        CarrierBoundary.ClassFile(name, file, String(file.readBytes(), Charsets.ISO_8859_1), inCompositionModule)
    }
}
