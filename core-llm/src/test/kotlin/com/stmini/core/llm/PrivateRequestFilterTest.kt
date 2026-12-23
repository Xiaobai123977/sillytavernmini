package com.stmini.core.llm

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.net.InetAddress
import org.junit.jupiter.api.function.Executable

class PrivateRequestFilterTest {
    @Test fun disabledPolicyAllowsPrivateAddressesAndDnsAnswers() {
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = false))
        filter.checkAddress("127.0.0.1")
        val address = InetAddress.getByName("192.168.1.8")
        assertEquals(listOf(address), filter.checkResolved("internal.example", listOf(address)))
    }

    @Test fun defaultsAllowFakeIpLoopbackAndUnresolvedHosts() {
        val filter = PrivateRequestFilter()
        filter.checkAddress("198.18.0.1")
        filter.checkAddress("127.0.0.1")
        filter.checkResolved("missing.local", emptyList(), strict = true)
    }

    @Test fun proxyEnabledDelegatesConfiguredProxyRoutingWithoutInstallingDnsFilter() {
        val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 3128))
        val base = okhttp3.OkHttpClient.Builder().proxy(proxy).build()
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true, requestProxyEnabled = true))
        val built = filter.clientBuilder(base).build()
        assertEquals(proxy, built.proxy)
        assertEquals(base.dns, built.dns)
    }

    @Test fun enabledPolicyStillFiltersWhenProxyIsNotConfiguredOrDirectOnly() {
        val base = okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true, requestProxyEnabled = true))
        assertNotSame(base.dns, filter.clientBuilder(base).build().dns)
        assertThrows(PrivateRequestFilter.PrivateRequestBlockedException::class.java, Executable {
            filter.checkResolved("internal.example", listOf(InetAddress.getByName("192.168.1.8")))
        })
    }

    @Test fun allowsDirectPrivateIpOnlyWhenWhitelisted() {
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true, allowedRanges = listOf("127.0.0.0/8")))
        filter.checkAddress("127.0.0.1")
        filter.checkAddress("127.0.0.1", strict = true)
    }

    @Test fun resolvesAndBlocksPrivateDnsAnswers() {
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true))
        assertThrows(PrivateRequestFilter.PrivateRequestBlockedException::class.java, Executable {
            filter.checkResolved("example.com", listOf(InetAddress.getByName("192.168.1.8")))
        })
    }

    @Test fun acceptsPublicResolvedAddressAndUsesResolvedSet() {
        val filter = PrivateRequestFilter()
        val address = InetAddress.getByName("93.184.216.34")
        assertEquals(listOf(address), filter.checkResolved("example.com", listOf(address)))
    }

    @Test fun unresolvedHostsFollowPolicy() {
        PrivateRequestFilter().checkResolved("missing-host.local", emptyList())
        PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true, allowUnresolvedHosts = true)).checkResolved("missing-host.local", emptyList())
    }

    @Test fun detectsIpv4RangesCgnatAndMappedIpv6() {
        val filter = PrivateRequestFilter()
        filter.checkAddress("198.18.0.1")
        filter.checkAddress("127.0.0.1")
        listOf("10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.1.1", "100.64.0.1", "127.0.0.1", "::1", "fc00::1", "fe80::1", "::ffff:192.168.1.1").forEach {
            assertTrue(filter.isPrivate(it), it)
        }
        assertFalse(filter.isPrivate("93.184.216.34"))
        assertFalse(filter.isPrivate("2001:4860:4860::8888"))
    }

    @Test fun strictAgentIgnoresWhitelistAndProxyDelegationIsExplicit() {
        val filter = PrivateRequestFilter(PrivateRequestFilter.Policy(enabled = true, allowedRanges = listOf("127.0.0.0/8")))
        filter.checkAddress("127.0.0.1")
        filter.checkAddress("127.0.0.1", strict = true)
        assertTrue(PrivateRequestFilter(PrivateRequestFilter.Policy(requestProxyEnabled = true)).policy.requestProxyEnabled)
    }
}
