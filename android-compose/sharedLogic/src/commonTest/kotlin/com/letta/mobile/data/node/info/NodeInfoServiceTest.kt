package com.letta.mobile.data.node.info

import com.letta.mobile.data.rpcwire.AdminRpcErrors
import com.letta.mobile.data.serialization.LettaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class NodeInfoServiceTest {
    @Test
    fun bootLineParsesAppliedAndSkippedCounts() {
        val set = RuntimePatchBootLine.parse("[stderr] [letta-code-patch] lcp-patches applied=36 skipped=0")

        assertEquals(RuntimePatchSet(RuntimePatchSet.SOURCE_BOOT_LINE, applied = 36, skipped = 0), set)
        assertNull(RuntimePatchBootLine.parse("[letta-code-patch] applied 36 runtime patch(es) to /opt/letta.js"))
    }

    @Test
    fun bootLineParsesTheIdsDigestWhenTheLoaderPrintsOne() {
        val digest = "0123456789abcdef".repeat(4)

        val set = RuntimePatchBootLine.parse("[letta-code-patch] lcp-patches applied=43 skipped=0 ids_sha256=$digest")

        assertEquals(RuntimePatchSet(RuntimePatchSet.SOURCE_BOOT_LINE, applied = 43, skipped = 0, digest = digest), set)
        assertNull(RuntimePatchBootLine.parse("lcp-patches applied=43 skipped=0 ids_sha256=NOT-HEX")?.digest)
        assertNull(RuntimePatchBootLine.parse("lcp-patches applied=43 skipped=0 ids_sha256=${digest}ff")?.digest)
    }

    @Test
    fun statusFileSourceReadsTheLoaderSummaryOnEveryCall() {
        val digest = "fedcba9876543210".repeat(4)
        var text: String? = null
        val source = RuntimePatchStatusFileSource { text }

        assertEquals(RuntimePatchSet.UNKNOWN, source.current(), "no file yet")

        text = "lcp-patches applied=43 skipped=0 ids_sha256=$digest\n"
        assertEquals(RuntimePatchSet(RuntimePatchSet.SOURCE_STATUS_FILE, applied = 43, skipped = 0, digest = digest), source.current())

        text = "lcp-patches applied=42 skipped=1 ids_sha256=$digest\n"
        assertEquals(42, source.current().applied, "a rewritten file is read again")

        text = "garbage"
        assertEquals(RuntimePatchSet.UNKNOWN, source.current())
        assertEquals(RuntimePatchSet.UNKNOWN, RuntimePatchStatusFileSource { error("unreadable") }.current())
    }

    @Test
    fun aStatusFileDigestReachesTheWire() = runTest {
        val digest = "0f".repeat(32)
        val facts = NodeFacts(
            runtimePatches = RuntimePatchStatusFileSource { "lcp-patches applied=43 skipped=0 ids_sha256=$digest" },
        )

        val patches = NodeInfoService(facts).readJson().jsonObject.getValue("runtime_patches").jsonObject

        assertEquals("\"status_file\"", patches.getValue("source").toString())
        assertEquals("\"$digest\"", patches.getValue("patch_ids_sha256").toString())
    }

    @Test
    fun observerKeepsTheLatestBootSummaryOnly() {
        val observer = RuntimePatchBootLineObserver()
        assertEquals(RuntimePatchSet.UNKNOWN, observer.current())

        observer.observe("lcp-patches applied=30 skipped=0")
        observer.observe("some other line")
        observer.observe("lcp-patches applied=36 skipped=1")

        assertEquals(36, observer.current().applied)
        assertEquals(1, observer.current().skipped)
    }

    @Test
    fun readsFactsVersionsModelsAndPatches() = runTest {
        val facts = NodeFacts(
            os = NodeOs.family("Windows 11"),
            appVersion = "1.4.0",
            capabilities = setOf(NodeCapability.STORE, NodeCapability.UI),
            runtimePatches = { RuntimePatchSet(RuntimePatchSet.SOURCE_BOOT_LINE, applied = 36, skipped = 0) },
        )
        val runtime = NodeRuntimeFacts.of({ "0.34.70" }) { listOf("anthropic/claude-sonnet-4-5", "openai/gpt-5", "openai/gpt-5") }

        val info = NodeInfoService(facts, runtime).read()

        assertEquals("windows", info.os)
        assertEquals("1.4.0", info.appVersion)
        assertEquals("0.34.70", info.lettaCodeVersion)
        assertEquals(StoreFormatVersion.CURRENT, info.storeFormat)
        assertEquals(listOf("ui", "store"), info.capabilities, "in the role table's order")
        assertEquals(listOf("anthropic/claude-sonnet-4-5", "openai/gpt-5"), info.models)
        assertEquals(36, info.runtimePatches.applied)
    }

    @Test
    fun aFailingAppServerReadsUnknownAndEmptyNeverAFailure() = runTest {
        val runtime = NodeRuntimeFacts.of({ error("not connected") }) { error("App Server down") }

        val info = NodeInfoService(NodeFacts.UNKNOWN, runtime).read()

        assertEquals(NodeInfoWire.UNKNOWN, info.lettaCodeVersion)
        assertEquals(emptyList(), info.models)
        assertEquals(RuntimePatchSet.UNKNOWN, info.runtimePatches)
    }

    @Test
    fun noPathSecretOrFreeTextReachesTheWire() = runTest {
        val facts = NodeFacts(
            os = "C:\\Users\\someone",
            appVersion = "/opt/baken/app 1.0 token=sk-abc",
            runtimePatches = { RuntimePatchSet(RuntimePatchSet.SOURCE_BOOT_LINE, applied = 1, skipped = 0, digest = "/root/x") },
        )
        val runtime = NodeRuntimeFacts.of({ "/root/letta-code-0.34.39" }) {
            listOf("/etc/passwd", "C:\\models\\x", "D:relative", "../escape", "ok/model-1")
        }

        val json = NodeInfoService(facts, runtime).readJson().toString()

        val info = NodeInfoService(facts, runtime).read()
        assertEquals(NodeInfoWire.UNKNOWN, info.os)
        assertEquals(NodeInfoWire.UNKNOWN, info.appVersion)
        assertEquals(NodeInfoWire.UNKNOWN, info.lettaCodeVersion)
        assertEquals(listOf("ok/model-1"), info.models)
        assertNull(info.runtimePatches.digest)
        listOf("/root", "/etc", "/opt", "Users", "sk-abc", "\\\\").forEach { leak ->
            assertTrue(leak !in json, "node.info leaked '$leak': $json")
        }
    }

    @Test
    fun theWireCarriesEveryFieldEvenWhenUnknown() = runTest {
        val result = NodeInfoService(NodeFacts.UNKNOWN).readJson().jsonObject

        assertEquals(
            setOf("schema", "os", "app_version", "letta_code_version", "store_format", "capabilities", "models", "runtime_patches"),
            result.keys,
        )
        assertEquals(setOf("source", "applied", "skipped", "patch_ids_sha256"), result.getValue("runtime_patches").jsonObject.keys)
    }

    @Test
    fun handshakeJudgesTheNodeItReads() = runTest {
        val wire = NodeInfoService(NodeFacts(capabilities = setOf(NodeCapability.CATALOG))).readJson()
        val reference = NodeInfo(lettaCodeVersion = "0.34.70")
        val calls = mutableListOf<String>()

        val result = NodeHandshake(NodeInfoRpc { method, _ -> calls += method; wire }) { reference }.run()

        assertEquals(listOf(NodeInfoWire.METHOD), calls)
        val checked = assertIs<NodeHandshakeResult.Checked>(result)
        assertEquals(NodeAvailability.LIMITED, checked.compatibility.availability, "unknown runtime cannot establish parity")
    }

    @Test
    fun handshakeTreatsAnUnknownMethodOrAdminGateAsALegacyNode() = runTest {
        val unknown = NodeHandshake(NodeInfoRpc { _, _ -> throw IllegalStateException(AdminRpcErrors.unknownMethod("node.info")) })
        val gated = NodeHandshake(NodeInfoRpc { _, _ -> throw IllegalStateException("forbidden") })
        val broken = NodeHandshake(NodeInfoRpc { _, _ -> throw IllegalStateException("Not connected to a host") })

        assertEquals(NodeHandshakeResult.Legacy, unknown.run())
        assertEquals(NodeHandshakeResult.Legacy, gated.run())
        assertEquals(NodeHandshakeResult.Failed("Not connected to a host"), broken.run())
    }

    @Test
    fun aResponseWithoutAStoreFormatIsNotChecked() = runTest {
        val wire = JsonObject(NodeInfoService(NodeFacts.UNKNOWN).readJson().jsonObject - "store_format")

        val result = NodeHandshake(NodeInfoRpc { _, _ -> wire }).run()

        assertIs<NodeHandshakeResult.Failed>(result)
    }

    @Test
    fun aFailingReferenceDoesNotMakeTheTargetLegacy() = runTest {
        val wire = NodeInfoService(NodeFacts.UNKNOWN).readJson()

        val result = NodeHandshake(NodeInfoRpc { _, _ -> wire }) { throw IllegalStateException("forbidden") }.run()

        assertIs<NodeHandshakeResult.Checked>(result)
    }

    @Test
    fun aMalformedCoreBindingIsDiscardedAndTheRestOfTheAnswerKept() = runTest {
        val facts = NodeFacts(appVersion = "1.2.3", capabilities = setOf(NodeCapability.CATALOG))
        val base = NodeInfoService(facts).readJson().jsonObject
        val expected = LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), base)
        val malformed: List<JsonElement> = listOf(
            JsonObject(emptyMap()),
            JsonObject(mapOf("core_node_id" to JsonPrimitive(7), "signature" to JsonArray(emptyList()))),
            JsonObject(mapOf("core_node_id" to JsonPrimitive("a".repeat(64)))),
            JsonPrimitive("not an object"),
            JsonArray(emptyList()),
        )
        for (binding in malformed) {
            val wire = JsonObject(base + ("core_binding" to binding))
            val info = LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), wire)
            assertEquals(expected, info, "core_binding=$binding")
            assertIs<NodeHandshakeResult.Checked>(NodeHandshake(NodeInfoRpc { _, _ -> wire }).run(), "core_binding=$binding")
        }
    }

    @Test
    fun aWellFormedCoreBindingStillDecodes() {
        val binding = NodeCoreBinding("a".repeat(64), "b".repeat(128))
        val wire = JsonObject(
            mapOf(
                "schema" to JsonPrimitive(1),
                "core_binding" to JsonObject(
                    mapOf("core_node_id" to JsonPrimitive(binding.coreNodeId), "signature" to JsonPrimitive(binding.signature)),
                ),
            ),
        )
        assertEquals(binding, LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), wire).coreBinding)
        assertNull(LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), JsonObject(wire - "core_binding")).coreBinding)
    }

    @Test
    fun patchCountsCompareSkippedOnlyWhenBothSidesReportIt() {
        val bootLine = RuntimePatchSet.SOURCE_BOOT_LINE
        val withSkipped = RuntimePatchSet(bootLine, applied = 36, skipped = 2)
        val withoutSkipped = RuntimePatchSet(bootLine, applied = 36)

        assertNull(withSkipped.differsFrom(withoutSkipped))
        assertEquals(true, withSkipped.differsFrom(RuntimePatchSet(bootLine, applied = 36, skipped = 1)))
        assertEquals(true, withoutSkipped.differsFrom(RuntimePatchSet(bootLine, applied = 35)))
    }
}
