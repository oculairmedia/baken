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
        val cDir = root.resolve("c")
        val files = listOf(
            write(aDir.resolve("First.kt"), "object First"),
            write(bDir.resolve("Second.kt"), "object Second"),
            write(cDir.resolve("Third.kt"), "object Third"),
        )

        var victim: Path? = null
        val found = walkSourceFilesSafely(
            root = root,
            onVisitFile = { visited ->
                if (victim == null) {
                    val target = files.first { it != visited }
                    victim = target
                    Files.deleteIfExists(target)
                    Files.deleteIfExists(target.parent)
                }
            },
            accept = { it.name.endsWith(".kt") },
        )

        val deleted = requireNotNull(victim)
        assertTrue(deleted !in found)
        assertEquals(2, found.size)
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
