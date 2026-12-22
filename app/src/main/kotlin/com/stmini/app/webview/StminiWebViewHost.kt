package com.stmini.app.webview

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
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
import com.stmini.core.model.ChatId
import com.stmini.core.model.MessageId
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.ExtensionFacade
import com.stmini.core.model.FrameKind
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Activity-scoped WebView. Lifecycle and transport callbacks run on the main thread. */
class StminiWebViewHost internal constructor(
    val view: WebView,
    private val extensionFacade: ExtensionFacade,
    private val epochs: RuntimeEpochCoordinator,
    private val newSession: (revokeBlob: (String) -> Unit) -> HostRuntime,
    private val hostCapabilities: Set<String>,
    private val currentChatId: () -> ChatId? = { null },
) : AutoCloseable {
    internal data class HostRuntime(val session: NativeFrameSession, val blobs: BlobUrlRegistry, val heights: HeightReportTracker)
    private data class Card(val id: String, val documentId: String, val proof: String, val capabilities: Set<String>,
                            val chatId: ChatId?, val messageId: MessageId?, val swipeIndex: Int?, val extensionId: String?) {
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
    private val floors = FloorWindowPolicy()
    private var nativePort: WebMessagePort? = null
    private var hostFrame: NativeFrameSession.Frame? = null
    private var loaded = false
    private var pageStarted = false
    private var closing = false
    private var rendererGone = false
    private var destroyed = false
    private val epochHook = epochs.registerCleanupHook { epoch ->
        if (epoch == session.epoch) withContext(dispatcher) {
            runtime.blobs.revokeEpoch(epoch)
            runtime.heights.revokeEpoch(epoch)
            beginClose(revokeEpoch = false)
        }
    }

    init {
        session.contextEventSink = { frameId, event ->
            withContext(dispatcher) {
                val card = cards[frameId] ?: error("Context event frame is no longer registered")
                check(!closing && card.frame?.activated == true) { "Context event frame is not ready for delivery" }
                send(buildJsonObject {
                    put("kind", "event"); put("frameId", frameId); put("documentId", card.documentId)
                    put("tokenGeneration", card.frame?.handle?.tokenGeneration)
                    put("eventId", event.eventId ?: "${session.runtimeId}:${event.sequence}")
                    put("sequence", event.sequence); put("name", event.name)
                    put("payload", buildJsonObject { event.payload.forEach { (key, value) -> put(key, value) } })
                })
            }
        }
        WebViewSettingsPolicy().applyTo(view.settings)
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.method != "GET") return forbidden()
                val interceptor = networkPolicy(extensionFacade.runtimeState.value.securityPolicy)
                val decision = interceptor.intercept(request.url.toString(), request.isForMainFrame)
                decision.resource?.let { return response(it.mimeType, it.body, it.csp) }
                val network = decision.network ?: return forbidden()
                val resource = try { WebViewExternalResources(interceptor).get(network) } catch (failure: IOException) {
                    Log.w(TAG, "External WebView resource unavailable", failure)
                    null
                }
                return resource?.let { response(it.mime, it.body, "default-src 'none'; sandbox", binary = true) } ?: forbidden()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                WebViewNavigationPolicy.shouldBlockNavigation(request.url.toString(), request.isForMainFrame, resources::containsKey)

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (!loaded || pageStarted || !WebViewNavigationPolicy.allowsMainFrame(url)) {
                    Log.w(TAG, "Unexpected WebView document navigation")
                    close()
                } else pageStarted = true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!closing && pageStarted && url == HOST_PAGE && nativePort == null) attachNativePort()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "WebView renderer exited")
                rendererGone = true
                close()
                destroyOnce()
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean =
                WebViewNavigationPolicy.allowsPopup()
        }
    }

    fun loadHostPage() {
        checkMain()
        check(!loaded && !closing)
        loaded = true
        view.loadUrl(HOST_PAGE)
        scope.launch {
            delay(10_000)
            if (hostFrame == null) {
                Log.e(TAG, "Trusted WebView bootstrap did not attach")
                close()
            }
        }
    }

    /** Install or recreate a card. An existing floor keeps its native frame and rotates its token. */
    fun putCard(floorId: String, html: String, summary: String = "", capabilities: Set<String> = emptySet(),
                chatId: ChatId? = null, messageId: MessageId? = null, swipeIndex: Int? = null, extensionId: String? = null) {
        checkMain()
        check(!closing)
        require(floorId.matches(Regex("[A-Za-z0-9_-]{1,64}")) && floorId != "host")
        require(html.length <= 512 * 1024 && summary.length <= 4096)
        val grants = capabilities.toSet()
        val trustedChatId = chatId ?: currentChatId()
        lifecycle {
            val change = floors.put(floorId, summary)
            for (retired in change.retired) retire(retired.id, retired.summary)
            for (evicted in change.evicted) retire(evicted)
            val id = session.cardId(floorId)
            val existing = session[id]
            // Capabilities and the trusted resource range are immutable on a registration.
            if (existing != null && (existing.registration.requestedCapabilities != grants || existing.registration.chatId != trustedChatId ||
                    existing.registration.messageId != messageId || existing.registration.swipeIndex != swipeIndex || existing.registration.extensionId != extensionId)) session.remove(id)
            val documentId = UUID.randomUUID().toString()
            cards.remove(id)?.let { resources.remove(it.path) }
            session[id]?.let { session.installDocument(it, documentId) }
            // A new frame stays unregistered until the shell verifies the sandbox, window and document proof.
            val card = Card(id, documentId, UUID.randomUUID().toString(), grants, trustedChatId, messageId, swipeIndex, extensionId)
            resources[card.path] = networkPolicy(extensionFacade.runtimeState.value.securityPolicy)
                .cardDocument(WebViewBootstrapBuilder.cardHtml(id, documentId, card.proof, html))
            cards[id] = card
            if (hostFrame != null) mount(card)
        }
    }

    fun removeCard(floorId: String) {
        checkMain()
        if (!closing) lifecycle {
            floors.remove(floorId)
            retire(floorId)
        }
    }

    private suspend fun retire(floorId: String, summary: String? = null) {
        val id = session.cardId(floorId)
        cards.remove(id)?.let { resources.remove(it.path) }
        session.remove(id)
        if (hostFrame != null) send(buildJsonObject {
            put("kind", "remove"); put("frameId", id); put("summary", summary)
        })
    }

    /** Mints a host-owned object URL tagged to the current card document. Main-thread only. */
    fun createBlobUrl(floorId: String, bytes: ByteArray, mime: String, result: (String?) -> Unit) {
        checkMain()
        val card = cards[session.cardId(floorId)]
        if (closing || hostFrame == null || card == null || card.frame?.activated != true || bytes.size > 256 * 1024 ||
            mime !in setOf("image/png", "image/jpeg", "image/webp", "audio/mpeg", "audio/ogg")) {
            result(null)
            return
        }
        val encoded = JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
        view.evaluateJavascript("URL.createObjectURL(new Blob([Uint8Array.from(atob($encoded), c => c.charCodeAt(0))], {type:${JsonPrimitive(mime)}}))") { raw ->
            val url = WebViewBridgeWire.parse("{\"url\":$raw}")?.string("url")
            if (url == null) {
                Log.e(TAG, "WebView failed to create an object URL")
                result(null)
            } else if (closing || cards[card.id] !== card) {
                revokeBlob(url)
                result(null)
            } else {
                val accepted = runtime.blobs.register(BlobUrlRegistry.Entry(url, card.id, session.epoch, bytes.size.toLong(), System.currentTimeMillis()))
                result(url.takeIf { accepted })
            }
        }
    }

    private fun attachNativePort() {
        val ports = view.createWebMessageChannel()
        nativePort = ports[1]
        ports[1].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                if (!closing && port === nativePort) {
                    val transferred = message.ports
                    if (!transferred.isNullOrEmpty()) {
                        transferred.forEach(WebMessagePort::close)
                        invalid("Unexpected transferred port")
                    } else receive(WebViewBridgeWire.parse(message.data))
                }
            }
        }, main)
        // The deferred bootstrap is served as part of the document. onPageFinished runs after its listener is installed.
        view.postWebMessage(WebMessage("stmini-native", arrayOf(ports[0])), Uri.parse(HOST_ORIGIN))
    }

    private fun receive(message: JsonObject?) {
        when (message?.string("kind")) {
            "ready" -> lifecycle {
                val origin = message.string("sourceOrigin")
                if (hostFrame != null || origin != HOST_ORIGIN) return@lifecycle invalid("Invalid shell origin")
                val frame = session.register(session.hostId, FrameKind.HOST, hostCapabilities)
                check(session.activate(frame, origin))
                hostFrame = frame
                floors.floors().filterNot { it.active }.asReversed().forEach { floor ->
                    send(buildJsonObject { put("kind", "remove"); put("frameId", session.cardId(floor.id)); put("summary", floor.summary) })
                }
                cards.values.forEach(::mount)
            }
            "activate" -> lifecycle {
                val card = cardFor(message) ?: return@lifecycle
                val origin = message.string("sourceOrigin")
                if (origin != "null" || card.frame != null) return@lifecycle invalid("Invalid card activation", card)
                val frame = session[card.id] ?: session.register(card.id, FrameKind.MESSAGE_FRAME, card.capabilities,
                    card.chatId, card.messageId, card.swipeIndex, card.extensionId).also {
                    session.installDocument(it, card.documentId)
                }
                check(session.activate(frame, origin))
                card.frame = frame
                session.markReady(frame)
                resources.remove(card.path) // The bootstrap and its proof are served only for the initial load.
                send(buildJsonObject {
                    put("kind", "binding"); put("frameId", card.id); put("documentId", card.documentId); put("auth", frame.binding())
                })
            }
            "drop" -> lifecycle {
                val card = cardFor(message) ?: return@lifecycle
                val floorId = card.id.substringAfter(":card:")
                floors.remove(floorId)
                retire(floorId)
            }
            "host-request" -> {
                val frame = hostFrame ?: return invalid("Shell is not registered")
                val origin = message.string("sourceOrigin") ?: return invalid("Missing shell origin")
                request(frame, null, JsonObject(frame.binding() + ("sourceOrigin" to JsonPrimitive(origin))), message.obj("request"))
            }
            "request", "stmini:height" -> {
                val card = cardFor(message) ?: return
                val frame = card.frame ?: return invalid("Card is not registered", card)
                val binding = message.obj("auth") ?: return invalid("Missing card binding", card)
                val body = message.obj("request")
                if (message.string("kind") == "request") request(frame, card, binding, body)
                else {
                    val auth = session.verifiedAuth(frame, binding.string("sourceOrigin").orEmpty(), binding)
                    if (auth == null || body == null) return invalid("Invalid height authorization", card)
                    val height = session.height(auth, body) ?: return
                    send(buildJsonObject {
                        put("kind", "height"); put("frameId", card.id); put("documentId", card.documentId)
                        put("tokenGeneration", height.key.tokenGeneration); put("height", height.height)
                    })
                }
            }
            else -> invalid("Invalid native transport envelope")
        }
    }

    private fun request(frame: NativeFrameSession.Frame, card: Card?, binding: JsonObject, body: JsonObject?) {
        val generation = frame.handle.tokenGeneration
        val auth = session.verifiedAuth(frame, binding.string("sourceOrigin").orEmpty(), binding)
        scope.launch {
            val reply = session.request(frame, auth, body)
            if (!closing && session[frame.id] === frame && frame.handle.tokenGeneration == generation &&
                (card == null || cards[frame.id] === card)) respond(card, reply, generation)
        }
    }

    private fun cardFor(message: JsonObject): Card? = cards[message.string("frameId")]?.takeIf { it.documentId == message.string("documentId") }

    private fun mount(card: Card) = send(buildJsonObject {
        put("kind", "mount"); put("frameId", card.id)
        put("html", buildJsonObject { put("url", "$CARD_ORIGIN${card.path}") })
        put("options", buildJsonObject { put("documentId", card.documentId); put("proof", card.proof) })
    })

    private fun respond(card: Card?, reply: BridgeResponseEnvelope, generation: Long? = card?.frame?.handle?.tokenGeneration) = send(buildJsonObject {
        put("kind", "response"); put("frameId", card?.id ?: session.hostId)
        put("documentId", card?.documentId); put("tokenGeneration", generation)
        put("response", WebViewBridgeWire.encode(reply))
    })

    private fun invalid(reason: String, card: Card? = null) = respond(card, errorResponse("", BridgeResponseStatus.PROTOCOL_ERROR, reason))

    private fun send(message: JsonObject) {
        if (!closing) nativePort?.postMessage(WebMessage(message.toString()))
    }

    private fun lifecycle(block: suspend () -> Unit) {
        scope.launch {
            try { dispatch.withLock { block() } }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                Log.e(TAG, "WebView lifecycle operation failed", failure)
                respond(null, errorResponse("", BridgeResponseStatus.INTERNAL_ERROR, "WebView lifecycle operation failed"))
                close()
            }
        }
    }

    private fun networkPolicy(policy: com.stmini.core.model.BridgeSecurityPolicy) =
        WebViewRequestInterceptor(WebViewOriginPolicy(policy), cardResource = resources::get)

    private fun revokeBlob(url: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!destroyed && !rendererGone) view.evaluateJavascript("URL.revokeObjectURL(${JsonPrimitive(url)})", null)
        } else main.post { revokeBlob(url) }
    }

    override fun close() = beginClose(revokeEpoch = true)

    private fun beginClose(revokeEpoch: Boolean) {
        checkMain()
        if (closing) return
        closing = true
        scope.cancel()
        nativePort?.close()
        nativePort = null
        resources.clear()
        CoroutineScope(dispatcher).launch {
            try {
                dispatch.withLock {
                    session.close()
                    if (revokeEpoch) epochs.revokeEpoch(session.epoch)
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.e(TAG, "WebView epoch cleanup failed", failure)
            } finally {
                epochHook.close()
                runtime.blobs.clearAll()
                runtime.heights.revokeEpoch(session.epoch)
                floors.clear()
                cards.clear()
                if (!rendererGone && !destroyed && loaded) {
                    // Drain queued revokeObjectURL calls before tearing down the document.
                    main.postDelayed(::destroyOnce, 1_000)
                    view.evaluateJavascript("true") { destroyOnce() }
                } else destroyOnce()
            }
        }
    }

    private fun destroyOnce() {
        if (destroyed) return
        destroyed = true
        (view.parent as? ViewGroup)?.removeView(view)
        if (!rendererGone) view.stopLoading()
        view.destroy()
    }

    private fun checkMain() = check(Looper.myLooper() == Looper.getMainLooper()) { "WebView host requires the main thread" }

    private companion object {
        const val TAG = "StminiWebViewHost"
        fun forbidden() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
        fun response(mime: String, body: ByteArray, csp: String, binary: Boolean = false) = WebResourceResponse(
            mime, if (binary) null else "UTF-8", 200, "OK", mapOf(
                "Content-Security-Policy" to csp, "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store",
                "Referrer-Policy" to "no-referrer", "Permissions-Policy" to "camera=(), microphone=(), geolocation=()",
            ), ByteArrayInputStream(body),
        )
    }
}
