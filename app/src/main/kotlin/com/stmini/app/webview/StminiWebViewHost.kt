package com.stmini.app.webview

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.stmini.app.di.RuntimeEpochCoordinator
import com.stmini.core.model.BridgeResponseEnvelope
import com.stmini.core.model.CharacterId
import com.stmini.core.model.ChatId
import com.stmini.core.model.MessageId
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.ExtensionFacade
import com.stmini.core.model.FrameKind
import com.stmini.core.model.PersonaId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Result of a streaming card DOM update request. */
enum class WebViewCardUpdateResult {
    UPDATED_IN_PLACE,
    THROTTLED,
    FULL_RELOADED,
    DEFERRED,
    NO_CARD,
}

/** Activity-scoped WebView. Lifecycle and transport callbacks run on the main thread. */
class StminiWebViewHost internal constructor(
    val view: WebView,
    private val extensionFacade: ExtensionFacade,
    private val epochs: RuntimeEpochCoordinator,
    private val newSession: (revokeBlob: (String) -> Unit) -> HostRuntime,
    private val hostCapabilities: Set<String>,
    private val currentChatId: () -> ChatId? = { null },
    private val generation: Long = 0,
    private val onStatus: (Long, String, Long, HostLifecycleState) -> Unit = { _, _, _, _ -> },
    private val onRendererGone: (Long) -> Unit = {},
    private val onCardHeightDp: (Long, String, Int) -> Unit = { _, _, _ -> },
    val consoleLogs: WebViewConsoleLogBuffer = WebViewConsoleLogBuffer(),
    initialThemeTokens: SmartThemeCssTokens = SmartThemeCssTokens.Default,
    private val localAssetResolver: WebViewLocalAssetResolver? = null,
    private val customCssProvider: () -> String = { "" },
) : AutoCloseable {
    internal data class HostRuntime(val session: NativeFrameSession, val blobs: BlobUrlRegistry, val heights: HeightReportTracker)
    private data class Card(
        val id: String,
        val documentId: String,
        val capabilities: Set<String>,
        val chatId: ChatId?,
        val messageId: MessageId?,
        val swipeIndex: Int?,
        val extensionId: String?,
        val scripts: List<String>,
        val initContext: kotlinx.serialization.json.JsonObject,
        val streamingEligible: Boolean,
        val streamGate: StreamingHtmlUpdateGate,
    ) {
        val path get() = "/card/$documentId"
        var frame: NativeFrameSession.Frame? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val dispatcher = Dispatchers.Main.immediate
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val dispatch = Mutex()
    private val runtime = newSession(::revokeBlob)
    private val session = runtime.session
    private val cards = linkedMapOf<String, Card>()
    private val resources = ConcurrentHashMap<String, WebViewRequestInterceptor.VirtualWebResource>()
    private val requestInterceptor = WebViewRequestInterceptor(
        origins = WebViewOriginPolicy(),
        cardResource = resources::get,
        localAssetResolver = localAssetResolver,
    )
    private val floors = FloorWindowPolicy()
    private val _lifecycleState = MutableStateFlow(HostLifecycleState.UNINITIALIZED)
    val lifecycleState: StateFlow<HostLifecycleState> = _lifecycleState.asStateFlow()
    internal val runtimeIdForCoordinator: String get() = session.runtimeId
    internal val isClosedOrClosing: Boolean get() = closing || destroyed
    private val touchArbiter = WebViewTouchArbiter()
    private var eventSequence = 0L
    private val cardHeightsDpMutable = MutableStateFlow<Map<String, Int>>(emptyMap())
    val cardHeightsDp: StateFlow<Map<String, Int>> = cardHeightsDpMutable.asStateFlow()
    internal var onConsoleLog: ((WebViewConsoleLogEntry) -> Unit)? = null
    private var currentThemeTokens: SmartThemeCssTokens = initialThemeTokens
    private val pendingHeightFlushes = mutableSetOf<String>()
    private var nativePort: WebMessagePort? = null
    private var hostFrame: NativeFrameSession.Frame? = null
    private var loaded = false
    private var pageStarted = false
    private var closing = false
    private var rendererGone = false
    @Volatile private var destroyed = false
    val isDestroyed: Boolean get() = destroyed
    private val closed = CompletableDeferred<Unit>()
    private val epochHook = epochs.registerCleanupHook { epoch ->
        if (epoch == session.epoch) withContext(dispatcher) {
            runtime.blobs.revokeEpoch(epoch)
            runtime.heights.revokeEpoch(epoch)
            beginClose(revokeEpoch = false)
        }
    }

    init {
        emitStatus(HostLifecycleState.CREATING)
        session.contextEventSink = { frameId, event ->
            withContext(dispatcher) {
                val card = cards[frameId] ?: error("Context event frame is no longer registered")
                check(!closing && card.frame?.activated == true) { "Context event frame is not ready for delivery" }
                send(buildJsonObject {
                    put("kind", "event"); put("frameId", frameId); put("documentId", card.documentId)
                    put("eventId", event.eventId ?: "${session.runtimeId}:${event.sequence}")
                    put("sequence", event.sequence); put("name", event.name)
                    put("payload", buildJsonObject { event.payload.forEach { (key, value) -> put(key, value) } })
                })
            }
        }
        WebViewSettingsPolicy().applyTo(view.settings)
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.method != "GET") return null
                val local = request.url.host.equals("appassets.androidplatform.net", true)
                val resource = requestInterceptor.intercept(request.url.toString(), request.isForMainFrame).resource
                if (resource != null) {
                    return response(resource.mimeType, resource.body, resource.statusCode, resource.reasonPhrase, resource.cacheControl)
                }
                return if (local) forbidden() else null
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                WebViewNavigationPolicy.shouldBlockNavigation(request.url.toString(), request.isForMainFrame, resources::containsKey)
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url == HOST_PAGE && !pageStarted) pageStarted = true
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (!closing && pageStarted && url == HOST_PAGE && nativePort == null) attachNativePort()
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "WebView renderer exited")
                rendererGone = true
                emitStatus(HostLifecycleState.RENDERER_GONE)
                onRendererGone(generation)
                close()
                destroyOnce()
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage): Boolean {
                Log.d(TAG, "JS ${consoleMessage.messageLevel()}: ${consoleMessage.message()} @${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}")
                return true
            }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean =
                WebViewNavigationPolicy.allowsPopup()
        }
        installTouchArbiter()
    }

    private fun installTouchArbiter() {
        view.setOnTouchListener { _, event ->
            val phase = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> TouchPhase.DOWN
                MotionEvent.ACTION_MOVE -> TouchPhase.MOVE
                MotionEvent.ACTION_UP -> TouchPhase.UP
                MotionEvent.ACTION_CANCEL -> TouchPhase.CANCEL
                else -> return@setOnTouchListener false
            }
            val scrollState = WebViewTouchArbiter.ContentScrollState(
                canScrollHorizontally = view.canScrollHorizontally(-1) || view.canScrollHorizontally(1),
                canScrollVertically = view.canScrollVertically(-1) || view.canScrollVertically(1),
                atTop = !view.canScrollVertically(-1),
                atBottom = !view.canScrollVertically(1),
            )
            applyTouchArbiterDecision(touchArbiter.onTouch(phase, event.x, event.y, scrollState))
            false
        }
        view.setOnScrollChangeListener { _, _, _, _, _ ->
            if (touchArbiter.mode == WebViewTouchArbiter.Mode.IDLE) return@setOnScrollChangeListener
            val clampedX = !view.canScrollHorizontally(-1) || !view.canScrollHorizontally(1)
            val clampedY = !view.canScrollVertically(-1) || !view.canScrollVertically(1)
            applyTouchArbiterDecision(touchArbiter.onOverScrolled(clampedX, clampedY))
        }
    }

    private fun applyTouchArbiterDecision(decision: TouchArbiterDecision) {
        when (decision) {
            TouchArbiterDecision.CAPTURE_CARD -> view.parent?.requestDisallowInterceptTouchEvent(true)
            TouchArbiterDecision.RELEASE_TO_PARENT -> view.parent?.requestDisallowInterceptTouchEvent(false)
            TouchArbiterDecision.OBSERVE -> Unit
        }
    }

    fun loadHostPage() {
        checkMain()
        check(!loaded && !closing)
        loaded = true
        view.loadUrl(HOST_PAGE)
    }

    /**
     * Broadcasts a host event (e.g. a script quick button event named by getButtonEvent) to
     * all registered cards or a single floor's card. Returns the number of target cards.
     */
    fun broadcastEvent(name: String, payload: JsonObject = JsonObject(emptyMap()), floorId: String? = null): Int {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { broadcastEvent(name, payload, floorId) }
            return 0
        }
        if (closing || name.isBlank() || hostFrame == null) return 0
        val targets = if (floorId == null) cards.values.toList() else listOfNotNull(cards[session.cardId(floorId)])
        if (targets.isEmpty()) return 0
        for (card in targets) {
            val sequence = ++eventSequence
            send(buildJsonObject {
                put("kind", "event")
                put("frameId", card.id)
                put("documentId", card.documentId)
                put("eventId", "${session.runtimeId}:${card.id}:$sequence")
                put("sequence", sequence)
                put("name", name)
                put("payload", payload)
            })
        }
        return targets.size
    }

    fun updateThemeTokens(tokens: SmartThemeCssTokens) {
        checkMain()
        currentThemeTokens = tokens
        if (!closing && hostFrame != null) {
            send(buildJsonObject {
                put("kind", "theme")
                put("theme", tokens.toJsonObject())
            })
        }
    }

    fun updateAssetContext(characterId: CharacterId?, personaId: PersonaId?) {
        localAssetResolver?.updateActiveContext(characterId, personaId)
    }

    fun putCard(floorId: String, html: String, summary: String = "", capabilities: Set<String> = emptySet(),
                chatId: ChatId? = null, messageId: MessageId? = null, swipeIndex: Int? = null, extensionId: String? = null,
                scripts: List<String> = emptyList(), initContext: kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.JsonObject(emptyMap()),
                themeTokens: SmartThemeCssTokens = currentThemeTokens) {
        checkMain()
        check(!closing)
        require(floorId.isNotBlank() && floorId != "host")
        require(html.length <= 16 * 1024 * 1024 && summary.length <= 4096)
        currentThemeTokens = themeTokens
        val grants = capabilities.toSet()
        val trustedChatId = chatId ?: currentChatId()
        lifecycle {
            val change = floors.put(floorId, summary)
            for (retired in change.retired) retire(retired.id, retired.summary)
            for (evicted in change.evicted) retire(evicted)
            val id = session.cardId(floorId)
            val existing = session[id]
            if (existing != null && (existing.registration.requestedCapabilities != grants || existing.registration.chatId != trustedChatId ||
                    existing.registration.messageId != messageId || existing.registration.swipeIndex != swipeIndex || existing.registration.extensionId != extensionId)) session.remove(id)
            val documentId = UUID.randomUUID().toString()
            cards.remove(id)?.let { old -> resources.remove(old.path); old.frame?.let { session.remove(it.id) } }
            session[id]?.let { session.installDocument(it, documentId) }
            val streamingEligible = scripts.isEmpty() && WebViewBootstrapBuilder.isPureStreamingFragment(html)
            val card = Card(
                id = id,
                documentId = documentId,
                capabilities = grants,
                chatId = trustedChatId,
                messageId = messageId,
                swipeIndex = swipeIndex,
                extensionId = extensionId,
                scripts = scripts,
                initContext = initContext,
                streamingEligible = streamingEligible,
                streamGate = StreamingHtmlUpdateGate(initialHash = stableHtmlHash64(html)),
            )
            resources[card.path] = requestInterceptor
                .cardDocument(WebViewBootstrapBuilder.cardHtml(id, documentId, html, scripts, initContext, themeTokens, customCss = customCssProvider()))
            cards[id] = card
            if (hostFrame != null) mount(card)
        }
    }

    /**
     * Streams a pure HTML/CSS fragment into the same floor card in place when possible.
     * Script-bearing documents fall back to a full card load only when allowFullReload is true.
     */
    fun updateCardHtml(
        floorId: String,
        html: String,
        scripts: List<String> = emptyList(),
        allowFullReload: Boolean = true,
    ): WebViewCardUpdateResult {
        checkMain()
        if (closing || floorId.isBlank() || floorId == "host") return WebViewCardUpdateResult.NO_CARD
        require(html.length <= 16 * 1024 * 1024)
        val id = session.cardId(floorId)
        val card = cards[id] ?: return WebViewCardUpdateResult.NO_CARD
        val pureNew = scripts.isEmpty() && WebViewBootstrapBuilder.isPureStreamingFragment(html)
        if (card.streamingEligible && pureNew) {
            if (!card.streamGate.shouldApply(html)) return WebViewCardUpdateResult.THROTTLED
            resources[card.path] = requestInterceptor.cardDocument(
                WebViewBootstrapBuilder.cardHtml(
                    frameId = id,
                    documentId = card.documentId,
                    html = html,
                    scripts = emptyList(),
                    initContext = card.initContext,
                    themeTokens = currentThemeTokens,
                    customCss = customCssProvider(),
                ),
            )
            if (hostFrame != null) {
                send(buildJsonObject {
                    put("kind", "stmini:stream-html")
                    put("frameId", card.id)
                    put("documentId", card.documentId)
                    put("html", html)
                })
            }
            return WebViewCardUpdateResult.UPDATED_IN_PLACE
        }
        if (!allowFullReload) return WebViewCardUpdateResult.DEFERRED
        val summary = floors.floors().firstOrNull { it.id == floorId }?.summary.orEmpty()
        putCard(
            floorId = floorId,
            html = html,
            summary = summary,
            capabilities = card.capabilities,
            chatId = card.chatId,
            messageId = card.messageId,
            swipeIndex = card.swipeIndex,
            extensionId = card.extensionId,
            scripts = scripts,
            initContext = card.initContext,
            themeTokens = currentThemeTokens,
        )
        return WebViewCardUpdateResult.FULL_RELOADED
    }

    fun removeCard(floorId: String) {
        checkMain()
        if (!closing) lifecycle { floors.remove(floorId); retire(floorId) }
    }

    /** Retires every registered card, closes the host and waits until its epoch is revoked and WebView destroyed. */
    suspend fun clearCardsAndCloseAndRevoke() {
        withContext(dispatcher) {
            if (!closing) {
                dispatch.withLock {
                    val floorsToRetire = floors.floors().map { it.id }
                    floorsToRetire.forEach { floorId -> floors.remove(floorId); retire(floorId) }
                }
                beginClose(revokeEpoch = true)
            }
        }
        closed.await()
    }

    private suspend fun retire(floorId: String, summary: String? = null) {
        val id = session.cardId(floorId)
        cards.remove(id)?.let { resources.remove(it.path) }
        pendingHeightFlushes.remove(id)
        if (cardHeightsDpMutable.value.containsKey(floorId)) {
            cardHeightsDpMutable.value = cardHeightsDpMutable.value - floorId
        }
        onCardHeightDp(generation, floorId, -1)
        session.remove(id)
        if (hostFrame != null) send(buildJsonObject { put("kind", "remove"); put("frameId", id); put("summary", summary) })
    }

    fun createBlobUrl(floorId: String, bytes: ByteArray, mime: String, result: (String?) -> Unit) {
        checkMain()
        val card = cards[session.cardId(floorId)]
        if (closing || hostFrame == null || card == null || card.frame?.activated != true || bytes.size > 16 * 1024 * 1024 ||
            !mime.startsWith("image/") && !mime.startsWith("audio/") && mime != "application/octet-stream") { result(null); return }
        val encoded = JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
        view.evaluateJavascript("URL.createObjectURL(new Blob([Uint8Array.from(atob($encoded), c => c.charCodeAt(0))], {type:${JsonPrimitive(mime)}}))") { raw ->
            val url = WebViewBridgeWire.parse("{\"url\":$raw}")?.string("url")
            if (url == null) { Log.e(TAG, "WebView failed to create an object URL"); result(null) }
            else if (closing || cards[card.id] !== card) { revokeBlob(url); result(null) }
            else result(url.takeIf { runtime.blobs.register(BlobUrlRegistry.Entry(url, card.id, session.epoch, bytes.size.toLong(), System.currentTimeMillis())) })
        }
    }

    private fun attachNativePort() {
        val ports = view.createWebMessageChannel()
        nativePort = ports[1]
        ports[1].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                if (!closing && port === nativePort) {
                    val transferred = message.ports
                    if (!transferred.isNullOrEmpty()) { transferred.forEach(WebMessagePort::close); invalid("Unexpected transferred port") }
                    else receive(WebViewBridgeWire.parse(message.data))
                }
            }
        }, main)
        view.postWebMessage(WebMessage("stmini-native", arrayOf(ports[0])), Uri.parse(HOST_ORIGIN))
    }

    private fun receive(message: JsonObject?) {
        when (message?.string("kind")) {
            "ready" -> lifecycle {
                val origin = message.string("sourceOrigin")
                if (hostFrame != null || origin != HOST_ORIGIN) return@lifecycle invalid("Invalid shell origin")
                val frame = session.register(session.hostId, FrameKind.HOST, hostCapabilities)
                check(session.activate(frame, origin)); hostFrame = frame
                emitStatus(HostLifecycleState.READY)
                floors.floors().filterNot { it.active }.asReversed().forEach { floor ->
                    send(buildJsonObject { put("kind", "remove"); put("frameId", session.cardId(floor.id)); put("summary", floor.summary) })
                }
                cards.values.forEach(::mount)
            }
            "activate" -> lifecycle {
                val card = cardFor(message) ?: return@lifecycle
                val origin = message.string("sourceOrigin")
                if (origin != HOST_ORIGIN || card.frame != null) return@lifecycle invalid("Invalid card activation", card)
                val frame = session[card.id] ?: session.register(card.id, FrameKind.MESSAGE_FRAME, card.capabilities,
                    card.chatId, card.messageId, card.swipeIndex, card.extensionId).also { session.installDocument(it, card.documentId) }
                check(session.activate(frame, origin)); card.frame = frame; session.markReady(frame)
                send(buildJsonObject { put("kind", "binding"); put("frameId", card.id); put("documentId", card.documentId); put("auth", frame.binding()) })
            }
            "drop" -> lifecycle { val card = cardFor(message) ?: return@lifecycle; floors.remove(card.id.substringAfter(":card:")); retire(card.id.substringAfter(":card:")) }
            "host-request" -> { val frame = hostFrame ?: return invalid("Shell is not registered"); val origin = message.string("sourceOrigin") ?: return invalid("Missing shell origin"); request(frame, null, JsonObject(frame.binding() + ("sourceOrigin" to JsonPrimitive(origin))), message.obj("request")) }
            "request", "stmini:height", "stmini:console" -> {
                val card = cardFor(message) ?: return; val frame = card.frame ?: return invalid("Card is not registered", card)
                val binding = message.obj("auth") ?: return invalid("Missing card binding", card); val body = message.obj("request")
                when (message.string("kind")) {
                    "request" -> request(frame, card, binding, body)
                    "stmini:height" -> {
                        val auth = session.verifiedAuth(frame, binding.string("sourceOrigin").orEmpty(), binding)
                        if (auth == null || body == null) return invalid("Invalid height authorization", card)
                        val height = session.height(auth, body)
                        if (height != null) {
                            applyCardHeight(card, height)
                        } else {
                            scheduleHeightFlush(card)
                        }
                    }
                    "stmini:console" -> {
                        val auth = session.verifiedAuth(frame, binding.string("sourceOrigin").orEmpty(), binding)
                        if (auth == null || body == null) return
                        recordConsoleLog(card, frame, body)
                    }
                }
            }
            else -> invalid("Invalid native transport envelope")
        }
    }

    private fun request(frame: NativeFrameSession.Frame, card: Card?, binding: JsonObject, body: JsonObject?) {
        val tokenGeneration = frame.handle.tokenGeneration; val auth = session.verifiedAuth(frame, binding.string("sourceOrigin").orEmpty(), binding)
        scope.launch { val reply = session.request(frame, auth, body)
            if (!closing && session[frame.id] === frame && frame.handle.tokenGeneration == tokenGeneration && (card == null || cards[frame.id] === card)) respond(card, reply) }
    }
    private fun recordConsoleLog(card: Card, frame: NativeFrameSession.Frame, body: JsonObject) {
        val level = ConsoleLogLevel.fromWire(body.string("level"))
        val msg = body.string("message").orEmpty()
        val source = body.string("source")
        val line = body.number("line")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
        val column = body.number("column")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
        val timestampMs = body.number("timestamp") ?: System.currentTimeMillis()
        val floorId = card.id.substringAfter(":card:")
        val entry = consoleLogs.append(
            frameId = frame.id,
            floorId = floorId,
            chatId = frame.registration.chatId ?: card.chatId,
            level = level,
            message = msg,
            source = source,
            line = line,
            column = column,
            timestampMs = timestampMs,
        )
        onConsoleLog?.invoke(entry)
    }

    private fun applyCardHeight(card: Card, height: HeightReportTracker.Report) {
        val floorId = card.id.substringAfter(":card:")
        // In Android WebView default viewport scaling (no wide viewport), 1 CSS px maps to 1 dp.
        val heightDp = height.height
        cardHeightsDpMutable.value = cardHeightsDpMutable.value + (floorId to heightDp)
        onCardHeightDp(generation, floorId, heightDp)
        send(buildJsonObject {
            put("kind", "height")
            put("frameId", card.id)
            put("documentId", card.documentId)
            put("height", height.height)
        })
    }
    private fun scheduleHeightFlush(card: Card) {
        if (!pendingHeightFlushes.add(card.id)) return
        main.postDelayed({
            pendingHeightFlushes.remove(card.id)
            if (closing || cards[card.id] !== card) return@postDelayed
            val flushed = runtime.heights.flush(HeightReportTracker.Key(card.id, session.epoch), force = true) ?: return@postDelayed
            applyCardHeight(card, flushed)
        }, 90L)
    }
    private fun cardFor(message: JsonObject): Card? = cards[message.string("frameId")]?.takeIf { it.documentId == message.string("documentId") }
    private fun mount(card: Card) = send(buildJsonObject { put("kind", "mount"); put("frameId", card.id); put("html", buildJsonObject { put("url", "$HOST_ORIGIN${card.path}") }); put("options", buildJsonObject { put("documentId", card.documentId); put("initContext", card.initContext) }) })
    private fun respond(card: Card?, reply: BridgeResponseEnvelope) = send(buildJsonObject { put("kind", "response"); put("frameId", card?.id ?: session.hostId); put("documentId", card?.documentId); put("response", WebViewBridgeWire.encode(reply)) })
    private fun invalid(reason: String, card: Card? = null) = respond(card, errorResponse("", BridgeResponseStatus.PROTOCOL_ERROR, reason))
    private fun send(message: JsonObject) { if (!closing) nativePort?.postMessage(WebMessage(message.toString())) }
    private fun lifecycle(block: suspend () -> Unit) { scope.launch { try { dispatch.withLock { block() } } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) { Log.e(TAG, "WebView lifecycle operation failed", failure); respond(null, errorResponse("", BridgeResponseStatus.INTERNAL_ERROR, failure.message ?: "WebView lifecycle operation failed")) } } }
    private fun revokeBlob(url: String) { if (Looper.myLooper() == Looper.getMainLooper()) { if (!destroyed && !rendererGone) view.evaluateJavascript("URL.revokeObjectURL(${JsonPrimitive(url)})", null) } else main.post { revokeBlob(url) } }
    override fun close() = beginClose(revokeEpoch = true)
    private fun beginClose(revokeEpoch: Boolean) {
        checkMain(); if (closing) return
        closing = true; emitStatus(HostLifecycleState.CLOSING)
        scope.cancel(); nativePort?.close(); nativePort = null; resources.clear(); localAssetResolver?.clearCache()
        CoroutineScope(dispatcher).launch {
            try { dispatch.withLock { session.close(); if (revokeEpoch) epochs.revokeEpoch(session.epoch) } }
            catch (failure: Exception) { if (failure is CancellationException) throw failure; Log.e(TAG, "WebView epoch cleanup failed", failure) }
            finally {
                epochHook.close(); runtime.blobs.clearAll(); runtime.heights.revokeEpoch(session.epoch); floors.clear(); cards.clear()
                pendingHeightFlushes.clear(); cardHeightsDpMutable.value = emptyMap()
                destroyOnce()
            }
        }
    }
    private fun destroyOnce() {
        checkMain()
        if (destroyed) return
        (view.parent as? ViewGroup)?.removeView(view)
        if (!rendererGone) view.stopLoading()
        view.webViewClient = WebViewClient()
        view.webChromeClient = WebChromeClient()
        view.destroy()
        destroyed = true
        emitStatus(HostLifecycleState.CLOSED)
        closed.complete(Unit)
    }
    private fun emitStatus(state: HostLifecycleState) {
        _lifecycleState.value = state
        onStatus(generation, session.runtimeId, session.epoch, state)
    }
    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "WebView host requires the main thread" }
    private companion object {
        const val TAG = "StminiWebViewHost"
        fun forbidden() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
        fun response(
            mime: String,
            body: ByteArray,
            statusCode: Int = 200,
            reasonPhrase: String = "OK",
            cacheControl: String = "no-store",
        ): WebResourceResponse {
            val encoding = if (mime.startsWith("text/") ||
                mime == "application/javascript" ||
                mime == "application/json" ||
                mime == "image/svg+xml"
            ) "UTF-8" else null
            return WebResourceResponse(mime, encoding, statusCode, reasonPhrase, mapOf("Cache-Control" to cacheControl), ByteArrayInputStream(body))
        }
    }
}
