package com.stmini.core.model

enum class FrameKind { HOST, MESSAGE_FRAME, BACKGROUND_SCRIPT }
enum class BridgeResponseStatus { OK, DENIED, EXPIRED_EPOCH, APPROVAL_REQUIRED, CONFLICT, PROTOCOL_ERROR, TIMEOUT, INTERNAL_ERROR }
enum class BridgeMessageKind { REQUEST, RESPONSE, EVENT, PORT_CLOSED }
enum class OriginAuthMode { STANDARD_ORIGIN, OPAQUE_WINDOW_PROXY }

class BridgeSecurityPolicy private constructor(
    val maxMessageBytes: Int,
    val maxJsonDepth: Int,
    val maxIdentifierLength: Int,
    val maxStringValueLength: Int,
    val requestTimeoutMs: Long,
    val allowExternalHttps: Boolean,
    val allowedExternalHttpsHosts: Set<String>,
    val allowExternalHttpsScripts: Boolean,
) {
    companion object {
        fun of(maxMessageBytes: Int = 256 * 1024, maxJsonDepth: Int = 16, maxIdentifierLength: Int = 128,
               maxStringValueLength: Int = 128 * 1024, requestTimeoutMs: Long = 15000,
               allowExternalHttps: Boolean = false, allowedExternalHttpsHosts: Set<String> = emptySet(),
               allowExternalHttpsScripts: Boolean = false) =
            BridgeSecurityPolicy(maxMessageBytes, maxJsonDepth, maxIdentifierLength, maxStringValueLength,
                requestTimeoutMs, allowExternalHttps, freezeSet(allowedExternalHttpsHosts.map { it.lowercase() }.toSet()),
                allowExternalHttpsScripts)
    }
}

internal fun normalizeOrigin(origin: String): String {
    require(origin != "*") { "Wildcard origins are not valid authenticated origins" }
    if (origin == "null") return origin
    val uri = java.net.URI(origin)
    val scheme = uri.scheme?.lowercase() ?: error("Invalid origin")
    require(scheme == "http" || scheme == "https")
    require(uri.host != null && uri.rawUserInfo == null && uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null)
    val port = uri.port
    val effective = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443)) -1 else port
    return "$scheme://${uri.host.lowercase()}" + (if (effective < 0) "" else ":$effective")
}

class FrameRegistration private constructor(
    val frameId: String, val kind: FrameKind, val expectedOrigin: String, val scopeEpoch: Long,
    val chatId: ChatId?, val messageId: MessageId?, val swipeIndex: Int?, val extensionId: String?, val requestedCapabilities: Set<String>,
    val runtimeId: String, val authMode: OriginAuthMode, val tokenGeneration: Long,
) {
    companion object {
        fun of(frameId: String, kind: FrameKind, expectedOrigin: String, scopeEpoch: Long, chatId: ChatId? = null,
            messageId: MessageId? = null, swipeIndex: Int? = null, extensionId: String? = null, requestedCapabilities: Set<String> = emptySet(),
            runtimeId: String = "default", authMode: OriginAuthMode = OriginAuthMode.STANDARD_ORIGIN,
            tokenGeneration: Long = 1): FrameRegistration {
            require(frameId.length <= 128)
            require(runtimeId.isNotBlank())
            require(tokenGeneration > 0)
            val normalized = normalizeOrigin(expectedOrigin)
            require((normalized == "null") == (authMode == OriginAuthMode.OPAQUE_WINDOW_PROXY)) {
                "Opaque origins require OPAQUE_WINDOW_PROXY and standard origins require STANDARD_ORIGIN"
            }
            return FrameRegistration(frameId, kind, normalized, scopeEpoch, chatId, messageId, swipeIndex,
                extensionId?.takeIf { it.isNotBlank() }, freezeSet(requestedCapabilities), runtimeId, authMode, tokenGeneration)
        }
    }
}

class FrameHandle private constructor(
    val frameId: String, val frameToken: String, val scopeEpoch: Long, val grantedCapabilities: Set<String>,
    val runtimeId: String, val authMode: OriginAuthMode, val tokenGeneration: Long,
) {
    fun rotated(newFrameToken: String, newScopeEpoch: Long = scopeEpoch): FrameHandle {
        require(newFrameToken != frameToken) { "Navigation/recreation must rotate the frame token" }
        return of(frameId, newFrameToken, newScopeEpoch, grantedCapabilities, runtimeId, authMode, tokenGeneration + 1)
    }
    companion object {
        fun of(frameId: String, frameToken: String, scopeEpoch: Long, grantedCapabilities: Set<String>,
               runtimeId: String = "default", authMode: OriginAuthMode = OriginAuthMode.STANDARD_ORIGIN,
               tokenGeneration: Long = 1) = FrameHandle(frameId, frameToken, scopeEpoch, freezeSet(grantedCapabilities),
            runtimeId, authMode, tokenGeneration.also { require(it > 0) })
    }
}

class BridgeRequestEnvelope private constructor(
    val requestId: String, val frameId: String, val method: String, val scopeEpoch: Long, val baseRevision: Long,
    val params: RawJsonDocument, val protocolVersion: Int, val runtimeId: String, val messageKind: BridgeMessageKind,
    val targetRevisions: Map<String, Long>, val chatId: ChatId?, val messageId: MessageId?, val swipeId: String?, val extensionId: String?,
    val tokenGeneration: Long,
) {
    companion object {
        fun of(requestId: String, frameId: String, method: String, scopeEpoch: Long, baseRevision: Long,
               params: RawJsonDocument, protocolVersion: Int = 1, runtimeId: String = "default",
               messageKind: BridgeMessageKind = BridgeMessageKind.REQUEST, targetRevisions: Map<String, Long> = emptyMap(),
               chatId: ChatId? = null, messageId: MessageId? = null, swipeId: String? = null, extensionId: String? = null,
               tokenGeneration: Long = 1) = BridgeRequestEnvelope(requestId, frameId, method, scopeEpoch, baseRevision,
            params, protocolVersion, runtimeId, messageKind, freezeMap(targetRevisions), chatId, messageId, swipeId, extensionId,
            tokenGeneration.also { require(it > 0) })
    }
}

class BridgeAuthContext private constructor(
    val windowProxyId: String, val runtimeId: String, val frameId: String, val frameToken: String,
    val sourceOrigin: String, val tokenGeneration: Long, val authMode: OriginAuthMode,
) {
    companion object {
        fun of(windowProxyId: String, runtimeId: String, frameId: String, frameToken: String,
               sourceOrigin: String, tokenGeneration: Long = 1,
               authMode: OriginAuthMode = if (sourceOrigin == "null") OriginAuthMode.OPAQUE_WINDOW_PROXY else OriginAuthMode.STANDARD_ORIGIN): BridgeAuthContext {
            require(windowProxyId.isNotBlank() && runtimeId.isNotBlank() && frameId.isNotBlank() && frameToken.isNotBlank())
            require(tokenGeneration > 0)
            val normalized = normalizeOrigin(sourceOrigin)
            require((normalized == "null") == (authMode == OriginAuthMode.OPAQUE_WINDOW_PROXY)) {
                "Opaque origins require OPAQUE_WINDOW_PROXY and standard origins require STANDARD_ORIGIN"
            }
            return BridgeAuthContext(windowProxyId, runtimeId, frameId, frameToken, normalized, tokenGeneration, authMode)
        }
    }
}

data class BridgeResponseEnvelope(
    val requestId: String, val status: BridgeResponseStatus, val payload: RawJsonDocument? = null,
    val errorCode: String? = null, val errorMessage: String? = null, val approvalRequestId: String? = null,
)
