package com.lagradost.hless

import java.net.InetAddress

/**
 * A token bucket per client address: [perMinute] requests a minute, up to
 * [perMinute] at once. 0 means no limit. Buckets that are full again are
 * forgotten, so the table stays small.
 */
class RateLimiter(
    private val perMinute: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxClients: Int = 10_000,
) {
    private class Bucket(var tokens: Double, var at: Long)

    private val buckets = HashMap<String, Bucket>()

    val enabled: Boolean get() = perMinute > 0

    /** True when [client] may make one more request now (and counts it). */
    @Synchronized
    fun allow(client: String): Boolean {
        if (perMinute <= 0) return true
        val now = clock()
        if (buckets.size >= maxClients) sweep(now)
        val bucket = buckets.getOrPut(client) { Bucket(perMinute.toDouble(), now) }
        bucket.tokens = minOf(perMinute.toDouble(), bucket.tokens + (now - bucket.at) * perMinute / 60_000.0)
        bucket.at = now
        if (bucket.tokens < 1.0) return false
        bucket.tokens -= 1.0
        return true
    }

    private fun sweep(now: Long) {
        // A bucket idle for a minute is full again: the same as no bucket.
        buckets.entries.removeIf { now - it.value.at >= 60_000L }
        // Still full (an address flood): start over rather than grow without bound.
        if (buckets.size >= maxClients) buckets.clear()
    }
}

/** An IP literal as an address, or null (never a DNS lookup). */
private fun ipOf(text: String): InetAddress? {
    val host = text.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (host.isEmpty() || !isIpLiteral(host)) return null
    return runCatching { InetAddress.getByName(host) }.getOrNull()
}

/**
 * The reverse proxies whose `X-Forwarded-For` is believed (`HLESS_TRUSTED_PROXIES`):
 * addresses and CIDR ranges, or `private` for every non-public address. Being on a
 * private network does not make a peer a proxy: a LAN client, or Docker's own
 * port forwarder, connects from a private address too and could otherwise pick
 * the address it is counted under.
 */
class TrustedProxies private constructor(private val nets: List<Pair<ByteArray, Int>>, private val anyPrivate: Boolean) {
    fun trusts(address: InetAddress): Boolean {
        if (anyPrivate && isPrivateNetwork(address)) return true
        val bytes = address.address
        return nets.any { (net, bits) -> net.size == bytes.size && prefixMatches(net, bytes, bits) }
    }

    fun trusts(address: String): Boolean = ipOf(address)?.let(::trusts) ?: false

    companion object {
        /** Loopback only: a proxy on the same host (or in the same container). */
        val DEFAULT: TrustedProxies = parse(listOf("127.0.0.0/8", "::1"))

        /** Parses `HLESS_TRUSTED_PROXIES`; throws on an entry that is not an address, a range or `private`. */
        fun parse(entries: List<String>): TrustedProxies {
            var anyPrivate = false
            val nets = ArrayList<Pair<ByteArray, Int>>()
            for (entry in entries.map { it.trim() }.filter { it.isNotEmpty() }) {
                if (entry.equals("private", ignoreCase = true)) {
                    anyPrivate = true
                    continue
                }
                val address = ipOf(entry.substringBefore('/'))
                    ?: throw IllegalArgumentException("not an IP address or range: '$entry'")
                val max = address.address.size * 8
                val bits = if ('/' in entry) entry.substringAfter('/').toIntOrNull() else max
                require(bits != null && bits in 0..max) { "bad prefix length in '$entry'" }
                nets += address.address to bits
            }
            return TrustedProxies(nets, anyPrivate)
        }

        private fun prefixMatches(net: ByteArray, address: ByteArray, bits: Int): Boolean {
            val whole = bits / 8
            for (i in 0 until whole) if (net[i] != address[i]) return false
            val rest = bits % 8
            if (rest == 0) return true
            val mask = (0xFF shl (8 - rest)) and 0xFF
            return (net[whole].toInt() and mask) == (address[whole].toInt() and mask)
        }
    }
}

/**
 * The address a request came from, as the rate limiter counts it. When the
 * connection comes from a [trusted] proxy, that is the right-most
 * `X-Forwarded-For` entry that is not itself a trusted proxy (proxies append
 * what they saw, so everything left of that is the client's to make up).
 * Otherwise it is the connection's address, whatever the headers say. An IPv6
 * address counts by its /64: one subscriber usually has a whole /64.
 */
internal fun clientAddress(remote: String, forwardedFor: String?, trusted: TrustedProxies = TrustedProxies.DEFAULT): String {
    if (forwardedFor.isNullOrBlank() || !trusted.trusts(remote)) return bucketKey(remote)
    val hops = forwardedFor.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    for (hop in hops.asReversed()) {
        val address = ipOf(hop) ?: return bucketKey(remote)   // not an address: the header is not a proxy's
        if (!trusted.trusts(address)) return bucketKey(address)
    }
    // Every hop is a proxy of ours: the left-most is as close to the client as it gets.
    return hops.firstOrNull()?.let { bucketKey(it) } ?: bucketKey(remote)
}

private fun bucketKey(text: String): String = ipOf(text)?.let(::bucketKey) ?: text.take(64)

private fun bucketKey(address: InetAddress): String {
    val bytes = address.address
    if (bytes.size != 16) return address.hostAddress
    return bytes.copyOf(8).joinToString(":", postfix = "::/64") { "%02x".format(it) }
}

/** True when an untrusted peer sent `X-Forwarded-For` that a misconfigured proxy setup would want believed. */
internal fun ignoredForwardedFor(remote: String, forwardedFor: String?, trusted: TrustedProxies): Boolean =
    !forwardedFor.isNullOrBlank() && !trusted.trusts(remote) && ipOf(remote)?.let(::isPrivateNetwork) == true

/**
 * Loopback, unspecified, link-local, private (10/8, 172.16/12, 192.168/16),
 * shared (100.64/10), reserved (0/8, 240/4), IPv6 unique-local and multicast:
 * where a proxy of this server can sit. Narrower than [isPublicAddress]'s
 * outbound rule, which also refuses documentation and special-use ranges that
 * no proxy of ours connects from.
 */
internal fun isPrivateNetwork(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress
    ) return true
    val b = address.address
    if (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC) return true
    if (b.size == 4) {
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        if (first == 0) return true
        if (first == 100 && (second and 0xC0) == 0x40) return true
        if (first >= 240) return true
    }
    return false
}
