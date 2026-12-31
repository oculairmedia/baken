package ca.oculair.baken.data.pairing.journey

/** Device limits in bytes, with peak memory keyed by catalog id. */
data class DeviceCapacity(val memory: Long, val free: Long, val peaks: Map<String, Long>) {
    /** Whether the model can run, independent of available storage. */
    fun runnable(model: SetUpModel): Boolean = memory >= peaks.getOrElse(model.id) { 0L }

    /** Temporary and final files plus a safety reserve; installed files need no additional space. */
    fun missing(model: SetUpModel): Long = if (model.state == SetUpModel.State.Ready || model.state is SetUpModel.State.Downloading) {
        0L
    } else {
        (model.sizeBytes * 2 + RESERVE - free).coerceAtLeast(0L)
    }

    /** Runnable choices, preferring installed files and then the smallest download. */
    fun options(models: List<SetUpModel>): List<SetUpModel> = models.filter(::runnable)
        .sortedWith(compareBy({ missing(it) > 0L }, { it.state != SetUpModel.State.Ready }, { it.sizeBytes }))
}

private const val RESERVE = 512L * 1024 * 1024
