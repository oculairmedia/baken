package ca.oculair.baken.ui.theme


import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight

internal val Typography.listItemHeadline: TextStyle
    get() = titleMedium

val Typography.listItemSupporting: TextStyle
    get() = bodySmall.copy(fontWeight = FontWeight.Medium)

val Typography.listItemMetadata: TextStyle
    get() = labelMedium.copy(fontWeight = FontWeight.SemiBold)

internal val Typography.listItemMetadataMonospace: TextStyle
    get() = labelMedium.copy(
        fontFamily = LettaCodeFont,
        fontWeight = FontWeight.SemiBold,
    )

private val Typography.dialogSectionHeading: TextStyle
    get() = labelLarge.copy(fontWeight = FontWeight.SemiBold)

val Typography.sectionTitle: TextStyle
    get() = titleSmallEmphasized

val Typography.chatBubbleSender: TextStyle
    get() = labelMediumEmphasized

internal val Typography.statValue: TextStyle
    get() = headlineMedium
