package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.settings.SettingsSectionModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest

/** One section shared by Settings and the shell, cancelled with the node or the host window. */
@OptIn(ExperimentalCoroutinesApi::class)
fun CoreIdentityProcess.memberSections(keys: IrohSecretKeyStore): Flow<StateFlow<SettingsSectionModel>?> =
    node.transformLatest { handle ->
        if (handle == null) {
            emit(null)
        } else {
            coroutineScope {
                emit(ConstellationMembersSection(CoreConstellationMembership(handle, signingKeys(keys)), this).model)
                awaitCancellation()
            }
        }
    }.flowOn(Dispatchers.IO)
