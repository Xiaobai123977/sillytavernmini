package com.stmini.core.storage.media

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.CancellationException

class JvmMediaAttachmentStore(private val blobStore: RecoverableBlobStore) : MediaAttachmentStore {
    override suspend fun put(attachmentId: String, bytes: ByteArray): DomainResult<Unit> = safely { blobStore.put(key(attachmentId), bytes.copyOf()); Unit }
    override suspend fun get(attachmentId: String): DomainResult<ByteArray?> = safely { blobStore.read(key(attachmentId))?.copyOf() }
    override suspend fun delete(attachmentId: String): DomainResult<Unit> = safely { blobStore.remove(key(attachmentId)); Unit }
    private fun key(id: String): String { require(id.isNotBlank()); return "media_att:$id" }
    private inline fun <T> safely(block: () -> T): DomainResult<T> = try { DomainResult.Ok(block()) } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { DomainResult.Err(DomainError.IntegrityFailed("media_attachment_store_failed", failure.message ?: "Media attachment storage failed")) }
}
