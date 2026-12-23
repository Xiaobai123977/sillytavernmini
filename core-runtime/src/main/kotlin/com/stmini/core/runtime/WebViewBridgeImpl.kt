package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

class WebViewBridgeImpl(
    private val approvals: ExtensionApprovalStore,
    private val policyProvider: () -> BridgeSecurityPolicy = { BridgeSecurityPolicy.of() },
    private val idGenerator: IdGenerator = object : IdGenerator {
        private var n = 0L
        private val random = SecureRandom()
        @Synchronized override fun nextId(prefix: String) = "$prefix-${++n}"
        override fun nextToken(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    },
    private val grantedCapabilities: (FrameRegistration) -> Set<String> = { emptySet() },
    private val handler: suspend (BridgeAuthContext, BridgeRequestEnvelope) -> DomainResult<RawJsonDocument> = { _, _ -> DomainResult.Err(DomainError.Validation("unknown_method", "No bridge handler is installed")) },
    private val slashCommandPort: SlashCommandPort? = null,
) : WebViewBridgePort {
    private data class Frame(val spec: FrameRegistration, var handle: FrameHandle, val staticGrants: Set<String>, var proxyId: String? = null, var closed: Boolean = false)
    private data class FrameSnapshot(val spec: FrameRegistration, val handle: FrameHandle, val staticGrants: Set<String>, val proxyId: String?, val closed: Boolean)
    private data class JobKey(val scopeEpoch: Long, val frameId: String)
    private val stateLock = Any()
    private val frames = mutableMapOf<String, Frame>()
    private val activeEpochs = mutableSetOf<Long>()
    private val revokedEpochs = mutableSetOf<Long>()
    private val jobs = mutableMapOf<JobKey, MutableSet<Job>>()
    private val frameCountState = MutableStateFlow(0)
    private val frameCountListeners = linkedSetOf<(Int) -> Unit>()
    val activeFrameCountState: StateFlow<Int> = frameCountState.asStateFlow()
    @Volatile private var securityPolicy: BridgeSecurityPolicy = policyProvider()

    fun updateSecurityPolicy(policy: BridgeSecurityPolicy) { securityPolicy = policy }
    fun activeFrameCount(): Int = frameCountState.value

    fun addFrameCountListener(listener: (Int) -> Unit): AutoCloseable {
        synchronized(stateLock) {
            frameCountListeners += listener
            listener(frameCountState.value)
        }
        return AutoCloseable { synchronized(stateLock) { frameCountListeners -= listener } }
    }

    private fun updateFrameCountLocked() {
        val count = frames.values.count { !it.closed }
        frameCountState.value = count
        frameCountListeners.toList().forEach { it(count) }
    }

    override suspend fun registerFrame(spec: FrameRegistration): DomainResult<FrameHandle> {
        val staticGrants = grantedCapabilities(spec).toSet()
        val grants = staticGrants.toMutableSet()
        val persisted = approvals.listPersisted()
        if (persisted is DomainResult.Ok) persisted.value
            .filter { it.frameId == spec.frameId && it.runtimeId == spec.runtimeId && it.scopeEpoch == spec.scopeEpoch }
            .forEach { grants += it.capability }
        val handle = FrameHandle.of(spec.frameId, idGenerator.nextToken(), spec.scopeEpoch, grants, spec.runtimeId, spec.authMode, spec.tokenGeneration)
        synchronized(stateLock) {
            if (spec.scopeEpoch in revokedEpochs) return DomainResult.Err(DomainError.Conflict.of("bridge_epoch", spec.scopeEpoch.toString(), setOf("scopeEpoch"), "Scope epoch was revoked"))
            if (frames.containsKey(spec.frameId)) return DomainResult.Err(DomainError.Conflict.of("bridge_frame", spec.frameId, setOf("frameId"), "Frame is already registered"))
            frames[spec.frameId] = Frame(spec, handle, staticGrants)
            activeEpochs += spec.scopeEpoch
            updateFrameCountLocked()
        }
        return DomainResult.Ok(handle)
    }

    /** Binds the browser-created MessagePort identity to a registered frame. */
    fun bindWindowProxy(frameId: String, windowProxyId: String): Boolean {
        synchronized(stateLock) {
            val frame = frames[frameId] ?: return false
            if (windowProxyId.isBlank() || frame.closed) return false
            frame.proxyId = windowProxyId
            return true
        }
    }

    override suspend fun unregisterFrame(frameId: String): DomainResult<Unit> {
        val jobsToCancel = synchronized(stateLock) {
            val frame = frames.remove(frameId) ?: return DomainResult.Err(DomainError.NotFound("bridge_frame", frameId, "Frame was not registered"))
            frame.closed = true
            val running = jobs.remove(JobKey(frame.spec.scopeEpoch, frameId))?.toList().orEmpty()
            updateFrameCountLocked()
            running
        }
        jobsToCancel.forEach { it.cancel(CancellationException("Frame unregistered")) }
        return DomainResult.Ok(Unit)
    }

    fun rotateFrameToken(frameId: String): DomainResult<FrameHandle> {
        val (handle, running) = synchronized(stateLock) {
            val frame = frames[frameId] ?: return DomainResult.Err(DomainError.NotFound("bridge_frame", frameId, "Frame was not registered"))
            val next = frame.handle.rotated(idGenerator.nextToken(), frame.spec.scopeEpoch)
            frame.handle = next
            next to jobs.remove(JobKey(frame.spec.scopeEpoch, frameId))?.toList().orEmpty()
        }
        running.forEach { it.cancel(CancellationException("Frame token rotated")) }
        return DomainResult.Ok(handle)
    }

    fun frameRegistration(frameId: String): FrameRegistration? = synchronized(stateLock) { frames[frameId]?.spec }

    fun isEpochActive(scopeEpoch: Long): Boolean = synchronized(stateLock) {
        scopeEpoch in activeEpochs && scopeEpoch !in revokedEpochs
    }

    override suspend fun revokeEpoch(scopeEpoch: Long): DomainResult<Unit> {
        val jobsToCancel = synchronized(stateLock) {
            revokedEpochs += scopeEpoch
            activeEpochs.remove(scopeEpoch)
            val runningKeys = jobs.keys.filter { it.scopeEpoch == scopeEpoch }
            val running = runningKeys.flatMap { jobs.remove(it).orEmpty() }
            frames.entries.removeIf { (_, frame) -> if (frame.spec.scopeEpoch == scopeEpoch) { frame.closed = true; true } else false }
            updateFrameCountLocked()
            running
        }
        jobsToCancel.forEach { it.cancel(CancellationException("Scope epoch revoked")) }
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
        val snapshot = synchronized(stateLock) {
            frames[auth.frameId]?.let { FrameSnapshot(it.spec, it.handle, it.staticGrants, it.proxyId, it.closed) }
        } ?: return response(requestId, BridgeResponseStatus.DENIED, "Frame is not registered")
        if (snapshot.closed || snapshot.proxyId != auth.windowProxyId) return response(requestId, BridgeResponseStatus.DENIED, "Window proxy mismatch or closed")
        if (auth.runtimeId != snapshot.spec.runtimeId || auth.frameId != snapshot.spec.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Runtime or frame mismatch")
        if (auth.authMode != snapshot.spec.authMode || normalizeOriginSafe(auth.sourceOrigin) != snapshot.spec.expectedOrigin) return response(requestId, BridgeResponseStatus.DENIED, "Origin authentication failed")
        if (auth.tokenGeneration != snapshot.handle.tokenGeneration || snapshot.spec.scopeEpoch != snapshot.handle.scopeEpoch) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame token generation expired")
        if (auth.frameToken != snapshot.handle.frameToken) return response(requestId, BridgeResponseStatus.DENIED, "Frame token mismatch")
        if (synchronized(stateLock) { snapshot.spec.scopeEpoch !in activeEpochs || snapshot.spec.scopeEpoch in revokedEpochs }) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        if (frameId != auth.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Envelope frame mismatch")
        if (number(parsed, "scopeEpoch", snapshot.spec.scopeEpoch) != snapshot.spec.scopeEpoch) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        val method = (parsed["method"] as? JsonPrimitive)?.contentOrNull ?: return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, "Missing method")
        val params = parsed["params"] as? JsonObject ?: JsonObject(emptyMap())
        val slashClassification = if (method == "tavern.triggerSlash" && slashCommandPort != null) {
            val script = (params["script"] as? JsonPrimitive)?.contentOrNull
                ?: (params["command"] as? JsonPrimitive)?.contentOrNull
            if (script == null) return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, "Missing script")
            when (val classified = slashCommandPort.classify(script)) {
                is DomainResult.Err -> return response(requestId, BridgeResponseStatus.DENIED, classified.error.message, classified.error.code)
                is DomainResult.Ok -> classified.value
            }
        } else null
        if (slashClassification?.tier == SlashPermissionTier.FORBIDDEN) {
            return response(requestId, BridgeResponseStatus.DENIED, "STscript command is forbidden", "stscript_command_forbidden")
        }
        if (isPermanentlyExcluded(method)) return response(requestId, BridgeResponseStatus.DENIED, "Permanently excluded capability: $method", "capability_unsupported")
        if (!matchesBoundScope(snapshot.spec, parsed, params)) return response(requestId, BridgeResponseStatus.DENIED, "Request target is outside the frame resource scope")
        val capability = canonicalCapability(method, (parsed["capability"] as? JsonPrimitive)?.contentOrNull, slashClassification)
        val staticAuthorized = capability in snapshot.staticGrants
        val persisted = (approvals.listPersisted() as? DomainResult.Ok)?.value?.firstOrNull {
            it.frameId == frameId && it.runtimeId == snapshot.spec.runtimeId && it.capability == capability && it.scopeEpoch == snapshot.spec.scopeEpoch
        }
        if (!staticAuthorized && persisted == null) {
            val oneTime = approvals.findGrant(frameId, snapshot.spec.runtimeId, capability, snapshot.spec.scopeEpoch).let { (it as? DomainResult.Ok)?.value }
            if (oneTime != null && oneTime.status == ExtensionApprovalStatus.APPROVED && !oneTime.persist) {
                val consumed = approvals.consumeOneTimeGrant(oneTime.requestId, oneTime.revision, System.currentTimeMillis())
                if (consumed !is DomainResult.Ok) return response(requestId, BridgeResponseStatus.APPROVAL_REQUIRED, "One-time approval was already consumed")
            } else {
                val authorizationStatus = synchronized(stateLock) {
                    when {
                        snapshot.spec.scopeEpoch in revokedEpochs || snapshot.spec.scopeEpoch !in activeEpochs -> BridgeResponseStatus.EXPIRED_EPOCH
                        frames[auth.frameId]?.let { it.handle.tokenGeneration != auth.tokenGeneration } == true -> BridgeResponseStatus.EXPIRED_EPOCH
                        frames[auth.frameId]?.let { current ->
                            !current.closed && current.proxyId == auth.windowProxyId && current.handle.frameToken == auth.frameToken
                        } != true -> BridgeResponseStatus.DENIED
                        else -> null
                    }
                }
                if (authorizationStatus != null) return response(requestId, authorizationStatus, "Frame or scope authorization expired")
                val pending = ExtensionApprovalRequest.createPending(idGenerator.nextId("approval"), frameId, capability,
                    "Capability requested by $method", System.currentTimeMillis(), snapshot.spec.scopeEpoch, snapshot.spec.runtimeId)
                val created = approvals.create(pending)
                val id = (created as? DomainResult.Ok)?.value?.requestId
                val postCreateStatus = synchronized(stateLock) {
                    when {
                        snapshot.spec.scopeEpoch in revokedEpochs || snapshot.spec.scopeEpoch !in activeEpochs -> BridgeResponseStatus.EXPIRED_EPOCH
                        frames[auth.frameId]?.let { it.handle.tokenGeneration != auth.tokenGeneration } == true -> BridgeResponseStatus.EXPIRED_EPOCH
                        frames[auth.frameId]?.let { current ->
                            !current.closed && current.proxyId == auth.windowProxyId && current.handle.frameToken == auth.frameToken
                        } != true -> BridgeResponseStatus.DENIED
                        else -> null
                    }
                }
                if (postCreateStatus != null) {
                    if (id != null) approvals.delete(id)
                    return response(requestId, postCreateStatus, "Frame or scope authorization expired")
                }
                return if (created is DomainResult.Ok) BridgeResponseEnvelope(requestId, BridgeResponseStatus.APPROVAL_REQUIRED, approvalRequestId = id)
                    else response(requestId, BridgeResponseStatus.INTERNAL_ERROR, "Approval request could not be created")
            }
        }
        val req = try { BridgeRequestEnvelope.of(requestId, frameId, method, number(parsed, "scopeEpoch", snapshot.spec.scopeEpoch), number(parsed, "baseRevision", 0),
            RawJsonDocument.of(params), runtimeId = auth.runtimeId, chatId = snapshot.spec.chatId, messageId = snapshot.spec.messageId,
            swipeId = snapshot.spec.swipeIndex?.toString(), extensionId = snapshot.spec.extensionId, tokenGeneration = auth.tokenGeneration) }
        catch (e: IllegalArgumentException) { return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, e.message ?: "Invalid request") }
        val timeout = securityPolicy.requestTimeoutMs
        return dispatch(auth, req, snapshot, timeout)
    }

    private suspend fun dispatch(auth: BridgeAuthContext, request: BridgeRequestEnvelope, snapshot: FrameSnapshot, timeoutMs: Long): BridgeResponseEnvelope = supervisorScope {
        val epoch = request.scopeEpoch
        val key = JobKey(epoch, auth.frameId)
        val work = async(start = CoroutineStart.LAZY) { handler(auth, request) }
        val admission = synchronized(stateLock) {
            val current = frames[auth.frameId]
            when {
                epoch in revokedEpochs || epoch !in activeEpochs -> BridgeResponseStatus.EXPIRED_EPOCH
                current == null || current.closed || current.spec.scopeEpoch != snapshot.spec.scopeEpoch -> BridgeResponseStatus.DENIED
                current.handle.tokenGeneration != auth.tokenGeneration -> BridgeResponseStatus.EXPIRED_EPOCH
                current.proxyId != auth.windowProxyId || current.handle.frameToken != auth.frameToken -> BridgeResponseStatus.DENIED
                else -> { jobs.getOrPut(key) { linkedSetOf() }.add(work); null }
            }
        }
        if (admission != null) {
            work.cancel()
            return@supervisorScope response(request.requestId, admission, "Frame or scope authorization expired before dispatch")
        }
        try {
            work.start()
            val outcome = withTimeoutOrNull(timeoutMs) { work.await() }
            when {
                !currentCoroutineContext().isActive -> throw CancellationException("Bridge caller cancelled")
                synchronized(stateLock) { epoch in revokedEpochs || epoch !in activeEpochs } -> { work.cancel(); response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch revoked") }
                synchronized(stateLock) { frames[auth.frameId]?.handle?.tokenGeneration?.let { it != auth.tokenGeneration } == true } ->
                    response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame token rotated")
                outcome == null -> { work.cancel(); response(request.requestId, BridgeResponseStatus.TIMEOUT, "Request timed out") }
                outcome is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, outcome.value)
                outcome is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, when {
                    synchronized(stateLock) { epoch in revokedEpochs || epoch !in activeEpochs } -> BridgeResponseStatus.EXPIRED_EPOCH
                    outcome.error.code == "frame_chat_revoked" || outcome.error.code == "frame_resource_mismatch" || outcome.error.code == "stscript_command_forbidden" -> BridgeResponseStatus.DENIED
                    outcome.error.code == "conflict" -> BridgeResponseStatus.CONFLICT
                    outcome.error.code == "expired_epoch" -> BridgeResponseStatus.EXPIRED_EPOCH
                    else -> BridgeResponseStatus.INTERNAL_ERROR
                }, errorCode = outcome.error.code, errorMessage = outcome.error.message)
                else -> response(request.requestId, BridgeResponseStatus.INTERNAL_ERROR, "Handler failed")
            }
        } catch (cancel: CancellationException) {
            work.cancel(cancel)
            if (!currentCoroutineContext().isActive) throw cancel
            synchronized(stateLock) {
                when {
                    epoch in revokedEpochs || epoch !in activeEpochs -> response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch revoked")
                    frames[auth.frameId]?.handle?.tokenGeneration?.let { it != auth.tokenGeneration } == true ->
                        response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame token rotated")
                    frames[auth.frameId]?.let { !it.closed && it.proxyId == auth.windowProxyId && it.handle.frameToken == auth.frameToken } != true -> response(request.requestId, BridgeResponseStatus.DENIED, "Frame was unregistered or rotated")
                    else -> throw cancel
                }
            }
        } finally {
            work.cancel()
            synchronized(stateLock) { jobs[key]?.let { it.remove(work); if (it.isEmpty()) jobs.remove(key) } }
        }
    }

    private fun matchesBoundScope(spec: FrameRegistration, envelope: JsonObject, params: JsonObject): Boolean {
        fun supplied(vararg keys: String): String? = keys.asSequence().mapNotNull { key ->
            (envelope[key] as? JsonPrimitive)?.contentOrNull ?: (params[key] as? JsonPrimitive)?.contentOrNull
        }.firstOrNull()
        fun matches(expected: String?, vararg keys: String): Boolean = expected == null || supplied(*keys) == null || supplied(*keys) == expected
        return matches(spec.chatId?.value, "chatId", "chat_id") &&
            matches(spec.messageId?.value, "messageId", "message_id") &&
            matches(spec.swipeIndex?.toString(), "swipeIndex", "swipe_id", "swipeId") &&
            matches(spec.extensionId, "extensionId", "extension_id")
    }

    private fun canonicalCapability(method: String, requested: String?, slash: SlashClassification? = null): String = when {
        method == "tavern.triggerSlash" -> slash?.requiredCapability ?: requested ?: method
        method.startsWith("tavern.") || method.startsWith("xiaobai.") || method.startsWith("xiaobaix.") -> method
        else -> requested ?: method
    }

    private fun isPermanentlyExcluded(method: String): Boolean {
        val tail = method.lowercase().removePrefix("xiaobaix.").removePrefix("xiaobai.")
        return listOf("ebook", "os", "agent", "cloud", "xiaobai_os", "assistant_agent", "cloud_tasks").any {
            tail == it || tail.startsWith("$it.")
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
    private fun response(id: String, status: BridgeResponseStatus, message: String, code: String = status.name.lowercase()) =
        BridgeResponseEnvelope(id, status, errorCode = code, errorMessage = message)
}
