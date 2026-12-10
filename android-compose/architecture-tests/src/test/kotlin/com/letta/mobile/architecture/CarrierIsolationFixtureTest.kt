package com.letta.mobile.architecture

import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [CarrierBoundary] finds concrete carriers and fails a shell that names or declares one, on fixtures with a known
 * answer, and [KotlinSources] reads declarations as the compiler parses them.
 */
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
        boundary.importCarrierTypes(classes("spi", "composition", "shell", "leak", "stray", "derived", "hidden"))
    }

    private val concrete: Set<String> by lazy { boundary.concreteCarriers(carrierClasses) }

    @Test
    fun `a class implementing the SPI directly or through a superclass, interface or alias is a concrete carrier wherever it lives`() {
        assertEquals(setOf(LOOP, BASE, DERIVED, STRAY, STRAY_API, ANONYMOUS) + HIDDEN, concrete)
        assertEquals(concrete + SPI + "$FIXTURES.stray.StrayApi", boundary.carrierTypeNames(carrierClasses))
    }

    @Test
    fun `a carrier outside the carrier packages and the composition is misplaced`() {
        val all = classes("spi", "composition", "shell", "leak", "stray", "derived", "hidden")
        assertEquals((HIDDEN + listOf(ANONYMOUS, STRAY_API, STRAY)).sorted(), boundary.misplacedCarriers(concrete, all))
    }

    @Test
    fun `another module's class in a composition package is a shell, for carriers and for what it names`() {
        val foreignSpi = readClassFiles(testClasses, listOf("$FIXTURES.spi"), inCompositionModule = false)
        assertEquals(listOf(BASE, DERIVED, LOOP), boundary.misplacedCarriers(setOf(LOOP, BASE, DERIVED), foreignSpi))

        val foreignComposition = readClassFiles(testClasses, listOf("$FIXTURES.composition"), inCompositionModule = false)
        assertEquals(
            listOf("$FIXTURES.composition.Composition -> $LOOP"),
            boundary.bytecodeViolations(foreignComposition, concrete),
        )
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

        assertEquals(listOf(LOOP, "$FIXTURES.impl.serveLoop", "$FIXTURES.impl.*"), hits(source))
        assertEquals(listOf("$LOOP (via a star import)"), hits("import $FIXTURES.spi.*\nval c = LoopCarrier()"))
        assertEquals(emptyList<String>(), hits("import $FIXTURES.spi.*\nval c: NodeCarrier? = null"))
    }

    @Test
    fun `the source scan flags a carrier written out in full, in backticks or imported under an alias, and nothing that only starts like one`() {
        assertEquals(listOf(LOOP), hits("val carrier: $LOOP? = null"))
        assertEquals(listOf(LOOP), hits("fun carrier() = $LOOP()"))
        assertEquals(listOf(LOOP), hits("import $FIXTURES.spi.`LoopCarrier`"))
        assertEquals(listOf(LOOP), hits("import $FIXTURES.spi.LoopCarrier as Loop\nval c = Loop()"))
        assertEquals(listOf("$LOOP (via a star import)"), hits("import $FIXTURES.`spi`.*\nval c = `LoopCarrier`()"))
        assertEquals(emptyList<String>(), hits("val carrier: $FIXTURES.spi.NodeCarrier? = null"))
        assertEquals(emptyList<String>(), hits("val factory = ${LOOP}Factory()"))
    }

    @Test
    fun `a carrier class or anonymous object declared outside the composition is found in source, behind an alias too`() {
        val root = File(requireNotNull(System.getProperty("architecture.projectRoot")), FIXTURE_SOURCES)
        val all = root.walkTopDown().filter { it.isFile }.associateBy { KotlinSources.read(it.readText(), it.name) }
        val outside = all.filterValues { it.parentFile.name !in setOf("spi", "composition") }
        fun found(types: Set<String>) = boundary.sourceImplementers(outside.keys.toList(), all.keys.toList(), types)
            .map { (source, what) -> "${outside.getValue(source).name}: $what" }.sorted()
        val expected = listOf(
            "AliasedCarrier.kt: AliasedCarrier",
            "AnonymousCarrier.kt: an object implementing NodeCarrier",
            "BacktickCarrier.kt: BacktickCarrier",
            "StrayApi.kt: StrayApiCarrier",
            "StrayCarrier.kt: StrayCarrier",
            "TypeAliasedCarrier.kt: TypeAliasedCarrier",
        )

        assertEquals(expected, found(boundary.carrierTypeNames(carrierClasses)))
        // From the SPI alone: the source scan follows a carrier interface or type alias the shell declares itself.
        assertEquals(expected, found(setOf(SPI)))
    }

    @Test
    fun `the parser gives each declaration's supertypes past generics, constructors, delegation, comments, strings and aliases`() {
        val parsed = KotlinSources.read(
            """
            package a.b

            import a.b.NodeCarrier as Carrier
            import a.c.*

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
            class Aliased : Carrier
            class Ticked : `NodeCarrier`
            typealias Lanes = NodeCallLane
            typealias Renamed<T> = Carrier
            """.trimIndent(),
        )

        assertEquals("a.b", parsed.packageName)
        assertEquals(listOf("a.b.NodeCarrier" to false, "a.c" to true), parsed.imports.map { it.name to it.allUnder })
        assertEquals(
            listOf(
                Triple("Plain", false, listOf("NodeCarrier")),
                Triple("Generic", false, listOf("Base", "NodeLink")),
                Triple("Wrapped", false, listOf("NodeLink", "Other")),
                Triple("Marker", false, emptyList<String>()),
                Triple("", false, listOf("NodeCarrier")),
                Triple("Lane", true, listOf("NodeCallLane")),
                Triple("Aliased", false, listOf("NodeCarrier")),
                Triple("Ticked", false, listOf("NodeCarrier")),
            ),
            parsed.declarations.map { Triple(it.name, it.isInterface, it.supertypes) },
        )
        assertEquals(listOf("Lanes" to "NodeCallLane", "Renamed" to "NodeCarrier"), parsed.typeAliases.map { it.name to it.target })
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

    private fun hits(source: String): List<String> = boundary.sourceHits(source, KotlinSources.read(source).imports, setOf(LOOP))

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

        /** Carriers that name the SPI under an import alias, through a type alias, or in backticks. */
        val HIDDEN = listOf("AliasedCarrier", "TypeAliasedCarrier", "BacktickCarrier").map { "$FIXTURES.hidden.$it" }
    }
}
