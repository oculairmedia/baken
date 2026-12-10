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
    fun `a class implementing the SPI directly or through a superclass or interface is a concrete carrier wherever it lives`() {
        assertEquals(setOf(LOOP, BASE, DERIVED, STRAY, STRAY_API, ANONYMOUS), concrete)
        assertEquals(concrete + SPI + "$FIXTURES.stray.StrayApi", boundary.carrierTypeNames(carrierClasses))
    }

    @Test
    fun `a carrier outside the carrier packages and the composition is misplaced`() {
        assertEquals(listOf(ANONYMOUS, STRAY_API, STRAY), boundary.misplacedCarriers(concrete))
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
        fun found(types: Set<String>) = boundary.sourceImplementers(outside, types).map { (file, what) -> "${file.name}: $what" }.sorted()
        val expected = listOf(
            "AnonymousCarrier.kt: an object implementing NodeCarrier",
            "StrayApi.kt: StrayApiCarrier",
            "StrayCarrier.kt: StrayCarrier",
        )

        assertEquals(expected, found(boundary.carrierTypeNames(carrierClasses)))
        // From the SPI alone: the source scan follows a carrier interface the shell declares itself.
        assertEquals(expected, found(setOf(SPI)))
    }

    @Test
    fun `declaration headers give their supertypes past type parameters, constructors, comments and strings`() {
        val source = """
            // class Commented : NodeCarrier
            val text = "class Quoted : NodeCarrier"
            class Plain(val x: Int = 1) : a.b.NodeCarrier
            class Generic<T : (Int) -> Unit>(f: T) : Base<T>(), NodeLink by link where T : Any {
            }
            class Wrapped(
                val y: String,
            ) :
                NodeLink,
                Other {
            }
            class Marker
            val carrier: NodeCarrier = object : NodeCarrier {}
            fun interface Lane : NodeCallLane
            val type = Plain::class
        """.trimIndent()

        assertEquals(
            listOf(
                Triple("Plain", false, listOf("NodeCarrier")),
                Triple("Generic", false, listOf("Base", "NodeLink")),
                Triple("Wrapped", false, listOf("NodeLink", "Other")),
                Triple("Marker", false, emptyList<String>()),
                Triple("", false, listOf("NodeCarrier")),
                Triple("Lane", true, listOf("NodeCallLane")),
            ),
            source.kotlinDeclarations().map { Triple(it.name, it.isInterface, it.supertypes) },
        )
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
        const val SPI = "$FIXTURES.spi.NodeCarrier"
        const val LOOP = "$FIXTURES.spi.LoopCarrier"
        const val BASE = "$FIXTURES.spi.BaseCarrier"
        const val DERIVED = "$FIXTURES.spi.DerivedCarrier"
        const val STRAY = "$FIXTURES.stray.StrayCarrier"
        const val STRAY_API = "$FIXTURES.stray.StrayApiCarrier"
        const val ANONYMOUS = "$FIXTURES.stray.AnonymousCarrierKt"
    }
}
