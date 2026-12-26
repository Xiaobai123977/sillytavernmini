package com.stmini.app.webview

import java.net.URI
import java.net.URISyntaxException

/**
 * Supplies the local shell, card documents, and HOST_ORIGIN virtual local assets
 * (CharX `assets/`, PNG `chara-ext-asset_*`, character/user avatars, and local media blobs).
 * Chromium handles every external http/https request directly without interference.
 */
class WebViewRequestInterceptor(
    private val origins: WebViewOriginPolicy = WebViewOriginPolicy(),
    private val cardResource: (String) -> VirtualWebResource? = { null },
    private val localAssetResolver: WebViewLocalAssetResolver? = null,
) {
    data class Decision(val resource: VirtualWebResource? = null)
    data class VirtualWebResource(
        val body: ByteArray,
        val mimeType: String,
        val statusCode: Int = 200,
        val reasonPhrase: String = "OK",
        val cacheControl: String = "no-store",
    )

    fun intercept(url: String, mainFrame: Boolean = false): Decision {
        val uri = parseUrl(url) ?: return Decision()
        if (origins.origin(uri)?.toString() != HOST_ORIGIN) return Decision()
        val path = uri.rawPath.ifEmpty { "/index.html" }
        if (mainFrame && !WebViewNavigationPolicy.allowsMainFrame(url)) return Decision()
        val resource = when {
            path == "/index.html" -> pageResource
            path == "/bootstrap.js" -> scriptResource
            path.startsWith("/card/") -> cardResource(path)
            WebViewLocalAssetRoutes.isLocalAssetPath(path) -> resolveLocalAsset(path)
            else -> null
        }
        return Decision(resource)
    }

    internal fun cardDocument(html: String): VirtualWebResource = VirtualWebResource(html.toByteArray(), "text/html")

    private fun resolveLocalAsset(path: String): VirtualWebResource {
        val payload = localAssetResolver?.resolve(path) ?: return notFoundResource
        return VirtualWebResource(
            body = payload.bytes,
            mimeType = payload.mimeType,
            statusCode = 200,
            reasonPhrase = "OK",
            cacheControl = payload.cacheControl,
        )
    }

    private val notFoundResource = VirtualWebResource(
        body = ByteArray(0),
        mimeType = "text/plain",
        statusCode = 404,
        reasonPhrase = "Not Found",
        cacheControl = "no-store",
    )

    private val pageResource by lazy {
        VirtualWebResource(
            """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><script defer src="/bootstrap.js"></script><main id="stmini-root"></main>""".toByteArray(),
            "text/html",
        )
    }
    private val scriptResource by lazy { VirtualWebResource(WebViewBootstrapBuilder.build().toByteArray(), "application/javascript") }
}

internal fun parseUrl(url: String): URI? = try {
    URI(url)
} catch (_: URISyntaxException) {
    if (url.contains(' ') && !url.contains('\r') && !url.contains('\n')) {
        try { URI(url.replace(" ", "%20")) } catch (_: URISyntaxException) { null }
    } else {
        null
    }
}
