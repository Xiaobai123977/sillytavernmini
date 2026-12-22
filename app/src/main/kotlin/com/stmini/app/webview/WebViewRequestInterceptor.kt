package com.stmini.app.webview

import com.stmini.core.model.BridgeSecurityPolicy
import java.net.URI

/** JVM-only URL gate used by Android WebViewClient and policy tests. */
class WebViewRequestInterceptor(
    private val policy: BridgeSecurityPolicy = BridgeSecurityPolicy.of(),
    private val origins: WebViewOriginPolicy = WebViewOriginPolicy(policy = policy),
    private val resources: Map<String, VirtualWebResource> = defaultResources(),
) {
    data class Decision(val allowed: Boolean, val resource: VirtualWebResource? = null, val reason: String? = null)
    data class VirtualWebResource(val body: ByteArray, val mimeType: String, val encoding: String = "UTF-8")

    fun intercept(url: String): Decision {
        val uri = runCatching { URI(url) }.getOrNull() ?: return Decision(false, reason = "invalid_url")
        val scheme = uri.scheme?.lowercase() ?: return Decision(false, reason = "missing_scheme")
        if (scheme in setOf("file", "content", "javascript")) return Decision(false, reason = "blocked_scheme")
        if (scheme == "http") return Decision(false, reason = "mixed_content")
        if (scheme != "https") return Decision(false, reason = "unsupported_scheme")
        val host = uri.host ?: return Decision(false, reason = "missing_host")
        if (origins.isVirtualHost(host) || origins.isVirtualVendor(host)) {
            val key = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/index.html").let { if (it.startsWith('/')) it else "/$it" }
            val resource = resources["${host.lowercase()}$key"]
                ?: return Decision(false, reason = "virtual_resource_missing")
            return Decision(true, resource)
        }
        return if (origins.allowsExternalHttps(host)) Decision(true) else Decision(false, reason = "external_https_denied")
    }

    fun cspFor(url: String): String? = runCatching { URI(url) }.getOrNull()?.host?.let {
        when {
            origins.isVirtualHost(it) -> origins.csp(false)
            origins.isVirtualVendor(it) -> origins.csp(true)
            else -> null
        }
    }

    companion object {
        fun defaultResources(): Map<String, VirtualWebResource> = mapOf(
            "host.stmini.local/index.html" to VirtualWebResource(
                "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"></head><body><main id=\"stmini-root\"></main></body></html>".toByteArray(),
                "text/html",
            ),
            "vendor.stmini.local/index.js" to VirtualWebResource("'use strict';".toByteArray(), "application/javascript"),
        )
    }
}
