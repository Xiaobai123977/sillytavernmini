package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeRequestEnvelope
import com.stmini.core.model.BridgeResponseEnvelope
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.CapabilityUnsupportedError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.contentOrNull

/** Dispatches already-authenticated envelopes into the XiaobaiX protocol namespace. */
class XiaobaiXRouter(
    handlers: Map<String, suspend (BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>> = emptyMap(),
) {
    private val handlers = handlers.toMap()
    private val eventLock = Any()
    private val eventResponses = object : LinkedHashMap<String, BridgeResponseEnvelope>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BridgeResponseEnvelope>?): Boolean = size > 256
    }
    private val inFlightEvents = mutableMapOf<String, CompletableDeferred<BridgeResponseEnvelope>>()

    suspend fun route(auth: BridgeAuthContext, request: BridgeRequestEnvelope): BridgeResponseEnvelope {
        if (auth.frameId != request.frameId || auth.runtimeId != request.runtimeId || auth.tokenGeneration != request.tokenGeneration) {
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = "bridge_auth_mismatch", errorMessage = "Authenticated frame does not match XiaobaiX request")
        }
        val method = request.method.lowercase()
        val methodTail = method.removePrefix("xiaobaix.").removePrefix("xiaobai.")
        val eventId = ((request.params.root as? kotlinx.serialization.json.JsonObject)?.get("eventId") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        val eventKey = eventId?.takeIf { it.isNotBlank() && it.length <= 128 }?.let { "${auth.runtimeId}:${auth.frameId}:$it" }
        val excluded = EXCLUDED.firstOrNull { methodTail == it || methodTail.startsWith("$it.") }
        if (excluded != null) {
            val error = CapabilityUnsupportedError(excluded, "Permanently excluded XiaobaiX capability: $excluded")
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = error.code, errorMessage = error.message)
        }
        if (methodTail !in ALLOWED_METHODS && ALLOWED_METHODS.none { methodTail.startsWith("$it.") }) {
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = "capability_unsupported", errorMessage = "Unsupported XiaobaiX method: ${request.method}")
        }
        val canonicalMethod = "xiaobai.$methodTail"
        val handler = handlers[method] ?: handlers[canonicalMethod] ?: return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
            errorCode = "capability_unsupported", errorMessage = "No XiaobaiX handler is bound for ${request.method}")

        var owner = true
        val shared = if (eventKey == null) null else synchronized(eventLock) {
            eventResponses[eventKey]?.let {
                owner = false
                return@synchronized CompletableDeferred(it)
            }
            inFlightEvents[eventKey]?.also { owner = false } ?: CompletableDeferred<BridgeResponseEnvelope>().also {
                inFlightEvents[eventKey] = it
            }
        }
        if (!owner) return checkNotNull(shared).await()

        try {
            val response = when (val result = handler(request)) {
                is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, payload = result.value)
                is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
                    errorCode = result.error.code, errorMessage = result.error.message)
            }
            if (eventKey != null) synchronized(eventLock) {
                eventResponses[eventKey] = response
                inFlightEvents.remove(eventKey, shared)
            }
            shared?.complete(response)
            return response
        } catch (failure: Throwable) {
            if (eventKey != null) synchronized(eventLock) { inFlightEvents.remove(eventKey, shared) }
            shared?.completeExceptionally(failure)
            throw failure
        }
    }

    companion object {
        private val ALLOWED_METHODS = setOf("context", "worldbook", "generate", "state", "vars", "resolve", "varevent")
        private val EXCLUDED = setOf("ebook", "os", "agent", "cloud", "xiaobai_os", "assistant_agent", "cloud_tasks")
    }
}
