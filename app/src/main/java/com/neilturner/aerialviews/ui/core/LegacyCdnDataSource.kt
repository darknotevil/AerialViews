package com.neilturner.aerialviews.ui.core

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.neilturner.aerialviews.R
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// App-local CA stores for the built-in CDN origins. Never disable TLS validation
// or modify Android's global CA store. Keep custom/local providers unchanged.
@OptIn(UnstableApi::class)
internal object LegacyCdnDataSource {
    private enum class Cdn(val hosts: Set<String>, val roots: Int) {
        APPLE(setOf("sylvan.apple.com"), R.raw.apple_root_ca),
        COMMUNITY(setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"), R.raw.github_roots),
        AMAZON(setOf("aebcs-cdn-prod-na.services.firetv.amazon.dev"), R.raw.amazon_root_ca)
    }

    private val clients = mutableMapOf<Cdn, OkHttpClient>()

    private fun certificates(context: Context, resource: Int): List<X509Certificate> =
        context.resources.openRawResource(resource).use {
            CertificateFactory.getInstance("X.509").generateCertificates(it).map { cert -> cert as X509Certificate }
        }

    @Synchronized
    private fun client(context: Context, cdn: Cdn): OkHttpClient {
        clients[cdn]?.let { return it }
        val roots = certificates(context, cdn.roots)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            roots.forEachIndexed { index, cert -> setCertificateEntry("root-$index", cert) }
        }
        val delegate = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(store)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()

        // Supply Apple's intermediate only as an untrusted chain-building
        // certificate. The root must still validate the full server chain.
        val manager = if (cdn == Cdn.APPLE) {
            val intermediate = certificates(context, R.raw.apple_server_intermediate).single()
            object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                    delegate.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val complete = if (chain.any { it == intermediate }) chain else chain + intermediate
                    delegate.checkServerTrusted(complete, authType)
                }
            }
        } else delegate
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        val result = OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, manager)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(cdn == Cdn.COMMUNITY)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                if (!request.url.isHttps || request.url.host !in cdn.hosts) {
                    throw IOException("Unexpected redirect outside " + cdn.name + " CDN")
                }
                Timber.i("CDN %s: HTTPS %s", cdn.name, request.url.host)
                try {
                    chain.proceed(request).also { response ->
                        // Do not log full URLs or query strings (signed CDN tokens).
                        Timber.i(
                            "CDN %s: %s HTTP %d (%s), range=%s, length=%s",
                            cdn.name,
                            request.url.host,
                            response.code,
                            response.protocol,
                            response.header("Content-Range") ?: "-",
                            response.header("Content-Length") ?: "-",
                        )
                    }
                } catch (e: IOException) {
                    Timber.w("CDN %s: %s %s", cdn.name, request.url.host, e.javaClass.simpleName)
                    throw e
                }
            }
            .build()
        clients[cdn] = result
        return result
    }

    fun factory(context: Context, uri: Uri?): DefaultDataSource.Factory {
        val cdn = if (uri?.scheme == "https") Cdn.entries.firstOrNull { uri.host?.lowercase() in it.hosts } else null
        if (cdn == null) return DefaultDataSource.Factory(context)
        Timber.i("CDN %s: dedicated TLS client for %s", cdn.name, uri?.host)
        return DefaultDataSource.Factory(context, OkHttpDataSource.Factory(client(context, cdn)))
    }
}
