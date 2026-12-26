package ca.oculair.baken.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.attachment.ImageIngressPolicy
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import ca.oculair.baken.ui.theme.tokens.LettaSurfaceSizes
import ca.oculair.baken.ui.icons.LettaIcons
import ca.oculair.baken.ui.components.foundation.LettaIconStyle
import ca.oculair.baken.ui.components.foundation.LettaIcon

/**
 * Full-content drop hint shown while an OS file drag hovers the window:
 * tells the user where the files will land and what is accepted.
 */
@Composable
internal fun ImageDropOverlay(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = LettaSurfaceSizes.dropScrimAlpha)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(LettaDimens.Stroke.hairline, MaterialTheme.colorScheme.primary),
            shadowElevation = LettaDimens.Space.md,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = LettaDimens.Space.xxl, vertical = LettaDimens.Space.xxl),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
            ) {
                LettaIcon(
                    imageVector = LettaIcons.Image,
                    contentDescription = null,
                    style = LettaIconStyle(LettaSurfaceSizes.dropGlyph, MaterialTheme.colorScheme.primary),
                )
                Text(
                    text = "Drop images to attach",
                    style = LettaTextStyles.titleMediumSemibold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    // Derived from the shared policy so the hint can never
                    // drift from what the ingress actually accepts.
                    text = "Up to ${ImageIngressPolicy.MAX_FILES} per drop · " +
                        ImageIngressPolicy.supportedFormatsLabel(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
