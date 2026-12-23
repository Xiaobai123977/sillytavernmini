package com.stmini.app.webview

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.ViewGroup
import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import com.stmini.app.MainActivity
import com.stmini.app.StminiApplication
import com.stmini.core.model.ExtensionApprovalStatus
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayInputStream
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class WebViewChromiumTest {
    private val instrumentation: Instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test(timeout = 35_000)
    fun shellFactoryRejectsSandboxFlagsAndUnverifiedReadyEvents() {
        val app = instrumentation.targetContext.applicationContext as StminiApplication
        val inbox = LinkedBlockingQueue<JsonObject>()
        val gate = WebViewRequestInterceptor(cardResource = { path ->
            val document = when (path) {
                "/card/test-document" -> """
                    <!doctype html><script>
                    window.addEventListener('message', event => {
                      if (event.data?.type === 'stmini:init') window.parent.postMessage('fixture:init-received', '$HOST_ORIGIN');
                    });
                    window.addEventListener('load', () => window.parent.postMessage('fixture:loaded', '$HOST_ORIGIN'));
                    </script>
                """.trimIndent()
                "/card/receiver" -> WebViewBootstrapBuilder.cardHtml("fixture", "receiver", "fixture-proof", """
                    <script>
                    for (const [source, origin] of [[self, '$HOST_ORIGIN'], [parent, 'null']]) {
                      const channel = new MessageChannel();
                      self.dispatchEvent(new MessageEvent('message', {
                        source, origin, data:{type:'stmini:init', frameId:'fixture'}, ports:[channel.port2]
                      }));
                      channel.port1.close();
                    }
                    </script>
                """.trimIndent())
                else -> null
            }
            document?.let(WebViewRequestInterceptor()::cardDocument)
        })
        lateinit var native: WebMessagePort
        val view = onMain {
            WebView(app).also { webView ->
                WebViewSettingsPolicy().applyTo(webView.settings)
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val resource = gate.intercept(request.url.toString(), request.isForMainFrame).resource ?: return null
                        return WebResourceResponse(resource.mimeType, "UTF-8", 200, "OK",
                            mapOf("Content-Security-Policy" to resource.csp), ByteArrayInputStream(resource.body))
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        val ports = view.createWebMessageChannel()
                        native = ports[1]
                        native.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                                inbox.add(checkNotNull(WebViewBridgeWire.parse(message.data)))
                            }
                        })
                        view.postWebMessage(WebMessage("stmini-native", arrayOf(ports[0])), Uri.parse(HOST_ORIGIN))
                    }
                }
                webView.loadUrl(HOST_PAGE)
            }
        }
        try {
            assertEquals("ready", inbox.poll(5, TimeUnit.SECONDS)?.string("kind"))
            fun mount(sandbox: String, documentId: String = "test-document") = onMain {
                native.postMessage(WebMessage("""{"kind":"mount","frameId":"fixture","html":{"url":"$CARD_ORIGIN/card/$documentId"},"options":{"documentId":"$documentId","proof":"fixture-proof","sandbox":"$sandbox"}}"""))
            }
            listOf("allow-same-origin", "allow-popups", "allow-top-navigation", "allow-popups-to-escape-sandbox", "allow-modals", "allow-forms").forEach {
                mount("allow-scripts $it")
                assertEquals("drop", inbox.poll(3, TimeUnit.SECONDS)?.string("kind"))
                assertEquals("0", evaluate(view, "document.querySelectorAll('iframe').length"))
            }
            evaluate(view, """
                window.fixtureLoaded = false;
                window.fixtureReceived = false;
                window.addEventListener('message', event => {
                  if (event.data === 'fixture:loaded') window.fixtureLoaded = true;
                  if (event.data === 'fixture:init-received') window.fixtureReceived = true;
                });
            """.trimIndent())
            mount("allow-scripts")
            await("isolated fixture loaded") { evaluate(view, "window.fixtureLoaded") == "true" }
            evaluate(view, """
                window.fixtureCheck = () => {
                  const contentWindow = document.querySelector('iframe').contentWindow;
                  const data = {type:'stmini:ready', frameId:'fixture', documentId:'test-document'};
                  window.dispatchEvent(new MessageEvent('message', {data, source:window, origin:'null'}));
                  window.dispatchEvent(new MessageEvent('message', {data, source:contentWindow, origin:'$HOST_ORIGIN'}));
                  setTimeout(() => { window.fixtureRejectionsChecked = !window.fixtureReceived; }, 150);
                };
                fixtureCheck();
            """.trimIndent())
            await("both invalid ready events were rejected") { evaluate(view, "window.fixtureRejectionsChecked") == "true" }
            // Positive control confirms this fixture can observe the actual transfer.
            evaluate(view, """
                window.dispatchEvent(new MessageEvent('message', {
                  data:{type:'stmini:ready', frameId:'fixture', documentId:'test-document'},
                  source:document.querySelector('iframe').contentWindow, origin:'null'
                }));
            """.trimIndent())
            await("Chromium transferred the port to the opaque window") { evaluate(view, "window.fixtureReceived") == "true" }
            mount("allow-scripts", "receiver")
            val activation = inbox.poll(3, TimeUnit.SECONDS)
            assertEquals("activate", activation?.string("kind"))
            assertEquals("null", activation?.string("sourceOrigin"))
            assertEquals("receiver", activation?.string("documentId"))
            evaluate(view, """
                const duplicate = new MessageChannel();
                duplicate.port1.onmessage = () => window.duplicateAccepted = true;
                document.querySelector('iframe').contentWindow.postMessage({type:'stmini:init',frameId:'fixture'}, '*', [duplicate.port2]);
                setTimeout(() => window.duplicateCheck = !window.duplicateAccepted, 150);
            """.trimIndent())
            await("the receiver ignored a second init transfer") { evaluate(view, "window.duplicateCheck") == "true" }
        } finally { onMain { view.destroy() } }
    }

    @Test(timeout = 35_000)
    @Suppress("DEPRECATION")
    fun activityAndOpaqueCardUseRealChromiumPorts() {
        val app = instrumentation.targetContext.applicationContext as StminiApplication
        await("application bootstrap") { app.bootstrapHolder.bootstrapState.value is com.stmini.app.di.AppBootstrapState.Ready }
        val container = app.container
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var extra: StminiWebViewHost? = null
        try {
            // The production Chat route actually instantiates and starts its trusted shell.
            await("Chat shell registered") { container.webViewBridge.activeFrameCount() == 1 }
            val host = onMain {
                container.createWebViewHost(activity).also {
                    extra = it
                    activity.addContentView(it.view, ViewGroup.LayoutParams(400, 600))
                    it.loadHostPage()
                }
            }
            onMain {
                val settings = host.view.settings
                assertFalse(settings.allowFileAccess)
                assertFalse(settings.allowContentAccess)
                assertFalse(settings.allowFileAccessFromFileURLs)
                assertFalse(settings.allowUniversalAccessFromFileURLs)
                assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, settings.mixedContentMode)
                assertFalse(settings.javaScriptCanOpenWindowsAutomatically)
                assertFalse(settings.supportMultipleWindows())
                assertTrue(settings.blockNetworkLoads)
            }
            await("second shell registered") { container.webViewBridge.activeFrameCount() == 2 }
            assertEquals("null", evaluate(host.view, "window.open('https://example.invalid')"))
            hostRequest(host.view)
            val cardHtml = """
                <style>body { margin:0 }</style><div id="body" style="height:128px"></div>
                <script>
                const body = document.getElementById('body');
                window.addEventListener('stmini:ready', async () => {
                  const context = await StminiBridge.request('xiaobai.context.get');
                  if (!context.frameId || self.origin !== 'null') return;
                  try { await StminiBridge.request('xiaobai.context.get', {}, -1); }
                  catch (error) { if (error.response.status !== 'PROTOCOL_ERROR') return; }
                  try { await StminiBridge.request('test.approval'); }
                  catch (error) {
                    if (error.response.status === 'APPROVAL_REQUIRED' && error.response.approvalRequestId) {
                      setTimeout(() => { body.style.height = '310px'; }, 140);
                    }
                  }
                }, {once:true});
                </script>
            """.trimIndent()
            onMain { host.putCard("test", cardHtml, capabilities = setOf("xiaobai.context.get")) }
            await("opaque card read, protocol error, approval and resized height") {
                evaluate(host.view, "document.querySelector('iframe')?.style.height") == "\"310px\""
            }
            assertEquals("\"allow-scripts\"", evaluate(host.view, "document.querySelector('iframe').getAttribute('sandbox')"))
            assertEquals("true", evaluate(host.view, "document.querySelector('iframe').contentDocument === null"))
            val pending = container.extensionFacade.pendingApprovals.value.single { it.capability == "test.approval" }
            assertEquals(3, container.webViewBridge.activeFrameCount())
            val blobResult = java.util.concurrent.CompletableFuture<String?>()
            onMain { host.createBlobUrl("test", byteArrayOf(1, 2, 3), "image/png") { blobResult.complete(it) } }
            val url = checkNotNull(blobResult.get(3, TimeUnit.SECONDS))
            assertTrue(url.startsWith("blob:$HOST_ORIGIN/"))
            evaluate(host.view, "window.revokedUrls = []; const revokeURL = URL.revokeObjectURL; URL.revokeObjectURL = value => { revokedUrls.push(value); revokeURL(value); }; true")
            onMain {
                host.putCard("test", """
                    <style>body { margin:0 }</style><div id="body" style="height:85px"></div>
                    <script>window.addEventListener('stmini:ready', async () => {
                      const result = await StminiBridge.request('xiaobai.context.get');
                      if (result.frameId) document.getElementById('body').style.height = '190px';
                    }, {once:true});</script>
                """.trimIndent(), capabilities = setOf("xiaobai.context.get"))
            }
            await("recreated document binds and old URL is revoked") {
                evaluate(host.view, "document.querySelector('iframe')?.style.height") == "\"190px\""
            }
            assertEquals("\"$url\"", evaluate(host.view, "revokedUrls[0]"))
            onMain { host.removeCard("test") }
            await("card removed from native registration and DOM") {
                container.webViewBridge.activeFrameCount() == 2 && evaluate(host.view, "document.querySelectorAll('iframe').length") == "0"
            }
            onMain { host.close() }
            await("closed shell revoked its epoch") {
                container.webViewBridge.activeFrameCount() == 1 &&
                    container.extensionFacade.pendingApprovals.value.none { it.requestId == pending.requestId && it.status == ExtensionApprovalStatus.PENDING }
            }
        } finally {
            onMain { extra?.close(); activity.finish() }
            await("activity disposed the Chat shell") { container.webViewBridge.activeFrameCount() == 0 }
        }
    }

    @Test(timeout = 35_000)
    fun clearAndRebuildClosesOldGenerationBeforeNewHostIsReady() {
        val app = instrumentation.targetContext.applicationContext as StminiApplication
        await("application bootstrap") { app.bootstrapHolder.bootstrapState.value is com.stmini.app.di.AppBootstrapState.Ready }
        val container = app.container
        val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            await("initial Chat host ready") { container.webViewHostCoordinator.status.value.state == HostLifecycleState.READY }
            val oldStatus = container.webViewHostCoordinator.status.value
            val oldHost = checkNotNull(container.webViewHostCoordinator.currentHostForTests)
            val oldChat = com.stmini.core.model.ChatId("old-chat")
            val oldFrameId = "old-chat-frame-${SystemClock.elapsedRealtime()}"
            val oldRegistration = com.stmini.core.model.FrameRegistration.of(oldFrameId, com.stmini.core.model.FrameKind.MESSAGE_FRAME, "null", oldStatus.scopeEpoch!!, chatId = oldChat, requestedCapabilities = setOf("xiaobai.context.get"), runtimeId = oldStatus.runtimeId!!, authMode = com.stmini.core.model.OriginAuthMode.OPAQUE_WINDOW_PROXY)
            val oldHandle = (kotlinx.coroutines.runBlocking { container.webViewBridge.registerFrame(oldRegistration) } as com.stmini.core.model.DomainResult.Ok).value
            assertTrue(container.webViewBridge.bindWindowProxy(oldFrameId, "old-proxy"))
            val oldAuth = com.stmini.core.model.BridgeAuthContext.of("old-proxy", oldHandle.runtimeId, oldHandle.frameId, oldHandle.frameToken, "null", oldHandle.tokenGeneration, oldHandle.authMode)
            kotlinx.coroutines.runBlocking { container.webViewHostCoordinator.requestRebuild("instrumentation_regression") }
            assertTrue("old WebView must be physically destroyed before its generation rebuild completes", oldHost.isDestroyed)
            await("new generation ready") {
                container.webViewHostCoordinator.status.value.generation == oldStatus.generation + 1 &&
                    container.webViewHostCoordinator.status.value.state == HostLifecycleState.READY
            }
            val rebuilt = container.webViewHostCoordinator.status.value
            assertNotEquals(oldStatus.scopeEpoch, rebuilt.scopeEpoch)
            assertEquals(rebuilt.generation, container.webViewHostCoordinator.hostGeneration.value)
            assertEquals(1, container.webViewBridge.activeFrameCount())
            container.webViewHostCoordinator.submitRenderRequest(WebViewRenderRequest("after_rebuild", "<p>new epoch</p>", chatId = container.chatFacade.activeSession.value?.summary?.id))
            await("rebuilt Host mounted and registered a new frame") { container.webViewBridge.activeFrameCount() == 2 }
            val oldResponse = kotlinx.coroutines.runBlocking { container.webViewBridge.handleAuthenticatedMessage(oldAuth, "{\"requestId\":\"old\",\"frameId\":\"$oldFrameId\",\"method\":\"xiaobai.context.get\",\"scopeEpoch\":${oldStatus.scopeEpoch},\"params\":{\"chatId\":\"${oldChat.value}\"}}".toByteArray()) }
            assertTrue(oldResponse.status == com.stmini.core.model.BridgeResponseStatus.DENIED || oldResponse.status == com.stmini.core.model.BridgeResponseStatus.EXPIRED_EPOCH)
            assertEquals(HostLifecycleState.READY, container.webViewHostCoordinator.status.value.state)
        } finally {
            onMain { activity.finish() }
        }
    }

    private fun hostRequest(view: WebView) {
        evaluate(view, "StminiBridge.request('xiaobai.context.get').then(result => window.hostRoundTrip = !!result.frameId)")
        await("host bridge request returned") { evaluate(view, "window.hostRoundTrip === true") == "true" }
    }

    private fun evaluate(view: WebView, script: String): String {
        val result = java.util.concurrent.CompletableFuture<String>()
        onMain { view.evaluateJavascript(script) { result.complete(it) } }
        return result.get(3, TimeUnit.SECONDS)
    }

    private fun <T> onMain(action: () -> T): T {
        val task = FutureTask(action)
        instrumentation.runOnMainSync(task)
        return task.get(3, TimeUnit.SECONDS)
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { description }
            SystemClock.sleep(50)
        }
    }
}
