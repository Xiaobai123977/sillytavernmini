package com.stmini.app.webview

/** Rejects stale observer reports and suppresses sub-hysteresis height changes. */
class HeightReportTracker(private val minHeightPx: Int = 80, private val maxHeightPx: Int = 4096, private val hysteresisPx: Int = 2) {
    data class Report(val frameId: String, val height: Int, val sequence: Long, val contentRevision: Long)
    init { require(minHeightPx >= 0 && maxHeightPx >= minHeightPx && hysteresisPx >= 0) }
    private data class State(var sequence: Long, var height: Int, var contentRevision: Long)
    private val states = mutableMapOf<String, State>()

    @Synchronized
    fun accept(report: Report): Report? {
        if (report.frameId.isBlank()) return null
        val height = report.height.coerceIn(minHeightPx, maxHeightPx)
        val previous = states[report.frameId]
        if (previous != null && report.sequence <= previous.sequence) return null
        if (previous != null && kotlin.math.abs(height - previous.height) < hysteresisPx) {
            previous.sequence = report.sequence
            previous.contentRevision = report.contentRevision
            return null
        }
        states[report.frameId] = State(report.sequence, height, report.contentRevision)
        return report.copy(height = height)
    }
}
