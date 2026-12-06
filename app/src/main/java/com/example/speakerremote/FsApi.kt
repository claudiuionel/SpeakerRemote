package com.example.speakerremote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import java.util.concurrent.TimeUnit

data class Entry(val key: Int, val id: String, val label: String)

class FsApi {
    var ip = ""
    var pin = "1234"
    private var sid: String? = null
    private val mutex = Mutex()
    // The speaker is a LAN device that may redirect to HTTPS with a self-signed certificate.
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .sslSocketFactory(
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }.socketFactory,
            trustAll
        )
        .hostnameVerifier { _, _ -> true }
        .build()

    fun configure(ip: String, pin: String) {
        if (ip != this.ip || pin != this.pin) sid = null
        this.ip = ip.trim(); this.pin = pin.trim()
    }

    private suspend fun http(url: String): String = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            it.body?.string() ?: throw IOException("Empty response")
        }
    }

    private suspend fun createSession() {
        val xml = http("http://$ip/fsapi/CREATE_SESSION?pin=$pin")
        sid = tag(xml, "sessionId") ?: throw IOException("No session (check PIN)")
    }

    /** Runs a request, recreating the session once on FS_TIMEOUT or an HTTP error. */
    private suspend fun call(path: String, extra: String = ""): String = mutex.withLock {
        var last: Exception? = null
        for (attempt in 0..1) {
            try {
                if (sid == null) createSession()
                val xml = http("http://$ip/fsapi/$path?pin=$pin&sid=$sid$extra")
                if (tag(xml, "status") == "FS_TIMEOUT") { sid = null; continue }
                return@withLock xml
            } catch (e: IOException) {
                last = e; sid = null
            }
        }
        throw last ?: IOException("Session timed out")
    }

    /** Value text of a GET node, or null when the node is unsupported. */
    suspend fun get(node: String): String? {
        val xml = call("GET/$node")
        if (tag(xml, "status") != "FS_OK") return null
        val v = Regex("<value>(.*?)</value>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)
        return v?.replace(Regex("<[^>]+>"), "")?.let(::unescape)?.trim()
    }

    /** Sends a SET and returns the speaker's status (FS_OK when accepted). */
    suspend fun set(node: String, value: Any): String? =
        tag(call("SET/$node", "&value=${java.net.URLEncoder.encode(value.toString(), "UTF-8")}"), "status")

    suspend fun list(node: String, max: Int): List<Entry> {
        val xml = call("LIST_GET_NEXT/$node/-1", "&maxItems=$max")
        return Regex("<item key=\"(\\d+)\">(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { m ->
                val body = m.groupValues[2]
                fun field(n: String) = Regex("<field name=\"$n\">(.*?)</field>", RegexOption.DOT_MATCHES_ALL)
                    .find(body)?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), "")?.let(::unescape)?.trim().orEmpty()
                Entry(m.groupValues[1].toInt(), field("id"), field("label").ifBlank { field("name") })
            }.toList()
    }

    /** Downloads album art; returns null on any failure. */
    suspend fun fetchImage(url: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use {
                if (it.isSuccessful) it.body?.bytes() else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Like list(), but returns every field of each item (used for the equalizer band limits). */
    suspend fun listFields(node: String, max: Int, from: Int = -1): List<Pair<Int, Map<String, String>>> {
        val xml = call("LIST_GET_NEXT/$node/$from", "&maxItems=$max")
        val st = tag(xml, "status")
        if (st != null && st.startsWith("FS_NODE")) throw IOException("not supported ($st)")
        return Regex("<item key=\"(\\d+)\">(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { m ->
            val fields = Regex("<field name=\"(\\w+)\">(.*?)</field>", RegexOption.DOT_MATCHES_ALL)
                .findAll(m.groupValues[2]).associate { f ->
                    f.groupValues[1] to unescape(f.groupValues[2].replace(Regex("<[^>]+>"), "")).trim()
                }
            m.groupValues[1].toInt() to fields
        }.toList()
    }

    private fun tag(xml: String, name: String) =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
}
