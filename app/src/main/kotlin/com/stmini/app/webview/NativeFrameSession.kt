package com.stmini.app.webview

import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeResponseEnvelope
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.ChatId
import com.stmini.core.model.MessageId
import com.stmini.core.model.DomainResult
import com.stmini.core.model.FrameHandle
import com.stmini.core.model.FrameKind
import com.stmini.core.model.FrameRegistration
import com.stmini.core.model.OriginAuthMode
import com.stmini.core.model.TavernContextSnapshot
import com.stmini.core.model.TavernEvent
import com.stmini.core.runtime.WebViewBridgeImpl
import com.stmini.core.runtime.xiaobaix.XiaobaiContextBridge
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.util.UUID

/** The UI thread owns the session. Only the verified shell port may deliver transport messages. */
internal class NativeFrameSession(
    private val bridge: WebViewBridgeImpl,
    val epoch: Long,
    private val blobs: BlobUrlRegistry,
    private val heights: HeightReportTracker,
    private val log: (String, Exception) -> Unit,
    private val contextBridge: XiaobaiContextBridge? = null,
) {
    internal class Frame(val registration: FrameRegistration, var handle: FrameHandle, var proxy: String) {
        val id get() = registration.frameId
        var documentId: String? = null
        var activated = false
        var rotateOnActivate = true

        fun binding() = buildJsonObject {
            put("frameId", id)
            put("windowProxyId", proxy)
            put("runtimeId", handle.runtimeId)
            put("scopeEpoch", handle.scopeEpoch)
            put("frameToken", handle.frameToken)
            put("authMode", handle.authMode.name)
            put("chatId", registration.chatId?.value)
            put("messageId", registration.messageId?.value)
            put("swipeIndex", registration.swipeIndex)
            put("extensionId", registration.extensionId)
        }
    }

    val runtimeId = UUID.randomUUID().toString()
    val hostId = "$runtimeId:host"
    var contextEventSink: suspend (frameId: String, event: XiaobaiContextBridge.ContextEvent) -> Unit = { _, _ -> }
    private val frames = linkedMapOf<String, Frame>()
    var closed = false
        private set

    init {
        contextBridge?.let { bridge.attachContextBridge(it) }
    }

    fun cardId(floorId: String): String = "$runtimeId:card:$floorId"
    operator fun get(frameId: String): Frame? = frames[frameId]

    suspend fun register(id: String, kind: FrameKind, capabilities: Set<String>, chatId: ChatId? = null,
                         messageId: MessageId? = null, swipeIndex: Int? = null, extensionId: String? = null): Frame {
        check(!closed)
        val spec = FrameRegistration.of(id, kind, HOST_ORIGIN, epoch,
            chatId = chatId, messageId = messageId, swipeIndex = swipeIndex, extensionId = extensionId,
            requestedCapabilities = capabilities, runtimeId = runtimeId,
            authMode = OriginAuthMode.STANDARD_ORIGIN)
        val frame = Frame(spec, bridge.registerFrame(spec).requireOk(), UUID.randomUUID().toString())
        frames[id] = frame
        contextBridge?.registerFrame(id, epoch, delivery = { frameId, event -> contextEventSink(frameId, event) }, chatId = chatId)
        if (!bridge.bindWindowProxy(id, frame.proxy)) {
            remove(id)
            error("Native frame binding failed")
        }
        return frame
    }

    fun installDocument(frame: Frame, documentId: String) {
        // Suspend authorization as soon as a replacement has been scheduled.
        frame.activated = false
        if (frame.documentId != null) {
            frame.handle = bridge.rotateFrameToken(frame.id).requireOk()
            frame.proxy = UUID.randomUUID().toString()
            check(bridge.bindWindowProxy(frame.id, frame.proxy))
            frame.rotateOnActivate = false
        }
        frame.documentId = documentId
        contextBridge?.markRecreating(frame.id, epoch)
        blobs.removeFrame(frame.id)
        heights.removeFrame(frame.id)
    }

    fun activate(frame: Frame, sourceOrigin: String): Boolean {
        if (closed || frames[frame.id] !== frame || frame.activated || sourceOrigin != frame.registration.expectedOrigin) return false
        if (frame.registration.kind == FrameKind.MESSAGE_FRAME && frame.rotateOnActivate) {
            frame.handle = bridge.rotateFrameToken(frame.id).requireOk()
        }
        frame.activated = true
        return true
    }

    suspend fun markReady(frame: Frame): Int = if (frames[frame.id] === frame && frame.activated) contextBridge?.markReady(frame.id, epoch) ?: 0 else 0

    /** Dispatches a chat-scoped event only to frames bound to the same chat. */
    suspend fun dispatchEvent(event: TavernEvent): Int {
        val context = contextBridge ?: return 0
        return bridge.dispatchEvent(event, context)
    }

    /** Publishes the latest SillyTavern.getContext() snapshot for this session epoch. */
    fun updateContext(snapshot: TavernContextSnapshot) {
        contextBridge?.updateContext(snapshot, epoch)
    }

    /** Realtime getContext snapshot for an activated frame; cross-chat reads return null. */
    fun contextSnapshot(frame: Frame, requestedChatId: String? = null): TavernContextSnapshot? {
        if (closed || frames[frame.id] !== frame || !frame.activated) return null
        val bound = frame.registration.chatId?.value
        if (bound != null && requestedChatId != null && requestedChatId != bound) return null
        val snapshot = contextBridge?.contextSnapshot(frame.id, epoch, bound ?: requestedChatId) ?: return null
        if (bound != null && snapshot.chatId != bound) return null
        if (bound == null && requestedChatId != null && snapshot.chatId != null && snapshot.chatId != requestedChatId) return null
        return snapshot
    }

    fun contextJson(frame: Frame, requestedChatId: String? = null): JsonObject? = contextSnapshot(frame, requestedChatId)?.toJson()


    suspend fun remove(id: String) {
        val frame = frames.remove(id) ?: return
        frame.activated = false
        try { bridge.unregisterFrame(id).requireOk() } finally {
            contextBridge?.unregisterFrame(id)
            blobs.removeFrame(id)
            heights.removeFrame(id)
        }
    }

    suspend fun close() {
        closed = true
        frames.keys.toList().forEach { id ->
            try { remove(id) } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                log("Frame removal failed", failure)
            }
        }
    }

    fun verifiedAuth(frame: Frame, sourceOrigin: String, binding: JsonObject): BridgeAuthContext? {
        if (closed || frames[frame.id] !== frame || !frame.activated || sourceOrigin != frame.registration.expectedOrigin ||
            binding != JsonObject(frame.binding() + ("sourceOrigin" to JsonPrimitive(sourceOrigin)))) return null
        return BridgeAuthContext.of(frame.proxy, frame.handle.runtimeId, frame.id, frame.handle.frameToken,
            sourceOrigin, frame.handle.tokenGeneration, frame.handle.authMode)
    }

    suspend fun request(frame: Frame, auth: BridgeAuthContext?, request: JsonObject?): BridgeResponseEnvelope {
        val id = request?.string("requestId")?.takeIf { it.length <= 128 }.orEmpty()
        val method = request?.string("method")
        val params = request?.get("params")
        val baseRevision = if (request?.containsKey("baseRevision") == true) request.number("baseRevision") else 0L
        if (id.isBlank() || method.isNullOrBlank() || method.length > 128 || params == null || baseRevision == null || baseRevision < 0) {
            return errorResponse(id, BridgeResponseStatus.PROTOCOL_ERROR, "Invalid bridge request envelope")
        }
        if (auth == null) return errorResponse(id, BridgeResponseStatus.DENIED, "Frame authorization failed")
        val envelope = buildJsonObject {
            put("requestId", id)
            put("method", method)
            put("params", params)
            put("frameId", frame.id)
            put("scopeEpoch", epoch)
            put("chatId", frame.registration.chatId?.value)
            put("messageId", frame.registration.messageId?.value)
            put("swipeId", frame.registration.swipeIndex?.toString())
            put("extensionId", frame.registration.extensionId)
            put("baseRevision", baseRevision)
        }
        return try { bridge.handleAuthenticatedMessage(auth, envelope.toString().toByteArray()) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            log("Bridge handler failed", failure)
            errorResponse(id, BridgeResponseStatus.INTERNAL_ERROR, failure.message ?: "Bridge handler failed")
        }
    }

    fun height(auth: BridgeAuthContext, request: JsonObject): HeightReportTracker.Report? {
        val height = request.number("height")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: return null
        val sequence = request.number("sequence") ?: return null
        val revision = request.number("contentRevision") ?: return null
        return heights.accept(HeightReportTracker.Report(HeightReportTracker.Key(auth.frameId, epoch), height, sequence, revision))
    }
}

internal object WebViewBridgeWire {
    fun parse(raw: String?): JsonObject? {
        if (raw == null || raw.length > 16 * 1024 * 1024 || raw.toByteArray().size > 16 * 1024 * 1024) return null
        return try { Json.parseToJsonElement(raw) as? JsonObject }
        catch (_: SerializationException) { null }
    }

    fun encode(response: BridgeResponseEnvelope): JsonObject = buildJsonObject {
        put("requestId", response.requestId)
        put("status", response.status.name)
        put("payload", response.payload?.root ?: JsonNull)
        put("approvalRequestId", response.approvalRequestId)
        put("error", if (response.errorCode == null && response.errorMessage == null) JsonNull else buildJsonObject {
            put("code", response.errorCode)
            put("message", response.errorMessage)
        })
    }
}

internal fun errorResponse(id: String, status: BridgeResponseStatus, message: String) =
    BridgeResponseEnvelope(id, status, errorCode = status.name.lowercase(), errorMessage = message)

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
internal fun <T> DomainResult<T>.requireOk(): T = when (this) {
    is DomainResult.Ok -> value
    is DomainResult.Err -> error(error.message)
}
