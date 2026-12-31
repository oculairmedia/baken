package ca.oculair.baken.runtime.local

import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.session.dialWithCurrentModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.jupiter.api.Tag

@Tag("unit")
class AndroidLocalRuntimeDialerTest {
    @Test
    fun slowDialCannotRestoreThePreviousModelAddress() = runTest {
        val old = LettaConfig("local", LettaConfig.Mode.LOCAL, "local-lettacode://device", localProviderBaseUrl = "https://old.invalid")
        val current = old.copy(localProviderBaseUrl = "https://new.invalid")
        val active = MutableStateFlow<LettaConfig?>(old)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val applied = mutableListOf<String?>()
        val slow = launch {
            dialWithCurrentModel(active, {
                assertEquals(old, it)
                started.complete(Unit)
                release.await()
            }) { _, config -> applied.add(config?.localProviderBaseUrl) }
        }
        started.await()
        active.value = current
        dialWithCurrentModel(active, { Unit }) { _, config -> applied.add(config?.localProviderBaseUrl) }
        release.complete(Unit)
        slow.join()
        assertEquals(listOf(current.localProviderBaseUrl, current.localProviderBaseUrl), applied)
    }
}
