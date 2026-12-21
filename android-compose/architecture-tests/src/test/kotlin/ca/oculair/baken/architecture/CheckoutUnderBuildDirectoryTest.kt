package ca.oculair.baken.architecture

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The Windows build box checks the repository out under `F:\build\letta-mobile`. Only directories inside
 * the Gradle tree mark build or generated output; an ancestor named `build` must not hide every source.
 */
class CheckoutUnderBuildDirectoryTest {
    @Test
    fun `generated detection ignores a build directory above the checkout`(@TempDir dir: Path) {
        val compose = dir.resolve("build/letta-mobile/android-compose")

        assertFalse(KotlinSourcePolicy.isGenerated(compose.resolve("app/src/main/kotlin/Example.kt")))
        assertTrue(KotlinSourcePolicy.isGenerated(compose.resolve("app/build/generated/ksp/Example.kt")))
        assertTrue(KotlinSourcePolicy.isGenerated(compose.resolve("app/src/main/generated/Example.kt")))
    }

    @Test
    fun `id ratchet scan still reads production sources under a build directory`(@TempDir dir: Path) {
        val compose = dir.resolve("build/letta-mobile/android-compose")
        val source = compose.resolve("sample/src/commonMain/kotlin/Example.kt")
        val output = compose.resolve("sample/src/commonMain/build/Generated.kt")
        listOf(source, output).forEach { file ->
            file.parent.createDirectories()
            file.writeText("val x = 1\n")
        }

        val files = IdRatchetScan.productionKotlinFiles(compose, listOf("sample")).map { it.name }.toList()

        assertEquals(listOf("Example.kt"), files)
    }
}
