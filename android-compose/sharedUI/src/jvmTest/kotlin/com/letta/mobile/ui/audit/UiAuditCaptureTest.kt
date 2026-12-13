@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.audit

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.letta.mobile.data.shell.ShellPageKind
import com.letta.mobile.data.shell.ShellSettingsSection
import com.letta.mobile.ui.settings.SettingsAnchors
import com.letta.mobile.ui.settings.SettingsPageTags
import java.io.File
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The UI audit capture: every screen of [UiAuditScreens] at every [UiAuditViewport], written as a
 * PNG plus `manifest.json` (route, state, viewport, the PNG, and each screen's visible actions and
 * text from the semantics tree) for the review step in `scripts/ui-audit/`.
 *
 * Rendering runs only where `LETTA_UI_AUDIT_OUT` names an output folder, which the UI audit
 * workflow sets; everywhere else only the coverage checks run.
 */
class UiAuditCaptureTest {

    @Test
    fun everyPageKindHasALoadedScreen() {
        val loaded = UiAuditScreens.all.filter { it.state == UiAuditStates.LOADED }.map { it.kind }.toSet()
        assertEquals(ShellPageKind.entries.toSet() - UiAuditScreens.notCapturedHere.keys, loaded)
    }

    @Test
    fun screenIdsAreUnique() {
        val ids = UiAuditScreens.all.map { "${it.route}/${it.state}" }
        assertEquals(ids.size, ids.toSet().size, "duplicate screens: ${ids.groupBy { it }.filterValues { it.size > 1 }.keys}")
    }

    @Test
    fun captureEveryScreenAtEveryViewport() {
        val outPath = System.getenv(OUT_ENV)
        assumeTrue("set $OUT_ENV to capture", !outPath.isNullOrBlank())
        val out = File(outPath!!).apply { mkdirs() }
        val pngDir = out.resolve("png").apply { mkdirs() }
        val records = UiAuditScreens.all.flatMap { screen ->
            UiAuditViewport.entries.map { viewport -> capture(screen, viewport, pngDir) }
        }
        val json = Json { prettyPrint = true }
        val manifest = manifestJson(records, System.getenv("GITHUB_SHA"))
        out.resolve("manifest.json").writeText(json.encodeToString(JsonObject.serializer(), manifest))
        assertTrue(records.all { pngDir.resolve(it.png.removePrefix("png/")).length() > 0 })
        val covered = records.flatMap { it.controlsUnderFloatingHeader() }
        assertEquals(emptyList(), covered, "page controls under the compact window's floating header")
    }

    /**
     * The compact window floats its minimal header over the page; every page but the chat rests below
     * it, so no page control may sit under the header's pills. The open drawer covers the page anyway.
     */
    private fun UiAuditScreenRecord.controlsUnderFloatingHeader(): List<String> {
        if (screen.kind == ShellPageKind.Chat) return emptyList()
        if (screen.state in setOf("beside-chat", UiAuditStates.DRAWER_OPEN)) return emptyList()
        val pills = actions.filter { it.label.startsWith(SWITCH_AGENT) || it.label == AGENTS_MENU }
        return actions.filterNot { it in pills }.mapNotNull { action ->
            pills.firstOrNull { pill -> action.boundsDp.overlaps(pill.boundsDp) }?.let { "$id: '${action.label}' under '${it.label}'" }
        }
    }

    private fun capture(screen: UiAuditScreen, viewport: UiAuditViewport, pngDir: File): UiAuditScreenRecord {
        lateinit var record: UiAuditScreenRecord
        runDesktopComposeUiTest(width = viewport.widthDp * SCALE, height = viewport.heightDp * SCALE) {
            // Mascot and shimmer loops never idle: step the clock instead of waiting for idle.
            mainClock.autoAdvance = false
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(SCALE.toFloat(), 1f)) {
                    UiAuditFrame { screen.content() }
                }
            }
            repeat(SETTLE_FRAMES) { mainClock.advanceTimeBy(FRAME_MILLIS) }
            if (screen.settleMillis > 0) mainClock.advanceTimeBy(screen.settleMillis)
            if (screen.route == "settings") {
                ShellSettingsSection.entries.find { it.name.lowercase() == screen.state }?.let { section ->
                    val tag = if (section == ShellSettingsSection.Pairing) SettingsPageTags.PAIRING
                    else SettingsPageTags.GROUP_PREFIX + SettingsAnchors.groupOf(section).name
                    onNodeWithTag(tag).assertIsDisplayed()
                }
            }
            val name = "${screen.route}__${screen.state}__${viewport.name}.png"
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", pngDir.resolve(name))
            val (actions, texts) = readSemantics(
                root = onRoot().fetchSemanticsNode(),
                density = SCALE.toFloat(),
                viewport = Rect(0f, 0f, viewport.widthDp.toFloat(), viewport.heightDp.toFloat()),
            )
            record = UiAuditScreenRecord(screen, viewport, "png/$name", actions, texts)
        }
        return record
    }

    private companion object {
        const val OUT_ENV = "LETTA_UI_AUDIT_OUT"
        const val SWITCH_AGENT = "Switch agent"
        const val AGENTS_MENU = "Agents and conversations"
        const val SCALE = 2
        const val SETTLE_FRAMES = 40
        const val FRAME_MILLIS = 16L
    }
}
