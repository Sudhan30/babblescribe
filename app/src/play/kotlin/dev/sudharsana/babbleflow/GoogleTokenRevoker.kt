package dev.sudharsana.babbleflow

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Revokes an access token's grant at Google (`https://oauth2.googleapis.com/revoke`), for the one case where the account name is not
 * known and the Identity `revokeAccess` call, which needs it, cannot be used: a connect that got a token but no email. It is the
 * fallback ADR-008 section 2 names. The token goes in the POST body only; it is never logged or put in an address or a message.
 *
 * Same posture as [DriveAppData]: HTTPS to one fixed host, no redirects, no cache, no cookies, no logging, a short timeout.
 */
internal class GoogleTokenRevoker @VisibleForTesting internal constructor(
    private val endpoint: HttpUrl,
    tls: Pair<SSLSocketFactory, X509TrustManager>?,
    timeoutMs: Long,
) {
    constructor() : this(ENDPOINT.toHttpUrl(), null, TIMEOUT_MS)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .sharedUserAgent()
        .apply { tls?.let { sslSocketFactory(it.first, it.second) } }
        .followRedirects(false).followSslRedirects(false).cache(null).cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false)
        // Every stage and the whole call are bound by the same limit, so "stops after 15 s" is true even for a server that trickles bytes.
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS).readTimeout(timeoutMs, TimeUnit.MILLISECONDS).writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .addInterceptor { chain ->
            val url = chain.request().url
            if (!url.isHttps || url.host != endpoint.host || url.port != endpoint.port || url.username.isNotEmpty() || url.password.isNotEmpty()) {
                throw IOException("Request to a host that is not allowed")
            }
            chain.proceed(chain.request())
        }
        .build()

    /** True when Google no longer honours [token]: it revoked it (200) or says it was not valid anyway (400). False for anything else. */
    suspend fun revoke(token: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(endpoint).post(FormBody.Builder().add("token", token).build()).build()
            client.newCall(request).execute().use { it.code == 200 || it.code == 400 }
        } catch (_: IOException) {
            false
        }
    }

    companion object {
        const val ENDPOINT = "https://oauth2.googleapis.com/revoke"
        /** The limit on one revoke call: the same 15 seconds the disconnect gives its revoke. */
        const val TIMEOUT_MS = 15_000L
    }
}
