package com.stmini.app.webview

enum class TouchPhase { DOWN, MOVE, UP, CANCEL }

enum class TouchArbiterDecision { OBSERVE, CAPTURE_CARD, RELEASE_TO_PARENT }

/**
 * Pure nested-scroll gesture arbiter for card WebViews embedded in a Compose LazyColumn.
 * Horizontal drags and in-card vertical scrolling stay inside the card; reaching the top/bottom
 * edge or a non-scrollable vertical surface releases the gesture to the outer chat list.
 */
class WebViewTouchArbiter(
    private val touchSlopPx: Float = 8f,
    private val horizontalRatio: Float = 1.05f,
) {
    data class ContentScrollState(
        val canScrollHorizontally: Boolean = false,
        val canScrollVertically: Boolean = false,
        val atTop: Boolean = true,
        val atBottom: Boolean = true,
    )

    enum class Mode { IDLE, OBSERVING, CARD_VERTICAL, CARD_HORIZONTAL, PARENT_VERTICAL }

    var mode: Mode = Mode.IDLE
        private set

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var decided = false

    init {
        require(touchSlopPx > 0f && horizontalRatio > 0f) { "Touch thresholds must be positive" }
    }

    fun reset() {
        mode = Mode.IDLE
        downX = 0f
        downY = 0f
        lastX = 0f
        lastY = 0f
        decided = false
    }

    fun shouldDisallowParentIntercept(): Boolean =
        mode == Mode.CARD_VERTICAL || mode == Mode.CARD_HORIZONTAL

    fun onTouch(
        phase: TouchPhase,
        x: Float,
        y: Float,
        content: ContentScrollState = ContentScrollState(),
    ): TouchArbiterDecision {
        when (phase) {
            TouchPhase.DOWN -> {
                reset()
                downX = x
                downY = y
                lastX = x
                lastY = y
                mode = Mode.OBSERVING
                return TouchArbiterDecision.OBSERVE
            }
            TouchPhase.UP, TouchPhase.CANCEL -> {
                val release = mode == Mode.PARENT_VERTICAL
                reset()
                return if (release) TouchArbiterDecision.RELEASE_TO_PARENT else TouchArbiterDecision.OBSERVE
            }
            TouchPhase.MOVE -> Unit
        }

        val stepDx = x - lastX
        val stepDy = y - lastY
        lastX = x
        lastY = y

        if (!decided) {
            val totalDx = x - downX
            val totalDy = y - downY
            val absX = kotlin.math.abs(totalDx)
            val absY = kotlin.math.abs(totalDy)
            if (absX < touchSlopPx && absY < touchSlopPx) return TouchArbiterDecision.OBSERVE
            decided = true
            if (absX >= absY * horizontalRatio) {
                mode = Mode.CARD_HORIZONTAL
                return TouchArbiterDecision.CAPTURE_CARD
            }
            return decideVertical(stepDy, content)
        }

        return when (mode) {
            Mode.CARD_HORIZONTAL -> TouchArbiterDecision.CAPTURE_CARD
            Mode.CARD_VERTICAL -> {
                val atEdge = (stepDy > 0f && (!content.canScrollVertically || content.atTop)) ||
                    (stepDy < 0f && (!content.canScrollVertically || content.atBottom))
                if (atEdge) {
                    mode = Mode.PARENT_VERTICAL
                    TouchArbiterDecision.RELEASE_TO_PARENT
                } else {
                    TouchArbiterDecision.CAPTURE_CARD
                }
            }
            Mode.PARENT_VERTICAL -> TouchArbiterDecision.RELEASE_TO_PARENT
            Mode.IDLE, Mode.OBSERVING -> TouchArbiterDecision.OBSERVE
        }
    }

    private fun decideVertical(stepDy: Float, content: ContentScrollState): TouchArbiterDecision {
        // Finger moving down (stepDy > 0) scrolls content toward its top edge.
        val towardTop = stepDy > 0f
        val blockedAtEdge = !content.canScrollVertically ||
            (towardTop && content.atTop) ||
            (!towardTop && content.atBottom)
        if (blockedAtEdge) {
            mode = Mode.PARENT_VERTICAL
            return TouchArbiterDecision.RELEASE_TO_PARENT
        }
        mode = Mode.CARD_VERTICAL
        return TouchArbiterDecision.CAPTURE_CARD
    }

    /** Called when the inner WebView reports an over-scroll clamp at its top/bottom boundary. */
    fun onOverScrolled(clampedX: Boolean, clampedY: Boolean): TouchArbiterDecision {
        if (clampedY) {
            mode = Mode.PARENT_VERTICAL
            return TouchArbiterDecision.RELEASE_TO_PARENT
        }
        return when (mode) {
            Mode.CARD_VERTICAL, Mode.CARD_HORIZONTAL -> TouchArbiterDecision.CAPTURE_CARD
            Mode.PARENT_VERTICAL -> TouchArbiterDecision.RELEASE_TO_PARENT
            Mode.IDLE, Mode.OBSERVING -> {
                if (clampedX) mode = Mode.IDLE
                TouchArbiterDecision.OBSERVE
            }
        }
    }
}
