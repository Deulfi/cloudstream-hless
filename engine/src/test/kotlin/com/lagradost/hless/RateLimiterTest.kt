package com.lagradost.hless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RateLimiterTest {
    @Test
    fun `allows the limit at once, then one more as time passes`() {
        var now = 0L
        val limiter = RateLimiter(3, clock = { now })
        repeat(3) { assertTrue(limiter.allow("a")) }
        assertFalse(limiter.allow("a"))
        assertTrue(limiter.allow("b"))   // per address
        now += 20_000                   // a third of a minute: one request back
        assertTrue(limiter.allow("a"))
        assertFalse(limiter.allow("a"))
    }

    @Test
    fun `zero means no limit`() {
        val limiter = RateLimiter(0)
        repeat(1_000) { assertTrue(limiter.allow("a")) }
    }

    @Test
    fun `a flood of addresses empties the table instead of growing it`() {
        val limiter = RateLimiter(1, clock = { 0L }, maxClients = 10)
        assertTrue(limiter.allow("a"))
        assertFalse(limiter.allow("a"))
        repeat(10) { limiter.allow("c$it") }
        assertTrue(limiter.allow("a"))   // its count went with the table
    }

    @Test
    fun `behind a trusted proxy the address the proxy added counts, otherwise the connection's`() {
        val proxy = TrustedProxies.parse(listOf("172.18.0.0/16"))
        assertEquals("203.0.113.9", clientAddress("172.18.0.2", "1.2.3.4, 203.0.113.9", proxy))
        // loopback is trusted by default
        assertEquals("203.0.113.9", clientAddress("127.0.0.1", "203.0.113.9"))
        // a public client cannot pick its own address by sending the header
        assertEquals("198.51.100.7", clientAddress("198.51.100.7", "10.0.0.1", proxy))
        assertEquals("172.18.0.2", clientAddress("172.18.0.2", null, proxy))
    }

    @Test
    fun `a private peer that is not a configured proxy cannot pick its own address`() {
        // Docker's port forwarder or a LAN client: private, but not a proxy
        assertEquals("172.17.0.1", clientAddress("172.17.0.1", "203.0.113.9"))
        assertEquals("192.168.1.20", clientAddress("192.168.1.20", "198.51.100.1"))
        assertTrue(ignoredForwardedFor("172.17.0.1", "203.0.113.9", TrustedProxies.DEFAULT))
        assertFalse(ignoredForwardedFor("198.51.100.7", "203.0.113.9", TrustedProxies.DEFAULT))
        assertFalse(ignoredForwardedFor("172.17.0.1", null, TrustedProxies.DEFAULT))
    }

    @Test
    fun `private trusts every non-public peer`() {
        val any = TrustedProxies.parse(listOf("private"))
        assertEquals("203.0.113.9", clientAddress("10.1.2.3", "203.0.113.9", any))
        assertEquals("198.51.100.7", clientAddress("198.51.100.7", "203.0.113.9", any))
    }

    @Test
    fun `a chain of trusted proxies is skipped, and garbage in the header is not believed`() {
        val proxies = TrustedProxies.parse(listOf("10.0.0.0/8", "127.0.0.1"))
        assertEquals("203.0.113.9", clientAddress("127.0.0.1", "6.6.6.6, 203.0.113.9, 10.0.0.5", proxies))
        assertEquals("127.0.0.1", clientAddress("127.0.0.1", "not-an-address", proxies))
        assertEquals("10.0.0.7", clientAddress("127.0.0.1", "10.0.0.7, 10.0.0.5", proxies))
    }

    @Test
    fun `an IPv6 client counts by its 64`() {
        assertEquals(
            clientAddress("2001:db8:1:2::1", null),
            clientAddress("2001:db8:1:2:ffff:ffff:ffff:ffff", null),
        )
        assertTrue(clientAddress("2001:db8:1:2::1", null) != clientAddress("2001:db8:1:3::1", null))
    }

    @Test
    fun `trusted proxies are parsed strictly`() {
        assertTrue(TrustedProxies.parse(listOf("::1")).trusts("::1"))
        assertTrue(TrustedProxies.parse(listOf("fd00::/8")).trusts("fd12::3"))
        assertFalse(TrustedProxies.parse(listOf("172.16.0.0/12")).trusts("172.32.0.1"))
        assertTrue(TrustedProxies.parse(listOf("172.16.0.0/12")).trusts("172.31.255.1"))
        assertFailsWith<IllegalArgumentException> { TrustedProxies.parse(listOf("proxy.local")) }
        assertFailsWith<IllegalArgumentException> { TrustedProxies.parse(listOf("10.0.0.0/33")) }
    }
}
