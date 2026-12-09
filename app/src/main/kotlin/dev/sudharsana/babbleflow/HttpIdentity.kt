package dev.sudharsana.babbleflow

import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** The User-Agent every request that names the app sends. It names the app and the platform and carries no version, so no provider learns which build a person runs. */
internal const val USER_AGENT = "BabbleScribe Android"

/**
 * Gives a request that sets no User-Agent the shared [USER_AGENT]. Without it OkHttp sends its own default, which names the library and its version.
 * An application interceptor, so it runs before OkHttp adds that default. A request that sets one keeps it (the sources set none but [USER_AGENT]; UserAgentTest checks).
 */
internal val userAgentInterceptor = Interceptor { chain ->
    val request = chain.request()
    chain.proceed(if (request.header("User-Agent") == null) request.newBuilder().header("User-Agent", USER_AGENT).build() else request)
}

/** Puts [userAgentInterceptor] on every client built here. [privateHttpOnly] does it, and so do the few clients that cannot use that gate. */
internal fun OkHttpClient.Builder.sharedUserAgent(): OkHttpClient.Builder = addInterceptor(userAgentInterceptor)

/**
 * The User-Agent of a model download. A download uses no account and no key, so the host that serves the file has no reason to learn which app asks for it.
 * "Mozilla/5.0" is the opening token almost every client sends, so it tells a host nothing: it names no app, no library and no platform, and the number in it
 * is the fixed legacy token, not a version of anything here. A host that refuses an empty or unusual value still serves it. Services the person connects keep [USER_AGENT].
 */
internal const val DOWNLOAD_USER_AGENT = "Mozilla/5.0"

/** Gives every request of a download client [DOWNLOAD_USER_AGENT], replacing any value, so neither the app name nor OkHttp's own default with its version goes out. */
internal val downloadUserAgentInterceptor = Interceptor { chain ->
    chain.proceed(chain.request().newBuilder().header("User-Agent", DOWNLOAD_USER_AGENT).build())
}

/** Puts [downloadUserAgentInterceptor] on a download client. Only [ModelDownloader] builds one. */
internal fun OkHttpClient.Builder.neutralDownloadUserAgent(): OkHttpClient.Builder = addInterceptor(downloadUserAgentInterceptor)
