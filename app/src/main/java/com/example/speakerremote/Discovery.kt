package com.example.speakerremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Found(val ip: String, val name: String)

private val probeClient = OkHttpClient.Builder()
    .connectTimeout(700, TimeUnit.MILLISECONDS)
    .readTimeout(1500, TimeUnit.MILLISECONDS)
    .followRedirects(false)
    .followSslRedirects(false)
    .build()

/**
 * Finds every FSAPI speaker on the Wi-Fi network. Combines mDNS (_fsapi._tcp.)
 * with a probe of the phone's /24 subnet, so it still works when mDNS is blocked.
 */
suspend fun discoverSpeakers(ctx: Context, pin: String): List<Found> = coroutineScope {
    val subnet = subnetIps(ctx)
    val sweep = async { probeAll(subnet, pin) }
    val nsdIps = nsdScan(ctx)
    val fromSweep = sweep.await()
    val extra = probeAll(nsdIps - subnet.toSet(), pin)
    (fromSweep + extra).distinctBy { it.ip }.sortedBy { it.name.lowercase() }
}

private suspend fun probeAll(ips: Collection<String>, pin: String): List<Found> = coroutineScope {
    val gate = Semaphore(48)
    ips.map { ip -> async { gate.withPermit { probe(ip, pin) } } }.awaitAll().filterNotNull()
}

private fun fetch(url: String): String? =
    probeClient.newCall(Request.Builder().url(url).build()).execute().use {
        if (it.isSuccessful) it.body?.string() else null
    }

private suspend fun probe(ip: String, pin: String): Found? = withContext(Dispatchers.IO) {
    try {
        val body = fetch("http://$ip/fsapi/CREATE_SESSION?pin=$pin") ?: return@withContext null
        if (!body.contains("fsapiResponse")) return@withContext null
        val sid = Regex("<sessionId>(.*?)</sessionId>").find(body)?.groupValues?.get(1)
        var name: String? = null
        if (sid != null) {
            val x = fetch("http://$ip/fsapi/GET/netRemote.sys.info.friendlyName?pin=$pin&sid=$sid")
            name = x?.let {
                Regex("<c8_array>(.*?)</c8_array>", RegexOption.DOT_MATCHES_ALL).find(it)?.groupValues?.get(1)?.trim()
            }
        }
        Found(ip, name?.takeIf { it.isNotBlank() } ?: "Speaker $ip")
    } catch (e: Exception) {
        null
    }
}

private fun subnetIps(ctx: Context): List<String> {
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val props = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
    val mine = props.linkAddresses.map { it.address }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress ?: return emptyList()
    val prefix = mine.split(".").take(3).joinToString(".")
    return (1..254).map { "$prefix.$it" }.filter { it != mine }
}

private suspend fun nsdScan(ctx: Context): Set<String> {
    val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    val found = ConcurrentHashMap.newKeySet<String>()
    val queue = ArrayDeque<NsdServiceInfo>()
    val lock = Any()
    var busy = false

    fun next() {
        val info = synchronized(lock) {
            if (busy || queue.isEmpty()) null else { busy = true; queue.removeFirst() }
        } ?: return
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                    synchronized(lock) { busy = false }; next()
                }
                override fun onServiceResolved(i: NsdServiceInfo) {
                    i.host?.hostAddress?.let { found.add(it) }
                    synchronized(lock) { busy = false }; next()
                }
            })
        } catch (e: Exception) {
            synchronized(lock) { busy = false }
        }
    }

    val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) {}
        override fun onServiceFound(info: NsdServiceInfo) {
            synchronized(lock) { queue.addLast(info) }; next()
        }
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) {}
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
    }
    try {
        val started = runCatching {
            nsd.discoverServices("_fsapi._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.isSuccess
        if (started) delay(5000)
    } finally {
        runCatching { nsd.stopServiceDiscovery(listener) }
    }
    return found
}
