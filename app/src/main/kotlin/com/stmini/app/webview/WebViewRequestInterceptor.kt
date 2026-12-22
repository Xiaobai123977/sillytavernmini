package com.stmini.app.webview

import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException

fun interface WebViewDnsResolver {
    @Throws(UnknownHostException::class)
    fun resolve(host: String): List<InetAddress>
}

/** Classifies virtual URLs separately from network URLs and pins each approved resolution. */
class WebViewRequestInterceptor(
    private val origins: WebViewOriginPolicy = WebViewOriginPolicy(),
    private val dns: WebViewDnsResolver = WebViewDnsResolver { InetAddress.getAllByName(it).toList() },
    private val cardResource: (String) -> VirtualWebResource? = { null },
) {
    class NetworkTarget internal constructor(val uri: URI, val addresses: List<InetAddress>)
    data class Decision(val resource: VirtualWebResource? = null, val network: NetworkTarget? = null, val reason: String? = null) {
        val allowed get() = resource != null || network != null
    }
    data class VirtualWebResource(val body: ByteArray, val mimeType: String, val csp: String)

    fun intercept(url: String, mainFrame: Boolean = false): Decision {
        val uri = parseUrl(url) ?: return Decision(reason = "invalid_url")
        val origin = origins.origin(uri) ?: return Decision(reason = "invalid_origin")
        val path = uri.rawPath.ifEmpty { "/index.html" }
        if (mainFrame && !WebViewNavigationPolicy.allowsMainFrame(url)) return Decision(reason = "main_frame_denied")
        val originString = origin.toString()
        if (origins.isVirtualName(origin.host)) {
            val resource = when (originString) {
                HOST_ORIGIN -> when (path) {
                    "/index.html" -> pageResource
                    "/bootstrap.js" -> scriptResource
                    else -> null
                }
                VENDOR_ORIGIN -> if (path == "/index.js") vendorResource else null
                CARD_ORIGIN -> if (uri.rawQuery == null) cardResource(path) else null
                else -> null
            }
            return if (resource == null) Decision(reason = "virtual_resource_missing") else Decision(resource = resource)
        }
        if (!origins.allowsExternal(origin)) return Decision(reason = "external_https_denied")
        val addresses = try { dns.resolve(origin.host).toList() } catch (_: UnknownHostException) {
            return Decision(reason = "dns_failed")
        }
        return if (addresses.isNotEmpty() && addresses.all(WebViewOriginPolicy::isPublicAddress)) {
            Decision(network = NetworkTarget(uri, addresses))
        } else Decision(reason = "dns_address_denied")
    }

    /** The fetcher never returns a redirect to WebView. Cross-origin redirects are denied as well. */
    fun redirect(from: NetworkTarget, location: String): NetworkTarget? {
        val reference = parseUrl(location) ?: return null
        val url = from.uri.resolve(reference)
        val target = intercept(url.toString()).network ?: return null
        return target.takeIf { origins.origin(it.uri) == origins.origin(from.uri) }
    }

    internal fun cardDocument(html: String): VirtualWebResource =
        VirtualWebResource(html.toByteArray(), "text/html", origins.csp(CARD_ORIGIN))

    private val pageResource by lazy {
        VirtualWebResource(
            """<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><script defer src="/bootstrap.js"></script><main id="stmini-root"></main>""".toByteArray(),
            "text/html", origins.csp(HOST_ORIGIN),
        )
    }
    private val scriptResource by lazy { VirtualWebResource(WebViewBootstrapBuilder.build().toByteArray(), "application/javascript", origins.csp(HOST_ORIGIN)) }
    private val vendorResource by lazy { VirtualWebResource("'use strict';".toByteArray(), "application/javascript", origins.csp(VENDOR_ORIGIN)) }
}

internal fun parseUrl(url: String): URI? = try { URI(url) } catch (_: URISyntaxException) { null }
