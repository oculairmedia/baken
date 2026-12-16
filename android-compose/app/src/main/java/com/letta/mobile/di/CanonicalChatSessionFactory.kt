package com.letta.mobile.di

import android.content.Context
import androidx.room.Room
import com.letta.mobile.data.local.RoomTimelineBoundedStore
import com.letta.mobile.data.local.RoomTimelineCheckpointCodec
import com.letta.mobile.data.local.TimelineLedgerDatabase
import com.letta.mobile.data.timeline.CanonicalTimelineSession
import com.letta.mobile.data.timeline.TimelineDurableCheckpoint
import com.letta.mobile.data.timeline.TimelineDurableCheckpointCodec
import com.letta.mobile.data.timeline.TimelineTransport
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.runtime.CanonicalChatSessionBinding
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.letta.mobile.data.repository.api.ISettingsRepository

/** Construction is dormant: injecting this factory never opens a database or installs the UI host. */
@Singleton
class CanonicalChatSessionFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transport: TimelineTransport,
    private val settings: ISettingsRepository,
) {
    private val store by lazy {
        RoomTimelineBoundedStore(
            Room.databaseBuilder(context, TimelineLedgerDatabase::class.java, "timeline-ledger-shadow.db").build(),
            object : RoomTimelineCheckpointCodec {
                override fun encode(checkpoint: TimelineDurableCheckpoint) = TimelineDurableCheckpointCodec.encode(checkpoint)
                override fun decode(bytes: ByteArray) = TimelineDurableCheckpointCodec.decode(bytes)
            },
        )
    }

    fun create(scope: TimelineScope, owner: CoroutineScope): CanonicalChatSessionBinding? {
        // Parent schema/activation review and shared render/status/approval adapter are prerequisites.
        if (!ACTIVATED) return null
        val config = settings.activeConfig.value ?: return null
        if (config.id != scope.backendId) return null
        val scopedOwner = backendSessionOwner(owner, settings.activeConfig, config)
        val job = checkNotNull(scopedOwner.coroutineContext[Job])
        return CanonicalChatSessionBinding(
            CanonicalTimelineSession(store, transport, scope, enabled = true), transport, scope, scopedOwner,
            onClose = { job.cancel() },
        )
    }

    private companion object {
        const val ACTIVATED = false
    }
}

internal fun <T> backendSessionOwner(
    owner: CoroutineScope,
    configurations: kotlinx.coroutines.flow.StateFlow<T>,
    selected: T,
): CoroutineScope {
    val job = Job(owner.coroutineContext[Job])
    return CoroutineScope(owner.coroutineContext + job).also { scoped ->
        scoped.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            configurations.first { it != selected }
            job.cancel()
        }
    }
}
