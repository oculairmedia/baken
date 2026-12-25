package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.composer.chatbar.growIn
import ca.oculair.baken.ui.chat.surface.touchStyle
import ca.oculair.baken.ui.theme.ChatExpressiveMotion
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.TouchComposerDimens

@Composable
internal fun LeadingPlace(model: ComposerModel, page: () -> Float) {
    val canvas = !touchStyle() && model.host.openCanvas != null
    val showBack by remember(page) { derivedStateOf { page() < 1f } }
    val showCanvas by remember(page, canvas) { derivedStateOf { canvas && page() > 0f } }
    Box(
        Modifier.layout { measurable, constraints ->
            val icon = measurable.measure(constraints)
            val share = if (canvas) 1f else 1f - page()
            layout((icon.width * share).toInt(), icon.height) { icon.placeRelative(0, 0) }
        },
        contentAlignment = Alignment.Center,
    ) {
        if (showBack) Box(Modifier.size(TouchComposerDimens.actionTarget).graphicsLayer { growIn(1f - page()) }) {
            TouchOpenChatButton { model.onIntent(ChatSurfaceIntent.Expand) }
        }
        if (showCanvas) Box(
            Modifier.size(TouchComposerDimens.actionTarget).graphicsLayer { growIn(page()) },
            contentAlignment = Alignment.Center,
        ) {
            ComposerShowCanvasButton { model.onIntent(ChatSurfaceIntent.OpenCanvas) }
        }
    }
}

@Composable
internal fun standalonePage(back: Boolean): () -> Float {
    val progress = animateFloatAsState(
        if (back) 0f else 1f,
        if (LocalReducedMotion.current) snap() else ChatExpressiveMotion.defaultSpatial(),
        label = "barPage",
    )
    return { progress.value.coerceIn(0f, 1f) }
}
