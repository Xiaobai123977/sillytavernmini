package com.stmini.app.webview

/** Records high-water marks even for reports suppressed by the resize debounce. */
class HeightReportTracker(
    private val minHeightPx: Int = 80,
    private val maxHeightPx: Int = 4096,
    private val hysteresisPx: Int = 2,
    private val minIntervalMs: Long = 50,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    data class Key(val frameId: String, val tokenGeneration: Long, val scopeEpoch: Long)
    data class Report(val key: Key, val height: Int, val sequence: Long, val contentRevision: Long)
    private data class State(var sequence: Long, var revision: Long, var appliedHeight: Int, var appliedAt: Long)
    private val states = mutableMapOf<Key, State>()

    init { require(minHeightPx in 0..maxHeightPx && hysteresisPx >= 0 && minIntervalMs >= 0) }

    @Synchronized
    fun accept(report: Report): Report? {
        if (report.key.frameId.isBlank() || report.key.tokenGeneration <= 0 || report.key.scopeEpoch < 0 ||
            report.sequence <= 0 || report.contentRevision < 0) return null
        val height = report.height.coerceIn(minHeightPx, maxHeightPx)
        val now = nowMs()
        val previous = states[report.key]
        if (previous != null) {
            if (report.contentRevision < previous.revision ||
                report.contentRevision == previous.revision && report.sequence <= previous.sequence) return null
            previous.sequence = report.sequence
            previous.revision = report.contentRevision
            if (kotlin.math.abs(height.toLong() - previous.appliedHeight) < hysteresisPx || now - previous.appliedAt < minIntervalMs) return null
        }
        states[report.key] = State(report.sequence, report.contentRevision, height, now)
        return report.copy(height = height)
    }

    @Synchronized fun removeFrame(frameId: String) { states.keys.removeAll { it.frameId == frameId } }
    @Synchronized fun revokeEpoch(epoch: Long) { states.keys.removeAll { it.scopeEpoch == epoch } }
}
