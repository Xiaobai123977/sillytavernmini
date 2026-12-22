package com.stmini.app.webview

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Chromium never performs the network request. TLS still uses the original HTTPS hostname. */
internal class WebViewExternalResources(private val interceptor: WebViewRequestInterceptor) {
    internal data class Resource(val mime: String, val body: ByteArray)

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .protocols(listOf(Protocol.HTTP_1_1))
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    @Throws(IOException::class)
    fun get(initial: WebViewRequestInterceptor.NetworkTarget): Resource? {
        var target = initial
        repeat(4) {
            val pinned = target
            val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
            val pinnedClient = client.newBuilder().connectionPool(pool).dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (!hostname.equals(pinned.uri.host, true)) throw UnknownHostException(hostname)
                    return pinned.addresses
                }
            }).build()
            val request = Request.Builder().url(pinned.uri.toASCIIString()).get().build()
            pinnedClient.newCall(request).execute().use { response ->
                if (response.code in REDIRECT_CODES) {
                    target = response.header("Location")?.let { interceptor.redirect(pinned, it) } ?: return null
                } else {
                    if (!response.isSuccessful) return null
                    val body = response.body ?: return null
                    val type = body.contentType() ?: return null
                    val mime = "${type.type}/${type.subtype}"
                    if (mime !in SAFE_MEDIA_TYPES || body.contentLength() > MAX_BYTES) return null
                    val source = body.source()
                    if (source.request(MAX_BYTES + 1)) return null
                    return Resource(mime, source.readByteArray())
                }
            }
        }
        return null
    }

    companion object {
        private const val MAX_BYTES = 4L * 1024 * 1024
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SAFE_MEDIA_TYPES = setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/avif", "audio/mpeg", "audio/ogg", "video/mp4", "video/webm")
    }
}
