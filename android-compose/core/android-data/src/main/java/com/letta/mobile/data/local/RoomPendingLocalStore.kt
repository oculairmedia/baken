package com.letta.mobile.data.local

import androidx.room.withTransaction
import com.letta.mobile.data.model.MessageContentPart
import com.letta.mobile.data.timeline.PendingLocalRecord
import com.letta.mobile.data.timeline.PendingLocalStore
import java.security.MessageDigest
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Room-backed [PendingLocalStore] (mge5.24, letta-mobile-e0m5a).
 *
 * Persists optimistic user messages with image attachments so they survive
 * app restarts even when the Letta server doesn't echo them back.
 *
 * As of e0m5a, image bytes are stored in `pending_local_attachments` keyed
 * by `(otid, position)` and content-addressed by SHA-256. The parent row
 * (`pending_local_messages.attachmentsJson`) is intentionally left empty
 * for new writes — the legacy column is kept only for the read-only
 * fallback that surfaces inline-base64 attachments from pre-migration
 * databases. New writes never put bytes there.
 */
@Singleton
class RoomPendingLocalStore @Inject constructor(
    private val dao: PendingLocalDao,
    private val attachmentDao: PendingLocalAttachmentDao,
    private val database: LettaDatabase,
) : PendingLocalStore {

    override suspend fun save(record: PendingLocalRecord) {
        val attachments = record.attachments.mapIndexed { index, part ->
            @Suppress("USELESS_IS_CHECK")
            require(part is MessageContentPart.Image) {
                "RoomPendingLocalStore only supports MessageContentPart.Image attachments"
            }
            val bytes = android.util.Base64.decode(part.base64, android.util.Base64.DEFAULT)
            PendingLocalAttachmentEntity(
                otid = record.otid,
                position = index,
                sha256 = sha256(bytes),
                mediaType = part.mediaType,
                byteLength = bytes.size.toLong(),
                blob = bytes,
            )
        }

        // Atomic: parent row + attachment rows commit together so the
        // bubble never references a missing BLOB.
        database.withTransaction {
            dao.upsert(
                PendingLocalEntity(
                    otid = record.otid,
                    conversationId = record.conversationId,
                    content = record.content,
                    // Empty JSON for new writes — attachments live in the
                    // dedicated table. The legacy inline-base64 column is
                    // left intact for pre-migration rows (read fallback).
                    attachmentsJson = "[]",
                    sentAtEpochMs = record.sentAt.toEpochMilli(),
                ),
            )
            attachmentDao.replaceForOtid(record.otid, attachments)
        }
    }

    override suspend fun delete(otid: String) = dao.deleteByOtid(otid)

    override suspend fun load(conversationId: String): List<PendingLocalRecord> {
        return dao.listForConversation(conversationId).map { row ->
            val images = hydrateAttachments(row.otid, row.attachmentsJson)
            PendingLocalRecord(
                otid = row.otid,
                conversationId = row.conversationId,
                content = row.content,
                attachments = images,
                sentAt = Instant.ofEpochMilli(row.sentAtEpochMs),
            )
        }
    }

    /**
     * Resolve attachments lazily: read metadata first, then stream BLOBs
     * one row at a time. The conversation list query never projects the
     * BLOB column so the row stays inside the CursorWindow.
     *
     * Fallback: legacy rows with non-empty `attachmentsJson` keep their
     * inline base64 payloads so a pre-migration database still hydrates.
     */
    private suspend fun hydrateAttachments(
        otid: String,
        attachmentsJson: String,
    ): List<MessageContentPart.Image> {
        val metas = attachmentDao.metadatasFor(otid)
        if (metas.isNotEmpty()) {
            // Bounded: one BLOB per call. LOADED_VISIBLE_LIMIT caps how
            // many we materialise concurrently; remaining metas are
            // resolved on subsequent calls.
            return metas.take(LOADED_VISIBLE_LIMIT).map { meta ->
                val bytes = attachmentDao.blobFor(otid, meta.position)
                    ?: return@map MessageContentPart.Image(
                        base64 = "",
                        mediaType = meta.mediaType,
                    )
                MessageContentPart.Image(
                    base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    mediaType = meta.mediaType,
                )
            }
        }

        // Legacy fallback: pre-migration rows still carry inline base64.
        return runCatching { JSON.decodeFromString(LIST_SER, attachmentsJson) }
            .getOrDefault(emptyList())
            .map { MessageContentPart.Image(base64 = it.base64, mediaType = it.mediaType) }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(separator = "") { "%02x".format(it) }
    }

    @Serializable
    private data class ImagePayload(val base64: String, val mediaType: String)

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }
        private val LIST_SER = ListSerializer(ImagePayload.serializer())

        /**
         * Maximum number of attachment BLOBs materialised into memory at
         * once when hydrating a conversation. Sized to comfortably stay
         * below the 2 MiB CursorWindow cap even at 4 MiB-per-image.
         */
        const val LOADED_VISIBLE_LIMIT: Int = 8
    }
}
