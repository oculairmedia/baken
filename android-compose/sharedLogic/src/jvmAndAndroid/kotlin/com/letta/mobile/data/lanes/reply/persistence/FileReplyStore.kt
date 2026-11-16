package com.letta.mobile.data.lanes.reply.persistence

import com.letta.mobile.data.lanes.reply.ReplyStore
import com.letta.mobile.data.lanes.reply.ReplySnapshot

import com.letta.mobile.data.controller.node.iroh.AtomicJsonFile
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.iroh.IrohAgentIdentity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/** Binds the shared reply policy to the host identity directory's atomic journal. */
fun fileReplyStore(identityDirectory: String? = null, clock: () -> Long = System::currentTimeMillis): ReplyStore {
    val identityRoot = identityDirectory?.let(::File) ?: File(System.getProperty("user.home"), ".letta/iroh/identities")
    val file = File(identityRoot, "reply-routing/pending.json").toPath().toAbsolutePath()
    return ReplyStore(transaction = { update ->
        withContext(Dispatchers.IO) {
            AtomicJsonFile.withProcessLock(file) {
                val state = AtomicJsonFile.readOrNull(file)?.let {
                    LettaJson.persisted.decodeFromString<ReplySnapshot>(it)
                } ?: ReplySnapshot()
                val next = update(state)
                AtomicJsonFile.write(file, LettaJson.persisted.encodeToString(next), requireAtomic = true)
                next
            }
        }
    }, clock = clock, endpointFor = { IrohAgentIdentity.knownNodeIdHex(com.letta.mobile.data.model.AgentId(it), identityRoot) },
        processEpoch = replyProcessEpoch,
        canonicalAgent = com.letta.mobile.data.model.AgentIdNamespace::normalizeToBareId)
}

private val replyProcessEpoch = java.util.UUID.randomUUID().toString()
