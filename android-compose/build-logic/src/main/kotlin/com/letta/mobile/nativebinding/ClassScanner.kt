package com.letta.mobile.nativebinding

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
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
            val keep: (ByteArray) -> Unit = { bytes -> read(bytes, isFirstParty)?.let { found.putIfAbsent(it.name, it) } }
            for (entry in entries) {
                when {
                    entry.isDirectory -> scanDirectory(entry, keep)
                    entry.isFile && entry.name.endsWith(".jar") -> scanJar(entry, keep)
                }
            }
            return ClassIndex(found.values)
        }

        private fun scanDirectory(directory: File, keep: (ByteArray) -> Unit) {
            directory.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { keep(it.readBytes()) }
        }

        private fun scanJar(jar: File, keep: (ByteArray) -> Unit) = ZipFile(jar).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory && isScannedClassFile(it.name) }
                .forEach { zipEntry -> keep(zip.getInputStream(zipEntry).use { it.readBytes() }) }
        }

        internal fun read(bytes: ByteArray, isFirstParty: (String) -> Boolean): ScannedClass? {
            val reader = ClassReader(bytes)
            val name = reader.className.binaryName()
            if (name == "module-info" || name.endsWith("package-info")) return null
            val firstParty = isFirstParty(name)
            val header = HeaderVisitor(collectDescriptorTypes = firstParty)
            reader.accept(header, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            return ScannedClass(
                name = name,
                superName = reader.superName?.binaryName(),
                interfaces = reader.interfaces.map { it.binaryName() },
                isInterface = reader.access and Opcodes.ACC_INTERFACE != 0,
                hasNativeMethods = header.native,
                references = if (firstParty) classReferences(reader) + header.descriptorTypes else emptySet(),
            )
        }

        /**
         * Classes named by CONSTANT_Class entries, plus every class in the descriptor of a field or
         * method the class refers to: a call's return type is named only in its CONSTANT_NameAndType,
         * with no class constant of its own. Arrays are reduced to their element class.
         */
        private fun classReferences(reader: ClassReader): Set<String> {
            val buffer = CharArray(reader.maxStringLength)
            val references = HashSet<String>()
            for (index in 1 until reader.itemCount) {
                val offset = reader.getItem(index)
                if (offset <= 0) continue
                when (reader.readByte(offset - 1)) {
                    // A CONSTANT_Class entry holds the index of its name.
                    CONSTANT_CLASS ->
                        reader.readUTF8(offset, buffer)?.let { objectClassName(Type.getObjectType(it)) }?.let(references::add)
                    // A member reference names its NameAndType second; that entry holds name, then descriptor.
                    CONSTANT_FIELDREF, CONSTANT_METHODREF, CONSTANT_INTERFACE_METHODREF ->
                        memberDescriptorTypes(reader, offset, buffer).forEach(references::add)
                }
            }
            return references
        }

        private fun memberDescriptorTypes(reader: ClassReader, offset: Int, buffer: CharArray): List<String> {
            val nameAndType = reader.getItem(reader.readUnsignedShort(offset + 2))
            val descriptor = reader.readUTF8(nameAndType + 2, buffer) ?: return emptyList()
            val types = if (descriptor.startsWith("(")) {
                Type.getMethodType(descriptor).let { it.argumentTypes.toList() + it.returnType }
            } else {
                listOf(Type.getType(descriptor))
            }
            return types.mapNotNull(::objectClassName)
        }

        private const val CONSTANT_CLASS = 7
        private const val CONSTANT_FIELDREF = 9
        private const val CONSTANT_METHODREF = 10
        private const val CONSTANT_INTERFACE_METHODREF = 11

        /** A class file of the jar's own, not a multi-release variant under META-INF or a module descriptor. */
        private fun isScannedClassFile(path: String): Boolean =
            path.endsWith(".class") && !path.startsWith("META-INF/") && !path.endsWith("module-info.class")

        private fun String.binaryName(): String = replace('/', '.')

        /** The class a type names, an array's element class included; null for primitives. */
        internal fun objectClassName(type: Type): String? {
            val element = if (type.sort == Type.ARRAY) type.elementType else type
            return element.className.takeIf { element.sort == Type.OBJECT }
        }
    }
}

/**
 * Reads what the index needs from a class header: whether it declares native methods and, for
 * first-party classes, the classes its field and method signatures name. A type that appears only in
 * a descriptor (a Library method's Structure parameter) has no CONSTANT_Class entry of its own.
 */
private class HeaderVisitor(private val collectDescriptorTypes: Boolean) : ClassVisitor(Opcodes.ASM9) {
    var native = false
        private set
    val descriptorTypes = HashSet<String>()

    // The value parameter is ASM's own signature.
    @Suppress("NoAnyType")
    override fun visitField(access: Int, name: String?, descriptor: String, signature: String?, value: Any?): FieldVisitor? {
        if (collectDescriptorTypes) add(Type.getType(descriptor))
        return null
    }

    override fun visitMethod(
        access: Int,
        name: String?,
        descriptor: String,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor? {
        if (access and Opcodes.ACC_NATIVE != 0) native = true
        if (collectDescriptorTypes) {
            val method = Type.getMethodType(descriptor)
            method.argumentTypes.forEach(::add)
            add(method.returnType)
        }
        return null
    }

    private fun add(type: Type) {
        ClassIndex.objectClassName(type)?.let(descriptorTypes::add)
    }
}
