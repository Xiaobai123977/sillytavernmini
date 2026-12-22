package com.stmini.core.storage.memory

import com.stmini.core.model.*
import com.stmini.core.storage.repository.JvmAssetTransactionRunner

/** Runs chat mutations and checkpoint updates through the same asset transaction runner. */
class JvmChatMemoryAtomicCoordinator(
    private val chatRepository: ChatRepository,
    private val memoryStore: MemoryStore,
    private val transactionRunner: JvmAssetTransactionRunner,
) : ChatMemoryAtomicCoordinator {
    override suspend fun <T> inTransaction(block: suspend () -> DomainResult<T>): DomainResult<T> =
        transactionRunner.inTransaction(block)

    override suspend fun deleteChatAndClearMemory(chatId: ChatId): DomainResult<Unit> =
        transactionRunner.inTransaction {
            when (val deleted = chatRepository.delete(chatId)) {
                is DomainResult.Err -> deleted
                is DomainResult.Ok -> clearMemory(chatId)
            }
        }

    override suspend fun forkChatAndInvalidateMemory(
        sourceChatId: ChatId,
        targetSnapshot: ChatSessionSnapshot,
    ): DomainResult<ChatSessionSnapshot> = transactionRunner.inTransaction {
        when (val saved = chatRepository.save(targetSnapshot, null)) {
            is DomainResult.Err -> saved
            is DomainResult.Ok -> if (memoryStore is JvmMemoryStore) {
                when (val invalidated = memoryStore.invalidateCheckpoint(sourceChatId)) {
                    is DomainResult.Err -> invalidated
                    is DomainResult.Ok -> saved
                }
            } else when (val checkpoint = memoryStore.getCheckpoint(sourceChatId)) {
                is DomainResult.Err -> checkpoint
                is DomainResult.Ok -> {
                    val old = checkpoint.value
                    if (old == null) saved
                    else when (val invalidated = memoryStore.commitCheckpoint(old.invalidate(), old.createdAtEpochMs)) {
                        is DomainResult.Err -> invalidated
                        is DomainResult.Ok -> saved
                    }
                }
            }
        }
    }

    private suspend fun clearMemory(chatId: ChatId): DomainResult<Unit> = memoryStore.clearHistory(chatId)
}
