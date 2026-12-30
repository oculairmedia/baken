package ca.oculair.baken.data.node.control.profile

internal class MissingAgentProfiles(val counts: Map<String, Int>) :
    IllegalArgumentException("Missing profiles: " + counts.toSortedMap().entries.joinToString { "${it.key} (${it.value})" })
