package com.stmini.core.llm

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale

/** SSRF policy matching SillyTavern's private request agent, with DNS pinning. */
class PrivateRequestFilter(
    val policy: Policy = Policy(),
) {
    data class Policy(
        val enabled: Boolean = true,
        val allowedRanges: List<String> = emptyList(),
        val bypassHosts: Set<String> = emptySet(),
        val allowUnresolvedHosts: Boolean = false,
        val requestProxyEnabled: Boolean = false,
    ) {
        init {
            allowedRanges.forEach { Cidr.parse(it) }
        }
    }

    private val allowlist = policy.allowedRanges.map(Cidr::parse)
    private val bypass = policy.bypassHosts.map { it.lowercase(Locale.ROOT) }.toSet()

    fun isPrivate(address: String): Boolean = classify(parseAddress(address)) != null

    fun isAllowed(address: String): Boolean = allowlist.any { it.matches(parseAddress(address)) }

    fun checkAddress(address: String, strict: Boolean = false) {
        if (!policy.enabled) return
        val normalized = parseAddress(address)
        val kind = classify(normalized)
        if (kind != null && (strict || !isAllowed(address))) {
            throw PrivateRequestBlockedException("Blocked request to private IP address: $address")
        }
    }

    /** Checks every DNS answer. The returned list is the set used by OkHttp for the socket. */
    fun checkResolved(host: String, addresses: List<InetAddress>, strict: Boolean = false): List<InetAddress> {
        if (!policy.enabled) return addresses
        if (!strict && host.lowercase(Locale.ROOT) in bypass) return addresses
        if (addresses.isEmpty()) {
            if (policy.allowUnresolvedHosts && !strict) return addresses
            throw PrivateRequestBlockedException("Unable to resolve host: $host")
        }
        addresses.forEach { address -> checkAddress(address.hostAddress, strict) }
        return addresses
    }

    fun dns(strict: Boolean = false): Dns = if (policy.enabled) dns(strict, Dns.SYSTEM) else Dns.SYSTEM

    fun clientBuilder(strict: Boolean = false): OkHttpClient.Builder = OkHttpClient.Builder().apply {
        if (policy.enabled) dns(dns(strict))
    }

    /** Builds on the supplied client so its timeouts, interceptors, proxy, TLS and EventListener remain active. */
    fun clientBuilder(baseClient: OkHttpClient, strict: Boolean = false): OkHttpClient.Builder = baseClient.newBuilder().apply {
        val proxyType = baseClient.proxy?.type()
        val proxyOwnsRouting = policy.enabled && policy.requestProxyEnabled && (proxyType == Proxy.Type.HTTP || proxyType == Proxy.Type.SOCKS)
        if (policy.enabled && !proxyOwnsRouting) dns(dns(strict, baseClient.dns))
    }

    private fun dns(strict: Boolean, delegate: Dns): Dns = FilteringDns(this, strict, delegate)

    private fun parseAddress(raw: String): InetAddress {
        val value = raw.trim().removePrefix("[").removeSuffix("]")
        require(isIpLiteral(value)) { "Expected an IP address: $raw" }
        return InetAddress.getByName(value)
    }

    companion object {
        private val ipv4Pattern = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")

        fun isIpLiteral(value: String): Boolean {
            val unbracketed = value.removePrefix("[").removeSuffix("]")
            if (ipv4Pattern.matches(unbracketed)) {
                return unbracketed.split('.').all { it.toIntOrNull() in 0..255 }
            }
            return unbracketed.contains(':') && runCatching { InetAddress.getByName(unbracketed) }.isSuccess
        }

        private fun classify(address: InetAddress): String? {
            val bytes = normalizedBytes(address)
            if (bytes.size == 4) {
                val n = bytes.map { it.toInt() and 0xff }
                return when {
                    n[0] == 0 -> "unspecified"
                    n[0] == 10 -> "private"
                    n[0] == 100 && n[1] in 64..127 -> "carrier-grade-nat"
                    n[0] == 127 -> "loopback"
                    n[0] == 169 && n[1] == 254 -> "link-local"
                    n[0] == 172 && n[1] in 16..31 -> "private"
                    n[0] == 192 && n[1] == 168 -> "private"
                    n[0] == 192 && n[1] == 0 && n[2] == 0 -> "special-use"
                    n[0] == 198 && n[1] in 18..19 -> "benchmark"
                    n[0] in 224..255 -> "multicast-or-reserved"
                    else -> null
                }
            }
            val first = (bytes[0].toInt() and 0xff)
            val second = (bytes[1].toInt() and 0xff)
            return when {
                bytes.all { it.toInt() == 0 } -> "unspecified"
                bytes.dropLast(1).all { it.toInt() == 0 } && bytes.last().toInt() == 1 -> "loopback"
                first and 0xfe == 0xfc -> "unique-local"
                first == 0xfe && second and 0xc0 == 0x80 -> "link-local"
                else -> null
            }
        }

        private fun normalizedBytes(address: InetAddress): ByteArray {
            val bytes = address.address
            if (bytes.size == 16 && bytes.copyOfRange(0, 10).all { it.toInt() == 0 } &&
                bytes[10].toInt() == 0xff.toByte().toInt() && bytes[11].toInt() == 0xff.toByte().toInt()) {
                return bytes.copyOfRange(12, 16)
            }
            return bytes
        }
    }

    private class FilteringDns(
        private val filter: PrivateRequestFilter,
        private val strict: Boolean,
        private val delegate: Dns,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = try {
                delegate.lookup(hostname)
            } catch (error: Exception) {
                if (filter.policy.allowUnresolvedHosts && !strict) return emptyList()
                throw PrivateRequestBlockedException("Unable to resolve host: $hostname", error)
            }
            return filter.checkResolved(hostname, addresses, strict)
        }
    }

    class PrivateRequestBlockedException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    private data class Cidr(val network: ByteArray, val prefixLength: Int) {
        fun matches(address: InetAddress): Boolean {
            val target = normalizedBytes(address)
            if (target.size != network.size) return false
            val fullBytes = prefixLength / 8
            val remaining = prefixLength % 8
            if (!target.copyOfRange(0, fullBytes).contentEquals(network.copyOfRange(0, fullBytes))) return false
            if (remaining == 0) return true
            val mask = (0xff shl (8 - remaining)) and 0xff
            return target[fullBytes].toInt() and mask == network[fullBytes].toInt() and mask
        }

        companion object {
            fun parse(raw: String): Cidr {
                val parts = raw.trim().split('/', limit = 2)
                val address = parts[0]
                require(isIpLiteral(address)) { "Invalid IP whitelist entry: $raw" }
                val parsed = InetAddress.getByName(address)
                val normalized = normalizedBytes(parsed)
                val prefix = parts.getOrNull(1)?.toIntOrNull() ?: normalized.size * 8
                require(prefix in 0..normalized.size * 8) { "Invalid CIDR prefix: $raw" }
                return Cidr(normalized.copyOf().also { maskNetwork(it, prefix) }, prefix)
            }

            private fun maskNetwork(bytes: ByteArray, prefix: Int) {
                val full = prefix / 8
                val remainder = prefix % 8
                if (remainder != 0) bytes[full] = (bytes[full].toInt() and ((0xff shl (8 - remainder)) and 0xff)).toByte()
                for (index in (if (remainder == 0) full else full + 1) until bytes.size) bytes[index] = 0
            }
        }
    }
}
