package com.stmini.app.webview

/** Reserved floor slot for session-scoped background/floating scripts (never a chat message floor). */
const val SESSION_FLOATING_FLOOR_ID = "__stmini_session_floating__"

const val DEFAULT_MULTI_FLOOR_RENDER_DEPTH = 3
const val MIN_MULTI_FLOOR_RENDER_DEPTH = 1
const val MAX_MULTI_FLOOR_RENDER_DEPTH = 8

/** Converts persisted render depth (0 = use safe default) into the bounded 1..8 slot count. */
fun effectiveMultiFloorRenderDepth(rawDepth: Int): Int =
    if (rawDepth <= 0) DEFAULT_MULTI_FLOOR_RENDER_DEPTH
    else rawDepth.coerceIn(MIN_MULTI_FLOOR_RENDER_DEPTH, MAX_MULTI_FLOOR_RENDER_DEPTH)

data class MultiFloorSlot(
    val floorId: String,
    val active: Boolean,
    val pinned: Boolean,
    val suppressed: Boolean,
    val candidate: Boolean,
    val touchOrder: Long,
)

data class MultiFloorDelta(
    val activated: List<String> = emptyList(),
    val deactivated: List<String> = emptyList(),
    val evicted: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = activated.isEmpty() && deactivated.isEmpty() && evicted.isEmpty()
}

/**
 * Pure slot allocator for same-screen multi-floor card rendering.
 * Keeps at most [effectiveRenderDepth] (default 3, hard cap 8) active floors; older renderable
 * floors remain tracked as lightweight placeholders and can be promoted with [expand].
 */
class WebViewMultiFloorPool(
    renderDepth: Int = DEFAULT_MULTI_FLOOR_RENDER_DEPTH,
    maxTrackedFloors: Int = 64,
) {
    val effectiveRenderDepth: Int = renderDepth.coerceIn(MIN_MULTI_FLOOR_RENDER_DEPTH, MAX_MULTI_FLOOR_RENDER_DEPTH)
    private val maxTracked = maxTrackedFloors.coerceAtLeast(effectiveRenderDepth)

    private data class Node(
        var candidate: Boolean = false,
        var pinned: Boolean = false,
        var suppressed: Boolean = false,
        var active: Boolean = false,
        var touch: Long = 0L,
    )

    private val nodes = linkedMapOf<String, Node>()
    private var clock = 0L

    @Synchronized
    fun syncCandidates(candidates: List<String>): MultiFloorDelta {
        val clean = candidates.asSequence()
            .map(String::trim)
            .filter { it.isNotBlank() && it != SESSION_FLOATING_FLOOR_ID }
            .distinct()
            .toList()
        val present = clean.toHashSet()
        nodes.forEach { (id, node) ->
            if (node.candidate && id !in present) node.candidate = false
        }
        for (id in clean) {
            val node = nodes.getOrPut(id) { Node() }
            node.candidate = true
            if (!node.pinned) node.touch = ++clock
        }
        val before = activeIdsInternal()
        val delta = recompute(before)
        val evicted = cleanupUntracked() + trimTracked()
        return delta.copy(evicted = (delta.evicted + evicted).distinct())
    }

    @Synchronized
    fun expand(floorId: String): MultiFloorDelta {
        val id = floorId.trim()
        if (id.isBlank() || id == SESSION_FLOATING_FLOOR_ID) return MultiFloorDelta()
        val before = activeIdsInternal()
        val node = nodes.getOrPut(id) { Node() }
        node.pinned = true
        node.suppressed = false
        node.touch = ++clock
        val delta = recompute(before)
        return delta.copy(evicted = (delta.evicted + trimTracked()).distinct())
    }

    @Synchronized
    fun collapse(floorId: String): MultiFloorDelta {
        val node = nodes[floorId.trim()] ?: return MultiFloorDelta()
        val before = activeIdsInternal()
        node.pinned = false
        node.suppressed = true
        return recompute(before)
    }

    @Synchronized
    fun remove(floorId: String): MultiFloorDelta {
        val id = floorId.trim()
        val before = activeIdsInternal()
        val removed = nodes.remove(id)
        val delta = recompute(before)
        return if (removed != null) delta.copy(evicted = (delta.evicted + id).distinct()) else delta
    }

    @Synchronized
    fun clear(): List<String> {
        val before = activeIdsInternal()
        nodes.clear()
        return before
    }

    @Synchronized
    fun activeFloorIds(): List<String> = activeIdsInternal()

    @Synchronized
    fun placeholderFloorIds(): List<String> = nodes.entries
        .filter { (_, node) -> !node.active && (node.candidate || node.pinned) }
        .sortedBy { it.value.touch }
        .map { it.key }

    @Synchronized
    fun isActive(floorId: String): Boolean = nodes[floorId]?.active == true

    @Synchronized
    fun isPlaceholder(floorId: String): Boolean = nodes[floorId]?.let { !it.active && (it.candidate || it.pinned) } == true

    @Synchronized
    fun slots(): List<MultiFloorSlot> = nodes.entries.sortedBy { it.value.touch }.map { (id, node) ->
        MultiFloorSlot(id, node.active, node.pinned, node.suppressed, node.candidate, node.touch)
    }

    private fun activeIdsInternal(): List<String> = nodes.entries
        .filter { it.value.active }
        .sortedBy { it.value.touch }
        .map { it.key }

    private fun recompute(beforeIds: Collection<String>): MultiFloorDelta {
        val before = beforeIds.toSet()
        val pinned = nodes.entries
            .filter { (_, node) -> node.pinned && !node.suppressed }
            .sortedByDescending { it.value.touch }
            .take(effectiveRenderDepth)
        val remaining = (effectiveRenderDepth - pinned.size).coerceAtLeast(0)
        val recent = if (remaining > 0) {
            nodes.entries
                .filter { (_, node) -> node.candidate && !node.pinned && !node.suppressed }
                .sortedByDescending { it.value.touch }
                .take(remaining)
        } else emptyList()
        val desired = (pinned + recent).map { it.key }.toSet()
        nodes.forEach { (id, node) -> node.active = id in desired }
        val activeOrdered = nodes.entries.filter { it.value.active }.sortedBy { it.value.touch }.map { it.key }
        return MultiFloorDelta(
            activated = activeOrdered.filter { it !in before },
            deactivated = before.filter { it !in desired }.sorted(),
        )
    }

    private fun cleanupUntracked(): List<String> {
        val remove = nodes.entries
            .filter { (_, node) -> !node.candidate && !node.pinned && !node.active && !node.suppressed }
            .map { it.key }
        remove.forEach(nodes::remove)
        return remove
    }

    private fun trimTracked(): List<String> {
        val evicted = mutableListOf<String>()
        while (nodes.size > maxTracked) {
            val victim = nodes.entries
                .filter { (_, node) -> !node.active }
                .minByOrNull { it.value.touch }?.key
                ?: nodes.entries.minByOrNull { it.value.touch }?.key
                ?: break
            nodes.remove(victim)
            evicted += victim
        }
        return evicted
    }
}

data class FloatingHostInput(
    val renderersActive: Boolean,
    val tavernHelperEnabled: Boolean,
    val hasActiveScripts: Boolean,
    val hasFloorHtml: Boolean,
    val hasChat: Boolean,
)

/** Decides whether the session-scoped floating/background script host must be mounted. */
object SessionFloatingHostPolicy {
    const val FLOATING_FLOOR_ID = SESSION_FLOATING_FLOOR_ID

    fun shouldMount(input: FloatingHostInput): Boolean =
        input.hasChat && input.renderersActive && input.tavernHelperEnabled &&
            input.hasActiveScripts && !input.hasFloorHtml

    fun shouldMount(
        hasActiveScripts: Boolean,
        hasFloorHtml: Boolean,
        renderersActive: Boolean = true,
        tavernHelperEnabled: Boolean = true,
        hasChat: Boolean = true,
    ): Boolean = shouldMount(
        FloatingHostInput(
            renderersActive = renderersActive,
            tavernHelperEnabled = tavernHelperEnabled,
            hasActiveScripts = hasActiveScripts,
            hasFloorHtml = hasFloorHtml,
            hasChat = hasChat,
        ),
    )
}
