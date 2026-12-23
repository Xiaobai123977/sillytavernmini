package com.stmini.app.webview

import com.stmini.app.di.RuntimeEpochCoordinator
import com.stmini.core.model.ChatId
import com.stmini.core.model.MessageId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Lifecycle state of one generation of the sandbox host. */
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
)

/** Tracks the currently composed host without retaining a host after its screen detaches. */
class WebViewHostCoordinator(private val revokeEpoch: suspend (Long) -> Unit) {
    constructor(epochs: RuntimeEpochCoordinator) : this(epochs::revokeEpoch)
    private val lock = Mutex()
    private val requests = AtomicLong()
    private var completedRequest = 0L
    private var attachedHost: StminiWebViewHost? = null
    internal var pendingRenderRequest: WebViewRenderRequest? = null
    private val generationMutable = MutableStateFlow(0L)
    val hostGeneration: StateFlow<Long> = generationMutable.asStateFlow()
    private val statusMutable = MutableStateFlow(WebViewHostStatus(0, null, null, HostLifecycleState.UNINITIALIZED))
    val status: StateFlow<WebViewHostStatus> = statusMutable.asStateFlow()

    fun attach(generation: Long, host: StminiWebViewHost) {
        if (generation != generationMutable.value) {
            host.close()
            return
        }
        attachedHost = host
        host.loadHostPage()
    }

    fun detach(generation: Long, host: StminiWebViewHost) {
        if (generation == generationMutable.value && attachedHost === host) {
            kotlinx.coroutines.MainScope().launch { requestRebuild("chat_screen_detached") }
        }
    }

    fun onHostStatus(generation: Long, runtimeId: String, scopeEpoch: Long, state: HostLifecycleState) {
        if (generation != generationMutable.value) return
        statusMutable.value = WebViewHostStatus(generation, runtimeId, scopeEpoch, state)
        if (state == HostLifecycleState.READY) {
            pendingRenderRequest?.also { pendingRenderRequest = null }?.let { render(host = attachedHost, request = it) }
        }
    }

    fun submitRenderRequest(request: WebViewRenderRequest) {
        val active = attachedHost
        if (statusMutable.value.generation == generationMutable.value && statusMutable.value.state == HostLifecycleState.READY && active != null) render(active, request)
        else pendingRenderRequest = request
    }

    suspend fun requestRebuild(reason: String, callbackGeneration: Long? = null) {
        require(reason.isNotBlank())
        if (callbackGeneration != null && callbackGeneration != generationMutable.value) return
        val sequence = requests.incrementAndGet()
        // Let callers in the same event burst publish their sequence before acquiring the rebuild lock.
        yield()
        lock.withLock {
            if (sequence <= completedRequest) return
            // Capture the newest request so a burst waiting for this lock produces one generation change.
            val target = requests.get()
            val old = attachedHost
            if (old != null) {
                val oldGeneration = generationMutable.value
                statusMutable.value = statusMutable.value.copy(generation = oldGeneration, state = HostLifecycleState.CLOSING)
                old.clearCardsAndCloseAndRevoke()
                if (attachedHost === old) attachedHost = null
            } else {
                statusMutable.value.scopeEpoch?.let { revokeEpoch(it) }
            }
            val next = generationMutable.value + 1
            generationMutable.value = next
            statusMutable.value = WebViewHostStatus(next, null, null, HostLifecycleState.UNINITIALIZED)
            completedRequest = target
        }
    }

    private fun render(host: StminiWebViewHost?, request: WebViewRenderRequest) {
        if (host == null) { pendingRenderRequest = request; return }
        if (!request.floorId.matches(Regex("[A-Za-z0-9_-]{1,64}")) || request.floorId == "host" ||
            request.html.length > 512 * 1024 || request.summary.length > 4096) return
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
        )
    }
}
