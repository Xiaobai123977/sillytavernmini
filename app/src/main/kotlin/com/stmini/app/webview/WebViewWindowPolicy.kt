package com.stmini.app.webview

/** Bounds live message documents while preserving a deterministic most-recent active window. */
class WebViewWindowPolicy(private val maxActiveFrames: Int = 6) {
    init { require(maxActiveFrames > 0) }
    data class Floor(val id: String, val html: String, val summary: String, val active: Boolean)
    private val order = linkedMapOf<String, Floor>()

    @Synchronized
    fun put(id: String, html: String, summary: String = ""): List<Floor> {
        require(id.isNotBlank())
        order.remove(id)
        order[id] = Floor(id, html, summary, true)
        val downgraded = mutableListOf<Floor>()
        while (order.values.count { it.active } > maxActiveFrames) {
            val oldest = order.values.first { it.active }
            val placeholder = oldest.copy(html = "", active = false)
            order[oldest.id] = placeholder
            downgraded += placeholder
        }
        return downgraded
    }

    @Synchronized fun floors(): List<Floor> = order.values.toList()
    @Synchronized fun activeIds(): List<String> = order.values.filter { it.active }.map { it.id }
}
