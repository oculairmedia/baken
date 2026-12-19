package ca.oculair.baken.mermaid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MermaidNativeJniSymbolContractTest {

    @Test
    fun `prebuilt Android mermaid libraries export every MermaidNativeRenderer external symbol`() {
        val expectedSymbols = expectedJniSymbols(MermaidNativeRenderer::class.java)
        assertTrue("Expected at least one external JNI method on MermaidNativeRenderer", expectedSymbols.isNotEmpty())

        val jniLibsDir = resolveJniLibsDir()
        for (abi in REQUIRED_ABIS) {
            val soFile = File(jniLibsDir, "$abi/$LIB_FILE_NAME")
            assertTrue("Missing prebuilt native library: ${soFile.path}", soFile.isFile)

            val exportedSymbols = readDefinedDynamicSymbols(soFile.readBytes())
            val missing = expectedSymbols.filterNot { it in exportedSymbols }
            assertTrue(
                "$abi/$LIB_FILE_NAME is missing JNI symbols: $missing",
                missing.isEmpty(),
            )
            assertFalse(
                "$abi/$LIB_FILE_NAME still exports legacy com.letta.mobile JNI symbols",
                exportedSymbols.any { it.startsWith(LEGACY_JNI_PREFIX) },
            )
        }
    }

    private fun expectedJniSymbols(clazz: Class<*>): Set<String> {
        val classPrefix = clazz.name.replace("_", "_1").replace('.', '_')
        return clazz.declaredMethods
            .filter { Modifier.isNative(it.modifiers) }
            .map { method -> "Java_${classPrefix}_${method.name.replace("_", "_1")}" }
            .toSet()
    }

    private fun resolveJniLibsDir(): File {
        val candidates = listOf(
            File("src/main/jniLibs"),
            File("designsystem/src/main/jniLibs"),
            File("android-compose/designsystem/src/main/jniLibs"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate designsystem jniLibs directory from ${File("").absolutePath}")
    }

    private fun readDefinedDynamicSymbols(bytes: ByteArray): Set<String> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        check(bytes.size >= MIN_ELF_HEADER_SIZE && isElfMagic(bytes)) { "Not a valid ELF binary" }
        val is64Bit = bytes[EI_CLASS_INDEX].toInt() == ELFCLASS64
        val sections = readSectionHeaders(buf, is64Bit)
        val dynsym = sections.firstOrNull { it.type == SHT_DYNSYM }
            ?: error("ELF binary has no SHT_DYNSYM section")
        val dynstr = sections[dynsym.link]
        return parseDefinedSymbols(buf, bytes, dynsym, dynstr, is64Bit)
    }

    private fun isElfMagic(bytes: ByteArray): Boolean =
        bytes[0] == ELF_MAGIC_0 &&
            bytes[1] == ELF_MAGIC_1 &&
            bytes[2] == ELF_MAGIC_2 &&
            bytes[3] == ELF_MAGIC_3

    private fun readSectionHeaders(buf: ByteBuffer, is64Bit: Boolean): List<ElfSection> {
        val shoff = if (is64Bit) buf.getLong(ELF64_SHOFF).toInt() else buf.getInt(ELF32_SHOFF)
        val shentsize = buf.getShort(if (is64Bit) ELF64_SHENTSIZE else ELF32_SHENTSIZE).toInt() and USHORT_MASK
        val shnum = buf.getShort(if (is64Bit) ELF64_SHNUM else ELF32_SHNUM).toInt() and USHORT_MASK
        return List(shnum) { index ->
            val base = shoff + index * shentsize
            if (is64Bit) {
                ElfSection(
                    type = buf.getInt(base + SH_TYPE_OFFSET),
                    offset = buf.getLong(base + ELF64_SH_OFFSET).toInt(),
                    size = buf.getLong(base + ELF64_SH_SIZE).toInt(),
                    link = buf.getInt(base + ELF64_SH_LINK),
                    entsize = buf.getLong(base + ELF64_SH_ENTSIZE).toInt(),
                )
            } else {
                ElfSection(
                    type = buf.getInt(base + SH_TYPE_OFFSET),
                    offset = buf.getInt(base + ELF32_SH_OFFSET),
                    size = buf.getInt(base + ELF32_SH_SIZE),
                    link = buf.getInt(base + ELF32_SH_LINK),
                    entsize = buf.getInt(base + ELF32_SH_ENTSIZE),
                )
            }
        }
    }

    private fun parseDefinedSymbols(
        buf: ByteBuffer,
        bytes: ByteArray,
        dynsym: ElfSection,
        dynstr: ElfSection,
        is64Bit: Boolean,
    ): Set<String> {
        val entrySize = dynsym.entsize.takeIf { it > 0 } ?: if (is64Bit) ELF64_SYM_SIZE else ELF32_SYM_SIZE
        val shndxOffset = if (is64Bit) ELF64_ST_SHNDX else ELF32_ST_SHNDX
        val count = dynsym.size / entrySize
        val symbols = HashSet<String>(count)
        for (i in 0 until count) {
            val entryBase = dynsym.offset + i * entrySize
            val nameOffset = buf.getInt(entryBase)
            val shndx = buf.getShort(entryBase + shndxOffset).toInt() and USHORT_MASK
            if (shndx != SHN_UNDEF && nameOffset > 0) {
                symbols += readCString(bytes, dynstr.offset + nameOffset, dynstr.offset + dynstr.size)
            }
        }
        return symbols
    }

    private fun readCString(bytes: ByteArray, start: Int, limit: Int): String {
        var end = start
        while (end < limit && bytes[end].toInt() != 0) {
            end++
        }
        return String(bytes, start, end - start, Charsets.UTF_8)
    }

    private data class ElfSection(
        val type: Int,
        val offset: Int,
        val size: Int,
        val link: Int,
        val entsize: Int,
    )

    private companion object {
        val REQUIRED_ABIS = listOf("arm64-v8a", "armeabi-v7a")
        const val LIB_FILE_NAME = "libletta_mermaid_renderer.so"
        const val LEGACY_JNI_PREFIX = "Java_com_letta_mobile_"

        const val MIN_ELF_HEADER_SIZE = 64
        const val ELF_MAGIC_0: Byte = 0x7F
        const val ELF_MAGIC_1: Byte = 'E'.code.toByte()
        const val ELF_MAGIC_2: Byte = 'L'.code.toByte()
        const val ELF_MAGIC_3: Byte = 'F'.code.toByte()
        const val EI_CLASS_INDEX = 4
        const val ELFCLASS64 = 2
        const val USHORT_MASK = 0xFFFF

        const val SHT_DYNSYM = 11
        const val SHN_UNDEF = 0
        const val SH_TYPE_OFFSET = 4

        const val ELF32_SHOFF = 32
        const val ELF32_SHENTSIZE = 46
        const val ELF32_SHNUM = 48
        const val ELF32_SH_OFFSET = 16
        const val ELF32_SH_SIZE = 20
        const val ELF32_SH_LINK = 24
        const val ELF32_SH_ENTSIZE = 36
        const val ELF32_SYM_SIZE = 16
        const val ELF32_ST_SHNDX = 14

        const val ELF64_SHOFF = 40
        const val ELF64_SHENTSIZE = 58
        const val ELF64_SHNUM = 60
        const val ELF64_SH_OFFSET = 24
        const val ELF64_SH_SIZE = 32
        const val ELF64_SH_LINK = 40
        const val ELF64_SH_ENTSIZE = 56
        const val ELF64_SYM_SIZE = 24
        const val ELF64_ST_SHNDX = 6
    }
}
