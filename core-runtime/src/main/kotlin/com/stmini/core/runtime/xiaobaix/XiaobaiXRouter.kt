package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeRequestEnvelope
import com.stmini.core.model.BridgeResponseEnvelope
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.CapabilityUnsupportedError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument

/** Dispatches already-authenticated envelopes into the XiaobaiX protocol namespace. */
class XiaobaiXRouter(
    handlers: Map<String, suspend (BridgeRequestEnvelope) -> DomainResult<RawJsonDocument>> = emptyMap(),
) {
    private val handlers = handlers.toMap()

    suspend fun route(auth: BridgeAuthContext, request: BridgeRequestEnvelope): BridgeResponseEnvelope {
        if (auth.frameId != request.frameId || auth.runtimeId != request.runtimeId || auth.tokenGeneration != request.tokenGeneration) {
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = "bridge_auth_mismatch", errorMessage = "Authenticated frame does not match XiaobaiX request")
        }
        val method = request.method.lowercase()
        val methodTail = method.removePrefix("xiaobaix.").removePrefix("xiaobai.")
        val excluded = EXCLUDED.firstOrNull { methodTail == it || methodTail.startsWith("$it.") }
        if (excluded != null) {
            val error = CapabilityUnsupportedError(excluded, "Permanently excluded XiaobaiX capability: $excluded")
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = error.code, errorMessage = error.message)
        }
        if (method !in ALLOWED_METHODS && ALLOWED_METHODS.none { method.startsWith("$it.") }) {
            return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED, errorCode = "capability_unsupported", errorMessage = "Unsupported XiaobaiX method: ${request.method}")
        }
        val handler = handlers[method] ?: return BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
            errorCode = "capability_unsupported", errorMessage = "No XiaobaiX handler is bound for ${request.method}")
        return when (val result = handler(request)) {
            is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, payload = result.value)
            is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.DENIED,
                errorCode = result.error.code, errorMessage = result.error.message)
        }
    }

    companion object {
        private val ALLOWED_METHODS = setOf("xiaobai.context", "xiaobai.worldbook", "xiaobai.generate", "xiaobai.state", "xiaobai.varevent")
        private val EXCLUDED = setOf("ebook", "xiaobai_os", "assistant_agent", "cloud_tasks")
    }
}
