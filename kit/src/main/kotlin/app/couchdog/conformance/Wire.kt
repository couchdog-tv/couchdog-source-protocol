package app.couchdog.conformance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.security.KeyStore
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** How long the kit waits, as Couchdog does (§6.5). Tests wait less. */
data class Timeouts(
    val health: Duration = 5.seconds,
    val read: Duration = 30.seconds,
    /** `lookup` with `q`, from revision 10. */
    val lookup: Duration = 10.seconds,
    val action: Duration = 120.seconds,
    /** How long a connector may take to send its events again after a failed delivery (spec §7: within a minute). */
    val retry: Duration = 70.seconds,
    /** How long `POST /couchdog/v1/update` may take to answer (§6.5, §9: it never waits for a download). */
    val update: Duration = 30.seconds,
    /** How long a connector that answered `202` has to come back (§9: within 10 minutes). */
    val back: Duration = 10.minutes,
    /** How often the kit asks again while a connector gets its update, or while it's away restarting (§9). */
    val poll: Duration = 5.seconds,
)

/** No answer: it timed out, or nothing answered. A check that meets one fails with its words. */
class Unanswered(message: String) : Exception(message)

/** An answer as it came: its status, Content-Type, text and how long it took. */
class Answer(
    val method: String, val path: String, val status: Int, val contentType: String?, val text: String, val millis: Long,
    /** The names of the headers it answered with, in lower case. */
    val headerNames: Set<String> = emptySet(),
) {
    /** The body as JSON, or null when it isn't. */
    val json: JsonElement? by lazy { if (Schemas.isJson(text)) Json.parseToJsonElement(text) else null }

    val ok get() = status in 200..299

    override fun toString() = "$method $path answered $status"
}

/**
 * What fetching a Play's URL gave (spec §6.7): its status, the headers the kit reads, and the start of its body. [url]
 * is where it ended, after any redirects, shown without its query.
 */
class Fetched(
    val url: String,
    val status: Int,
    val contentType: String?,
    val contentRange: String?,
    val contentLength: Long?,
    val bytes: ByteArray,
    /** Where a redirect leads (`Location`), read only of a pairing page (§5). */
    val location: String? = null,
) {
    val ok get() = status in 200..299

    override fun toString() = "GET $url answered $status"
}

/**
 * Calls one connector at [base] (no trailing slash): plain, or over HTTPS trusting only the certificate whose SHA-256
 * is [pinned] (hex), whatever name it was made for, as Couchdog does (§5). Over HTTPS with nothing pinned, its
 * certificate is checked by its name (§5, revision 6), against [publicTrust] (null: this machine's own).
 */
class Wire(val base: String, pinned: String?, publicTrust: X509TrustManager? = null) {
    private val client: OkHttpClient = OkHttpClient.Builder().apply {
        // Each call sets its own timeout (§6.5); none of OkHttp's own.
        connectTimeout(0, TimeUnit.MILLISECONDS)
        readTimeout(0, TimeUnit.MILLISECONDS)
        writeTimeout(0, TimeUnit.MILLISECONDS)
        retryOnConnectionFailure(false)
        if (pinned != null) {
            val trust = PinnedTrust(pinned)
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            sslSocketFactory(ssl.socketFactory, trust)
            hostnameVerifier { _, _ -> true }
        } else if (publicTrust != null) {
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(publicTrust), null) }
            sslSocketFactory(ssl.socketFactory, publicTrust)
        }
    }.build()

    /**
     * [method] [path] with [query] percent-encoded (each value whole: a time, an `ids` object), [token] as a bearer,
     * [body] as JSON and any other [headers]; within [timeout], else [Unanswered]. [raw] sends that text as the body
     * instead, as [rawType] (null: with no `Content-Type` at all), as a page on another site could (§5).
     */
    fun call(
        method: String,
        path: String,
        timeout: Duration,
        query: List<Pair<String, String>> = emptyList(),
        token: String? = null,
        body: JsonElement? = null,
        headers: Map<String, String> = emptyMap(),
        raw: String? = null,
        rawType: String? = null,
    ): Answer {
        val shown = path + if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        val request = Request.Builder().url(base + shown).apply {
            header("Accept", "application/json")
            token?.let { header("Authorization", "Bearer $it") }
            headers.forEach { (k, v) -> header(k, v) }
            val content = raw?.toByteArray()?.toRequestBody(rawType?.toMediaType())
                ?: body?.let { Json.encodeToString(JsonElement.serializer(), it).toRequestBody(JSON) }
            method(method, content ?: if (method == "POST") ByteArray(0).toRequestBody(null) else null)
        }.build()
        val call = client.newCall(request)
        call.timeout().timeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        val started = System.nanoTime()
        return try {
            call.execute().use { response ->
                val text = response.body.string()
                Answer(
                    method, shown, response.code, response.header("Content-Type"), text, (System.nanoTime() - started) / 1_000_000,
                    response.headers.names().mapTo(mutableSetOf()) { it.lowercase() },
                )
            }
        } catch (e: InterruptedIOException) {
            throw Unanswered("$method $shown didn't answer within ${timeout.inWholeSeconds.coerceAtLeast(1)} s (§6.5)")
        } catch (e: IOException) {
            throw Unanswered("$method $shown: nothing answered (${e.message})")
        }
    }

    /** Drops the connections kept open: after the connector restarted (§9), none of them leads anywhere. */
    fun forget() = client.connectionPool.evictAll()

    /** The connector's own origin, as the kit calls it (§6.7): its scheme, host and port. */
    private val own: URI = URI(base)

    /** On its own origin: its pinned certificate, following no redirect by itself. */
    private val ownMedia: OkHttpClient by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    /** Anywhere else a stream can be (a CDN, another host): trusted as the web is, following no redirect by itself. */
    private val elsewhere: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(0, TimeUnit.MILLISECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false).build()
    }

    /** [url] as Couchdog reads it: absolute, or relative to the address it calls the connector at (§6.7). */
    fun resolve(url: String): URI = own.resolve(url)

    /** Whether [uri] is on the connector's own origin (§6.7). */
    fun isOwn(uri: URI): Boolean = sameOrigin(uri, own)

    /**
     * GETs a Play's [url] (spec §6.7), resolved as [resolve] does, reading at most [maxBytes] of its body within
     * [timeout] (else [Unanswered]). [headers] (the Play's) go only to [url]'s own origin, on every hop; [range], the
     * kit's own, goes on every hop. Redirects are followed by
     * hand, as Couchdog follows them: only to `https`, or within the connector's own origin (failing the check for
     * any other). On the connector's own origin, its pinned certificate is the one trusted.
     */
    fun fetch(url: String, headers: Map<String, String>, timeout: Duration, maxBytes: Int, range: String? = null): Fetched {
        val origin = resolve(url)
        var at = origin
        repeat(MAX_REDIRECTS + 1) {
            val shown = at.toString().substringBefore('?')
            val request = try {
                Request.Builder().url(at.toString()).apply {
                    if (sameOrigin(at, origin)) headers.forEach { (k, v) -> header(k, v) }
                    range?.let { header("Range", it) }
                }.get().build()
            } catch (e: IllegalArgumentException) {
                throw Unanswered("$shown isn't a URL that can be fetched (${e.message})")
            }
            val call = (if (isOwn(at)) ownMedia else elsewhere).newCall(request)
            call.timeout().timeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            val next = try {
                call.execute().use { response ->
                    val location = response.header("Location")
                    if (response.code in 300..399 && location != null) {
                        at.resolve(location)
                    } else {
                        return Fetched(
                            shown, response.code, response.header("Content-Type"), response.header("Content-Range"),
                            response.header("Content-Length")?.toLongOrNull(), response.body.byteStream().use { it.readNBytes(maxBytes) },
                        )
                    }
                }
            } catch (e: InterruptedIOException) {
                throw Unanswered("GET $shown didn't answer within ${timeout.inWholeSeconds.coerceAtLeast(1)} s")
            } catch (e: IOException) {
                throw Unanswered("GET $shown: nothing answered (${e.message})")
            }
            if (!isOwn(next) && !next.scheme.orEmpty().equals("https", ignoreCase = true)) {
                throw CheckFailed("GET $shown redirects to ${next.toString().substringBefore('?')}: Couchdog follows a redirect only to https, or within the connector's own address (§6.7)")
            }
            at = next
        }
        throw CheckFailed("GET ${origin.toString().substringBefore('?')}: more than $MAX_REDIRECTS redirects")
    }

    /** Another port of the connector's own host, its certificate not pinned: only read, nothing sent to it. */
    private val anyCertificate: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(ShowAnyCertificate), null) }
        elsewhere.newBuilder().sslSocketFactory(ssl.socketFactory, ShowAnyCertificate).hostnameVerifier { _, _ -> true }.build()
    }

    /**
     * GETs the connector's pairing page at [url] (§5) as a browser would ask for it, following no redirect (one is its
     * sign-in), within [timeout] (else [Unanswered]). On its own origin its pinned certificate is the one trusted.
     */
    fun page(url: URI, timeout: Duration): Fetched {
        val shown = url.toString()
        val request = Request.Builder().url(shown).header("Accept", "text/html").get().build()
        val call = (if (isOwn(url)) ownMedia else anyCertificate).newCall(request)
        call.timeout().timeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { response ->
                Fetched(shown, response.code, response.header("Content-Type"), null, null, response.body.byteStream().use { it.readNBytes(PAGE_BYTES) }, response.header("Location"))
            }
        } catch (e: InterruptedIOException) {
            throw Unanswered("GET $shown didn't answer within ${timeout.inWholeSeconds.coerceAtLeast(1)} s")
        } catch (e: IOException) {
            throw Unanswered("GET $shown: nothing answered (${e.message})")
        }
    }

    private fun sameOrigin(a: URI, b: URI) =
        a.scheme.orEmpty().equals(b.scheme.orEmpty(), ignoreCase = true) && a.host.orEmpty().equals(b.host.orEmpty(), ignoreCase = true) && portOf(a) == portOf(b)

    private fun portOf(uri: URI) = if (uri.port != -1) uri.port else if (uri.scheme.orEmpty().equals("https", ignoreCase = true)) 443 else 80

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val MAX_REDIRECTS = 10

        /** As much of a pairing page as the kit reads looking for the code. */
        private const val PAGE_BYTES = 1 shl 20

        /** Percent-encodes [value] whole, spaces as `%20`. */
        fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }
}

/** Trusts the certificate whose SHA-256 is [pinned] (hex), and nothing else. */
internal class PinnedTrust(private val pinned: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.firstOrNull() ?: throw CertificateException("No certificate")
        if (sha256Hex(leaf.encoded) != pinned) throw CertificateException("Not the certificate paired with")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw CertificateException("No client certificates")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private object ShowAnyCertificate : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** The certificate an `https` [address] shows, DER-encoded, read without trusting it (only to show its check). */
fun certificateAt(address: String): ByteArray {
    val uri = URI(address)
    val port = if (uri.port == -1) 443 else uri.port
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(ShowAnyCertificate), null) }
    val wait = 10.seconds.inWholeMilliseconds.toInt()
    try {
        (ssl.socketFactory.createSocket() as SSLSocket).use { socket ->
            socket.connect(InetSocketAddress(uri.host, port), wait)
            socket.soTimeout = wait
            socket.startHandshake()
            return (socket.session.peerCertificates.first() as X509Certificate).encoded
        }
    } catch (e: IOException) {
        throw Unanswered("$address: no TLS answer (${e.message})")
    }
}

/** This machine's own certificate authorities, as the web trusts them. */
fun systemTrust(): X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()

/**
 * Whether the certificate an `https` [address] shows is valid for its host's name by [trust]'s certificate
 * authorities: what lets Couchdog check a connector by its name, with nothing pinned (§5, revision 6). Never for an IP
 * address.
 */
fun validForName(address: String, trust: X509TrustManager): Boolean {
    val uri = URI(address)
    val host = uri.host?.removeSurrounding("[", "]") ?: return false
    if (isIpAddress(host)) return false
    val port = if (uri.port == -1) 443 else uri.port
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val wait = 10.seconds.inWholeMilliseconds.toInt()
    return try {
        (ssl.socketFactory.createSocket() as SSLSocket).use { socket ->
            socket.sslParameters = socket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                serverNames = listOf(SNIHostName(host))
            }
            socket.connect(InetSocketAddress(host, port), wait)
            socket.soTimeout = wait
            socket.startHandshake()
            true
        }
    } catch (e: SSLException) {
        false
    } catch (e: IOException) {
        throw Unanswered("$address: no TLS answer (${e.message})")
    }
}

/** Whether [host] is an IPv4 or IPv6 address written out, not a name. */
fun isIpAddress(host: String): Boolean =
    host.contains(':') || Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$").matches(host)

/** A certificate's SHA-256 in lowercase hex: what's pinned, and what pairing sends (`pairing.json`'s `certificate`). */
fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

/**
 * A certificate's check (§5): the first 8 characters of its SHA-256 in base32 (RFC 4648's alphabet, upper case,
 * no padding), the short form a person compares by eye with what the connector shows.
 */
fun certificateCheck(der: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(der)
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    val out = StringBuilder()
    var buffer = 0
    var bits = 0
    for (byte in digest) {
        buffer = (buffer shl 8) or (byte.toInt() and 0xff)
        bits += 8
        while (bits >= 5 && out.length < 8) {
            out.append(alphabet[(buffer shr (bits - 5)) and 0x1f])
            bits -= 5
        }
        if (out.length == 8) break
    }
    return out.toString()
}
