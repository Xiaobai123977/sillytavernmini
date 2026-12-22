package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.charset.StandardCharsets
import java.util.Base64

class JvmAiConfigRepository(
    private val secretStore: SecretStore,
    initialProviders: List<AiProviderConfig> = emptyList(),
    initialPoolEntries: List<AiPoolEntry> = emptyList(),
    initialRoutingConfig: AiRoutingConfig = AiRoutingConfig(),
) : AiConfigRepository {
    private val lock = Mutex()
    private val providerState = MutableStateFlow(initialProviders.toList())
    private val poolState = MutableStateFlow(initialPoolEntries.toList())
    private val routingState = MutableStateFlow(initialRoutingConfig)

    override val providers: StateFlow<List<AiProviderConfig>> = providerState.asStateFlow()
    override val poolEntries: StateFlow<List<AiPoolEntry>> = poolState.asStateFlow()
    override val routingConfig: StateFlow<AiRoutingConfig> = routingState.asStateFlow()

    override suspend fun getProvider(id: ProviderId): DomainResult<AiProviderConfig> = lock.withLock {
        providerState.value.firstOrNull { it.id == id }?.let { DomainResult.Ok(it) }
            ?: DomainResult.Err(DomainError.NotFound("provider", id.value, "Provider not found"))
    }

    override suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate): DomainResult<AiProviderConfig> = lock.withLock {
        val old = providerState.value.firstOrNull { it.id == config.id }
        val oldSecret = old?.let { secretStore.get(it.secretRef) }
        val secretNeedsCompensation = secretUpdate !is SecretUpdate.Keep
        try {
            when (secretUpdate) {
                SecretUpdate.Keep -> Unit
                is SecretUpdate.Set -> secretStore.put(config.secretRef, secretUpdate.secret)
                SecretUpdate.Clear -> secretStore.delete(config.secretRef)
            }
            providerState.value = providerState.value.filterNot { it.id == config.id } + config
            DomainResult.Ok(config)
        } catch (failure: Throwable) {
            val rollbackFailure = if (secretNeedsCompensation) {
                runCatching { restoreSecret(config.secretRef, oldSecret) }.exceptionOrNull()
            } else {
                null
            }
            if (rollbackFailure != null) {
                DomainResult.Err(
                    DomainError.IntegrityFailed(
                        "secret_rollback_failed",
                        secretRollbackFailureMessage(
                            failure,
                            rollbackFailure,
                            listOfNotNull(oldSecret, (secretUpdate as? SecretUpdate.Set)?.secret),
                        ),
                    ),
                )
            } else {
                DomainResult.Err(
                    DomainError.IntegrityFailed(
                        "config_save_failed",
                        safeFailureDetail(failure, listOfNotNull(oldSecret, (secretUpdate as? SecretUpdate.Set)?.secret)),
                    ),
                )
            }
        }
    }

    override suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean): DomainResult<Unit> = lock.withLock {
        val provider = providerState.value.firstOrNull { it.id == id }
            ?: return@withLock DomainResult.Err(DomainError.NotFound("provider", id.value, "Provider not found"))
        val refs = poolState.value.filter { it.providerId == id }
        if (refs.isNotEmpty() && !forceDetach) {
            return@withLock DomainResult.Err(
                DomainError.Conflict.of("provider", id.value, setOf("poolEntries"), "Provider is referenced by pool entries"),
            )
        }
        val oldProviders = providerState.value
        val oldPool = poolState.value
        val secretRefs = (listOf(provider.secretRef) + refs.mapNotNull { it.overrideSecretRef }).distinct()
        val oldSecrets = secretRefs.associateWith { ref -> secretStore.get(ref) }
        val deletedSecretRefs = ArrayList<String>()
        val deletionStateFailures = ArrayList<String>()
        try {
            providerState.value = oldProviders.filterNot { it.id == id }
            if (forceDetach) poolState.value = oldPool.filterNot { it.providerId == id }
            for (ref in secretRefs) {
                try {
                    secretStore.delete(ref)
                    if (oldSecrets[ref] != null) deletedSecretRefs += ref
                } catch (deleteFailure: Throwable) {
                    if (oldSecrets[ref] != null) {
                        try {
                            if (!secretStore.has(ref)) deletedSecretRefs += ref
                        } catch (verificationFailure: Throwable) {
                            deletionStateFailures += "$ref state could not be verified: ${safeFailureDetail(verificationFailure, oldSecrets.values)}"
                        }
                    }
                    throw deleteFailure
                }
            }
            DomainResult.Ok(Unit)
        } catch (failure: Throwable) {
            providerState.value = oldProviders
            poolState.value = oldPool
            val rollbackFailures = ArrayList(deletionStateFailures)
            for (ref in deletedSecretRefs.asReversed()) {
                val oldSecret = oldSecrets[ref] ?: continue
                try {
                    secretStore.put(ref, oldSecret)
                } catch (rollbackFailure: Throwable) {
                    rollbackFailures += "$ref: ${safeFailureDetail(rollbackFailure, oldSecrets.values)}"
                }
            }
            val failureDetail = safeFailureDetail(failure, oldSecrets.values)
            val integrityError = if (rollbackFailures.isEmpty()) {
                DomainError.IntegrityFailed("secret_cleanup_failed", failureDetail)
            } else {
                DomainError.IntegrityFailed(
                    "secret_cleanup_rollback_failed",
                    "Provider secret cleanup failed ($failureDetail) and rollback failed for ${rollbackFailures.joinToString("; ")}. Manual secret-store recovery may be required.",
                )
            }
            DomainResult.Err(integrityError)
        }
    }

    private fun safeFailureDetail(error: Throwable, secrets: Collection<SecretMaterial?>): String {
        var detail = error.message ?: error::class.simpleName ?: "Secret-store operation failed"
        secrets.filterNotNull().forEach { secret -> detail = detail.replace(secret.unsafeReveal(), "[REDACTED]") }
        return detail
    }

    override suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate): DomainResult<AiPoolEntry> = lock.withLock {
        if (providerState.value.none { it.id == entry.providerId }) {
            return@withLock DomainResult.Err(DomainError.NotFound("provider", entry.providerId.value, "Provider not found"))
        }
        val old = poolState.value.firstOrNull { it.id == entry.id }
        val ref = entry.overrideSecretRef ?: old?.overrideSecretRef
        val oldSecret = ref?.let { secretStore.get(it) }
        val secretNeedsCompensation = overrideSecretUpdate !is SecretUpdate.Keep && ref != null
        try {
            when (overrideSecretUpdate) {
                SecretUpdate.Keep -> Unit
                is SecretUpdate.Set -> if (ref == null) throw IllegalArgumentException("overrideSecretRef is required") else secretStore.put(ref, overrideSecretUpdate.secret)
                SecretUpdate.Clear -> if (ref != null) secretStore.delete(ref)
            }
            poolState.value = poolState.value.filterNot { it.id == entry.id } + entry
            DomainResult.Ok(entry)
        } catch (failure: Throwable) {
            val rollbackFailure = if (secretNeedsCompensation) {
                runCatching { restoreSecret(ref, oldSecret) }.exceptionOrNull()
            } else {
                null
            }
            if (rollbackFailure != null) {
                DomainResult.Err(
                    DomainError.IntegrityFailed(
                        "secret_rollback_failed",
                        secretRollbackFailureMessage(
                            failure,
                            rollbackFailure,
                            listOfNotNull(oldSecret, (overrideSecretUpdate as? SecretUpdate.Set)?.secret),
                        ),
                    ),
                )
            } else {
                DomainResult.Err(
                    DomainError.IntegrityFailed(
                        "pool_entry_save_failed",
                        safeFailureDetail(failure, listOfNotNull(oldSecret, (overrideSecretUpdate as? SecretUpdate.Set)?.secret)),
                    ),
                )
            }
        }
    }

    override suspend fun deletePoolEntry(id: PoolEntryId): DomainResult<Unit> = lock.withLock {
        val old = poolState.value.firstOrNull { it.id == id }
            ?: return@withLock DomainResult.Err(DomainError.NotFound("poolEntry", id.value, "Pool entry not found"))
        val oldPool = poolState.value
        val overrideSecretRef = old.overrideSecretRef
        val oldSecret = overrideSecretRef?.let { secretStore.get(it) }
        try {
            poolState.value = oldPool.filterNot { it.id == id }
            overrideSecretRef?.let { secretStore.delete(it) }
            DomainResult.Ok(Unit)
        } catch (failure: Throwable) {
            val rollbackFailures = ArrayList<String>()
            try {
                poolState.value = oldPool
            } catch (rollbackFailure: Throwable) {
                rollbackFailures += "pool entry state: ${safeFailureDetail(rollbackFailure, listOfNotNull(oldSecret))}"
            }
            if (overrideSecretRef != null && oldSecret != null) {
                try {
                    restoreSecret(overrideSecretRef, oldSecret)
                } catch (rollbackFailure: Throwable) {
                    rollbackFailures += "$overrideSecretRef: ${safeFailureDetail(rollbackFailure, listOf(oldSecret))}"
                }
            }
            val failureDetail = safeFailureDetail(failure, listOfNotNull(oldSecret))
            if (rollbackFailures.isEmpty()) {
                DomainResult.Err(DomainError.IntegrityFailed("secret_cleanup_failed", failureDetail))
            } else {
                DomainResult.Err(
                    DomainError.IntegrityFailed(
                        "secret_cleanup_rollback_failed",
                        "Pool entry secret cleanup failed ($failureDetail) and rollback failed for ${rollbackFailures.joinToString("; ")}. Manual secret-store recovery may be required.",
                    ),
                )
            }
        }
    }

    override suspend fun updateRoutingConfig(config: AiRoutingConfig): DomainResult<AiRoutingConfig> = lock.withLock {
        if (config.cooldownSeconds < 0 || config.maxFailoverAttempts < 0 || config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0) {
            return@withLock DomainResult.Err(DomainError.Validation("invalid_routing_config", "Routing values must be positive"))
        }
        routingState.value = config
        DomainResult.Ok(config)
    }

    private fun secretRollbackFailureMessage(
        failure: Throwable,
        rollbackFailure: Throwable,
        secrets: Collection<SecretMaterial>,
    ): String {
        return "Secret update failed (${safeFailureDetail(failure, secrets)}) and rollback failed (${safeFailureDetail(rollbackFailure, secrets)}). Manual secret-store recovery may be required."
    }

    private suspend fun restoreSecret(ref: String, oldSecret: SecretMaterial?) {
        if (oldSecret != null) secretStore.put(ref, oldSecret) else secretStore.delete(ref)
    }
}

private val builtInSensitiveHeaders = setOf(
    "authorization", "proxy-authorization", "x-api-key", "api-key", "x-goog-api-key",
    "cookie", "set-cookie", "proxy-authenticate", "www-authenticate", "api_key", "apikey", "token", "secret",
)

object RequestLogRedactor {
    fun redactHeaders(headers: Map<String, String>, additionalSensitiveHeaderNames: Set<String> = emptySet()): Map<String, String> {
        val sensitive = builtInSensitiveHeaders + additionalSensitiveHeaderNames.map { it.lowercase() }
        return headers.mapValues { (name, value) -> if (name.lowercase() in sensitive) "[REDACTED]" else value }
    }

    fun redactSummary(summary: String, additionalSensitiveHeaderNames: Set<String> = emptySet(), secretValues: Collection<String> = emptyList()): String {
        var result = summary
        val names = builtInSensitiveHeaders + additionalSensitiveHeaderNames.map { it.lowercase() }
        names.forEach { name ->
            result = result.replace(Regex("(?i)(\\b${Regex.escape(name)}\\s*[:=]\\s*)([^,;\\s}]+)"), "$1[REDACTED]")
        }
        secretValues.filter { it.isNotEmpty() }.forEach { result = result.replace(it, "[REDACTED]") }
        return result
    }
}

class JvmRequestLogRepository(
    private val maxRecentLogs: Int = 200,
    private val secretValues: suspend () -> Collection<String> = { emptyList() },
    private val additionalSensitiveHeaderNames: Set<String> = emptySet(),
) : RequestLogRepository {
    init { require(maxRecentLogs > 0) }
    private val lock = Mutex()
    private val state = MutableStateFlow<List<RedactedRequestLog>>(emptyList())
    override val recentLogs: StateFlow<List<RedactedRequestLog>> = state.asStateFlow()

    override suspend fun append(log: RedactedRequestLog) = lock.withLock {
        val safe = log.copy(redactedSummary = RequestLogRedactor.redactSummary(log.redactedSummary, additionalSensitiveHeaderNames, secretValues()))
        state.value = (listOf(safe) + state.value).take(maxRecentLogs)
    }

    override suspend fun listPage(page: PageRequest): DomainResult<PageResult<RedactedRequestLog>> = lock.withLock {
        val ordered = state.value.sortedWith(compareByDescending<RedactedRequestLog> { it.timestampEpochMs }.thenBy { it.id })
        val start = decodeCursor(page.cursor)
        val slice = ordered.drop(start).take(page.limit)
        val next = if (start + slice.size < ordered.size) encodeCursor(start + slice.size) else null
        DomainResult.Ok(PageResult.of(slice, next, ordered.size))
    }

    override suspend fun clear(): DomainResult<Unit> = lock.withLock { state.value = emptyList(); DomainResult.Ok(Unit) }

    private fun encodeCursor(index: Int): String = Base64.getUrlEncoder().withoutPadding().encodeToString(index.toString().toByteArray(StandardCharsets.UTF_8))
    private fun decodeCursor(cursor: String?): Int = cursor?.let {
        runCatching { String(Base64.getUrlDecoder().decode(it), StandardCharsets.UTF_8).toInt() }.getOrDefault(0)
    } ?: 0
}
