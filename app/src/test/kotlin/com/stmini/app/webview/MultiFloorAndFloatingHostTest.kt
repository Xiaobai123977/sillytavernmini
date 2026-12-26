package com.stmini.app.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MultiFloorAndFloatingHostTest {
    @Test
    fun `render depth defaults to three and is bounded between one and eight`() {
        assertEquals(3, effectiveMultiFloorRenderDepth(0))
        assertEquals(3, effectiveMultiFloorRenderDepth(-4))
        assertEquals(1, effectiveMultiFloorRenderDepth(1))
        assertEquals(7, effectiveMultiFloorRenderDepth(7))
        assertEquals(8, effectiveMultiFloorRenderDepth(12))
        assertEquals(8, effectiveMultiFloorRenderDepth(99))

        val defaultWindow = FloorWindowPolicy.forRenderDepth(0)
        assertEquals(3, defaultWindow.activeLimit)
        val cappedWindow = FloorWindowPolicy.forRenderDepth(20)
        assertEquals(8, cappedWindow.activeLimit)
        val shallowWindow = FloorWindowPolicy.forRenderDepth(2)
        repeat(4) { shallowWindow.put("floor-$it", "s$it") }
        assertEquals(2, shallowWindow.floors().count { it.active })
        assertFalse(shallowWindow.floors().first { it.id == "floor-0" }.active)
        assertTrue(shallowWindow.floors().last { it.id == "floor-3" }.active)
    }

    @Test
    fun `multi floor pool retains recent slots and promotes expanded old floors with bounded eviction`() {
        val pool = WebViewMultiFloorPool()
        assertEquals(3, pool.effectiveRenderDepth)
        val first = pool.syncCandidates(listOf("f1", "f2", "f3", "f4", "f5"))
        assertEquals(listOf("f3", "f4", "f5"), pool.activeFloorIds())
        assertEquals(listOf("f1", "f2"), pool.placeholderFloorIds())
        assertEquals(listOf("f3", "f4", "f5"), first.activated)
        assertEquals(3, pool.slots().count { it.active })

        // Clicking an older floor pins and promotes it, evicting the oldest active recent slot.
        val expanded = pool.expand("f1")
        assertEquals(setOf("f1", "f4", "f5"), pool.activeFloorIds().toSet())
        assertEquals(listOf("f3"), expanded.deactivated)
        assertTrue(pool.slots().first { it.floorId == "f1" }.pinned)

        val secondExpand = pool.expand("f2")
        assertEquals(setOf("f1", "f2", "f5"), pool.activeFloorIds().toSet())
        assertEquals(listOf("f4"), secondExpand.deactivated)
        assertEquals(3, pool.activeFloorIds().size)

        // Syncing after a new message keeps pinned floors and promotes the newest candidate.
        pool.syncCandidates(listOf("f5", "f6"))
        assertEquals(setOf("f1", "f2", "f6"), pool.activeFloorIds().toSet())

        // Collapsing a floor deactivates it; further syncs keep it suppressed until expanded again.
        pool.collapse("f1")
        assertFalse(pool.isActive("f1"))
        pool.syncCandidates(listOf("f5", "f6"))
        assertFalse(pool.isActive("f1"))
        assertTrue(pool.activeFloorIds().size <= 3)

        pool.expand("f1")
        assertTrue(pool.isActive("f1"))

        val removed = pool.remove("f5")
        assertTrue("f5" in removed.evicted)
        val cleared = pool.clear()
        assertTrue(cleared.contains("f1"))
        assertTrue(pool.activeFloorIds().isEmpty())
    }

    @Test
    fun `multi floor pool caps active slots at eight even for deep history`() {
        val pool = WebViewMultiFloorPool(renderDepth = 50)
        assertEquals(8, pool.effectiveRenderDepth)
        val floors = (1..12).map { "floor-$it" }
        pool.syncCandidates(floors)
        assertEquals(floors.takeLast(8), pool.activeFloorIds())
        assertEquals(4, pool.placeholderFloorIds().size)
    }

    @Test
    fun `session floating host mounts only for active background scripts without floor html`() {
        assertEquals("__stmini_session_floating__", SESSION_FLOATING_FLOOR_ID)
        assertEquals("__stmini_session_floating__", SessionFloatingHostPolicy.FLOATING_FLOOR_ID)
        assertTrue(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = true))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = false, hasFloorHtml = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, renderersActive = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, tavernHelperEnabled = false))
        assertFalse(SessionFloatingHostPolicy.shouldMount(hasActiveScripts = true, hasFloorHtml = false, hasChat = false))
    }

    @Test
    fun `touch arbiter captures horizontal drags and card scrolling but releases at vertical edges`() {
        val arbiter = WebViewTouchArbiter(touchSlopPx = 8f)
        assertEquals(TouchArbiterDecision.OBSERVE, arbiter.onTouch(TouchPhase.DOWN, 100f, 100f))
        assertFalse(arbiter.shouldDisallowParentIntercept())
        assertEquals(TouchArbiterDecision.OBSERVE, arbiter.onTouch(TouchPhase.MOVE, 103f, 101f))
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, arbiter.onTouch(TouchPhase.MOVE, 130f, 103f))
        assertTrue(arbiter.shouldDisallowParentIntercept())
        assertEquals(WebViewTouchArbiter.Mode.CARD_HORIZONTAL, arbiter.mode)
        assertEquals(TouchArbiterDecision.OBSERVE, arbiter.onTouch(TouchPhase.UP, 130f, 103f))
        assertFalse(arbiter.shouldDisallowParentIntercept())

        val scrollableMiddle = WebViewTouchArbiter.ContentScrollState(
            canScrollVertically = true, atTop = false, atBottom = false,
        )
        arbiter.onTouch(TouchPhase.DOWN, 50f, 50f)
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, arbiter.onTouch(TouchPhase.MOVE, 50f, 90f, scrollableMiddle))
        assertEquals(WebViewTouchArbiter.Mode.CARD_VERTICAL, arbiter.mode)
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, arbiter.onTouch(TouchPhase.MOVE, 50f, 120f, scrollableMiddle))
        // Reaching the top edge mid-gesture hands the rest of the drag back to the outer LazyColumn.
        val atTop = scrollableMiddle.copy(atTop = true)
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, arbiter.onTouch(TouchPhase.MOVE, 50f, 140f, atTop))
        assertEquals(WebViewTouchArbiter.Mode.PARENT_VERTICAL, arbiter.mode)
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, arbiter.onTouch(TouchPhase.MOVE, 50f, 160f, scrollableMiddle))
        arbiter.onTouch(TouchPhase.UP, 50f, 160f)
        assertEquals(WebViewTouchArbiter.Mode.IDLE, arbiter.mode)

        // Vertical drag starting at the top edge or on a non-scrollable card goes to the parent list.
        arbiter.onTouch(TouchPhase.DOWN, 10f, 10f)
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, arbiter.onTouch(TouchPhase.MOVE, 10f, 40f, atTop))
        arbiter.onTouch(TouchPhase.DOWN, 10f, 10f)
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, arbiter.onTouch(TouchPhase.MOVE, 10f, 40f))
        // Dragging upward at the bottom edge also releases to the parent.
        arbiter.onTouch(TouchPhase.DOWN, 10f, 200f)
        val atBottom = scrollableMiddle.copy(atBottom = true)
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, arbiter.onTouch(TouchPhase.MOVE, 10f, 150f, atBottom))

        // Over-scroll clamp releases a vertical card gesture, while horizontal over-scroll keeps card capture.
        val horizontal = WebViewTouchArbiter()
        horizontal.onTouch(TouchPhase.DOWN, 0f, 0f)
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, horizontal.onTouch(TouchPhase.MOVE, 30f, 2f))
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, horizontal.onOverScrolled(clampedX = true, clampedY = false))
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, horizontal.onOverScrolled(clampedX = false, clampedY = true))

        val vertical = WebViewTouchArbiter()
        vertical.onTouch(TouchPhase.DOWN, 0f, 0f)
        assertEquals(TouchArbiterDecision.CAPTURE_CARD, vertical.onTouch(TouchPhase.MOVE, 0f, 30f, scrollableMiddle))
        assertEquals(TouchArbiterDecision.RELEASE_TO_PARENT, vertical.onOverScrolled(clampedX = false, clampedY = true))
    }

    @Test
    fun `height tracker applies growth immediately and coalesces shrink jitter`() {
        var now = 100L
        val tracker = HeightReportTracker(nowMs = { now })
        val key = HeightReportTracker.Key("card-details", 3)
        assertEquals(300, tracker.accept(HeightReportTracker.Report(key, 300, sequence = 1, contentRevision = 1))?.height)

        // Expanding <details> inside the throttle window must not be clipped.
        now = 110L
        assertEquals(520, tracker.accept(HeightReportTracker.Report(key, 520, sequence = 2, contentRevision = 2))?.height)

        // Collapsing panels inside the throttle window is coalesced to the newest height.
        now = 120L
        assertEquals(null, tracker.accept(HeightReportTracker.Report(key, 280, sequence = 3, contentRevision = 3)))
        now = 125L
        assertEquals(null, tracker.accept(HeightReportTracker.Report(key, 240, sequence = 4, contentRevision = 4)))
        assertEquals(240, tracker.flush(key, force = true)?.height)

        // Switching tabs grows again after the shrink: growth still applies immediately.
        now = 130L
        assertEquals(600, tracker.accept(HeightReportTracker.Report(key, 600, sequence = 5, contentRevision = 5))?.height)

        // Tiny jitter under hysteresis is suppressed until the trailing flush, which ignores it.
        now = 200L
        assertEquals(null, tracker.accept(HeightReportTracker.Report(key, 599, sequence = 6, contentRevision = 6)))
        assertEquals(null, tracker.flush(key, force = true))
        now = 140L
        assertEquals(null, tracker.accept(HeightReportTracker.Report(key, 450, sequence = 7, contentRevision = 7)))
        now = 205L
        assertEquals(450, tracker.flush(key)?.height)
    }
}
