package ca.oculair.baken.ui.pairing.journey

import ca.oculair.baken.data.model.DisplayNames
import ca.oculair.baken.data.pairing.journey.FirstOpenFailure
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.journey.approve.JoinAccessChoice
import ca.oculair.baken.data.pairing.nearby.join.AdmittedGrant

/**
 * The words of the first pairing journey, exactly as the owner-approved prototype has them.
 * One word for the things you own: Devices.
 */
internal object FirstOpenStrings {
    private const val NAME = DisplayNames.PRODUCT

    // Welcome.
    const val WELCOME_TITLE = "Welcome to $NAME"
    const val WELCOME_BODY = "Your agents, on all your devices."
    const val ALREADY_USE = "I already use $NAME"
    const val ALREADY_USE_DETAIL = "on another phone or computer"
    const val SET_UP_HERE = "Set up $NAME here"
    const val SET_UP_HERE_DETAIL = "this is my first device"

    // Listening.
    const val LISTEN_TITLE = "Open $NAME on your other device"
    const val LISTEN_BODY = "It will ask to add this device. Keep both on the same Wi-Fi."
    const val LISTENING = "Looking for your devices…"
    const val SCAN_INSTEAD = "Scan a code instead"
    const val PASTE_A_LINK = "Paste a link"

    // Check the code.
    const val CHECK_TITLE = "Check the code"
    const val CHECK_BODY = "Your other device is asking to add this device. Make sure it shows:"
    const val CHECK_HINT = "Confirm the codes match here and approve on your other device."
    const val CODES_DIFFER = "The codes are different"

    // You're in.
    const val YOURE_IN = "You're in"
    const val YOURE_IN_BODY = "This device is now one of your devices. Your other device chose what it can use."
    const val OPEN_AGENTS = "Open my agents"

    /** Said on "You're in" when other pairing links were still waiting: they were not used. */
    fun ignoredLinks(count: Int) = if (count == 1) {
        "Another pairing link was ignored because this device is now set up."
    } else {
        "$count other pairing links were ignored because this device is now set up."
    }

    // Fallbacks.
    const val SCAN_TITLE = "Scan the code"
    const val SCAN_BODY = "On your other device, open Devices → Add a device."
    const val PASTE_TITLE = "Paste the link"
    const val PASTE_BODY = "Copy it from Devices → Add a device on your other device."
    const val PASTE_LINK_INSTEAD = "Paste a link instead"

    // Set up here.
    const val SET_UP_TITLE = "Set up $NAME here"
    const val NO_RUNTIME = "This version of $NAME cannot run agents on this device."
    const val SET_UP_BODY = "This device becomes your first. You can add phones and computers later."
    const val NAME_DEVICE = "Name this device"
    const val CONTINUE = "Continue"
    const val OWN_SERVER = "I run my own server (Advanced)"

    // Advanced.
    const val ADVANCED_TITLE = "Connect to a server"
    const val ADVANCED_BODY = "For people running $NAME on their own machine."
    const val SERVER_ADDRESS = "Server address"
    const val SERVER_HINT = "iroh://… or ws://…"
    const val CONNECT = "Connect"

    // Choose a model (setting up here on a device that runs its agents on a model it holds).
    const val MODEL_TITLE = "Choose a model to finish"
    const val MODEL_BODY = "Your agents run on this device, so it needs a model. Download one, then finish."
    const val MODEL_NONE = "No models are available for this device."
    const val DOWNLOAD = "Download"
    const val DOWNLOADING = "Downloading…"
    const val USE_MODEL = "Use this model"
    const val BACK = "Back"
    const val THINK = "How should your agent think?"
    const val PROVIDER = "Connect a provider"
    const val SEARCH_PROVIDERS = "Search providers"
    const val NO_MATCH = "No matching providers."
    const val VERIFY_ON_SEND = "Your provider checks your login when you send your first message."
    const val LOCAL = "Use a model on this device"
    const val PICK = "Choose a model"
    const val AGENT_NAME = "Agent name"
    const val NAME_AGENT = "Name your agent"
    const val CREATE = "Create agent"
    const val CREATING = "Opening your chat…"
    const val RETRY = "Try again"
    const val PREPARING = "Preparing this device. This can take a minute."
    const val MORE_PROVIDERS = "You can connect more providers later in Settings."
    const val GO_HOME = "Go to Home"
    const val SAVING = "Creating your agent…"
    const val NO_PROVIDERS = "Could not load providers. Try again or go back."
    const val REJECTED = "The provider did not accept the connection. Check your login and try again."
    const val NO_MODELS = "No models were returned. Try again or choose another provider."
    const val UNKNOWN_CREATE = "Could not confirm whether your agent was created. Try again to check."
    const val NOT_CREATED = "Could not create your agent. Try again or choose another model."
    const val NOT_OPEN = "Your agent is ready, but the chat could not open. Try again or go to Home."

    // The device that already has access.
    const val CHECK_PHONE = "Check this code matches the other device:"
    const val NOT_ME = "Not me"
    const val APPROVE = "Approve"
    const val DISMISSED = "Request dismissed. Nothing was added."
    const val SEE_DEVICES = "See devices"
    const val DONE = "Done"
    const val APPROVE_FAILED = "That didn't finish, so it may or may not have been added. Check Devices."
    const val REQUEST_ENDED = "That request has ended. Nothing was added."
    const val PICK_NEEDS_UPDATE = "This Baken needs an update to pick agents."
    const val CHOOSE_AGAIN = "Choose again"
    const val PICK_NEEDS_UPDATE_BODY = "Choose Everything or Chat only for now, or update Baken on your server first."
    const val PICK_AGENTS_HINT = "Choose the agents it may use"

    fun wantsToJoin(name: String) = "$name wants to join"

    fun added(name: String) = "$name added"

    /** What "You're in" says this device can use, from what the host reported; the neutral line when it did not say. */
    fun youreIn(grant: AdmittedGrant?): String {
        val agents = grant?.agentIds
        return when {
            grant == null -> YOURE_IN_BODY
            agents != null -> "This device can use ${agentCount(agents.size)} on your $NAME."
            grant.access == JoinAccess.DESKTOP -> "This device can use everything on your $NAME."
            grant.access == JoinAccess.CHAT -> "This device can chat with your agents on your $NAME."
            else -> YOURE_IN_BODY
        }
    }

    private fun agentCount(count: Int) = if (count == 1) "1 agent" else "$count agents"

    fun accessLabel(choice: JoinAccessChoice): String = when (choice) {
        JoinAccessChoice.EVERYTHING -> "Everything"
        JoinAccessChoice.CHAT_ONLY -> "Chat only"
        JoinAccessChoice.PICK_AGENTS -> "Pick agents"
    }

    /** Each failure, in plain words, with its one way forward: title, body, action. */
    fun failure(failure: FirstOpenFailure): FailureCopy = when (failure) {
        FirstOpenFailure.CODES_DIFFER -> FailureCopy("Stopped: the codes didn't match", "Nothing was joined.", "Start again")
        FirstOpenFailure.NOTHING_NEARBY -> FailureCopy(
            "Can't find your other device",
            "On your other device, open $NAME Settings to show a pairing code or share an invite link.",
            "Try again",
            secondary = SCAN_INSTEAD,
        )
        FirstOpenFailure.CODE_EXPIRED -> FailureCopy("This code expired", "Codes only last a few minutes. Try again.", "Show a new code")
        FirstOpenFailure.CAMERA_OFF -> FailureCopy(
            "Camera access is off",
            "Turn it on in settings to scan, or paste the link instead.",
            "Open settings",
            secondary = PASTE_LINK_INSTEAD,
        )
        FirstOpenFailure.CANT_REACH -> FailureCopy("Can't reach your $NAME", "Check this device's connection.", "Try again")
        FirstOpenFailure.NOT_ME -> FailureCopy(
            "Nothing was joined",
            "Your other device said this request wasn't from you.",
            "Start again",
        )
    }

    /** The approving device's own failure: it may not add others. */
    val NOT_ALLOWED = FailureCopy("This device can't add others", "Approve it on a device with full access.", "OK")
}

/** A failure screen: what happened, what it means, and the one way forward ([secondary] when there are two doors). */
internal data class FailureCopy(val title: String, val body: String, val action: String, val secondary: String? = null)

/** Test tags for the first-open screens and the join card. */
internal object FirstOpenTags {
    const val SCREEN = "first_open_screen"
    const val ALREADY_USE = "first_open_already_use"
    const val SET_UP_HERE = "first_open_set_up_here"
    const val LISTENING = "first_open_listening"
    const val SCAN_INSTEAD = "first_open_scan_instead"
    const val PASTE_INSTEAD = "first_open_paste_instead"
    const val CODE = "first_open_code"
    const val CODES_DIFFER = "first_open_codes_differ"
    const val OPEN_AGENTS = "first_open_open_agents"
    const val DEVICE_NAME = "first_open_device_name"
    const val CONTINUE = "first_open_continue"
    const val OWN_SERVER = "first_open_own_server"
    const val SERVER_ADDRESS = "first_open_server_address"
    const val CONNECT = "first_open_connect"
    const val FAILURE = "first_open_failure"
    const val FAILURE_ACTION = "first_open_failure_action"
    const val FAILURE_SECONDARY = "first_open_failure_secondary"
    const val BACK = "first_open_back"

    const val JOIN_CARD = "join_request_card"
    const val JOIN_CODE = "join_request_code"
    const val JOIN_ACCESS = "join_request_access_"
    const val JOIN_APPROVE = "join_request_approve"
    const val JOIN_NOT_ME = "join_request_not_me"
    const val JOIN_DONE = "join_request_done"
    const val JOIN_CHOOSE_AGAIN = "join_request_choose_again"
    const val JOIN_AGENTS = "join_request_agents"
    const val MODEL_ROW = "first_open_model_"
}

internal object DeviceText {
    const val DOWNLOAD = "Download and use"
    const val CHOOSE = "Choose another model"
    const val WAIT = "Wait for Wi-Fi"
    const val WAITING = "Waiting for Wi-Fi…"
    const val MOBILE = "Use mobile data"
    const val CHECKING = "Checking the download…"
    const val CANCEL = "Cancel"
    const val MEMORY = "This phone doesn’t have enough memory to run our smallest tested model. Connect a provider instead."

    fun free(size: String) = "$size free on this device"
    fun space(size: String) = "Free up $size to download this model."
    fun recommended(size: String) = "Recommended · $size"
    fun failure(reason: String) = when {
        reason.contains("checksum", true) || reason.contains("empty", true) -> "The file was damaged. Download it again."
        reason.contains("storage", true) || reason.contains("space", true) -> "Not enough space. Free up storage and try again."
        else -> "Download failed. Check your internet connection and try again."
    }
}
