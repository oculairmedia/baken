package ca.oculair.baken.data.plugin.app

import ca.oculair.baken.data.plugin.PluginCapability
import ca.oculair.baken.data.plugin.PluginContract
import ca.oculair.baken.data.plugin.PluginManifest
import ca.oculair.baken.data.plugin.PluginManifestParser
import ca.oculair.baken.data.plugin.PluginPackage
import ca.oculair.baken.data.plugin.PluginPackageResult
import ca.oculair.baken.data.plugin.PluginPage
import ca.oculair.baken.data.plugin.ZipPluginPackageReader
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class AppPackage(val title: String, val icon: String, val files: Map<String, String>) {
    fun build(id: String, revision: Int): PluginPackage {
        require(title.isNotBlank()) { "title must not be blank" }
        val manifest = PluginManifest(
            1, id, title, "1.0.$revision", "baken", PluginContract(1),
            capabilities = listOf(PluginCapability.UI_PAGES),
            pages = mapOf("main" to PluginPage(INDEX)),
            app = PluginApp("main", title, icon),
        )
        val entries = mapOf("letta-plugin.json" to PluginManifestParser.encode(manifest), INDEX to document())
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((path, text) in entries) {
                zip.putNextEntry(ZipEntry(path).apply { time = 0L })
                zip.write(text.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return when (val result = ZipPluginPackageReader().read(bytes.toByteArray(), null)) {
            is PluginPackageResult.Read -> result.pkg
            is PluginPackageResult.Refused -> throw IllegalArgumentException(result.problems.joinToString { it.message })
        }
    }

    // Resolve scripts before packaging so a single versioned read always yields a whole document.
    private fun document(): String {
        require(files.size <= MAX_FILES) { "at most $MAX_FILES files" }
        var remaining = MAX_BYTES
        for ((path, text) in files) {
            require(path == INDEX || SCRIPT.matches(path)) { "expected $INDEX or pages/<name>.js, .css or .json, got $path" }
            require(text.length <= remaining && text.encodeToByteArray().size <= remaining) { "files exceed $MAX_BYTES bytes" }
            remaining -= text.encodeToByteArray().size
        }
        val html = requireNotNull(files[INDEX]) { "missing $INDEX" }
        val replacements = (files - INDEX).map { (path, body) ->
            val (tag, value) = inlineAsset(path.removePrefix("pages/"), body)
            val start = html.indexOf(tag)
            require(start >= 0 && start == html.lastIndexOf(tag)) { "expected exactly one $tag" }
            (start until start + tag.length) to value
        }
        return replacements.sortedByDescending { it.first.first }.fold(html) { result, (range, value) ->
            result.replaceRange(range, value)
        }
    }

    private fun inlineAsset(name: String, text: String): Pair<String, String> {
        val end = if (name.endsWith(".css")) "style" else "script"
        require(!text.contains("</$end", ignoreCase = true)) { "$name contains a closing $end tag" }
        val tag = """<script src="$name"></script>"""
        return when (name.substringAfterLast('.')) {
            "css" -> """<link rel="stylesheet" href="$name">""" to "<style>$text</style>"
            "json" -> {
                Json.parseToJsonElement(text)
                val key = name.substringBeforeLast('.')
                tag to """<script type="application/json" id="$key">$text</script>"""
            }
            else -> tag to "<script>$text</script>"
        }
    }

    private companion object {
        const val INDEX = "pages/index.html"
        const val MAX_FILES = 32
        const val MAX_BYTES = 2 * 1024 * 1024
        val SCRIPT = Regex("pages/[a-zA-Z0-9_-]+[.](js|css|json)")
    }
}
