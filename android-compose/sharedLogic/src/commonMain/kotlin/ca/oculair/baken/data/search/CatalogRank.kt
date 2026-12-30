package ca.oculair.baken.data.search

/** Rank eligible rows only. Stable sorting preserves recency or host order within a tier. */
fun <T> List<T>.rankCatalog(query: String, limit: Int, title: (T) -> String): List<T> {
    val needle = query.trim()
    if (needle.isEmpty()) return take(limit)
    return sortedBy { matchTier(title(it).trim(), needle) }.take(limit)
}

private enum class Tier { Exact, Prefix, Contains, Secondary }

private fun matchTier(title: String, needle: String): Tier = when {
    title.equals(needle, ignoreCase = true) -> Tier.Exact
    title.startsWith(needle, ignoreCase = true) -> Tier.Prefix
    title.contains(needle, ignoreCase = true) -> Tier.Contains
    else -> Tier.Secondary
}
