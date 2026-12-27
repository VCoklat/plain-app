package com.ismartcoding.plain.rust.graphql

import com.ismartcoding.plain.models.ManagedResource
import okhttp3.OkHttpClient
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.util.concurrent.TimeUnit

private data class PinnedOrigin(val host: String, val port: Int, val fingerprint: String)

private fun ManagedResource.pinnedOrigin(): PinnedOrigin {
    val url = url.toHttpUrl()
    require(url.isHttps) { "Peer resources require HTTPS" }
    return PinnedOrigin(url.host, url.port, tlsCertificateSha256)
}

internal fun createPeerResourceHttpClient(resource: ManagedResource): OkHttpClient =
    createPeerResourceHttpClient(resource.pinnedOrigin())

private fun createPeerResourceHttpClient(origin: PinnedOrigin, imageRequests: Boolean = false): OkHttpClient {
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("Client certificates are unsupported")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException("Missing peer certificate")
            val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (digest != origin.fingerprint) throw CertificateException("Peer certificate changed")
        }
    }
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
    return OkHttpClient.Builder()
        .apply { if (imageRequests) dispatcher(Dispatcher().apply { maxRequestsPerHost = 12 }) }
        .sslSocketFactory(ssl.socketFactory, trust)
        .hostnameVerifier { hostname, _ -> hostname == origin.host }
        .followRedirects(false)
        .followSslRedirects(false)
        // Only for GET: a kept connection may be gone. Whoever sends anything else turns this off.
        .retryOnConnectionFailure(true)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
}

private const val MAX_IMAGE_ORIGINS = 8
private val imageClients = LinkedHashMap<PinnedOrigin, OkHttpClient>(MAX_IMAGE_ORIGINS, 0.75f, true)
private val resourceClients = LinkedHashMap<PinnedOrigin, OkHttpClient>(MAX_IMAGE_ORIGINS, 0.75f, true)

internal fun peerResourceHttpClient(resource: ManagedResource): OkHttpClient {
    val origin = resource.pinnedOrigin()
    return synchronized(resourceClients) {
        resourceClients.getOrPut(origin) {
            if (resourceClients.size == MAX_IMAGE_ORIGINS) resourceClients.remove(resourceClients.keys.first())
            createPeerResourceHttpClient(origin)
        }
    }
}

/** The phone is on another network: connections kept from the last one lead nowhere. */
internal fun forgetPeerConnections() {
    val clients = synchronized(imageClients) { imageClients.values.toList() } +
        synchronized(resourceClients) { resourceClients.values.toList() } + peerHttpClient
    for (client in clients) client.connectionPool.evictAll()
}

internal fun peerImageHttpClient(resource: ManagedResource): OkHttpClient {
    val origin = resource.pinnedOrigin()
    return synchronized(imageClients) {
        imageClients.getOrPut(origin) {
            if (imageClients.size == MAX_IMAGE_ORIGINS) imageClients.remove(imageClients.keys.first())
            createPeerResourceHttpClient(origin, imageRequests = true)
        }
    }
}
