package com.letta.mobile.nativebinding

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipFile

/** What the binding generators need to know about one class file. Names are binary (`a.b.C$D`). */
data class ScannedClass(
    val name: String,
    val superName: String?,
    val interfaces: List<String>,
    val isInterface: Boolean,
    val hasNativeMethods: Boolean,
    /** Classes named in the constant pool; read for first-party classes only. */
    val references: Set<String> = emptySet(),
)

/**
 * Reads class headers from a classpath (jars and class directories) with ASM, and answers which JNA
 * supertypes each class has. Method bodies are skipped, so a full desktop classpath scans in seconds.
 */
class ClassIndex(classes: Iterable<ScannedClass>) {
    val byName: Map<String, ScannedClass> = classes.associateBy { it.name }
    private val supertypeCache = HashMap<String, Set<String>>()

    /** The members of [BindingSurface.jnaSupertypes] that [name] extends or implements. */
    fun jnaSupertypesOf(name: String, surface: BindingSurface = NativeBindingSurface): Set<String> =
        supertypeCache[name] ?: computeSupertypes(name, surface).also { supertypeCache[name] = it }

    private fun computeSupertypes(name: String, surface: BindingSurface): Set<String> {
        val cls = byName[name] ?: return emptySet()
        val result = HashSet<String>()
        for (parent in listOfNotNull(cls.superName) + cls.interfaces) {
            if (parent in surface.jnaSupertypes) result += parent
            result += jnaSupertypesOf(parent, surface)
        }
        return result
    }

    companion object {
        /** Scans [entries]; first-party classes (per [isFirstParty]) also record their references. */
        fun scan(entries: Iterable<File>, isFirstParty: (String) -> Boolean): ClassIndex {
            val found = LinkedHashMap<String, ScannedClass>()
            for (entry in entries) {
                when {
                    entry.isDirectory -> entry.walkTopDown()
                        .filter { it.isFile && it.name.endsWith(".class") }
                        .forEach { file -> read(file.readBytes(), isFirstParty)?.let { found.putIfAbsent(it.name, it) } }
                    entry.isFile && entry.name.endsWith(".jar") -> ZipFile(entry).use { zip ->
                        for (zipEntry in zip.entries()) {
                            val path = zipEntry.name
                            if (zipEntry.isDirectory || !isScannedClassFile(path)) continue
                            val bytes = zip.getInputStream(zipEntry).use { it.readBytes() }
                            read(bytes, isFirstParty)?.let { found.putIfAbsent(it.name, it) }
                        }
                    }
                }
            }
            return ClassIndex(found.values)
        }

        internal fun read(bytes: ByteArray, isFirstParty: (String) -> Boolean): ScannedClass? {
            val reader = ClassReader(bytes)
            val name = reader.className.binaryName()
            if (name == "module-info" || name.endsWith("package-info")) return null
            var native = false
            reader.accept(
                object : ClassVisitor(Opcodes.ASM9) {
                    override fun visitMethod(
                        access: Int,
                        name: String?,
                        descriptor: String?,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        if (access and Opcodes.ACC_NATIVE != 0) native = true
                        return null
                    }
                },
                ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
            )
            return ScannedClass(
                name = name,
                superName = reader.superName?.binaryName(),
                interfaces = reader.interfaces.map { it.binaryName() },
                isInterface = reader.access and Opcodes.ACC_INTERFACE != 0,
                hasNativeMethods = native,
                references = if (isFirstParty(name)) classReferences(reader) else emptySet(),
            )
        }

        private fun classReferences(reader: ClassReader): Set<String> {
            val buffer = CharArray(reader.maxStringLength)
            val references = HashSet<String>()
            for (index in 1 until reader.itemCount) {
                val offset = reader.getItem(index)
                // A CONSTANT_Class entry (tag 7) holds the index of its name.
                if (offset > 0 && reader.readByte(offset - 1) == CONSTANT_CLASS) {
                    val internalName = reader.readUTF8(offset, buffer) ?: continue
                    if (!internalName.startsWith("[")) references += internalName.binaryName()
                }
            }
            return references
        }

        private const val CONSTANT_CLASS = 7

        /** A class file of the jar's own, not a multi-release variant under META-INF or a module descriptor. */
        private fun isScannedClassFile(path: String): Boolean =
            path.endsWith(".class") && !path.startsWith("META-INF/") && !path.endsWith("module-info.class")

        private fun String.binaryName(): String = replace('/', '.')
    }
}
