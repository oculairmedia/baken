package ca.oculair.baken.desktop.chat

import ca.oculair.baken.ui.ambient.AMBIENT_GLOW_MAIN_PREMULTIPLIED
import ca.oculair.baken.ui.ambient.AMBIENT_GLOW_SHADER_SOURCE
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotEquals

class AuroraPixelsTest {
    @Test
    fun skippingTheEmptyFieldMatchesTheUnconditionalShader() {
        val source = AMBIENT_GLOW_SHADER_SOURCE + AMBIENT_GLOW_MAIN_PREMULTIPLIED
        val reference = source.lineSequence().filterNot { "if (uv.y < backStart)" in it }.joinToString("\n")
        assertNotEquals(reference, source)
        for (top in listOf(0.35f, 0.9f)) {
            for (time in listOf(0f, 17.5f, 1023f)) {
                assertContentEquals(render(reference, top, time), render(source, top, time))
            }
        }
    }

    private fun render(source: String, top: Float, time: Float): ByteArray = Bitmap().use { bitmap ->
        bitmap.allocN32Pixels(64, 96)
        bitmap.erase(0)
        RuntimeEffect.makeForShader(source).use { effect ->
            RuntimeShaderBuilder(effect).use { builder ->
                builder.uniform("uSize", 64f, 96f)
                builder.uniform("uTime", time)
                builder.uniform("uAgitation", 1f)
                builder.uniform("uEnvelope", 1f)
                builder.uniform("uBandTop", top)
                builder.uniform("uBandPeak", 0.995f)
                builder.uniform("uColor", 0.4f, 0.6f, 1f, 1f)
                draw(bitmap, builder)
            }
        }
        checkNotNull(bitmap.readPixels())
    }

    private fun draw(bitmap: Bitmap, builder: RuntimeShaderBuilder) {
        builder.makeShader(null).use { shader ->
            Paint().use { paint ->
                paint.shader = shader
                Canvas(bitmap).use { it.drawPaint(paint) }
            }
        }
    }
}
