package com.letta.mobile.architecture

import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [CarrierBoundary] finds concrete carriers and fails a shell that names or declares one, on fixtures with a known answer. */
class CarrierIsolationFixtureTest {
    private val boundary = CarrierBoundary(
        spiPackage = "$FIXTURES.spi",
        implementationPackages = listOf("$FIXTURES.impl"),
        composition = listOf("$FIXTURES.spi..", "$FIXTURES.composition"),
    )

    /** This module's compiled test classes, where the fixtures are. */
    private val testClasses: Path = Path.of(javaClass.protectionDomain.codeSource.location.toURI())

    private fun classes(vararg packages: String) = readClassFiles(testClasses, packages.map { "$FIXTURES.$it" })

    private val carrierClasses by lazy {
        boundary.importCarrierTypes(classes("spi", "composition", "shell", "leak", "stray", "derived"))
    }

    private val concrete: Set<String> by lazy { boundary.concreteCarriers(carrierClasses) }

    @Test
    fun `a class implementing the SPI directly or through a superclass is a concrete carrier wherever it lives`() {
        assertEquals(setOf(LOOP, BASE, DERIVED, STRAY, ANONYMOUS), concrete)
        assertEquals(concrete + "$FIXTURES.spi.NodeCarrier", boundary.carrierTypeNames(carrierClasses))
    }

    @Test
    fun `a carrier outside the carrier packages and the composition is misplaced`() {
        assertEquals(listOf(ANONYMOUS, STRAY), boundary.misplacedCarriers(concrete))
    }

    @Test
    fun `a shell that holds only the SPI passes while the composition names the carrier`() {
        assertEquals(emptyList<String>(), boundary.bytecodeViolations(classes("spi", "composition", "shell"), concrete))
    }

    @Test
    fun `a shell that builds a concrete carrier fails, also one that implements the SPI only through its superclass`() {
        assertEquals(
            listOf("$FIXTURES.leak.LeakyShell -> $LOOP"),
            boundary.bytecodeViolations(classes("spi", "shell", "leak"), concrete),
        )
        assertEquals(
            listOf("$FIXTURES.derived.DerivedShell -> $DERIVED"),
            boundary.bytecodeViolations(classes("spi", "derived"), concrete),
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
    fun `the source scan flags a carrier written out in full or in backticks and nothing that only starts like one`() {
        assertEquals(listOf(LOOP), boundary.sourceHits("val carrier: $LOOP? = null", setOf(LOOP)))
        assertEquals(listOf(LOOP), boundary.sourceHits("fun carrier() = $LOOP()", setOf(LOOP)))
        assertEquals(listOf(LOOP), boundary.sourceHits("import $FIXTURES.spi.`LoopCarrier`", setOf(LOOP)))
        assertEquals(emptyList<String>(), boundary.sourceHits("val carrier: $FIXTURES.spi.NodeCarrier? = null", setOf(LOOP)))
        assertEquals(emptyList<String>(), boundary.sourceHits("val factory = ${LOOP}Factory()", setOf(LOOP)))
    }

    @Test
    fun `a carrier class or anonymous object declared outside the composition is found in source`() {
        val root = File(requireNotNull(System.getProperty("architecture.projectRoot")), FIXTURE_SOURCES)
        val outside = root.walkTopDown().filter { it.isFile && it.parentFile.name !in setOf("spi", "composition") }.toList()

        val found = boundary.sourceImplementers(outside, boundary.carrierTypeNames(carrierClasses))
            .map { (file, what) -> "${file.name}: $what" }.sorted()

        assertEquals(listOf("AnonymousCarrier.kt: an object implementing NodeCarrier", "StrayCarrier.kt: StrayCarrier"), found)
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
        const val FIXTURE_SOURCES = "android-compose/architecture-tests/src/test/kotlin/com/letta/mobile/architecture/fixtures/carrier"
        const val LOOP = "$FIXTURES.spi.LoopCarrier"
        const val BASE = "$FIXTURES.spi.BaseCarrier"
        const val DERIVED = "$FIXTURES.spi.DerivedCarrier"
        const val STRAY = "$FIXTURES.stray.StrayCarrier"
        const val ANONYMOUS = "$FIXTURES.stray.AnonymousCarrierKt"
    }
}
