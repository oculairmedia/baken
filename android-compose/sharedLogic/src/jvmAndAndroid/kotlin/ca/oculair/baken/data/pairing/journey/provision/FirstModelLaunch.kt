package ca.oculair.baken.data.pairing.journey.provision

import ca.oculair.baken.data.model.LettaConfig
import java.io.File

/** The local directory and (only for a download) the handle exposed by the device bridge. */
fun interface FirstModelLaunch {
    /** Prepare the storage directory and optional local model endpoint. */
    suspend fun prepare(config: LettaConfig?): Pair<File, String?>
}
