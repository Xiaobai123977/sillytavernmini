package com.stmini.app.webview

import java.net.URI
import java.net.URISyntaxException

/** Supplies the local shell and card documents. Chromium handles every external request directly. */
class WebViewRequestInterceptor(
    private val origins: WebViewOriginPolicy = WebViewOriginPolicy(),
    private val cardResource: (String) -> VirtualWebResource? = { null },
) {
    data class Decision(val resource: VirtualWebResource? = null)
    data class VirtualWebResource(val body: ByteArray, val mimeType: String)

    fun intercept(url: String, mainFrame: Boolean = false): Decision {
        val uri = parseUrl(url) ?: return Decision()
        if (origins.origin(uri)?.toString() != HOST_ORIGIN) return Decision()
        val path = uri.rawPath.ifEmpty { "/index.html" }
        if (mainFrame && !WebViewNavigationPolicy.allowsMainFrame(url)) return Decision()
        val resource = when {
            path == "/index.html" -> pageResource
            path == "/bootstrap.js" -> scriptResource
            path.startsWith("/card/") && uri.rawQuery == null -> cardResource(path)
            else -> null
        }
        return Decision(resource)
    }

    internal fun cardDocument(html: String): VirtualWebResource = VirtualWebResource(html.toByteArray(), "text/html")

    private val pageResource by lazy {
        VirtualWebResource(
            """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><script defer src="/bootstrap.js"></script><main id="stmini-root"></main>""".toByteArray(),
            "text/html",
        )
    }
    private val scriptResource by lazy { VirtualWebResource(WebViewBootstrapBuilder.build().toByteArray(), "application/javascript") }
}

internal fun parseUrl(url: String): URI? = try { URI(url) } catch (_: URISyntaxException) { null }
