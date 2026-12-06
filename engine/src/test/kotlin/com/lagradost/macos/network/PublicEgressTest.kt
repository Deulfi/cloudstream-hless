package com.lagradost.macos.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PublicEgressTest {

    private fun fixed(vararg addresses: String) = Dns { _ -> addresses.map { InetAddress.getByName(it) } }

    @Test
    fun `a name with any non-public address is refused, a public one resolves`() {
        assertFailsWith<UnknownHostException> { PublicEgress.dns(fixed("10.0.0.1")).lookup("lan.example") }
        assertFailsWith<UnknownHostException> { PublicEgress.dns(fixed("93.184.216.34", "127.0.0.1")).lookup("mixed.example") }
        assertFailsWith<UnknownHostException> { PublicEgress.dns(fixed("169.254.169.254")).lookup("metadata.example") }
        assertEquals(1, PublicEgress.dns(fixed("93.184.216.34")).lookup("public.example").size)
    }

    @Test
    fun `a connection to a private address is dropped before the request is sent`() {
        ServerSocket().use { server ->
            server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            val received = AtomicInteger()
            val acceptor = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        while (true) {
                            val n = socket.getInputStream().read()
                            if (n < 0) break
                            received.incrementAndGet()
                        }
                    }
                }
            }
            val client = OkHttpClient.Builder()
                .addNetworkInterceptor(PublicEgress.interceptor)
                .retryOnConnectionFailure(false)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            // An IP literal: OkHttp never asks the resolver about it, so the interceptor must catch it.
            assertFailsWith<IOException> {
                client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/secret").build()).execute().close()
            }
            acceptor.join(3_000)
            assertEquals(0, received.get(), "no request byte may reach a private address")
        }
    }
}
