package com.stmini.app.webview

import com.stmini.app.feature.resources.withAllowExternalHttps
import com.stmini.core.model.BridgeSecurityPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewHostCoordinatorTest {
    @Test
    fun `unattached host rebuild advances generation once and stale status is ignored`() = runBlocking {
        val revoked = mutableListOf<Long>()
        val coordinator = WebViewHostCoordinator { epoch -> revoked += epoch }
        coordinator.onHostStatus(0, "previous", 18L, HostLifecycleState.READY)
        assertEquals(HostLifecycleState.READY, coordinator.status.value.state)
        val a = async { coordinator.requestRebuild("first") }
        val b = async { coordinator.requestRebuild("second") }
        a.await(); b.await()
        assertEquals(1L, coordinator.hostGeneration.value)
        assertEquals(listOf(18L), revoked)
        assertEquals(HostLifecycleState.UNINITIALIZED, coordinator.status.value.state)
        coordinator.onHostStatus(0, "stale", 19L, HostLifecycleState.READY)
        assertEquals(1L, coordinator.status.value.generation)
        assertEquals(HostLifecycleState.UNINITIALIZED, coordinator.status.value.state)
    }

    @Test
    fun `only the most recent render request remains buffered before ready`() {
        // The host is not attached until Compose creates its generation, so the current
        // pending request is delivered through this public API when it becomes ready.
        val coordinator = WebViewHostCoordinator { }
        val latest = WebViewRenderRequest("floor_b", "<p>b</p>")
        coordinator.submitRenderRequest(WebViewRenderRequest("floor_a", "<p>a</p>"))
        coordinator.submitRenderRequest(latest)
        assertEquals(latest, coordinator.pendingRenderRequest)
        val initial = BridgeSecurityPolicy.of(
            maxMessageBytes = 1111, maxJsonDepth = 12, maxIdentifierLength = 72,
            maxStringValueLength = 3333, requestTimeoutMs = 4567,
            allowExternalHttps = false, allowedExternalHttpsHosts = setOf("cdn.example", "assets.example"),
        )
        val enabled = initial.withAllowExternalHttps(true)
        assertEquals(initial.maxMessageBytes, enabled.maxMessageBytes)
        assertEquals(initial.maxJsonDepth, enabled.maxJsonDepth)
        assertEquals(initial.maxIdentifierLength, enabled.maxIdentifierLength)
        assertEquals(initial.maxStringValueLength, enabled.maxStringValueLength)
        assertEquals(initial.requestTimeoutMs, enabled.requestTimeoutMs)
        assertEquals(initial.allowedExternalHttpsHosts, enabled.allowedExternalHttpsHosts)
        assertTrue(enabled.allowExternalHttps)
        val disabled = enabled.withAllowExternalHttps(false)
        assertFalse(disabled.allowExternalHttps)
        assertEquals(enabled.maxMessageBytes, disabled.maxMessageBytes)
    }
}
