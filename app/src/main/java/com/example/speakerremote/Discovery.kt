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
data class ScanResult(val found: List<Found>, val summary: String)

// Follows redirects (some speakers bounce http to https) and accepts self-signed certificates.
private val probeClient = OkHttpClient.Builder()
    .connectTimeout(1200, TimeUnit.MILLISECONDS)
    .readTimeout(2500, TimeUnit.MILLISECONDS)
    .trustLan()
    .build()

/**
 * Finds FSAPI speakers: probes the phone's whole subnet, the /24 of every saved speaker
 * (in case the speakers sit in another range), and listens for mDNS (_fsapi._tcp.).
 */
suspend fun discoverSpeakers(ctx: Context, pin: String, savedIps: List<String>): ScanResult = coroutineScope {
    val targets = scanTargets(ctx, savedIps)
    val sweep = async { probeAll(targets.ips, pin) }
    val nsdIps = nsdScan(ctx)
    val fromSweep = sweep.await()
    val extra = probeAll(nsdIps - targets.ips.toSet(), pin)
    val all = (fromSweep + extra).distinctBy { it.ip }.sortedBy { it.name.lowercase() }
    ScanResult(all, "Checked ${targets.ips.size} addresses (${targets.label}) and mDNS.")
}

private class Targets(val ips: List<String>, val label: String)

private fun toIp(v: Int) = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

private fun scanTargets(ctx: Context, savedIps: List<String>): Targets {
    val ips = linkedSetOf<String>()
    val labels = mutableListOf<String>()
    var mine: String? = null
    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val link = cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
        ?.firstOrNull { val a = it.address; a is Inet4Address && !a.isLoopbackAddress }
    if (link != null) {
        mine = link.address.hostAddress
        val b = link.address.address
        val ipInt = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or
            ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
        val bits = if (link.prefixLength in 22..30) link.prefixLength else 24
        val net = ipInt and ((-1) shl (32 - bits))
        for (i in 1 until (1 shl (32 - bits)) - 1) ips.add(toIp(net + i))
        labels.add("${toIp(net)}/$bits")
    }
    val v4 = Regex("""\d+\.\d+\.\d+\.\d+""")
    val seen = mutableSetOf<String>()
    for (s in savedIps) {
        if (!v4.matches(s)) continue
        val prefix = s.substringBeforeLast('.')
        if (seen.add(prefix)) {
            for (i in 1..254) ips.add("$prefix.$i")
            labels.add("$prefix.x")
        }
    }
    mine?.let { ips.remove(it) }
    return Targets(ips.toList(), if (labels.isEmpty()) "no Wi-Fi network found" else labels.joinToString(", "))
}

private suspend fun probeAll(ips: Collection<String>, pin: String): List<Found> = coroutineScope {
    val gate = Semaphore(64)
    ips.map { ip -> async { gate.withPermit { probeSpeaker(ip, pin) } } }.awaitAll().filterNotNull()
}

private fun fetch(url: String): String? =
    probeClient.newCall(Request.Builder().url(url).build()).execute().use {
        if (it.isSuccessful) it.body?.string() else null
    }

/** Returns the speaker at [ip] (with its name when readable), or null if nothing FSAPI answers there. */
suspend fun probeSpeaker(ip: String, pin: String): Found? = withContext(Dispatchers.IO) {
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
