package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import com.letta.mobile.data.voice.host.v2.WakeCatalogEntry
import com.letta.mobile.data.voice.host.v2.base.WakeModelId
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import java.nio.file.Files
import java.security.MessageDigest

/** A catalog source under test with the bytes of every file it must serve. */
internal class CatalogUnderTest(
    /** The source. */
    val source: WakeCatalogSource,
    /** The file bytes by phrase; every key is served, with exactly these bytes. */
    val files: Map<WakeModelId, ByteArray>,
    /** Releases what the source holds. */
    val cleanup: () -> Unit = {},
)

/** The subject of [WakeCatalogSourceContractSpec]. */
internal fun catalogSubject(name: String, build: () -> CatalogUnderTest): ContractSubject<CatalogUnderTest> =
    ContractSubject(name = name, create = { build() }, dispose = { it.cleanup() })

private const val CHUNK = 7

/**
 * The laws every [WakeCatalogSource] satisfies: it lists exactly what it can serve, each entry's size and SHA-256 describe
 * the bytes it serves, reading in chunks reproduces the file, and reads outside a file or of an uncatalogued phrase are null.
 */
internal abstract class WakeCatalogSourceContractSpec(
    subject: ContractSubject<CatalogUnderTest>,
) : ContractSpec<CatalogUnderTest>(subject, { catalogLaws() })

private fun CatalogUnderTest.read(phrase: WakeModelId): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    var offset = 0L
    while (true) {
        val slice = source.slice(phrase, offset, CHUNK).shouldNotBeNull()
        slice.bytes.size shouldBeGreaterThan 0
        out.write(slice.bytes)
        offset += slice.bytes.size
        if (slice.last) break
    }
    return out.toByteArray()
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun ContractScope<CatalogUnderTest>.catalogLaws() {
    law("it lists exactly the phrases it can serve") {
        source.entries().map { it.modelId }.toSet() shouldBe files.keys
    }
    law("each entry's size and digest describe the bytes served") {
        source.entries().forEach { entry ->
            val bytes = files.getValue(entry.modelId)
            entry.sizeBytes shouldBe bytes.size.toLong()
            entry.sha256 shouldBe sha256(bytes)
        }
    }
    law("reading in chunks reproduces the file and marks only the end as last") {
        files.forEach { (phrase, bytes) -> read(phrase).toList() shouldContainExactly bytes.toList() }
    }
    law("a read at or past the end, or before the start, is null") {
        files.forEach { (phrase, bytes) ->
            source.slice(phrase, bytes.size.toLong(), CHUNK).shouldBeNull()
            source.slice(phrase, -1, CHUNK).shouldBeNull()
        }
    }
    law("a phrase that is not catalogued is null") {
        source.slice(WakeModelId("not_in_catalog"), 0, CHUNK).shouldBeNull()
    }
    law("a chunk is never larger than the limit") {
        files.keys.forEach { phrase -> source.slice(phrase, 0, 3).shouldNotBeNull().bytes.size shouldBeGreaterThan 0 }
        files.keys.forEach { phrase -> (source.slice(phrase, 0, 3)?.bytes?.size ?: 0) shouldBe minOf(3, files.getValue(phrase).size) }
    }
}

private val FILES: Map<WakeModelId, ByteArray> = mapOf(
    WakeModelId("hey_alba") to ByteArray(20) { it.toByte() },
    WakeModelId("okay_computer") to ByteArray(7) { (it * 3).toByte() },
)

/** A catalog that serves its entries from memory: the fake subject. */
internal class InMemoryWakeCatalog(private val files: Map<WakeModelId, ByteArray>) : WakeCatalogSource {
    override fun entries(): List<WakeCatalogEntry> = files.map { (phrase, bytes) ->
        WakeCatalogEntry(
            modelId = phrase, label = phrase.value, sha256 = sha256(bytes), sizeBytes = bytes.size.toLong(),
            defaultSensitivity = 0.5f, licence = "Test model", devOnly = false,
        )
    }

    override fun slice(phrase: WakeModelId, offset: Long, limit: Int): WakeAssetSlice? {
        val bytes = files[phrase] ?: return null
        if (offset < 0 || offset >= bytes.size) return null
        val end = minOf(bytes.size.toLong(), offset + limit).toInt()
        return WakeAssetSlice(bytes.copyOfRange(offset.toInt(), end), last = end >= bytes.size)
    }
}

/** The fake in memory. */
internal class InMemoryWakeCatalogContractSpec : WakeCatalogSourceContractSpec(
    catalogSubject("InMemoryWakeCatalog") { CatalogUnderTest(InMemoryWakeCatalog(FILES), FILES) },
)

/** The real source over a host directory with `catalog.json`. */
internal class DirectoryWakeCatalogContractSpec : WakeCatalogSourceContractSpec(
    catalogSubject("DirectoryWakeCatalog") {
        val dir = Files.createTempDirectory("wake-catalog")
        FILES.forEach { (phrase, bytes) -> Files.write(dir.resolve("${phrase.value}.onnx"), bytes) }
        Files.writeString(dir.resolve("catalog.json"), catalogJson(FILES.map { (phrase, bytes) -> catalogEntry(phrase, bytes) }))
        CatalogUnderTest(DirectoryWakeCatalog(dir), FILES, cleanup = { dir.toFile().deleteRecursively() })
    },
)

private fun catalogEntry(
    phrase: WakeModelId,
    bytes: ByteArray,
    file: String = "${phrase.value}.onnx",
    digest: String = sha256(bytes),
    size: Long = bytes.size.toLong(),
) =
    """{"phrase":"${phrase.value}","display":"${phrase.value}","file":"$file","size":$size,"sha256":"$digest",""" +
        """"default_sensitivity":0.5,"licence":"Test model"}"""

private fun catalogJson(entries: List<String>) = """{"entries":[${entries.joinToString(",")}]}"""

/** What the directory catalog refuses to serve: anything it cannot serve exactly as the catalog describes. */
internal class DirectoryWakeCatalogRefusalTest : io.kotest.core.spec.style.FunSpec({
    fun withDir(body: (java.nio.file.Path) -> Unit) {
        val dir = Files.createTempDirectory("wake-catalog-refuse")
        try {
            body(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
    val bytes = ByteArray(10) { it.toByte() }
    val phrase = WakeModelId("hey_alba")

    test("an entry whose digest does not match the file is omitted") {
        withDir { dir ->
            Files.write(dir.resolve("hey_alba.onnx"), bytes)
            Files.writeString(dir.resolve("catalog.json"), catalogJson(listOf(catalogEntry(phrase, bytes, digest = "f".repeat(64)))))
            DirectoryWakeCatalog(dir).entries() shouldBe emptyList()
        }
    }
    test("an entry whose size does not match the file is omitted") {
        withDir { dir ->
            Files.write(dir.resolve("hey_alba.onnx"), bytes)
            Files.writeString(dir.resolve("catalog.json"), catalogJson(listOf(catalogEntry(phrase, bytes, size = 11))))
            DirectoryWakeCatalog(dir).entries() shouldBe emptyList()
        }
    }
    test("a file name that leaves the directory or is hidden is omitted") {
        withDir { dir ->
            Files.write(dir.parent.resolve("outside.onnx"), bytes)
            Files.write(dir.resolve(".hidden.onnx"), bytes)
            val entries = listOf(
                catalogEntry(WakeModelId("up"), bytes, file = "../outside.onnx"),
                catalogEntry(WakeModelId("hidden"), bytes, file = ".hidden.onnx"),
                catalogEntry(WakeModelId("slash"), bytes, file = "sub/x.onnx"),
            )
            Files.writeString(dir.resolve("catalog.json"), catalogJson(entries))
            try {
                DirectoryWakeCatalog(dir).entries() shouldBe emptyList()
            } finally {
                Files.deleteIfExists(dir.parent.resolve("outside.onnx"))
            }
        }
    }
    test("a missing or malformed catalog serves nothing") {
        withDir { dir ->
            DirectoryWakeCatalog(dir).entries() shouldBe emptyList()
            Files.writeString(dir.resolve("catalog.json"), "{nope")
            DirectoryWakeCatalog(dir).entries() shouldBe emptyList()
        }
    }
    test("a replaced file is checked again and omitted when it no longer matches") {
        withDir { dir ->
            val file = dir.resolve("hey_alba.onnx")
            Files.write(file, bytes)
            Files.writeString(dir.resolve("catalog.json"), catalogJson(listOf(catalogEntry(phrase, bytes))))
            val catalog = DirectoryWakeCatalog(dir)
            catalog.entries().size shouldBe 1
            Files.write(file, ByteArray(10) { 9 })
            file.toFile().setLastModified(System.currentTimeMillis() + 5_000)
            catalog.entries() shouldBe emptyList()
        }
    }
    test("a repeated phrase is listed once") {
        withDir { dir ->
            Files.write(dir.resolve("hey_alba.onnx"), bytes)
            Files.writeString(dir.resolve("catalog.json"), catalogJson(listOf(catalogEntry(phrase, bytes), catalogEntry(phrase, bytes))))
            DirectoryWakeCatalog(dir).entries().size shouldBe 1
        }
    }
})
