package com.letta.mobile.architecture

import com.tngtech.archunit.core.importer.ClassFileImporter
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [CarrierBoundary] finds concrete carriers and fails a shell that names one, on fixtures with a known answer. */
class CarrierIsolationFixtureTest {
    private val boundary = CarrierBoundary(
        spiPackage = "$FIXTURES.spi",
        implementationPackages = listOf("$FIXTURES.impl"),
        composition = listOf("$FIXTURES.spi..", "$FIXTURES.composition"),
    )

    /** This module's compiled test classes, where the fixtures are. */
    private val testClasses: Path = Path.of(javaClass.protectionDomain.codeSource.location.toURI())

    private fun classes(vararg packages: String) = readClassFiles(testClasses, packages.map { "$FIXTURES.$it" })

    private val concrete: Set<String> by lazy {
        val candidates = boundary.carrierCandidates(classes("spi", "composition", "shell", "leak", "stray"))
        boundary.concreteCarriers(ClassFileImporter().importPaths(candidates))
    }

    @Test
    fun `a class implementing the SPI is a concrete carrier wherever it lives and the SPI itself is not`() {
        assertEquals(setOf(LOOP, STRAY), concrete)
    }

    @Test
    fun `a carrier outside the carrier packages and the composition is misplaced`() {
        assertEquals(listOf(STRAY), boundary.misplacedCarriers(concrete))
    }

    @Test
    fun `a shell that holds only the SPI passes while the composition names the carrier`() {
        assertEquals(emptyList<String>(), boundary.bytecodeViolations(classes("spi", "composition", "shell"), concrete))
    }

    @Test
    fun `a shell that builds a concrete carrier fails`() {
        assertEquals(
            listOf("$FIXTURES.leak.LeakyShell -> $LOOP"),
            boundary.bytecodeViolations(classes("spi", "shell", "leak"), concrete),
        )
    }

    @Test
    fun `reading no classes fails`() {
        val read = runCatching { classes("absent") }

        assertTrue(read.isFailure, "a read of nothing returned ${read.getOrNull()}")
    }

    @Test
    fun `the source scan flags a carrier, a member, an implementation package and a star import that uses one`() {
        val source = """
            import $FIXTURES.spi.NodeCarrier
            import $FIXTURES.spi.LoopCarrier
            import $FIXTURES.spi.LoopCarrier.Companion
            import $FIXTURES.impl.serveLoop
            import $FIXTURES.impl.*
        """.trimIndent()

        assertEquals(listOf(LOOP, "$FIXTURES.impl.serveLoop", "$FIXTURES.impl.*"), boundary.sourceHits(source, setOf(LOOP)))
        assertEquals(listOf("$LOOP (via a star import)"), boundary.sourceHits("import $FIXTURES.spi.*\nval c = LoopCarrier()", setOf(LOOP)))
        assertEquals(emptyList<String>(), boundary.sourceHits("import $FIXTURES.spi.*\nval c: NodeCarrier? = null", setOf(LOOP)))
    }

    @Test
    fun `the source scan flags a carrier written out in full and nothing that only starts like one`() {
        assertEquals(listOf(LOOP), boundary.sourceHits("val carrier: $LOOP? = null", setOf(LOOP)))
        assertEquals(listOf(LOOP), boundary.sourceHits("fun carrier() = $LOOP()", setOf(LOOP)))
        assertEquals(emptyList<String>(), boundary.sourceHits("val carrier: $FIXTURES.spi.NodeCarrier? = null", setOf(LOOP)))
        assertEquals(emptyList<String>(), boundary.sourceHits("val factory = ${LOOP}Factory()", setOf(LOOP)))
    }

    @Test
    fun `only the composition and the carrier packages may name a carrier`() {
        assertTrue(boundary.mayName("$FIXTURES.spi"))
        assertTrue(boundary.mayName("$FIXTURES.spi.inner"))
        assertTrue(boundary.mayName("$FIXTURES.composition"))
        assertFalse(boundary.mayName("$FIXTURES.composition.inner"))
        assertFalse(boundary.mayName("$FIXTURES.shell"))
        assertFalse(boundary.mayName("${FIXTURES}x.spi"))
    }

    private companion object {
        const val FIXTURES = "com.letta.mobile.architecture.fixtures.carrier"
        const val LOOP = "$FIXTURES.spi.LoopCarrier"
        const val STRAY = "$FIXTURES.stray.StrayCarrier"
    }
}
