package com.example.speakerremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class Found(val ip: String, val name: String)
data class ScanResult(val found: List<Found>, val summary: String)

// Both clients follow redirects (some speakers bounce http to https) and accept self-signed certificates.
private val fastClient = OkHttpClient.Builder()
    .connectTimeout(1200, TimeUnit.MILLISECONDS)
    .readTimeout(2500, TimeUnit.MILLISECONDS)
    .trustLan()
    .build()

// For speakers that are slow to wake up from Wi-Fi power saving.
private val slowClient = fastClient.newBuilder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(6, TimeUnit.SECONDS)
    .build()

private val V4 = Regex("""\d+\.\d+\.\d+\.\d+""")

private class ProbeCtx {
    val notes = ConcurrentLinkedQueue<String>()
    val slow: MutableSet<String> = ConcurrentHashMap.newKeySet()
}

/**
 * Finds FSAPI speakers. Saved speakers are checked first with long timeouts, then the phone's
 * whole subnet and the /24 of every saved speaker are probed, and mDNS (_fsapi._tcp.) is
 * consulted. Addresses that answered too slowly are retried with long timeouts.
 */
suspend fun discoverSpeakers(ctx: Context, pin: String, savedIps: List<String>): ScanResult = coroutineScope {
    val pc = ProbeCtx()
    val saved = savedIps.filter { V4.matches(it) }.distinct()
    val savedJob = async { saved.map { ip -> async { probe(ip, pin, slowClient, pc) } }.awaitAll().filterNotNull() }
    val targets = scanTargets(ctx, savedIps)
    val sweep = async { probeAll(targets.ips.filter { it !in saved }, pin, pc) }
    val ssdp = async { ssdpScan(ctx) }
    val nsdIps = nsdScan(ctx)
    val ssdpIps = ssdp.await()
    val fromSaved = savedJob.await()
    val fromSweep = sweep.await()
    val retry = pc.slow.filter { ip -> ip !in saved && fromSweep.none { it.ip == ip } }
    val retried = retry.map { ip -> async { probe(ip, pin, slowClient, pc) } }.awaitAll().filterNotNull()
    val extra = probeAll((nsdIps + ssdpIps) - targets.ips.toSet() - saved.toSet(), pin, pc)
    val all = (fromSaved + fromSweep + retried + extra).distinctBy { it.ip }.sortedBy { it.name.lowercase() }
    val notes = pc.notes.distinct().take(5)
    val summary = buildString {
        append("Checked ${targets.ips.size} addresses (${targets.label}), mDNS and SSDP (${ssdpIps.size} devices answered).")
        if (retry.isNotEmpty()) append(" Retried ${retry.size} slow address(es).")
        if (notes.isNotEmpty()) append(" Replied but unusable: ${notes.joinToString("; ")}.")
    }
    ScanResult(all, summary)
}

private fun toIp(v: Int) = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

private class Targets(val ips: List<String>, val label: String)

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

private suspend fun probeAll(ips: Collection<String>, pin: String, pc: ProbeCtx): List<Found> = coroutineScope {
    val gate = Semaphore(40)
    ips.map { ip -> async { gate.withPermit { probe(ip, pin, fastClient, pc) } } }.awaitAll().filterNotNull()
}

private class Resp(val code: Int, val body: String)

private fun get(client: OkHttpClient, url: String): Resp =
    client.newCall(Request.Builder().url(url).build()).execute().use { Resp(it.code, it.body?.string().orEmpty()) }

private suspend fun probe(ip: String, pin: String, client: OkHttpClient, pc: ProbeCtx?): Found? =
    withContext(Dispatchers.IO) {
        try {
            val r = get(client, "http://$ip/fsapi/CREATE_SESSION?pin=$pin")
            if (!r.body.contains("fsapiResponse")) {
                if (pc != null && (r.body.contains("fsapi", true) || r.code == 401 || r.code == 403)) {
                    pc.notes.add("$ip HTTP ${r.code}")
                }
                return@withContext null
            }
            val sid = Regex("<sessionId>(.*?)</sessionId>").find(r.body)?.groupValues?.get(1)
            var name: String? = null
            if (sid != null) {
                name = try {
                    val x = get(client, "http://$ip/fsapi/GET/netRemote.sys.info.friendlyName?pin=$pin&sid=$sid")
                    Regex("<c8_array>(.*?)</c8_array>", RegexOption.DOT_MATCHES_ALL).find(x.body)?.groupValues?.get(1)?.trim()
                } catch (e: Exception) {
                    null
                }
            }
            Found(ip, name?.takeIf { it.isNotBlank() } ?: "Speaker $ip")
        } catch (e: SocketTimeoutException) {
            if (pc != null && e.message.orEmpty().contains("connect", ignoreCase = true).not()) pc.slow.add(ip)
            null
        } catch (e: SSLException) {
            pc?.notes?.add("$ip secure connection failed")
            null
        } catch (e: Exception) {
            null
        }
    }

/** Returns the speaker at [ip] (with its name when readable), or null if nothing FSAPI answers there. */
suspend fun probeSpeaker(ip: String, pin: String): Found? = probe(ip, pin, slowClient, null)

/** UPnP/SSDP search: Frontier Silicon speakers announce themselves with urn:schemas-frontier-silicon-com:fs_reference:fsapi:1. */
private suspend fun ssdpScan(ctx: Context): Set<String> = withContext(Dispatchers.IO) {
    val found = HashSet<String>()
    val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val lock = wifi.createMulticastLock("fsapi-ssdp").apply { setReferenceCounted(false) }
    var socket: DatagramSocket? = null
    try {
        lock.acquire()
        socket = DatagramSocket().apply { soTimeout = 600 }
        val group = InetAddress.getByName("239.255.255.250")
        repeat(2) {
            for (st in listOf("urn:schemas-frontier-silicon-com:fs_reference:fsapi:1", "ssdp:all")) {
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray()
                runCatching { socket.send(DatagramPacket(msg, msg.size, group, 1900)) }
            }
        }
        val end = System.currentTimeMillis() + 4000
        val buf = ByteArray(2048)
        while (System.currentTimeMillis() < end) {
            ensureActive()
            try {
                val p = DatagramPacket(buf, buf.size)
                socket.receive(p)
                val ip = p.address.hostAddress
                if (ip != null && V4.matches(ip)) found.add(ip)
            } catch (e: SocketTimeoutException) {
                // keep listening until the window closes
            }
        }
    } catch (e: Exception) {
        // SSDP is a bonus; ignore failures
    } finally {
        socket?.close()
        if (lock.isHeld) lock.release()
    }
    found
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
