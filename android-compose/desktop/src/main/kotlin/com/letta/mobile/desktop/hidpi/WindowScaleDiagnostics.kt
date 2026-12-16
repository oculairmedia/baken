package com.letta.mobile.desktop.hidpi

import androidx.compose.ui.unit.Density
import org.jetbrains.skiko.SkiaLayer
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.lang.Runnable

/** Opt-in window geometry only; never includes UI content, identifiers or process environment. */
internal class WindowScaleDiagnostics(
    private val window: Window,
    private val outer: Density,
    private val inner: Density,
) : Runnable {
    override fun run() {
        if (!java.lang.Boolean.getBoolean("letta.desktop.scaleDiagnostics")) return
        val transform = window.graphicsConfiguration.defaultTransform
        val layers = layers(window).joinToString { "${it.contentScale}" }
        println(
            "[window-scale] outer=${outer.density} inner=${inner.density} fontScale=${inner.fontScale} " +
                "transform=${transform.scaleX}x${transform.scaleY} skia=[$layers] " +
                "uiScale=${System.getProperty("sun.java2d.uiScale")} " +
                "uiScaleEnabled=${System.getProperty("sun.java2d.uiScale.enabled")} " +
                "skikoAutoDpi=${System.getProperty("skiko.linux.autodpi")} " +
                "desktopScale=${System.getProperty("letta.desktop.density")} " +
                "window=${window.width}x${window.height} target48dp=${48 * inner.density}px",
        )
    }

    private fun layers(component: Component): List<SkiaLayer> = when (component) {
        is SkiaLayer -> listOf(component)
        is Container -> component.components.flatMap(::layers)
        else -> emptyList()
    }
}
