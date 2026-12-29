package dev.sudharsana.babbleflow

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Decides whether a host may be reached over plain HTTP.
 *
 * Android's network security config cannot express IP ranges, so the manifest side must stay permissive
 * (see res/xml/network_security_config.xml) and this classifier is the real gate. It never resolves names:
 * a DNS name is accepted only by suffix, and an address only when it is a literal in a private range.
 */
internal object PrivateNetwork {
    private val NAME_SUFFIXES = listOf(".local", ".lan", ".home.arpa", ".ts.net")
    private val HOST_CHARS = Regex("[a-z0-9._-]+")
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    const val HTTP_REFUSED = "HTTP is only allowed for your own network: a home or office address, a VPN or Tailscale address, or a .local name. Use HTTPS for this server."

    /** True when [host] is a loopback, private, CGNAT or unique local address, or a local network name. */
    fun isPrivateHost(host: String): Boolean {
        var h = host.trim().lowercase()
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length - 1)
        h = h.substringBefore('%') // IPv6 zone id
        val dotted = h.endsWith('.')
        h = h.trimEnd('.')
        if (h.isEmpty()) return false
        if (dotted && h.all { it in '0'..'9' || it == '.' }) return false // OkHttp reads "10.0.0.1." as an IP itself
        if (h.contains(':')) return isPrivateV6(h)
        val v4 = IPV4.matchEntire(h)
        if (v4 != null) {
            val octets = v4.groupValues.drop(1)
            // Leading zeros are ambiguous (octal in some parsers), so refuse them.
            if (octets.any { it.length > 1 && it.startsWith("0") }) return false
            val b = octets.map { it.toInt() }
            return if (b.all { it in 0..255 }) isPrivateV4(b[0], b[1]) else false
        }
        if (!HOST_CHARS.matches(h)) return false
        if (h == "localhost" || h.endsWith(".localhost")) return true
        return NAME_SUFFIXES.any { h.endsWith(it) && h.length > it.length }
    }

    /** True when a RESOLVED address is loopback, private, CGNAT or unique local. Names are checked by suffix only, so DNS must not escape the gate. */
    fun isPrivateAddress(address: InetAddress): Boolean {
        val b = address.address.map { it.toInt() and 0xFF }
        return when (address) {
            is Inet4Address -> isPrivateV4(b[0], b[1])
            is Inet6Address -> address.isLoopbackAddress || (b[0] and 0xFE) == 0xFC || address.isLinkLocalAddress ||
                (address.isIPv4CompatibleAddress.not() && b.take(10).all { it == 0 } && b[10] == 0xFF && b[11] == 0xFF && isPrivateV4(b[12], b[13]))
            else -> false
        }
    }

    /**
     * The strict test behind "Phone and my server only", for a RESOLVED address: loopback, RFC1918, link-local or IPv6 unique
     * local. 100.64.0.0/10 is carrier NAT as well as Tailscale, so it counts only when [host] ends in `.ts.net`. A
     * `.ts.net` name that resolves to a public address (Tailscale Funnel) is therefore refused.
     */
    fun isOwnNetworkAddress(address: InetAddress, host: String): Boolean {
        val b = address.address.map { it.toInt() and 0xFF }
        return when (address) {
            is Inet4Address -> isOwnV4(b, host)
            is Inet6Address -> address.isLoopbackAddress || (b[0] and 0xFE) == 0xFC || address.isLinkLocalAddress ||
                (b.take(10).all { it == 0 } && b[10] == 0xFF && b[11] == 0xFF && isOwnV4(b.drop(12), host))
            else -> false
        }
    }

    private fun isOwnV4(b: List<Int>, host: String) = b[0] == 127 || b[0] == 10 || (b[0] == 172 && b[1] in 16..31) ||
        (b[0] == 192 && b[1] == 168) || (b[0] == 169 && b[1] == 254) || (b[0] == 100 && b[1] in 64..127 && isTailnetName(host))

    fun isTailnetName(host: String) = host.trim().lowercase().trimEnd('.').let { it.endsWith(".ts.net") && it.length > ".ts.net".length }

    /** True for a host OkHttp may read as an IP itself, so it never reaches our [Dns]: digits and dots only, or anything with a colon. */
    fun looksNumeric(host: String) = host.contains(':') || host.trimEnd('.').let { h -> h.isNotEmpty() && h.all { it in '0'..'9' || it == '.' } }

    /** The address [host] spells out when it is an IP literal, else null. Never resolves a name. */
    fun literalAddress(host: String): InetAddress? {
        val h = host.trim().trim('[', ']').substringBefore('%').trimEnd('.')
        if (IPV4.matchEntire(h)?.groupValues?.drop(1)?.any { it.length > 1 && it.startsWith("0") } == true) return null // octal or decimal is ambiguous
        val literal = IPV4.matchEntire(h) != null || (h.contains(':') && h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' })
        return if (literal) runCatching { InetAddress.getByName(h) }.getOrNull() else null
    }

    private fun isPrivateV4(a: Int, b: Int) = a == 127 || a == 10 ||
        (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127)

    private fun isPrivateV6(h: String): Boolean {
        if (!h.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) return false
        val address = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false // literal only, no DNS
        if (address is Inet4Address) { // IPv4 mapped IPv6 collapses to a v4 address
            val b = address.address.map { it.toInt() and 0xFF }
            return isPrivateV4(b[0], b[1])
        }
        if (address !is Inet6Address) return false
        val b = address.address.map { it.toInt() and 0xFF }
        val loopback = b.take(15).all { it == 0 } && b[15] == 1
        val ula = (b[0] and 0xFE) == 0xFC
        val linkLocal = b[0] == 0xFE && (b[1] and 0xC0) == 0x80
        return loopback || ula || linkLocal
    }
}

/**
 * True only when the network code would send [address] encrypted. It reads the address as OkHttp does, which also takes spellings such as
 * `http:/host`, so a test of the text's first characters is not enough. An address it cannot read is not called encrypted.
 */
internal fun isEncryptedAddress(address: String): Boolean = address.trim().toHttpUrlOrNull()?.isHttps == true

/** Shared HTTP opt-in rule: HTTPS always works, HTTP needs the user's opt-in and a private host. */
internal fun HttpUrl.requireTransport(allowHttp: Boolean, needOptIn: String) {
    if (isHttps) return
    // Typed, so an editor shows the note in the phone's language. The messages stay English for tests and debugging.
    if (!Distribution.allowPlainHttp) throw ConnectionProblem(ConnectionNote.HTTPS_ONLY, Distribution.HTTPS_ONLY)
    if (!allowHttp) throw ConnectionProblem(ConnectionNote.HTTP_OFF, needOptIn)
    if (!PrivateNetwork.isPrivateHost(host)) throw ConnectionProblem(ConnectionNote.HTTP_NOT_PRIVATE, PrivateNetwork.HTTP_REFUSED)
}

/**
 * HTTP/1.1 only. OkHttp 4 puts no size limit on HTTP/2 headers, so a server could use up the app's memory with them. Requests to one host still
 * reuse an idle connection; only requests that run at the same time each open their own.
 *
 * Also gives every request the shared [USER_AGENT] when it sets none ([sharedUserAgent]), so no request carries OkHttp's own default, which names the library version.
 * Also the one gate for "On this phone only" ([PhoneOnly]): every user data client is built here, so none can skip it.
 * An application interceptor refuses before a connection opens; a network interceptor refuses again once one is open, before any byte is written.
 *
 * For plain HTTP requests, refuses a connection whose RESOLVED address is not private. The name check alone
 * (a `.local` or `.ts.net` suffix) cannot stop DNS from answering with a public address. Runs as a network
 * interceptor, so it fires after the socket is open and before any header, token or body is written.
 */
internal fun OkHttpClient.Builder.privateHttpOnly(): OkHttpClient.Builder = dispatcher(PhoneOnly.dispatcher).protocols(listOf(Protocol.HTTP_1_1)).addInterceptor(PhoneOnly.interceptor).sharedUserAgent().addNetworkInterceptor(PhoneOnly.interceptor).addNetworkInterceptor(Interceptor { chain ->
    val request = chain.request()
    if (!request.url.isHttps) {
        if (!Distribution.allowPlainHttp) throw IOException(Distribution.HTTPS_ONLY) // also stops an https to http redirect
        val route = chain.connection()?.route()
        val address = route?.socketAddress?.address
        if (route == null || route.proxy.type() != java.net.Proxy.Type.DIRECT) throw IOException(PrivateNetwork.HTTP_REFUSED)
        if (address == null || !PrivateNetwork.isPrivateAddress(address)) throw IOException(PrivateNetwork.HTTP_REFUSED)
    }
    chain.proceed(request)
})

private const val SEND_ONCE_IDLE_SECONDS = 2L

/**
 * For a client that sends a person's words or audio: a request whose body began to leave is never sent again, because a second POST could bill it
 * twice. The body is one shot, and Retry-After is taken off a 503, which OkHttp would otherwise follow with a second send.
 * [OkHttpClient.Builder.retryOnConnectionFailure] may stay on: OkHttp then only moves to another address while nothing of the body has been written.
 *
 * Also gives the client a pool of its own that drops a quiet connection after [SEND_ONCE_IDLE_SECONDS]. Many servers close one after 5 seconds, and a
 * request written to a connection the server has closed fails, because it may not be sent again. OkHttp only looks for a closed connection after 10.
 */
internal fun OkHttpClient.Builder.sendBodyOnce(): OkHttpClient.Builder = connectionPool(ConnectionPool(5, SEND_ONCE_IDLE_SECONDS, TimeUnit.SECONDS)).addInterceptor(Interceptor { chain ->
    val request = chain.request()
    val body = request.body
    chain.proceed(if (body == null) request else request.newBuilder().method(request.method, OneShotBody(body)).build())
}).addNetworkInterceptor(Interceptor { chain ->
    val response = chain.proceed(chain.request())
    if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
})

private class OneShotBody(private val body: RequestBody) : RequestBody() {
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
}

/**
 * A client that only ever talks to addresses on the user's own network: every name must resolve entirely to such addresses, no proxy
 * stands in between, and the connected address is checked again. Host name suffixes like `.ts.net` are not trusted by themselves,
 * since a Tailscale Funnel name resolves to a public address.
 */
internal fun OkHttpClient.Builder.ownNetworkOnly(upstream: Dns = Dns.SYSTEM): OkHttpClient.Builder = proxy(java.net.Proxy.NO_PROXY).dns(PrivateOnlyDns(upstream))
    .addNetworkInterceptor(Interceptor { chain ->
        val address = chain.connection()?.route()?.socketAddress?.address
        if (address == null || !PrivateNetwork.isOwnNetworkAddress(address, chain.request().url.host)) throw PrivateAddressRefused(chain.request().url.host)
        chain.proceed(chain.request())
    })

/** Raised before a connection when a name resolves outside the user's own network while "Phone and my server only" is on. */
internal class PrivateAddressRefused(host: String) : UnknownHostException("$host does not resolve to an address on your own network")

/**
 * Resolves through [upstream] and refuses unless EVERY answer passes [PrivateNetwork.isOwnNetworkAddress]. OkHttp connects
 * only to the addresses this returns, so there is no gap between the check and the connect for DNS rebinding to use.
 * Pair it with `proxy(Proxy.NO_PROXY)`: behind a proxy the proxy would resolve the name, not this.
 */
internal class PrivateOnlyDns(private val upstream: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val found = upstream.lookup(hostname)
        if (found.isEmpty() || found.any { !PrivateNetwork.isOwnNetworkAddress(it, hostname) }) throw PrivateAddressRefused(hostname)
        return found
    }
}
