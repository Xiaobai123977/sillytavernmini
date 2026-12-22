package com.stmini.app.webview

import com.stmini.core.model.BridgeSecurityPolicy

/** Origin and CSP rules for the trusted shell, bundled vendor resources, and opaque card frames. */
class WebViewOriginPolicy(
    val hostOrigin: String = "https://host.stmini.local",
    val vendorOrigin: String = "https://vendor.stmini.local",
    private val policy: BridgeSecurityPolicy = BridgeSecurityPolicy.of(),
) {
    fun csp(vendorPath: Boolean = false): String {
        val connect = buildList {
            add("'self'")
            if (!vendorPath) add(vendorOrigin)
            if (policy.allowExternalHttps) policy.allowedExternalHttpsHosts.sorted().forEach { add("https://$it") }
        }.joinToString(" ")
        val script = if (vendorPath) "'self'" else "'self' $vendorOrigin"
        val frame = if (vendorPath) "'none'" else hostOrigin
        return "default-src 'none'; base-uri 'none'; object-src 'none'; frame-ancestors 'none'; form-action 'none'; script-src $script; style-src 'self' 'unsafe-inline' $vendorOrigin; img-src 'self' data: blob: $vendorOrigin; font-src 'self' data: $vendorOrigin; connect-src $connect; frame-src $frame; media-src 'self' blob: $vendorOrigin"
    }

    fun isVirtualHost(host: String?): Boolean = host.equals("host.stmini.local", true)
    fun isVirtualVendor(host: String?): Boolean = host.equals("vendor.stmini.local", true)

    fun allowsExternalHttps(host: String?): Boolean = policy.allowExternalHttps &&
        host?.lowercase() in policy.allowedExternalHttpsHosts
}
