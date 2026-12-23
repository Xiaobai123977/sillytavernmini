package com.stmini.app.webview

import java.net.URI

internal const val HOST_ORIGIN = "https://appassets.androidplatform.net"
internal const val HOST_PAGE = "$HOST_ORIGIN/index.html"

/** Parser for the one local WebView document origin. */
class WebViewOriginPolicy {
    internal data class Origin(val host: String, val port: Int) {
        override fun toString() = "https://$host" + if (port == 443) "" else ":$port"
    }

    internal fun origin(uri: URI): Origin? {
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase() ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        if (port !in 1..65535) return null
        return Origin(host, port)
    }

    internal fun isVirtualName(host: String): Boolean = host.equals("appassets.androidplatform.net", true)
}
