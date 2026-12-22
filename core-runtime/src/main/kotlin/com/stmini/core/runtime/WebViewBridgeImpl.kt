package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

class WebViewBridgeImpl(
    private val approvals: ExtensionApprovalStore,
    private val policyProvider: () -> BridgeSecurityPolicy = { BridgeSecurityPolicy.of() },
    private val idGenerator: IdGenerator = object : IdGenerator {
        private var n = 0L
        @Synchronized override fun nextId(prefix: String) = "$prefix-${++n}"
        override fun nextToken(bytes: Int) = "token-${nextId("secure")}"
    },
    private val grantedCapabilities: (FrameRegistration) -> Set<String> = { emptySet() },
    private val handler: suspend (BridgeAuthContext, BridgeRequestEnvelope) -> DomainResult<RawJsonDocument> = { _, _ -> DomainResult.Err(DomainError.Validation("unknown_method", "No bridge handler is installed")) },
) : WebViewBridgePort {
    private data class Frame(val spec: FrameRegistration, var handle: FrameHandle, var proxyId: String? = null, var closed: Boolean = false)
    private val frames = ConcurrentHashMap<String, Frame>()
    private val activeEpochs = ConcurrentHashMap.newKeySet<Long>()
    private val jobs = ConcurrentHashMap<Long, MutableSet<Job>>()
    @Volatile private var securityPolicy: BridgeSecurityPolicy = policyProvider()

    fun updateSecurityPolicy(policy: BridgeSecurityPolicy) { securityPolicy = policy }
    fun activeFrameCount(): Int = frames.values.count { !it.closed }

    override suspend fun registerFrame(spec: FrameRegistration): DomainResult<FrameHandle> {
        val grants = grantedCapabilities(spec).toMutableSet()
        val persisted = approvals.listPersisted()
        if (persisted is DomainResult.Ok) persisted.value.filter { it.frameId == spec.frameId }.forEach { grants += it.capability }
        val handle = FrameHandle.of(spec.frameId, idGenerator.nextToken(), spec.scopeEpoch, grants, spec.runtimeId, spec.authMode, spec.tokenGeneration)
        if (frames.putIfAbsent(spec.frameId, Frame(spec, handle)) != null) return DomainResult.Err(DomainError.Conflict.of("bridge_frame", spec.frameId, setOf("frameId"), "Frame is already registered"))
        activeEpochs += spec.scopeEpoch
        return DomainResult.Ok(handle)
    }

    /** Binds the browser-created MessagePort identity to a registered frame. */
    fun bindWindowProxy(frameId: String, windowProxyId: String): Boolean {
        val frame = frames[frameId] ?: return false
        if (windowProxyId.isBlank() || frame.closed) return false
        frame.proxyId = windowProxyId
        return true
    }

    override suspend fun unregisterFrame(frameId: String): DomainResult<Unit> {
        val frame = frames.remove(frameId) ?: return DomainResult.Err(DomainError.NotFound("bridge_frame", frameId, "Frame was not registered"))
        frame.closed = true
        return DomainResult.Ok(Unit)
    }

    fun rotateFrameToken(frameId: String): DomainResult<FrameHandle> {
        val frame = frames[frameId] ?: return DomainResult.Err(DomainError.NotFound("bridge_frame", frameId, "Frame was not registered"))
        val next = frame.handle.rotated(idGenerator.nextToken(), frame.spec.scopeEpoch)
        frame.handle = next
        return DomainResult.Ok(next)
    }

    override suspend fun revokeEpoch(scopeEpoch: Long): DomainResult<Unit> {
        activeEpochs.remove(scopeEpoch)
        jobs.remove(scopeEpoch)?.toList()?.forEach { it.cancel(CancellationException("Scope epoch revoked")) }
        frames.entries.removeIf { (_, frame) -> if (frame.spec.scopeEpoch == scopeEpoch) { frame.closed = true; true } else false }
        approvals.revokeEpoch(scopeEpoch, System.currentTimeMillis())
        return DomainResult.Ok(Unit)
    }

    override suspend fun handleAuthenticatedMessage(auth: BridgeAuthContext, rawUtf8Bytes: ByteArray): BridgeResponseEnvelope {
        val bytes = rawUtf8Bytes.copyOf()
        val protocolError = validatePayload(bytes, securityPolicy)
        if (protocolError != null) return response("", BridgeResponseStatus.PROTOCOL_ERROR, protocolError)
        val parsed = try { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject } catch (_: Throwable) { null }
            ?: return response("", BridgeResponseStatus.PROTOCOL_ERROR, "Message must be a JSON object")
        val requestId = (parsed["requestId"] as? JsonPrimitive)?.contentOrNull ?: ""
        val frameId = (parsed["frameId"] as? JsonPrimitive)?.contentOrNull ?: ""
        val frame = frames[auth.frameId] ?: return response(requestId, BridgeResponseStatus.DENIED, "Frame is not registered")
        if (frame.closed || frame.proxyId != auth.windowProxyId) return response(requestId, BridgeResponseStatus.DENIED, "Window proxy mismatch or closed")
        if (auth.runtimeId != frame.spec.runtimeId || auth.frameId != frame.spec.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Runtime or frame mismatch")
        if (auth.authMode != frame.spec.authMode || normalizeOriginSafe(auth.sourceOrigin) != frame.spec.expectedOrigin) return response(requestId, BridgeResponseStatus.DENIED, "Origin authentication failed")
        if (auth.tokenGeneration != frame.handle.tokenGeneration || frame.spec.scopeEpoch != frame.handle.scopeEpoch) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame token generation expired")
        if (auth.frameToken != frame.handle.frameToken) return response(requestId, BridgeResponseStatus.DENIED, "Frame token mismatch")
        if (frame.spec.scopeEpoch !in activeEpochs) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        if (frameId != auth.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Envelope frame mismatch")
        if (number(parsed, "scopeEpoch", frame.spec.scopeEpoch) != frame.spec.scopeEpoch) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        val method = (parsed["method"] as? JsonPrimitive)?.contentOrNull ?: return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, "Missing method")
        val capability = (parsed["capability"] as? JsonPrimitive)?.contentOrNull ?: method
        if (capability !in frame.handle.grantedCapabilities) {
            val persisted = approvals.listPersisted()
            if (persisted is DomainResult.Ok && persisted.value.any { it.frameId == frameId && it.capability == capability }) {
                // Durable grants are authorization inputs even if the initial handle predates them.
            } else {
                val request = ExtensionApprovalRequest.createPending(idGenerator.nextId("approval"), frameId, capability, "Capability requested by $method", System.currentTimeMillis(), frame.spec.scopeEpoch)
                val created = approvals.create(request)
                val id = (created as? DomainResult.Ok)?.value?.requestId
                return BridgeResponseEnvelope(requestId, BridgeResponseStatus.APPROVAL_REQUIRED, approvalRequestId = id)
            }
        }
        val req = try { BridgeRequestEnvelope.of(requestId, frameId, method, number(parsed, "scopeEpoch", frame.spec.scopeEpoch), number(parsed, "baseRevision", 0), RawJsonDocument.of(parsed["params"] ?: JsonObject(emptyMap())), runtimeId = auth.runtimeId, tokenGeneration = auth.tokenGeneration) }
            catch (e: IllegalArgumentException) { return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, e.message ?: "Invalid request") }
        val timeout = securityPolicy.requestTimeoutMs
        return dispatch(auth, req, timeout)
    }

    private suspend fun dispatch(auth: BridgeAuthContext, request: BridgeRequestEnvelope, timeoutMs: Long): BridgeResponseEnvelope = coroutineScope {
        val epoch = request.scopeEpoch
        if (epoch !in activeEpochs) return@coroutineScope response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        val parent = currentCoroutineContext()[Job]
        val child = SupervisorJob(parent)
        jobs.computeIfAbsent(epoch) { ConcurrentHashMap.newKeySet() }.add(child)
        try {
            val work = async(child) { handler(auth, request) }
            val outcome = withTimeoutOrNull(timeoutMs) { work.await() }
            when {
                !currentCoroutineContext().isActive -> throw CancellationException("Bridge caller cancelled")
                epoch !in activeEpochs -> { child.cancel(); response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch revoked") }
                outcome == null -> { child.cancel(); response(request.requestId, BridgeResponseStatus.TIMEOUT, "Request timed out") }
                outcome is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, outcome.value)
                outcome is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, if (epoch !in activeEpochs) BridgeResponseStatus.EXPIRED_EPOCH else BridgeResponseStatus.INTERNAL_ERROR, errorCode = outcome.error.code, errorMessage = outcome.error.message)
                else -> response(request.requestId, BridgeResponseStatus.INTERNAL_ERROR, "Handler failed")
            }
        } catch (cancel: CancellationException) {
            child.cancel(cancel)
            if (!currentCoroutineContext().isActive) throw cancel
            if (epoch !in activeEpochs) response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch revoked") else throw cancel
        } finally {
            child.cancel()
            jobs[epoch]?.remove(child)
        }
    }

    private fun validatePayload(bytes: ByteArray, policy: BridgeSecurityPolicy): String? {
        if (bytes.size > policy.maxMessageBytes) return "Message exceeds size limit"
        val root = try { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) } catch (_: Throwable) { return "Invalid JSON" }
        fun walk(element: JsonElement, depth: Int): String? {
            if (depth > policy.maxJsonDepth) return "JSON depth exceeds limit"
            when (element) {
                is JsonObject -> for ((key, value) in element) { if (key.length > policy.maxIdentifierLength) return "Identifier exceeds length limit"; walk(value, depth + 1)?.let { return it } }
                is JsonArray -> for (value in element) walk(value, depth + 1)?.let { return it }
                is JsonPrimitive -> if (element.isString && element.content.length > policy.maxStringValueLength) return "String value exceeds length limit"
            }
            return null
        }
        return walk(root, 1)
    }
    private fun normalizeOriginSafe(value: String): String = runCatching {
        if (value == "null") return@runCatching value
        val uri = java.net.URI(value)
        val scheme = uri.scheme?.lowercase() ?: return@runCatching ""
        if (scheme != "http" && scheme != "https" || uri.host == null || uri.rawUserInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return@runCatching ""
        val port = if ((scheme == "http" && uri.port == 80) || (scheme == "https" && uri.port == 443)) -1 else uri.port
        "$scheme://${uri.host.lowercase()}" + if (port < 0) "" else ":$port"
    }.getOrDefault("")
    private fun number(obj: JsonObject, key: String, default: Long) = (obj[key] as? JsonPrimitive)?.longOrNull ?: default
    private fun response(id: String, status: BridgeResponseStatus, message: String) = BridgeResponseEnvelope(id, status, errorCode = status.name.lowercase(), errorMessage = message)
}
