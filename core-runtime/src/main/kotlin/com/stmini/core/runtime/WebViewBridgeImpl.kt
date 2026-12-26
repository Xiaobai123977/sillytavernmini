package com.stmini.core.runtime

import com.stmini.core.model.*
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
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

    @Volatile private var attachedContextBridge: XiaobaiContextBridge? = null

    /** Binds the per-frame chat-filtered context/event bridge used by this bridge instance. */
    fun attachContextBridge(bridge: XiaobaiContextBridge) { attachedContextBridge = bridge }

    /** Registered, non-closed frames bound to [chatId] in an active epoch. */
    fun activeFrameIdsForChat(chatId: ChatId?): List<String> = synchronized(stateLock) {
        frames.values.filter { frame ->
            !frame.closed && frame.spec.scopeEpoch in activeEpochs && frame.spec.scopeEpoch !in revokedEpochs && frame.spec.chatId == chatId
        }.map { it.spec.frameId }
    }

    /** Broadcasts an event only to active frames registered for the event's chatId. */
    suspend fun dispatchEvent(event: TavernEvent, bridge: XiaobaiContextBridge? = attachedContextBridge): Int {
        val allowed = activeFrameIdsForChat(event.chatId).toSet()
        if (allowed.isEmpty() || bridge == null) return 0
        return bridge.dispatchEvent(event, allowed)
    }

    /** Returns the realtime getContext snapshot for a registered frame, refusing cross-chat reads. */
    fun contextSnapshot(frameId: String, requestedChatId: String? = null, bridge: XiaobaiContextBridge? = attachedContextBridge): TavernContextSnapshot? {
        val registration = synchronized(stateLock) { frames[frameId]?.takeIf { !it.closed }?.spec } ?: return null
        if (registration.scopeEpoch !in activeEpochs || registration.scopeEpoch in revokedEpochs) return null
        val boundChat = registration.chatId?.value
        if (boundChat != null && requestedChatId != null && requestedChatId != boundChat) return null
        val target = bridge ?: return null
        val snapshot = target.contextSnapshot(frameId, registration.scopeEpoch, boundChat ?: requestedChatId) ?: return null
        if (boundChat != null && snapshot.chatId != boundChat) return null
        if (boundChat == null && requestedChatId != null && snapshot.chatId != null && snapshot.chatId != requestedChatId) return null
        return snapshot
    }

    fun contextJson(frameId: String, requestedChatId: String? = null, bridge: XiaobaiContextBridge? = attachedContextBridge): JsonObject? =
        contextSnapshot(frameId, requestedChatId, bridge)?.toJson()

    /** Publishes the latest getContext snapshot into the attached bridge for active frames. */
    fun updateChatContext(snapshot: TavernContextSnapshot, bridge: XiaobaiContextBridge? = attachedContextBridge): Boolean {
        val target = bridge ?: return false
        val epoch = synchronized(stateLock) {
            frames.values.filter { !it.closed && it.spec.scopeEpoch in activeEpochs && it.spec.scopeEpoch !in revokedEpochs }
                .maxOfOrNull { it.spec.scopeEpoch } ?: return false
        }
        target.updateContext(snapshot, epoch)
        return true
    }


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
        if (bytes.size > 16 * 1024 * 1024) return response("", BridgeResponseStatus.PROTOCOL_ERROR, "Message exceeds size limit")
        val parsed = try { Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject } catch (_: Throwable) { null }
            ?: return response("", BridgeResponseStatus.PROTOCOL_ERROR, "Message must be a JSON object")
        val requestId = (parsed["requestId"] as? JsonPrimitive)?.contentOrNull ?: ""
        val frameId = (parsed["frameId"] as? JsonPrimitive)?.contentOrNull ?: ""
        val snapshot = synchronized(stateLock) {
            frames[auth.frameId]?.let { FrameSnapshot(it.spec, it.handle, it.staticGrants, it.proxyId, it.closed) }
        } ?: return response(requestId, BridgeResponseStatus.DENIED, "Frame is not registered")
        if (snapshot.closed) return response(requestId, BridgeResponseStatus.DENIED, "Frame is closed")
        if (auth.runtimeId != snapshot.spec.runtimeId || auth.frameId != snapshot.spec.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Runtime or frame mismatch")
        if (auth.tokenGeneration != snapshot.handle.tokenGeneration) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame generation expired")
        if (synchronized(stateLock) { snapshot.spec.scopeEpoch !in activeEpochs || snapshot.spec.scopeEpoch in revokedEpochs }) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        if (frameId != auth.frameId) return response(requestId, BridgeResponseStatus.DENIED, "Envelope frame mismatch")
        if (number(parsed, "scopeEpoch", snapshot.spec.scopeEpoch) != snapshot.spec.scopeEpoch) return response(requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch expired")
        val method = (parsed["method"] as? JsonPrimitive)?.contentOrNull ?: return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, "Missing method")
        val params = parsed["params"] as? JsonObject ?: JsonObject(emptyMap())
        val requestedChat = (parsed["chatId"] as? JsonPrimitive)?.contentOrNull
            ?: (parsed["chat_id"] as? JsonPrimitive)?.contentOrNull
            ?: (params["chatId"] as? JsonPrimitive)?.contentOrNull
            ?: (params["chat_id"] as? JsonPrimitive)?.contentOrNull
        val boundChatId = snapshot.spec.chatId?.value
        if (boundChatId != null && requestedChat != null && requestedChat != boundChatId) return response(requestId, BridgeResponseStatus.DENIED, "Request targets another chat")
        val req = try { BridgeRequestEnvelope.of(requestId, frameId, method, number(parsed, "scopeEpoch", snapshot.spec.scopeEpoch), number(parsed, "baseRevision", 0),
            RawJsonDocument.of(params), runtimeId = auth.runtimeId, chatId = snapshot.spec.chatId, messageId = snapshot.spec.messageId,
            swipeId = snapshot.spec.swipeIndex?.toString(), extensionId = snapshot.spec.extensionId, tokenGeneration = auth.tokenGeneration) }
        catch (e: IllegalArgumentException) { return response(requestId, BridgeResponseStatus.PROTOCOL_ERROR, e.message ?: "Invalid request") }
        return dispatch(auth, req, snapshot)
    }

    private suspend fun dispatch(auth: BridgeAuthContext, request: BridgeRequestEnvelope, snapshot: FrameSnapshot): BridgeResponseEnvelope = supervisorScope {
        val epoch = request.scopeEpoch
        val key = JobKey(epoch, auth.frameId)
        val work = async(start = CoroutineStart.LAZY) { handler(auth, request) }
        val admission = synchronized(stateLock) {
            val current = frames[auth.frameId]
            when {
                epoch in revokedEpochs || epoch !in activeEpochs -> BridgeResponseStatus.EXPIRED_EPOCH
                current == null || current.closed || current.spec.scopeEpoch != snapshot.spec.scopeEpoch -> BridgeResponseStatus.DENIED
                else -> { jobs.getOrPut(key) { linkedSetOf() }.add(work); null }
            }
        }
        if (admission != null) {
            work.cancel()
            return@supervisorScope response(request.requestId, admission, "Frame or scope authorization expired before dispatch")
        }
        try {
            work.start()
            val outcome = work.await()
            when {
                !currentCoroutineContext().isActive -> throw CancellationException("Bridge caller cancelled")
                synchronized(stateLock) { epoch in revokedEpochs || epoch !in activeEpochs } -> { work.cancel(); response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Scope epoch revoked") }
                synchronized(stateLock) { frames[auth.frameId]?.handle?.tokenGeneration?.let { it != auth.tokenGeneration } == true } ->
                    response(request.requestId, BridgeResponseStatus.EXPIRED_EPOCH, "Frame token rotated")
                outcome is DomainResult.Ok -> BridgeResponseEnvelope(request.requestId, BridgeResponseStatus.OK, outcome.value)
                outcome is DomainResult.Err -> BridgeResponseEnvelope(request.requestId, when {
                    synchronized(stateLock) { epoch in revokedEpochs || epoch !in activeEpochs } -> BridgeResponseStatus.EXPIRED_EPOCH
                    outcome.error.code == "frame_chat_revoked" || outcome.error.code == "frame_resource_mismatch" || outcome.error.code == "stscript_command_forbidden" || outcome.error.code == "extension_disabled" -> BridgeResponseStatus.DENIED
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
                    frames[auth.frameId]?.closed != false -> response(request.requestId, BridgeResponseStatus.DENIED, "Frame was unregistered or rotated")
                    else -> throw cancel
                }
            }
        } finally {
            work.cancel()
            synchronized(stateLock) { jobs[key]?.let { it.remove(work); if (it.isEmpty()) jobs.remove(key) } }
        }
    }

    private fun number(obj: JsonObject, key: String, default: Long) = (obj[key] as? JsonPrimitive)?.longOrNull ?: default
    private fun response(id: String, status: BridgeResponseStatus, message: String, code: String = status.name.lowercase()) =
        BridgeResponseEnvelope(id, status, errorCode = code, errorMessage = message)
}
