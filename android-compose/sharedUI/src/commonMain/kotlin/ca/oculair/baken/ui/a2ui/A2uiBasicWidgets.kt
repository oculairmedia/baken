package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.data.timeline.timelineLogger
import ca.oculair.baken.ui.components.foundation.LettaIcon
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.icons.lettaIconByName
import ca.oculair.baken.ui.theme.LettaDimens
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest

@Composable
internal fun A2uiRenderContext.A2uiText(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val text = component.resolveText(surface, renderScope)
    if (text == null) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_TEXT))
        return
    }
    Text(
        text = text,
        modifier = modifier,
        style = component.textStyle(),
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun A2uiRenderContext.A2uiImage(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val imageUrl = resolveBindingText(component.raw["url"] ?: component.raw["src"], surface, renderScope)
    if (imageUrl.isNullOrBlank()) {
        A2uiSkeletonImage(modifier = modifier.testTag(A2uiTestTags.MISSING_IMAGE))
        return
    }

    val context = LocalPlatformContext.current
    val request = remember(context, imageUrl) {
        ImageRequest.Builder(context)
            .data(imageUrl)
            .memoryCacheKey("a2ui-image:$imageUrl")
            .diskCacheKey("a2ui-image:$imageUrl")
            .build()
    }
    val placeholder = ColorPainter(MaterialTheme.colorScheme.surfaceVariant)
    val error = ColorPainter(MaterialTheme.colorScheme.errorContainer)
    AsyncImage(
        model = request,
        contentDescription = resolveBindingText(
            component.raw["alt"] ?: component.raw["contentDescription"],
            surface,
            renderScope,
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = component.height() ?: A2uiDimens.imageMinHeight)
            .then(component.aspectRatioModifier()),
        placeholder = placeholder,
        error = error,
        contentScale = component.contentScale(),
    )
}

@Composable
internal fun A2uiRenderContext.A2uiIcon(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val name = resolveBindingText(component.raw["name"] ?: component.raw["icon"], surface, renderScope)
        ?.takeIf { it.isNotBlank() }
    val size = component.iconSize()
    val imageVector = name?.let(::lettaIconByName)

    if (name == null || imageVector == null) {
        LaunchedEffect(component.id, name) {
            timelineLogger("A2UI").warn(
                "Unsupported A2UI Icon name=${name.orEmpty()} componentId=${component.id}",
            )
        }
        A2uiSkeletonIcon(
            modifier = modifier.testTag(A2uiTestTags.MISSING_ICON),
            size = size,
        )
        return
    }

    val contentDescription = resolveBindingText(
        component.raw["contentDescription"] ?: component.raw["description"] ?: component.raw["label"],
        surface,
        renderScope,
    ) ?: name
    LettaIcon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        modifier = modifier.testTag(A2uiTestTags.ICON),
        style = LettaIconStyle(size = size, tint = component.iconTint()),
    )
}

@Composable
private fun A2uiSkeletonIcon(
    modifier: Modifier = Modifier,
    size: Dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = A2uiDimens.skeletonFillAlpha)),
    )
}

private fun A2uiComponent.iconSize(): Dp =
    raw.dpValue("sizeDp", "size_dp", "dp") ?: when (raw.stringValue("size")?.trim()?.lowercase()) {
        "xs" -> LettaDimens.Space.md
        "sm" -> LettaDimens.Space.lg
        "md", null, "" -> LettaDimens.Space.xl
        "lg" -> LettaDimens.Space.xxl
        else -> raw.dpValue("size") ?: LettaDimens.Space.xl
    }

@Composable
private fun A2uiComponent.iconTint(): Color =
    when (raw.stringValue("tint", "color")?.trim()) {
        "primary" -> MaterialTheme.colorScheme.primary
        "onPrimary" -> MaterialTheme.colorScheme.onPrimary
        "primaryContainer" -> MaterialTheme.colorScheme.primaryContainer
        "onPrimaryContainer" -> MaterialTheme.colorScheme.onPrimaryContainer
        "secondary" -> MaterialTheme.colorScheme.secondary
        "onSecondary" -> MaterialTheme.colorScheme.onSecondary
        "secondaryContainer" -> MaterialTheme.colorScheme.secondaryContainer
        "onSecondaryContainer" -> MaterialTheme.colorScheme.onSecondaryContainer
        "tertiary" -> MaterialTheme.colorScheme.tertiary
        "onTertiary" -> MaterialTheme.colorScheme.onTertiary
        "tertiaryContainer" -> MaterialTheme.colorScheme.tertiaryContainer
        "onTertiaryContainer" -> MaterialTheme.colorScheme.onTertiaryContainer
        "error" -> MaterialTheme.colorScheme.error
        "onError" -> MaterialTheme.colorScheme.onError
        "errorContainer" -> MaterialTheme.colorScheme.errorContainer
        "onErrorContainer" -> MaterialTheme.colorScheme.onErrorContainer
        "surface" -> MaterialTheme.colorScheme.surface
        "onSurface" -> MaterialTheme.colorScheme.onSurface
        "surfaceVariant" -> MaterialTheme.colorScheme.surfaceVariant
        "onSurfaceVariant", null, "" -> MaterialTheme.colorScheme.onSurfaceVariant
        "outline" -> MaterialTheme.colorScheme.outline
        "outlineVariant" -> MaterialTheme.colorScheme.outlineVariant
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

@Composable
internal fun A2uiDivider(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    if (component.raw.stringValue("axis", "orientation") == "vertical") {
        VerticalDivider(
            modifier = modifier
                .height(component.height() ?: LettaDimens.Space.xxl)
                .testTag(A2uiTestTags.DIVIDER),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    } else {
        HorizontalDivider(
            modifier = modifier
                .fillMaxWidth()
                .testTag(A2uiTestTags.DIVIDER),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}
