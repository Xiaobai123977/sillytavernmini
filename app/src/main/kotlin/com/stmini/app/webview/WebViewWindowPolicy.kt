package com.stmini.app.webview

/** Only the trusted shell may be a top-level document. Popups never get a WebView. */
object WebViewNavigationPolicy {
    private val origins = WebViewOriginPolicy()
    fun allowsMainFrame(url: String): Boolean = parseUrl(url)?.let { origins.origin(it)?.toString() == HOST_ORIGIN } == true
    fun allowsPopup(): Boolean = true

    internal fun shouldBlockNavigation(url: String, mainFrame: Boolean, isInstalledCard: (String) -> Boolean): Boolean {
        if (mainFrame) return !allowsMainFrame(url)
        val uri = parseUrl(url) ?: return true
        return origins.origin(uri)?.toString() != HOST_ORIGIN || !isInstalledCard(uri.rawPath)
    }
}

/** Bounds both live card documents and retained summaries, in last-update order. */
class FloorWindowPolicy(private val maxActiveFrames: Int = 10, private val maxTotalFloors: Int = 24) {
    data class Floor(val id: String, val summary: String, val active: Boolean)
    data class Change(val retired: List<Floor>, val evicted: List<String>)
    private val order = linkedMapOf<String, Floor>()

    init { require(maxActiveFrames in 1..maxTotalFloors) }

    @Synchronized
    fun put(id: String, summary: String = ""): Change {
        require(id.isNotBlank())
        order.remove(id)
        order[id] = Floor(id, summary, true)
        val retired = if (order.values.count { it.active } > maxActiveFrames) {
            val oldest = order.values.first { it.active }.copy(active = false)
            order[oldest.id] = oldest
            listOf(oldest)
        } else emptyList()
        val evicted = if (order.size > maxTotalFloors) listOf(order.keys.first().also { order.remove(it) }) else emptyList()
        return Change(retired, evicted)
    }

    @Synchronized fun floors(): List<Floor> = order.values.toList()
    @Synchronized fun remove(id: String) { order.remove(id) }
    @Synchronized fun clear() { order.clear() }

    val activeLimit: Int get() = maxActiveFrames
    val totalLimit: Int get() = maxTotalFloors

    companion object {
        const val DEFAULT_RENDER_DEPTH = DEFAULT_MULTI_FLOOR_RENDER_DEPTH
        const val MAX_RENDER_DEPTH = MAX_MULTI_FLOOR_RENDER_DEPTH

        /** Builds a bounded window for multi-floor card rendering (default 3, capped at 8). */
        fun forRenderDepth(renderDepth: Int = DEFAULT_RENDER_DEPTH): FloorWindowPolicy {
            val depth = effectiveMultiFloorRenderDepth(renderDepth)
            return FloorWindowPolicy(maxActiveFrames = depth, maxTotalFloors = maxOf(24, depth))
        }
    }
}
