package ca.oculair.baken.data.timeline.presentation

import kotlinx.serialization.json.JsonElement

internal class FeedRouteGeneration

/** The route metadata and rows are published together; a null snapshot is still opening. */
internal class RoutedFeedRows<Row>(
    val generation: FeedRouteGeneration,
    val readArchive: (suspend (String) -> JsonElement?)?,
    val readyRows: List<Row>?,
) : List<Row> by readyRows.orEmpty()
