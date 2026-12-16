package com.letta.mobile.data.chat.selection

/** One target policy for every conversation selector; work records remain available for viewing. */
fun List<String>.isConversationMessageTarget(metadataKnown: Boolean = true): Boolean = metadataKnown && "lane:work" !in this
