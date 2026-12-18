package com.letta.mobile.data.node

import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.data.node.core.shell.CoreCatalogShell
import com.letta.mobile.data.node.core.CoreNodeHandle
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * catalog-v1 §6.5: a host serves shell state and pins from the catalog shell only while its running core is
 * the shell's writer; with no core, a stopped one, or a core of another member, it keeps its own files. Whether
 * a core writes is asked once per core, and again while the core cannot tell yet.
 */
class CatalogShellWriterTest {
    private var running: CoreNodeHandle? = null
    private val writer = CatalogShellWriter { running }

    @Test
    fun onlyARunningGenesisCoreServesTheCatalogShell() = runBlocking {
        val genesis = Core(answer = null)
        val member = Core(answer = CoreException.Refused("only the genesis node creates the shell"))
        val stopped = Core(answer = null, isRunning = false)
        val served = listOf(null, genesis, member, stopped).map { core ->
            running = core
            val catalog = writer.catalog()
            catalog != null && catalog === core?.catalogShell
        }
        assertEquals(listOf(false, true, false, false), served)
        // The answer is kept for the core last asked: asking it again is free; a core that came back is asked again.
        running = member
        writer.catalog()
        running = genesis
        writer.catalog()
        writer.catalog()
        assertEquals(listOf(2, 1, 0), listOf(genesis, member, stopped).map { it.asked })
    }

    @Test
    fun aCoreWithoutItsCatalogRootYetIsAskedAgain() = runBlocking {
        val early = Core(answer = CoreException.Catalog("no catalog root"))
        running = early
        val first = writer.catalog()
        early.answer = null
        assertEquals(listOf(null, early.catalogShell, 2), listOf(first, writer.catalog(), early.asked))
    }

    private class Core(var answer: CoreException?, override val isRunning: Boolean = true) : CoreNodeHandle by unused() {
        var asked = 0

        override val catalogShell: CoreCatalogShell = object : CoreCatalogShell by unusedShell() {
            override suspend fun create() {
                asked++
                answer?.let { throw it }
            }
        }
    }

    private companion object {
        fun unused(): CoreNodeHandle = Proxy.newProxyInstance(
            CoreNodeHandle::class.java.classLoader, arrayOf(CoreNodeHandle::class.java),
        ) { _, method, _ -> error(method.name) } as CoreNodeHandle

        fun unusedShell(): CoreCatalogShell = Proxy.newProxyInstance(
            CoreCatalogShell::class.java.classLoader, arrayOf(CoreCatalogShell::class.java),
        ) { _, method, _ -> error(method.name) } as CoreCatalogShell
    }
}
