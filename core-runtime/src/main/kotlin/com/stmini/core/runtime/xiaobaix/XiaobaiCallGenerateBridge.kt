package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.CapabilityUnsupportedError
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement

/** Cancellable callGenerate adapter with an explicitly bound host generation port. */
class XiaobaiCallGenerateBridge(
    private val currentScopeEpoch: () -> Long,
    private val scopeEpochValidator: ((Long) -> Boolean)? = null,
    private val generation: (suspend (scopeEpoch: Long, request: JsonElement) -> JsonElement)? = null,
) {
    suspend fun callGenerate(scopeEpoch: Long, request: JsonElement): DomainResult<JsonElement> {
        val port = generation ?: return DomainResult.Err(CapabilityUnsupportedError("xiaobaix.generate", "callGenerate is not bound to a generation port"))
        if (!(scopeEpochValidator?.invoke(scopeEpoch) ?: (scopeEpoch == currentScopeEpoch()))) return DomainResult.Err(DomainError.Cancelled("XiaobaiX generation scope epoch expired"))
        return try {
            currentCoroutineContext().ensureActive()
            val response = port(scopeEpoch, request)
            currentCoroutineContext().ensureActive()
            if (!(scopeEpochValidator?.invoke(scopeEpoch) ?: (scopeEpoch == currentScopeEpoch()))) DomainResult.Err(DomainError.Cancelled("XiaobaiX generation scope epoch expired"))
            else DomainResult.Ok(response)
        } catch (error: CancellationException) {
            throw error
        }
    }
}
