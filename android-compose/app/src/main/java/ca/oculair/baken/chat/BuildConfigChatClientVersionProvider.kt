package ca.oculair.baken.chat

import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.feature.chat.coordination.ChatClientVersionProvider
import javax.inject.Inject

class BuildConfigChatClientVersionProvider @Inject constructor() : ChatClientVersionProvider {
    override val clientVersion: String = "letta-mobile/${BuildConfig.VERSION_NAME} (android)"
}
