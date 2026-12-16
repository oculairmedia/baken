package com.letta.mobile.ui.shell.pages.home.cast

import androidx.compose.runtime.Stable
import androidx.compose.ui.geometry.Offset
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.storage.SecureSettingsStore
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import com.letta.mobile.ui.shell.pages.home.MARK_ID

/** A mascot's preferred home in the plaza, expressed relative to its usable room. */
internal data class PlazaAnchor(val x: Float, val y: Float) {
    fun resolve(body: CastBody, field: CastField): Offset = Offset(
        x * (field.width - body.tile).coerceAtLeast(0f),
        y * (field.height - body.tile).coerceAtLeast(0f),
    )

    companion object {
        fun from(body: CastBody, at: Offset, field: CastField): PlazaAnchor = PlazaAnchor(
            (at.x / (field.width - body.tile).coerceAtLeast(1f)).coerceIn(0f, 1f),
            (at.y / (field.height - body.tile).coerceAtLeast(1f)).coerceIn(0f, 1f),
        )
    }
}

/** Persistent homes, keyed by agent ID. The brand mark is deliberately never anchored. */
@Stable
internal class PlazaAnchors(initial: Map<String, PlazaAnchor> = emptyMap()) {
    private val values = initial.toMutableMap()

    fun positions(): Map<String, PlazaAnchor> = values.toMap()

    fun place(id: String, body: CastBody, at: Offset, field: CastField) {
        if (id != MARK_ID) values[id] = PlazaAnchor.from(body, at, field)
    }
}

/** Small persistence port so the stage remains usable in previews and platform-independent tests. */
internal interface PlazaAnchorStorage {
    fun load(): Map<String, PlazaAnchor>
    fun save(anchors: Map<String, PlazaAnchor>)
}

/** Settings binding shared by Android and desktop. Invalid or damaged values safely reset to no homes. */
internal class SettingsPlazaAnchorStorage(private val settings: SecureSettingsStore) : PlazaAnchorStorage {
    override fun load(): Map<String, PlazaAnchor> = runCatching {
        val saved = settings.getString(KEY) ?: return emptyMap()
        LettaJson.persisted.decodeFromString(codec, saved)
            .filter { (id, point) -> id.isNotBlank() && id != MARK_ID && point.size == 2 && point.all { it in 0f..1f } }
            .mapValues { (_, point) -> PlazaAnchor(point.first(), point.last()) }
    }.getOrDefault(emptyMap())

    override fun save(anchors: Map<String, PlazaAnchor>) {
        val records = anchors.mapValues { (_, anchor) -> listOf(anchor.x, anchor.y) }
        settings.putDurableString(KEY, LettaJson.persisted.encodeToString(codec, records))
    }

    private companion object {
        const val KEY = "home.plaza.anchors"
        val codec = MapSerializer(String.serializer(), ListSerializer(Float.serializer()))
    }
}

