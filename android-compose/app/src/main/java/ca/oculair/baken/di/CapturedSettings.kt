package ca.oculair.baken.di

import ca.oculair.baken.data.repository.api.ISettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import javax.inject.Singleton

@Singleton
/** One captured config, pinned for the lifetime of a single selected-runtime capture. */
internal class CapturedSettings(
    delegate: ISettingsRepository,
    config: ca.oculair.baken.data.model.LettaConfig,
) : ISettingsRepository by delegate {
    override val activeConfig = MutableStateFlow<ca.oculair.baken.data.model.LettaConfig?>(config)
    override val activeConfigChanges = flowOf(config)
}
