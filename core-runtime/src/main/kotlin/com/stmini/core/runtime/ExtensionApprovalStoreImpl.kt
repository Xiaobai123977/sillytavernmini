package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ExtensionApprovalStoreImpl : ExtensionApprovalStore {
    private val mutex = Mutex()
    private val items = linkedMapOf<String, ExtensionApprovalRequest>()
    private val revokedEpochs = mutableSetOf<Long>()
    private val mutableApprovals = MutableStateFlow<List<ExtensionApprovalRequest>>(emptyList())
    override val approvals: StateFlow<List<ExtensionApprovalRequest>> = mutableApprovals.asStateFlow()

    private fun publish() { mutableApprovals.value = items.values.toList() }

    override suspend fun create(request: ExtensionApprovalRequest): DomainResult<ExtensionApprovalRequest> = mutex.withLock {
        if (request.scopeEpoch in revokedEpochs) return@withLock DomainResult.Err(DomainError.Conflict.of("bridge_epoch", request.scopeEpoch.toString(), setOf("scopeEpoch"), "Scope epoch was revoked"))
        if (items.containsKey(request.requestId)) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_approval", request.requestId, setOf("requestId"), "Request ID already exists"))
        items[request.requestId] = request
        publish()
        DomainResult.Ok(request)
    }

    override suspend fun get(requestId: String): DomainResult<ExtensionApprovalRequest?> = mutex.withLock { DomainResult.Ok(items[requestId]) }
    override suspend fun listPending(): DomainResult<List<ExtensionApprovalRequest>> = mutex.withLock { DomainResult.Ok(items.values.filter { it.status == ExtensionApprovalStatus.PENDING }) }
    override suspend fun listPersisted(): DomainResult<List<ExtensionApprovalRequest>> = mutex.withLock { DomainResult.Ok(items.values.filter { it.status == ExtensionApprovalStatus.APPROVED && it.persist }) }
    override suspend fun findGrant(frameId: String, runtimeId: String, capability: String, scopeEpoch: Long): DomainResult<ExtensionApprovalRequest?> = mutex.withLock {
        DomainResult.Ok(items.values.lastOrNull { it.frameId == frameId && it.runtimeId == runtimeId && it.capability == capability && it.scopeEpoch == scopeEpoch && it.status == ExtensionApprovalStatus.APPROVED })
    }

    override suspend fun resolve(requestId: String, allow: Boolean, persist: Boolean, expectedRevision: Long, resolvedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> = mutex.withLock {
        val current = items[requestId] ?: return@withLock DomainResult.Err(DomainError.NotFound("extension_approval", requestId, "Approval request was not found"))
        if (current.revision != expectedRevision) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_approval", requestId, setOf("revision"), "Approval revision changed"))
        val result = if (allow) current.approve(persist, resolvedAtEpochMs) else current.deny(resolvedAtEpochMs)
        if (result is DomainResult.Ok) { items[requestId] = result.value; publish() }
        result
    }

    override suspend fun revokeEpoch(scopeEpoch: Long, revokedAtEpochMs: Long): DomainResult<Int> = mutex.withLock {
        revokedEpochs += scopeEpoch
        var changed = 0
        items.toMap().forEach { (id, current) ->
            if (current.scopeEpoch == scopeEpoch && (current.status == ExtensionApprovalStatus.PENDING || current.status == ExtensionApprovalStatus.APPROVED && !current.persist)) {
                val result = current.expire(revokedAtEpochMs)
                if (result is DomainResult.Ok) { items[id] = result.value; changed++ }
            }
        }
        if (changed > 0) publish()
        DomainResult.Ok(changed)
    }

    override suspend fun revokePersistedGrant(requestId: String, expectedRevision: Long, revokedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> = mutex.withLock {
        val current = items[requestId] ?: return@withLock DomainResult.Err(DomainError.NotFound("extension_approval", requestId, "Approval request was not found"))
        if (current.revision != expectedRevision) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_approval", requestId, setOf("revision"), "Approval revision changed"))
        val result = current.revokePersistedGrant(revokedAtEpochMs)
        if (result is DomainResult.Ok) { items[requestId] = result.value; publish() }
        result
    }

    override suspend fun consumeOneTimeGrant(requestId: String, expectedRevision: Long, consumedAtEpochMs: Long): DomainResult<ExtensionApprovalRequest> = mutex.withLock {
        val current = items[requestId] ?: return@withLock DomainResult.Err(DomainError.NotFound("extension_approval", requestId, "Approval request was not found"))
        if (current.revision != expectedRevision) return@withLock DomainResult.Err(DomainError.Conflict.of("extension_approval", requestId, setOf("revision"), "Approval revision changed"))
        val result = current.consume(consumedAtEpochMs)
        if (result is DomainResult.Ok) { items[requestId] = result.value; publish() }
        result
    }

    override suspend fun delete(requestId: String): DomainResult<Unit> = mutex.withLock {
        if (items.remove(requestId) == null) return@withLock DomainResult.Err(DomainError.NotFound("extension_approval", requestId, "Approval request was not found"))
        publish()
        DomainResult.Ok(Unit)
    }
}
