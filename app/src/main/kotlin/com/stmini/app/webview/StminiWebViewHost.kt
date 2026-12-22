package com.stmini.app.webview

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.OriginAuthMode
import com.stmini.core.model.WebViewBridgePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Hardened Android WebView shell. The core bridge remains platform independent. */
@SuppressLint("SetJavaScriptEnabled")
class StminiWebViewHost(
    private val webView: WebView,
    private val bridge: WebViewBridgePort,
    private val interceptor: WebViewRequestInterceptor = WebViewRequestInterceptor(),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var nativePort: WebMessagePort? = null

    init {
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            domStorageEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val decision = interceptor.intercept(request.url.toString())
                val resource = decision.resource
                if (resource != null) {
                    val headers = linkedMapOf("Content-Security-Policy" to (interceptor.cspFor(request.url.toString()) ?: "default-src 'none'"), "X-Content-Type-Options" to "nosniff")
                    return WebResourceResponse(resource.mimeType, resource.encoding, 200, "OK", headers, ByteArrayInputStream(resource.body))
                }
                if (!decision.allowed) return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", mapOf("Content-Security-Policy" to "default-src 'none'"), ByteArrayInputStream(ByteArray(0)))
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !interceptor.intercept(request.url.toString()).allowed
        }
    }

    fun loadHostPage() {
        webView.loadUrl("https://host.stmini.local/index.html")
        webView.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) { attachNativePort() }
        })
    }

    private fun attachNativePort() {
        nativePort?.close()
        val ports = webView.createWebMessageChannel()
        val native = ports[1]
        native.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                val raw = message.data ?: return
                runCatching {
                    val json = JSONObject(raw)
                    val authMode = if (json.optString("sourceOrigin") == "null") OriginAuthMode.OPAQUE_WINDOW_PROXY else OriginAuthMode.STANDARD_ORIGIN
                    val auth = BridgeAuthContext.of(
                        json.getString("windowProxyId"), json.getString("runtimeId"), json.getString("frameId"),
                        json.getString("frameToken"), json.getString("sourceOrigin"), json.getLong("tokenGeneration"), authMode,
                    )
                    val bytes = json.getString("data").toByteArray(Charsets.UTF_8)
                    scope.launch {
                        val response = bridge.handleAuthenticatedMessage(auth, bytes)
                        port.postMessage(WebMessage(JSONObject()
                            .put("requestId", response.requestId).put("status", response.status.name)
                            .put("payload", response.payload?.root?.toString()).put("errorCode", response.errorCode)
                            .put("errorMessage", response.errorMessage).toString()))
                    }
                }
            }
        })
        nativePort = native
        webView.postWebMessage(WebMessage("stmini-native", arrayOf(ports[0])), Uri.parse("https://host.stmini.local"))
        webView.evaluateJavascript(WebViewBootstrapBuilder.build(), null)
    }

    override fun close() {
        nativePort?.close()
        nativePort = null
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        webView.stopLoading()
        webView.webViewClient = WebViewClient()
        webView.destroy()
    }
}
