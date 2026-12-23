package com.stmini.app.webview

import com.stmini.app.feature.resources.withAllowExternalHttps
import com.stmini.core.model.BridgeSecurityPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewHostCoordinatorTest {
    @Test
    fun `unattached host rebuilds requested after completion are separate generations`() = runBlocking {
        val revoked = mutableListOf<Long>()
        val coordinator = WebViewHostCoordinator { epoch -> revoked += epoch }
        coordinator.onHostStatus(0, "previous", 18L, HostLifecycleState.READY)
        assertEquals(HostLifecycleState.READY, coordinator.status.value.state)
        val a = async { coordinator.requestRebuild("first") }
        val b = async { coordinator.requestRebuild("second") }
        a.await(); b.await()
        assertEquals(2L, coordinator.hostGeneration.value)
        assertEquals(listOf(18L), revoked)
        assertEquals(HostLifecycleState.UNINITIALIZED, coordinator.status.value.state)
        coordinator.onHostStatus(0, "stale", 19L, HostLifecycleState.READY)
        assertEquals(2L, coordinator.status.value.generation)
        assertEquals(HostLifecycleState.UNINITIALIZED, coordinator.status.value.state)
    }

    @Test
    fun `rebuild requests during old host close share one deterministic flight`() = runBlocking {
        val closeEntered = CompletableDeferred<Unit>()
        val allowClose = CompletableDeferred<Unit>()
        var closeCount = 0
        val coordinator = WebViewHostCoordinator { }
        coordinator.onHostStatus(0, "old", 31L, HostLifecycleState.READY)
        coordinator.rebuildCloseOverride = {
            closeCount++
            closeEntered.complete(Unit)
            allowClose.await()
        }

        val first = async { coordinator.requestRebuild("manual") }
        closeEntered.await()
        val concurrent = listOf("renderer_gone", "renderer_gone", "chat_switch").map { reason ->
            async { coordinator.requestRebuild(reason) }
        }
        yield()
        assertEquals(0L, coordinator.hostGeneration.value)
        allowClose.complete(Unit)
        (listOf(first) + concurrent).awaitAll()

        assertEquals(1, closeCount)
        assertEquals(1L, coordinator.hostGeneration.value)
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
