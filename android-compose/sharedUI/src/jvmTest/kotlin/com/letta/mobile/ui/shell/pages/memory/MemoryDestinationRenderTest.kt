@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.shell.pages.memory

import com.letta.mobile.ui.memory.EXTERNAL_PREFIX
import com.letta.mobile.ui.memory.TOPIC_PREFIX
import com.letta.mobile.ui.memory.withExternalMemory

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.letta.mobile.data.memory.graph.MemoryPageState
import com.letta.mobile.data.memory.memfs.MemfsFile
import com.letta.mobile.data.memory.memfs.MemfsFileKind
import com.letta.mobile.data.memory.memfs.MemfsLoad
import com.letta.mobile.data.memory.memfs.MemfsPageActions
import com.letta.mobile.data.memory.memfs.MemfsPageState
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.ProvideLettaHost
import com.letta.mobile.ui.memory.MemoryGraphRenderTest
import com.letta.mobile.ui.shell.pages.memfs.MemfsPageOptions
import com.letta.mobile.ui.theme.SharedMaterialTheme
import java.io.File
import java.lang.reflect.Proxy
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Memory destination as the shell shows it (the page header and the Blocks | Files switch, with
 * no agent picker: the shell picks the agent) in the dark theme at a phone (360dp), either side of the 720dp
 * breakpoint (700dp, 760dp) and a wide desktop (1200dp): Blocks with nothing selected, Blocks with
 * a block open, and Files. Writes PNGs to build/memory-destination-render/ for review; it asserts
 * only that each rendered.
 */
class MemoryDestinationRenderTest {
    private val graph = MemoryGraphRenderTest()

    @Test
    fun externalNodesUseOnlyTheSelectedAgentsOnDemandFiles() {
        val memory = graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK)
        val paths = memory.externalPaths(FILES.copy(query = "unrelated"))
        kotlin.test.assertEquals(listOf("reference/pm/checkpoint.md", "reference/pm/routing.md"), paths)
        assertTrue(memory.externalPaths(FILES.copy(agentId = "other")).isEmpty())
        assertTrue(MemoryPageState().externalPaths(FILES).isEmpty())
        assertTrue(memory.externalPaths(FILES.copy(memfsEnabled = false)).isEmpty())
        val expanded = memory.withExternalMemory(paths)
        for (path in paths) {
            assertTrue(expanded.layout[EXTERNAL_PREFIX + path] != null)
            assertTrue(expanded.view.edges.any { it.fromId == "agent:agent-1" && it.toId == EXTERNAL_PREFIX + path })
        }
        val large = memory.withExternalMemory(List(500) { "reference/$it.md" })
        kotlin.test.assertEquals(memory.view.nodes.size + 1, large.view.nodes.size)
        assertTrue(large.view.nodes.last().id == TOPIC_PREFIX + "reference/")
        val zoomed = memory.withExternalMemory(List(500) { "reference/$it.md" }, detail = true)
        kotlin.test.assertEquals(memory.view.nodes.size + 33, zoomed.view.nodes.size)
        assertTrue(zoomed.view.node(EXTERNAL_PREFIX + "reference/0.md") != null)
        assertTrue(zoomed.view.node(EXTERNAL_PREFIX) != null)
    }

    @Test
    fun selectingExternalMemoryOpensOnlyTheListedPath() {
        val opened = mutableListOf<String>()
        val views = mutableListOf<MemoryWorkspaceView>()
        val binding = MemoryWorkspaceBinding(
            memory = graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK),
            memoryActions = graph.actions(),
            files = FILES,
            filesActions = object : MemfsPageActions by filesActions() {
                override fun openFile(path: String) { opened += path }
            },
            onFilesAgentChange = {},
            view = MemoryWorkspaceView.Blocks,
            onViewChange = { views += it },
        )
        val explorer = MemoryExplorer()
        val actions = binding.graphActions(binding.memory.externalPaths(FILES), explorer)
        actions.selectNode(EXTERNAL_PREFIX + "system/persona.md")
        assertTrue(explorer.path == null)
        actions.selectNode(EXTERNAL_PREFIX + "reference/pm/routing.md")
        assertTrue(views.isEmpty() && opened.isEmpty())
        kotlin.test.assertEquals("reference/pm/routing.md", explorer.path)
        explorer.edit(binding)
        kotlin.test.assertEquals(listOf("reference/pm/routing.md"), opened)
        kotlin.test.assertEquals(listOf(MemoryWorkspaceView.Files), views)
    }

    @Test
    fun rendersBlocksAndFilesAtEveryWidth() {
        listOf(PHONE, BELOW, ABOVE, WIDE).forEach { width ->
            val selected = graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK)
            render("memory-$width-blocks.png", width, MemoryWorkspaceView.Blocks, selected.copy(selection = null))
            render("memory-$width-block-open.png", width, MemoryWorkspaceView.Blocks, selected)
            render("memory-$width-files.png", width, MemoryWorkspaceView.Files, selected.copy(selection = null))
        }
    }

    @Test
    fun shortPointerPaneShowsGraphWithoutSelection() {
        val memory = graph.pageState(MemoryGraphRenderTest.HUMAN_BLOCK).copy(selection = null)
        render("memory-535-short.png", 535, MemoryWorkspaceView.Blocks, memory, height = 306)
    }

    private fun render(name: String, width: Int, view: MemoryWorkspaceView, memory: MemoryPageState, height: Int = HEIGHT) =
        runDesktopComposeUiTest(width = width, height = height) {
            val touch = width <= BELOW && height == HEIGHT
            val binding = MemoryWorkspaceBinding(
                memory = memory,
                memoryActions = graph.actions(),
                files = FILES,
                filesActions = filesActions(),
                onFilesAgentChange = {},
                view = view,
                onViewChange = {},
                filesOptions = MemfsPageOptions(touch = touch),
            )
            setContent {
                SharedMaterialTheme(darkTheme = true) {
                    ProvideLettaHost(if (touch) LettaHost.Touch else LettaHost.Pointer) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            MemoryWorkspacePage(binding)
                        }
                    }
                }
            }
            // Let the graph's bloom run out and the simulation park.
            mainClock.advanceTimeBy(MemoryGraphRenderTest.BLOOM_SETTLE_MILLIS)
            waitForIdle()
            val out = File("build/memory-destination-render").apply { mkdirs() }.resolve(name)
            val image = onRoot().captureToImage().toAwtImage()
            ImageIO.write(image, "png", out)
            if (height == 306) {
                val colors = image.getRGB(40, 190, 440, 110, null, 0, 440)
                assertTrue(colors.count { pixel ->
                    val red = pixel shr 16 and 255
                    val blue = pixel and 255
                    kotlin.math.abs(red - blue) > 60
                } > 30, "Expected colored graph nodes below the filters")
            }
            assertTrue(out.length() > 0)
        }

    private fun filesActions(): MemfsPageActions =
        Proxy.newProxyInstance(MemfsPageActions::class.java.classLoader, arrayOf(MemfsPageActions::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "MemfsPageActions"
                else -> null
            }
        } as MemfsPageActions

    private companion object {
        const val PHONE = 360
        const val BELOW = 700
        const val ABOVE = 760
        const val WIDE = 1200
        const val HEIGHT = 820
        val FILES = MemfsPageState(
            agentId = "agent-1",
            load = MemfsLoad.Loaded,
            files = listOf("system/persona.md", "system/human.md", "reference/pm/checkpoint.md", "reference/pm/routing.md").map { path ->
                MemfsFile(path, isSystem = path.startsWith("system/"), description = null, sizeBytes = 2_048, kind = MemfsFileKind.Markdown)
            },
        )
    }
}
