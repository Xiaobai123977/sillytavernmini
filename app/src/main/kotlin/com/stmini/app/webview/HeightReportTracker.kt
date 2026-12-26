package com.stmini.app.webview

/** Records high-water marks and exposes a trailing-edge flush for reports suppressed by throttling. */
class HeightReportTracker(
    private val minHeightPx: Int = 80,
    private val maxHeightPx: Int = 8192,
    private val hysteresisPx: Int = 2,
    private val minIntervalMs: Long = 65,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    data class Key(val frameId: String, val scopeEpoch: Long)
    data class Report(val key: Key, val height: Int, val sequence: Long, val contentRevision: Long)
    private data class State(var sequence: Long, var revision: Long, var appliedHeight: Int, var appliedAt: Long, var pending: Report? = null)
    private val states = mutableMapOf<Key, State>()

    init { require(minHeightPx in 0..maxHeightPx && hysteresisPx >= 0 && minIntervalMs >= 0) }

    @Synchronized
    fun accept(report: Report): Report? {
        if (!isValid(report)) return null
        val height = report.height.coerceIn(minHeightPx, maxHeightPx)
        val normalized = report.copy(height = height)
        val now = nowMs()
        val previous = states[report.key]
        if (previous == null) {
            states[report.key] = State(report.sequence, report.contentRevision, height, now)
            return normalized
        }
        if (report.contentRevision < previous.revision || report.contentRevision == previous.revision && report.sequence <= previous.sequence) return null
        previous.sequence = report.sequence
        previous.revision = report.contentRevision
        val latest = previous.pending?.takeIf { it.contentRevision > normalized.contentRevision ||
            it.contentRevision == normalized.contentRevision && it.sequence > normalized.sequence } ?: normalized
        val delta = latest.height - previous.appliedHeight
        if (kotlin.math.abs(delta) < hysteresisPx) {
            previous.pending = latest
            return null
        }
        // Expanding content (e.g. <details> or switching tabs) applies immediately so the iframe is never
        // clipped by the throttle window; shrinking/shifting stays throttled and trailing-edge coalesced
        // to avoid jitter while panels collapse.
        val growing = delta > 0
        if (!growing && now - previous.appliedAt < minIntervalMs) {
            previous.pending = latest
            return null
        }
        previous.pending = null
        previous.appliedHeight = latest.height
        previous.appliedAt = now
        previous.sequence = latest.sequence
        previous.revision = latest.contentRevision
        return latest
    }

    /** Applies the latest suppressed legal report once the throttle interval has elapsed. */
    @Synchronized
    fun flush(key: Key, force: Boolean = false): Report? {
        val state = states[key] ?: return null
        val pending = state.pending ?: return null
        val now = nowMs()
        if (!force && now - state.appliedAt < minIntervalMs) return null
        if (kotlin.math.abs(pending.height - state.appliedHeight) < hysteresisPx) {
            state.pending = null
            return null
        }
        state.pending = null
        state.appliedHeight = pending.height
        state.appliedAt = now
        state.sequence = pending.sequence
        state.revision = pending.contentRevision
        return pending
    }

    private fun isValid(report: Report) = report.key.frameId.isNotBlank() && report.key.scopeEpoch >= 0 &&
        report.sequence > 0 && report.contentRevision >= 0

    @Synchronized fun removeFrame(frameId: String) { states.keys.removeAll { it.frameId == frameId } }
    @Synchronized fun revokeEpoch(epoch: Long) { states.keys.removeAll { it.scopeEpoch == epoch } }
}
