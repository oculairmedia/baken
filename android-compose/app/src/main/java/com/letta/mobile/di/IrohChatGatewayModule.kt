package com.letta.mobile.di

import com.letta.mobile.data.chat.approval.SettingsApprovalOutboxStore
import com.letta.mobile.data.repository.iroh.IrohAdminRpcChatGateway
import com.letta.mobile.data.runtime.IrohApprovalControls
import com.letta.mobile.data.runtime.PermissionModeSettings
import com.letta.mobile.data.storage.SecureSettingsStore
import com.letta.mobile.data.transport.api.IChannelTransport
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * letta-mobile-ckmub.6.5.3: the shared Iroh chat gateway and approval controls over the session's
 * channel transport, as desktop and web bind them. Both classes live in sharedLogic; this module only
 * binds them. [IChannelTransport] is the session-scoped proxy, so one singleton follows the active
 * graph across reconnects and host switches. Nothing injects these yet: the first consumer is the
 * chat entry's `rememberShellTimelineChat(backend = ...)`. They are built on first injection, so
 * until then they add no relay fold and no second approval-outbox replay.
 */
@Module
@InstallIn(SingletonComponent::class)
object IrohChatGatewayModule {
    /** The host's parked approvals, answer outbox and mode chip; lives as long as the transport proxy (the process). */
    @Provides
    @Singleton
    @Suppress("NoDetachedCoroutineLifecycle") // Process lifetime, like the approval relay client.
    fun provideIrohApprovalControls(
        transport: IChannelTransport,
        permissionModes: PermissionModeSettings,
        store: SecureSettingsStore,
    ): IrohApprovalControls = IrohApprovalControls(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        transport = transport,
        registry = permissionModes.modes,
        outboxStore = SettingsApprovalOutboxStore(store),
    )

    /** The shared chat owner's backend: conversations, models, approvals and sends over `admin_rpc`. */
    @Provides
    @Singleton
    fun provideIrohAdminRpcChatGateway(
        transport: IChannelTransport,
        approvalControls: IrohApprovalControls,
    ): IrohAdminRpcChatGateway = IrohAdminRpcChatGateway(
        transport,
        deviceLabel = ANDROID_DEVICE_LABEL,
        approvalControls = approvalControls,
    )

    private const val ANDROID_DEVICE_LABEL = "letta-android"
}
