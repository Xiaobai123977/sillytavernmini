package com.stmini.app.webview

import com.stmini.app.di.RuntimeEpochCoordinator
import com.stmini.core.model.CharacterId
import com.stmini.core.model.ChatId
import com.stmini.core.model.MessageId
import com.stmini.core.model.PersonaId
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Lifecycle state of one generation of the WebView host. */
enum class HostLifecycleState { UNINITIALIZED, CREATING, READY, CLOSING, CLOSED, RENDERER_GONE }
data class WebViewHostStatus(val generation: Long, val runtimeId: String?, val scopeEpoch: Long?, val state: HostLifecycleState)
data class WebViewRenderRequest(
    val floorId: String,
    val html: String,
    val summary: String = "",
    val requestedCapabilities: Set<String> = emptySet(),
    val chatId: ChatId? = null,
    val messageId: MessageId? = null,
    val swipeIndex: Int? = null,
    val extensionId: String? = null,
    /** Enabled tavern_helper card scripts; executed in the same frame after the card document. */
    val scripts: List<String> = emptyList(),
    /** Lossless initial context snapshot exposed as window.__STMINI_INIT__. */
    val initContext: JsonObject = JsonObject(emptyMap()),
    /** Standard SillyTavern `--SmartTheme*` CSS tokens injected into card `<head>`. */
    val themeTokens: SmartThemeCssTokens = SmartThemeCssTokens.Default,
)

/** Tracks the currently composed host without retaining a host after its screen detaches. */
class WebViewHostCoordinator(private val revokeEpoch: suspend (Long) -> Unit) {
    constructor(epochs: RuntimeEpochCoordinator) : this(epochs::revokeEpoch)
    private val stateMutex = Mutex()
    private var inFlightRebuild: CompletableDeferred<Unit>? = null
    /** Test seam for controlling the old-host close boundary without constructing Android WebView. */
    internal var rebuildCloseOverride: (suspend () -> Unit)? = null
    private var attachedHost: StminiWebViewHost? = null
    private val poolHosts = linkedSetOf<StminiWebViewHost>()
    private val poolHostFloors = mutableMapOf<StminiWebViewHost, MutableSet<String>>()
    private val poolHostRuntimeIds = mutableSetOf<String>()
    internal val attachedHostForTests: StminiWebViewHost? get() = attachedHost
    internal val currentHostForTests: StminiWebViewHost? get() = attachedHost
    internal var pendingRenderRequest: WebViewRenderRequest? = null
    private val generationMutable = MutableStateFlow(0L)
    val hostGeneration: StateFlow<Long> = generationMutable.asStateFlow()
    private val statusMutable = MutableStateFlow(WebViewHostStatus(0, null, null, HostLifecycleState.UNINITIALIZED))
    val status: StateFlow<WebViewHostStatus> = statusMutable.asStateFlow()
    private val cardHeightsDpMutable = MutableStateFlow<Map<String, Int>>(emptyMap())
    val cardHeightsDp: StateFlow<Map<String, Int>> = cardHeightsDpMutable.asStateFlow()
    val consoleLogBuffer: WebViewConsoleLogBuffer = WebViewConsoleLogBuffer()
    val consoleLogs: StateFlow<List<WebViewConsoleLogEntry>> get() = consoleLogBuffer.entries
    private var currentThemeTokens: SmartThemeCssTokens = SmartThemeCssTokens.Default
    private var currentAssetContext: WebViewActiveAssetContext = WebViewActiveAssetContext()

    fun attach(generation: Long, host: StminiWebViewHost) {
        if (generation != generationMutable.value) {
            host.close()
            return
        }
        attachedHost = host
        host.onConsoleLog = { entry -> consoleLogBuffer.appendEntry(entry) }
        host.updateThemeTokens(currentThemeTokens)
        host.updateAssetContext(currentAssetContext.characterId, currentAssetContext.personaId)
        host.loadHostPage()
    }

    fun updateAssetContext(characterId: CharacterId?, personaId: PersonaId?) {
        currentAssetContext = WebViewActiveAssetContext(characterId, personaId)
        attachedHost?.updateAssetContext(characterId, personaId)
        poolHosts.toList().forEach { it.updateAssetContext(characterId, personaId) }
    }

    fun updateThemeTokens(tokens: SmartThemeCssTokens) {
        currentThemeTokens = tokens
        val targets = (listOfNotNull(attachedHost) + poolHosts.toList()).distinct()
        if (targets.isEmpty()) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch {
                targets.forEach { target ->
                    if (attachedHost === target || target in poolHosts) target.updateThemeTokens(tokens)
                }
            }
        } else {
            targets.forEach { it.updateThemeTokens(tokens) }
        }
    }

    /** Registers a dedicated multi-floor/session floating host and starts its trusted shell page. */
    fun adoptPoolHost(generation: Long, host: StminiWebViewHost) {
        if (generation != generationMutable.value) {
            host.close()
            return
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch { adoptPoolHost(generation, host) }
            return
        }
        if (host in poolHosts) return
        poolHosts += host
        poolHostFloors.getOrPut(host) { linkedSetOf() }
        poolHostRuntimeIds += host.runtimeIdForCoordinator
        host.onConsoleLog = { entry -> consoleLogBuffer.appendEntry(entry) }
        host.updateThemeTokens(currentThemeTokens)
        host.updateAssetContext(currentAssetContext.characterId, currentAssetContext.personaId)
        host.loadHostPage()
    }

    /** Renders a card request on a specific pooled host (multi-floor card / session floating host). */
    fun renderOnHost(generation: Long, host: StminiWebViewHost, request: WebViewRenderRequest) {
        if (generation != generationMutable.value || host !in poolHosts || host.isClosedOrClosing) return
        require(request.floorId.isNotBlank() && request.floorId != "host")
        require(request.html.length <= 16 * 1024 * 1024 && request.summary.length <= 4096)
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch { renderOnHost(generation, host, request) }
            return
        }
        if (generation != generationMutable.value || host !in poolHosts || host.isClosedOrClosing) return
        poolHostFloors.getOrPut(host) { linkedSetOf() } += request.floorId
        host.putCard(
            floorId = request.floorId,
            html = request.html,
            summary = request.summary,
            capabilities = request.requestedCapabilities,
            chatId = request.chatId,
            messageId = request.messageId,
            swipeIndex = request.swipeIndex,
            extensionId = request.extensionId,
            scripts = request.scripts,
            initContext = request.initContext,
            themeTokens = request.themeTokens,
        )
    }

    fun removePoolCard(generation: Long, host: StminiWebViewHost, floorId: String) {
        if (floorId.isBlank()) return
        poolHostFloors[host]?.remove(floorId)
        cardHeightsDpMutable.value = cardHeightsDpMutable.value - floorId
        if (generation != generationMutable.value || host !in poolHosts || host.isClosedOrClosing) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch {
                if (generation == generationMutable.value && host in poolHosts && !host.isClosedOrClosing) host.removeCard(floorId)
            }
        } else {
            host.removeCard(floorId)
        }
    }

    /** Releases a pooled host immediately (chat switch / exit / render depth eviction). */
    fun releasePoolHost(generation: Long, host: StminiWebViewHost) {
        poolHosts.remove(host)
        poolHostRuntimeIds.remove(host.runtimeIdForCoordinator)
        val floors = poolHostFloors.remove(host).orEmpty()
        if (floors.isNotEmpty()) cardHeightsDpMutable.value = cardHeightsDpMutable.value - floors.toSet()
        if (host === attachedHost || host.isDestroyed) return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch { if (!host.isDestroyed) host.close() }
        } else {
            host.close()
        }
    }

    /** Broadcasts a getButtonEvent-style script button event to every live host/card. */
    fun broadcastScriptEvent(name: String, payload: JsonObject = JsonObject(emptyMap())): Int {
        if (name.isBlank()) return 0
        val targets = (listOfNotNull(attachedHost) + poolHosts.toList()).distinct()
        var delivered = 0
        for (host in targets) {
            if (!host.isClosedOrClosing) delivered += host.broadcastEvent(name, payload)
        }
        return delivered
    }

    fun clearConsoleLogsForFrame(frameId: String): Int = consoleLogBuffer.clearFrame(frameId)

    fun clearConsoleLogsForChat(chatId: ChatId): Int = consoleLogBuffer.clearChat(chatId)

    fun detach(generation: Long, host: StminiWebViewHost) {
        if (generation == generationMutable.value && attachedHost === host) {
            kotlinx.coroutines.MainScope().launch { requestRebuild("chat_screen_detached") }
        }
    }

    fun onHostStatus(generation: Long, runtimeId: String, scopeEpoch: Long, state: HostLifecycleState) {
        if (generation != generationMutable.value) return
        val primary = attachedHost
        if (runtimeId in poolHostRuntimeIds) return
        if (primary != null && runtimeId != primary.runtimeIdForCoordinator) return
        statusMutable.value = WebViewHostStatus(generation, runtimeId, scopeEpoch, state)
        if (state == HostLifecycleState.READY) {
            pendingRenderRequest?.also { pendingRenderRequest = null }?.let { render(host = attachedHost, request = it) }
        }
    }

    fun onCardHeight(generation: Long, floorId: String, heightDp: Int) {
        if (generation != generationMutable.value || floorId.isBlank()) return
        cardHeightsDpMutable.value = if (heightDp > 0) {
            cardHeightsDpMutable.value + (floorId to heightDp)
        } else {
            cardHeightsDpMutable.value - floorId
        }
    }

    fun removeCard(floorId: String) {
        if (floorId.isBlank()) return
        cardHeightsDpMutable.value = cardHeightsDpMutable.value - floorId
        if (pendingRenderRequest?.floorId == floorId) pendingRenderRequest = null
        val active = attachedHost ?: return
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch {
                if (attachedHost === active) active.removeCard(floorId)
            }
        } else {
            active.removeCard(floorId)
        }
    }

    /**
     * Requests an in-place DOM update of an already-registered card.
     * Pure HTML/CSS fragments reuse the existing iframe; script cards defer until a full render.
     */
    fun updateCardHtml(
        floorId: String,
        html: String,
        scripts: List<String> = emptyList(),
        allowFullReload: Boolean = false,
    ): WebViewCardUpdateResult {
        if (floorId.isBlank()) return WebViewCardUpdateResult.NO_CARD
        val active = attachedHost ?: return WebViewCardUpdateResult.NO_CARD
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch {
                if (attachedHost === active) active.updateCardHtml(floorId, html, scripts, allowFullReload)
            }
            return WebViewCardUpdateResult.DEFERRED
        }
        return active.updateCardHtml(floorId, html, scripts, allowFullReload)
    }

    fun submitRenderRequest(request: WebViewRenderRequest) {
        val active = attachedHost
        if (statusMutable.value.generation == generationMutable.value && statusMutable.value.state == HostLifecycleState.READY && active != null) render(active, request)
        else pendingRenderRequest = request
    }

    suspend fun requestRebuild(reason: String, callbackGeneration: Long? = null) {
        require(reason.isNotBlank())
        val (flight, owner) = stateMutex.withLock {
            if (callbackGeneration != null && callbackGeneration != generationMutable.value) return
            val current = inFlightRebuild
            if (current != null) current to false
            else CompletableDeferred<Unit>().also { inFlightRebuild = it } to true
        }
        if (!owner) {
            flight.await()
            return
        }
        try {
            val old = stateMutex.withLock { attachedHost }
            val pooled = poolHosts.toList()
            poolHosts.clear()
            poolHostFloors.clear()
            poolHostRuntimeIds.clear()
            if (old != null) {
                statusMutable.value = statusMutable.value.copy(generation = generationMutable.value, state = HostLifecycleState.CLOSING)
                (rebuildCloseOverride ?: { old.clearCardsAndCloseAndRevoke() })()
                stateMutex.withLock { if (attachedHost === old) attachedHost = null }
            } else if (rebuildCloseOverride != null) {
                rebuildCloseOverride?.invoke()
            } else {
                val epoch = stateMutex.withLock { statusMutable.value.scopeEpoch }
                epoch?.let { revokeEpoch(it) }
            }
            pooled.forEach { host -> if (!host.isDestroyed) runCatching { host.close() } }
            stateMutex.withLock {
                val next = generationMutable.value + 1
                generationMutable.value = next
                cardHeightsDpMutable.value = emptyMap()
                statusMutable.value = WebViewHostStatus(next, null, null, HostLifecycleState.UNINITIALIZED)
                if (inFlightRebuild === flight) inFlightRebuild = null
                flight.complete(Unit)
            }
        } catch (failure: Throwable) {
            stateMutex.withLock {
                if (inFlightRebuild === flight) inFlightRebuild = null
                flight.completeExceptionally(failure)
            }
            throw failure
        }
    }

    private fun render(host: StminiWebViewHost?, request: WebViewRenderRequest) {
        if (host == null) { pendingRenderRequest = request; return }
        require(request.floorId.isNotBlank() && request.floorId != "host")
        require(request.html.length <= 16 * 1024 * 1024 && request.summary.length <= 4096)
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            kotlinx.coroutines.MainScope().launch { render(host, request) }
            return
        }
        host.putCard(
            floorId = request.floorId,
            html = request.html,
            summary = request.summary,
            capabilities = request.requestedCapabilities,
            chatId = request.chatId,
            messageId = request.messageId,
            swipeIndex = request.swipeIndex,
            extensionId = request.extensionId,
            scripts = request.scripts,
            initContext = request.initContext,
            themeTokens = request.themeTokens,
        )
    }
}
