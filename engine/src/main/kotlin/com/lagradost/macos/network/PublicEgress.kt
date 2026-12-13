package com.lagradost.macos.network

import com.lagradost.macos.RepositoryTransport
import okhttp3.Dns
import okhttp3.Interceptor
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException

/**
 * Keeps provider traffic on public addresses when extensions run without the
 * worker sandbox (an embedder that loads them in-process, such as the headless
 * addon). The sandbox's egress proxy does this for workers; in-process, the
 * shared provider clients are the only place left to do it.
 *
 * Two checks, because OkHttp asks [Dns] only about names: the resolver refuses
 * a name with any non-public address, and a network interceptor refuses the
 * connection it was handed when its address is not public (an IP literal, a
 * redirect to one). Neither sends a request to a private address.
 */
object PublicEgress {
    /** Set before [com.lagradost.macos.NetworkSetup.install]; off by default (the app's workers have the proxy). */
    @Volatile
    var enabled: Boolean = false

    /**
     * For an embedder, before [com.lagradost.macos.NetworkSetup.install]. [LocalDestinationGuard] is on every
     * provider client and refuses private addresses by itself, so [allowLan] opens it too.
     */
    fun configure(allowLan: Boolean) {
        enabled = !allowLan
        if (allowLan) LocalDestinationGuard.allowed = { true }
    }

    private val allowed: (InetAddress) -> Boolean = RepositoryTransport::isPublicAddress

    fun dns(delegate: Dns): Dns = Dns { hostname ->
        val addresses = delegate.lookup(hostname)
        if (addresses.any { !allowed(it) }) throw UnknownHostException("refused: resolves to a non-public address")
        addresses
    }

    val interceptor: Interceptor = Interceptor { chain ->
        val route = chain.connection()?.route()
        val address = route?.socketAddress?.address
        // Through a configured proxy the socket is the proxy's; only direct connections are judged here.
        if (route != null && route.proxy.type() == Proxy.Type.DIRECT && address != null && !allowed(address)) {
            throw IOException("refused: not a public address")
        }
        chain.proceed(chain.request())
    }
}
