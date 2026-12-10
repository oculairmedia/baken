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

    private val concrete: Set<String> by lazy { boundary.concreteCarriers(ClassFileImporter().importPackages("$FIXTURES.spi")) }

    @Test
    fun `a class implementing the SPI is a concrete carrier and the SPI itself is not`() {
        assertEquals(setOf("$FIXTURES.spi.LoopCarrier"), concrete)
    }

    @Test
    fun `a shell that holds only the SPI passes while the composition names the carrier`() {
        val scanned = listOf("$FIXTURES.spi", "$FIXTURES.composition", "$FIXTURES.shell")

        assertEquals(emptyList<String>(), boundary.bytecodeViolations(testClasses, concrete, scanned))
    }

    @Test
    fun `a shell that builds a concrete carrier fails`() {
        val scanned = listOf("$FIXTURES.spi", "$FIXTURES.shell", "$FIXTURES.leak")

        assertEquals(
            listOf("$FIXTURES.leak.LeakyShell -> $FIXTURES.spi.LoopCarrier"),
            boundary.bytecodeViolations(testClasses, concrete, scanned),
        )
    }

    @Test
    fun `the bytecode scan fails when it reads no classes`() {
        val scan = runCatching { boundary.bytecodeViolations(testClasses, concrete, listOf("$FIXTURES.absent")) }

        assertTrue(scan.isFailure, "a scan of nothing returned ${scan.getOrNull()}")
    }

    @Test
    fun `the import scan flags a carrier, its members, an implementation package and a star import that uses one`() {
        val source = """
            import $FIXTURES.spi.NodeCarrier
            import $FIXTURES.spi.LoopCarrier
            import $FIXTURES.spi.LoopCarrier.Companion
            import $FIXTURES.impl.serveLoop
            import $FIXTURES.impl.*
        """.trimIndent()

        assertEquals(
            listOf("$FIXTURES.spi.LoopCarrier", "$FIXTURES.spi.LoopCarrier.Companion", "$FIXTURES.impl.serveLoop", "$FIXTURES.impl.*"),
            boundary.importHits(source, concrete),
        )
        assertEquals(
            listOf("$FIXTURES.spi.LoopCarrier (via a star import)"),
            boundary.importHits("import $FIXTURES.spi.*\nval carrier = LoopCarrier()", concrete),
        )
        assertEquals(emptyList<String>(), boundary.importHits("import $FIXTURES.spi.*\nval carrier: NodeCarrier? = null", concrete))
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
    }
}
