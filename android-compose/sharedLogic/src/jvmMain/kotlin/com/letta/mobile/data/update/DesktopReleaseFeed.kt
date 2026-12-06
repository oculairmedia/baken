package com.letta.mobile.data.update

/** The public GitHub release feed and the channels published by the release workflow. */
internal object DesktopReleaseFeed {
    const val OWNER = "oculairmedia"
    const val REPOSITORY = "baken"

    fun channelFor(version: String): String {
        val prerelease = version.substringBefore('+').substringAfter('-', missingDelimiterValue = "")
        if (prerelease.isEmpty()) return "latest"
        val label = prerelease.lowercase().takeWhile { it in 'a'..'z' }
        return if (label == "alpha") "alpha" else "beta"
    }
}
