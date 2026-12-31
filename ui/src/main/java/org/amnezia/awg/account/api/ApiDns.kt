/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.account.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.HttpUrl
import org.amnezia.awg.dns.proxy.DnsBootstrap
import org.amnezia.awg.dns.proxy.DnsProtocol
import org.amnezia.awg.dns.proxy.DnsProxyTuning
import org.amnezia.awg.dns.proxy.DohUpstream
import org.amnezia.awg.dns.proxy.EncryptedDns
import org.amnezia.awg.dns.proxy.addressQuery
import org.amnezia.awg.dns.proxy.addressesOf
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Addresses of the API's domains: the phone's DNS, or what an encrypted DNS server said after no
 * domain could be reached ([lookUp]). A wrong address cannot do harm: the domain still has to prove
 * its name with TLS.
 *
 * @param ask the IPv4 addresses of the given names, from outside this network's DNS; blocks.
 */
class ApiDns(private val ask: (List<String>) -> Map<String, List<InetAddress>> = ::askEncrypted) : Dns {
    private val system = ConcurrentHashMap<String, List<InetAddress>>()
    private val found = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        found[hostname]?.let { return it }
        system.remove(hostname)
        return Dns.SYSTEM.lookup(hostname).also { system[hostname] = it }
    }

    /** Those of [urls] that have other addresses than the phone's DNS gave; [lookup] uses these from now on. */
    fun lookUp(urls: List<HttpUrl>): List<HttpUrl> {
        val named = urls.filter { url -> '.' in url.host && url.host.any { it in 'a'..'z' } }
        if (named.isEmpty()) return emptyList()
        val answers = ask(named.map { it.host })
        return named.filter { url ->
            val addresses = answers[url.host].orEmpty()
            // One of the phone's own addresses again would fail again.
            val other = addresses.isNotEmpty() && addresses.none { it in system[url.host].orEmpty() }
            if (other) found[url.host] = addresses
            other
        }
    }

    fun forget(hostname: String) {
        found.remove(hostname)
    }

    fun forgetAll() = found.clear()

    private companion object {
        const val BUDGET_MILLIS = 5_000L

        // By address, so that no name has to be looked up first or can be blocked on the way.
        val SERVERS = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9")

        /** Asks all [SERVERS] at once and takes the first that knows any of [names]. */
        fun askEncrypted(names: List<String>): Map<String, List<InetAddress>> = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(BUDGET_MILLIS) {
                val answers = Channel<Map<String, List<InetAddress>>>(SERVERS.size)
                coroutineScope {
                    val asking = launch {
                        for (server in SERVERS) launch { answers.send(ask(server, names)) }
                    }
                    var first = emptyMap<String, List<InetAddress>>()
                    for (i in SERVERS.indices) if (first.isEmpty()) first = answers.receive()
                    asking.cancel()
                    first
                }
            }.orEmpty()
        }

        private suspend fun ask(server: String, names: List<String>): Map<String, List<InetAddress>> {
            val dns = EncryptedDns(DnsProtocol.DOH, server, port = 443, path = "/dns-query")
            val tuning = DnsProxyTuning(staleMillis = BUDGET_MILLIS)
            val upstream = DohUpstream(dns, DnsBootstrap(dns, { emptyList() }, tuning), tuning, tuning.client)
            return try {
                names.associateWith { name ->
                    addressQuery(0, name)?.let { upstream.query(it, again = false).addressesOf(name)?.addresses }.orEmpty()
                }.filterValues { it.isNotEmpty() }
            } catch (_: IOException) {
                emptyMap()
            } finally {
                upstream.reset()
            }
        }
    }
}
