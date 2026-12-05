package com.example.speakerremote

import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** LAN speakers may redirect to HTTPS with a self-signed certificate; accept it for local scanning. */
fun OkHttpClient.Builder.trustLan(): OkHttpClient.Builder {
    val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }
    return sslSocketFactory(ctx.socketFactory, tm).hostnameVerifier { _, _ -> true }
}
