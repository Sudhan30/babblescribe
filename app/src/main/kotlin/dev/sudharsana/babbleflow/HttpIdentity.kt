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
