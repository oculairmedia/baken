package ca.oculair.baken.architecture

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.writeText

/**
 * Regression guards for letta-mobile-k6o1h: architecture source walks must prune build/cache
 * directories and survive files or subdirectories vanishing mid-walk under parallel Gradle tasks.
 */
class SafeSourceTreeWalkTest {

    @Test
    fun `walk skips build and cache directories`(@TempDir root: Path) {
        val kept = write(root.resolve("android-compose/sharedLogic/src/commonMain/kotlin/Keep.kt"), "object Keep")
        write(root.resolve("android-compose/app/build/tmp/Generated.kt"), "object Generated")
        write(root.resolve("android-compose/.gradle/cache/Temp.kt"), "object Temp")
        write(root.resolve("android-compose/web/node_modules/pkg/Index.kt"), "object Index")

        val found = walkSourceFilesSafely(root.resolve("android-compose")) { it.name.endsWith(".kt") }

        assertEquals(listOf(kept), found)
    }

    @Test
    fun `walk survives a sibling directory disappearing mid-walk`(@TempDir root: Path) {
        val aDir = root.resolve("a")
        val bDir = root.resolve("b")
        val first = write(aDir.resolve("First.kt"), "object First")
        val vanishing = write(bDir.resolve("Vanishing.kt"), "object Vanishing")
        val cDir = root.resolve("c")
        val survivor = write(cDir.resolve("Survivor.kt"), "object Survivor")

        var deleted = false
        val found = walkSourceFilesSafely(
            root = root,
            onVisitFile = { visited ->
                if (!deleted && visited != vanishing) {
                    deleted = true
                    Files.deleteIfExists(vanishing)
                    Files.deleteIfExists(bDir)
                }
            },
            accept = { it.name.endsWith(".kt") },
        )

        assertTrue(deleted)
        assertTrue(first in found || survivor in found)
        assertTrue(vanishing !in found)
    }

    @Test
    fun `ScriptedMicrophoneScan ignores MicrophoneDecorator inside build directories`(@TempDir root: Path) {
        val realSeam = write(
            root.resolve("android-compose/sharedLogic/src/androidMain/kotlin/a/MicrophoneDecorator.kt"),
            "fun interface MicrophoneDecorator { fun wrap() }",
        )
        write(
            root.resolve("android-compose/app/build/generated/MicrophoneDecorator.kt"),
            "fun interface MicrophoneDecorator { fun wrap() }",
        )

        assertEquals(listOf(realSeam), ScriptedMicrophoneScan.seamFiles(root))
    }

    private fun write(path: Path, text: String): Path {
        Files.createDirectories(path.parent)
        path.writeText(text)
        return path
    }
}
