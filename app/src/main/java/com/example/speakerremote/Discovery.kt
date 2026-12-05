package com.example.speakerremote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Looks for a speaker advertising _fsapi._tcp. and returns its IP, or null after 8 seconds. */
suspend fun discoverSpeaker(ctx: Context): String? {
    val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    var listener: NsdManager.DiscoveryListener? = null
    try {
        return withTimeoutOrNull(8000) {
            suspendCancellableCoroutine<String?> { cont ->
                val l = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(type: String) {}
                    override fun onServiceFound(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(i: NsdServiceInfo, code: Int) {}
                            override fun onServiceResolved(i: NsdServiceInfo) {
                                val host = i.host?.hostAddress
                                if (host != null && cont.isActive) cont.resume(host)
                            }
                        })
                    }
                    override fun onServiceLost(info: NsdServiceInfo) {}
                    override fun onDiscoveryStopped(type: String) {}
                    override fun onStartDiscoveryFailed(type: String, code: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onStopDiscoveryFailed(type: String, code: Int) {}
                }
                listener = l
                nsd.discoverServices("_fsapi._tcp.", NsdManager.PROTOCOL_DNS_SD, l)
            }
        }
    } finally {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
    }
}
