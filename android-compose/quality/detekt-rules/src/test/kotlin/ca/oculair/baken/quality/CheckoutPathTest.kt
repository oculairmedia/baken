package ca.oculair.baken.quality

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** A checkout such as `F:\\build\\letta-mobile` must not look like build output. */
class CheckoutPathTest {
    private fun findings(root: File, path: String): Int =
        NoAnyType().lintAt(root, path, "class Sample(val value: Any)\n").size

    @Test
    fun `a checkout below a folder named build or src is still checked`(@TempDir root: File) {
        assertEquals(1, findings(root, "build/letta-mobile/android-compose/sharedUI/src/commonMain/kotlin/A.kt"))
        assertEquals(1, findings(root, "src/test-checkouts/android-compose/sharedUI/src/commonMain/kotlin/A.kt"))
    }

    @Test
    fun `build output and test sources inside the project stay exempt`(@TempDir root: File) {
        assertEquals(0, findings(root, "a/android-compose/sharedUI/build/generated/ksp/kotlin/A.kt"))
        assertEquals(0, findings(root, "a/android-compose/sharedUI/src/commonTest/kotlin/A.kt"))
    }
}
