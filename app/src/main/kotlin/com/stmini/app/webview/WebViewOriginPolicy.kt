package com.stmini.app.webview

import com.stmini.core.model.BridgeSecurityPolicy
import java.net.InetAddress
import java.net.URI

internal const val HOST_ORIGIN = "https://host.stmini.local"
internal const val VENDOR_ORIGIN = "https://vendor.stmini.local"
internal const val CARD_ORIGIN = "https://card.stmini.local"
internal const val HOST_PAGE = "$HOST_ORIGIN/index.html"

/** Virtual origins and allowlisted HTTPS resources share the same URL parser. */
class WebViewOriginPolicy(
    private val policy: BridgeSecurityPolicy = BridgeSecurityPolicy.of(),
    private val externalPorts: Map<String, Set<Int>> = emptyMap(),
) {
    internal data class Origin(val host: String, val port: Int) {
        override fun toString() = "https://$host" + if (port == 443) "" else ":$port"
    }

    internal fun origin(uri: URI): Origin? {
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase() ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        if (!isDnsName(host) || port !in 1..65535) return null
        if (!uri.rawAuthority.equals(host, true) && !uri.rawAuthority.equals("$host:${uri.port}", true)) return null
        return Origin(host, port)
    }

    internal fun allowsExternal(origin: Origin): Boolean = policy.allowExternalHttps &&
        origin.host in policy.allowedExternalHttpsHosts && origin.port in (externalPorts[origin.host] ?: setOf(443)) &&
        !isVirtualName(origin.host) && origin.host.substringAfterLast('.') !in setOf("localhost", "local", "internal", "home", "lan", "onion")

    internal fun isVirtualName(host: String) = host in virtualNames

    internal fun csp(origin: String): String {
        val common = "default-src 'none'; base-uri 'none'; object-src 'none'; form-action 'none'; worker-src 'none'; connect-src 'none'"
        val external = policy.allowedExternalHttpsHosts.filter(::isDnsName).flatMap { host ->
            (externalPorts[host] ?: setOf(443)).sorted().map { Origin(host, it) }
        }.filter { it.port in 1..65535 && allowsExternal(it) }.joinToString(" ")
        return when (origin) {
            HOST_ORIGIN -> "$common; frame-ancestors 'none'; script-src 'self' $VENDOR_ORIGIN; style-src 'self' 'unsafe-inline'; frame-src $CARD_ORIGIN; img-src 'self' blob:; media-src blob:"
            CARD_ORIGIN -> "$common; sandbox allow-scripts; frame-ancestors $HOST_ORIGIN; frame-src 'none'; script-src 'unsafe-inline' $VENDOR_ORIGIN; style-src 'unsafe-inline' $VENDOR_ORIGIN; img-src data: blob: $VENDOR_ORIGIN $external; media-src blob: $external; font-src $VENDOR_ORIGIN"
            else -> "$common; frame-ancestors 'none'"
        }
    }

    companion object {
        private val virtualNames = setOf("host.stmini.local", "vendor.stmini.local", "card.stmini.local")
        private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val numericLabel = Regex("(?:[0-9]+|0x[0-9a-f]*)")

        private fun isDnsName(host: String): Boolean = host.length <= 253 && '.' in host &&
            host.split('.').all(label::matches) && !numericLabel.matches(host.substringAfterLast('.'))

        internal fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isSiteLocalAddress ||
                address.isLinkLocalAddress || address.isMulticastAddress) return false
            val bytes = address.address.map { it.toInt() and 255 }
            val (a, b, c) = bytes
            return when (bytes.size) {
                4 -> a !in setOf(0, 10, 127) && a < 224 &&
                    !(a == 100 && b in 64..127 || a == 169 && b == 254 || a == 172 && b in 16..31 ||
                        a == 192 && (b == 168 || b == 0 && c in setOf(0, 2) || b == 88 && c == 99) ||
                        a == 198 && (b in 18..19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113)
                // Accept global unicast only, excluding IETF special assignments, documentation and tunneling.
                16 -> a in 0x20..0x3f && !(a == 0x20 && (b == 2 || b == 1 &&
                    (c < 2 || c == 0x0d && bytes[3] == 0xb8))) && !(a == 0x3f && b == 0xff)
                else -> false
            }
        }
    }
}
