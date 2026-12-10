package com.letta.mobile.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoParentDeclaration
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import java.io.File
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
     * anywhere (an import, a member import, a type or call written out in full, backticks or not), or a star import of
     * a carrier's package when the carrier's simple name then appears in the file. SPI names never count.
     */
    fun sourceHits(source: String, concrete: Set<String>): List<String> {
        val text = source.replace("`", "")
        val qualified = concrete.filter { it.writtenInFull().containsMatchIn(text) }
        val implementation = implementationPackages.flatMap { pkg ->
            Regex("""(?<![\w.])${Regex.escape(pkg)}\.(\w+|\*)""").findAll(text).map { "$pkg.${it.groupValues[1]}" }
        }
        val stars = IMPORT.findAll(text).map { it.groupValues[1] }.filter { it.endsWith(".*") }.map { it.removeSuffix(".*") }.toSet()
        val starred = (concrete - qualified.toSet()).filter { name ->
            name.substringBeforeLast('.') in stars && Regex("""\b${name.substringAfterLast('.')}\b""").containsMatchIn(text)
        }
        return (qualified + implementation + starred.map { "$it (via a star import)" }).distinct()
    }

    /**
     * The classes and objects declared in [sources] that implement or extend one of the carrier [types] (simple names
     * compared), and the anonymous objects that do, as `file to what`. Only files that mention a carrier type are
     * parsed. The caller passes the sources outside [composition]: a carrier declared there is a carrier a shell owns.
     */
    fun sourceImplementers(sources: List<File>, types: Set<String>): List<Pair<File, String>> {
        val simple = types.map { it.substringAfterLast('.') }.toSet()
        val mention = Regex("""\b(?:${simple.joinToString("|") { Regex.escape(it) }})\b""")
        val texts = sources.associateWith { it.readText() }.filterValues { mention.containsMatchIn(it) }
        if (texts.isEmpty()) return emptyList()
        val anonymous = texts.flatMap { (file, text) ->
            OBJECT_EXPRESSION.findAll(text).flatMap { it.groupValues[1].split(',') }.map { it.supertypeName() }
                .filter { it in simple }.map { file to "an object implementing $it" }
        }
        return declaredImplementers(texts.keys, simple) + anonymous
    }

    /** Named classes and objects in [files] whose direct supertypes include one of the [simple] names, read by Konsist. */
    private fun declaredImplementers(files: Set<File>, simple: Set<String>): List<Pair<File, String>> {
        val byPath = files.associateBy { it.canonicalPath }
        val scope = Konsist.scopeFromExternalDirectories(files.map { it.parentFile.absolutePath }.distinct())
            .slice { File(it.path).canonicalPath in byPath }
        fun List<KoParentDeclaration>.implementCarrier() = any { it.name.supertypeName() in simple }
        val classes = scope.classes(includeNested = true, includeLocal = true).filter { it.parents().implementCarrier() }
            .map { byPath.getValue(File(it.containingFile.path).canonicalPath) to it.name }
        val objects = scope.objects(includeNested = true).filter { it.parents().implementCarrier() }
            .map { byPath.getValue(File(it.containingFile.path).canonicalPath) to it.name }
        return classes + objects
    }

    private companion object {
        val SPI_INTERFACES = listOf("NodeCarrier", "NodeLink", "NodePeerLink", "NodeCallLane")
        val IMPORT = Regex("""(?m)^\s*import\s+(\w+(?:\.\w+)*(?:\.\*)?)""")
        val OBJECT_EXPRESSION = Regex("""\bobject\s*:\s*([^{]+)\{""")

        /** This qualified name written out in full: not inside a longer name, though a member or nested class may follow. */
        fun String.writtenInFull(): Regex = Regex("""(?<![\w.])${Regex.escape(this)}(?!\w)""")

        /** The simple type name of one supertype entry: `a.B<T>(x)` and `B by d` are both `B`. */
        fun String.supertypeName(): String =
            substringBefore('(').substringBefore(" by ").substringBefore('<').trim().substringAfterLast('.')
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
