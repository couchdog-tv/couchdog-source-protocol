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
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long the kit waits, as Couchdog does (§6.5). Tests wait less. */
data class Timeouts(
    val health: Duration = 5.seconds,
    val read: Duration = 30.seconds,
    val action: Duration = 120.seconds,
    /** How long a connector may take to send its events again after a failed delivery (spec §7: within a minute). */
    val retry: Duration = 70.seconds,
)

/** No answer: it timed out, or nothing answered. A check that meets one fails with its words. */
class Unanswered(message: String) : Exception(message)

/** An answer as it came: its status, Content-Type, text and how long it took. */
class Answer(val method: String, val path: String, val status: Int, val contentType: String?, val text: String, val millis: Long) {
    /** The body as JSON, or null when it isn't. */
    val json: JsonElement? by lazy { if (Schemas.isJson(text)) Json.parseToJsonElement(text) else null }

    val ok get() = status in 200..299

    override fun toString() = "$method $path answered $status"
}

/** What fetching a stream's URL gave: its status, Content-Type and the start of its body. [url] is shown without its query. */
class Fetched(val url: String, val status: Int, val contentType: String?, val bytes: ByteArray) {
    val ok get() = status in 200..299

    override fun toString() = "GET $url answered $status"
}

/**
 * Calls one connector at [base] (no trailing slash): plain, or over HTTPS trusting only the certificate whose SHA-256
 * is [pinned] (hex), whatever name it was made for, as Couchdog does (§5).
 */
class Wire(val base: String, pinned: String?) {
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
        }
    }.build()

    /**
     * [method] [path] with [query] percent-encoded (each value whole: a time, an `ids` object), [token] as a bearer,
     * [body] as JSON and any other [headers]; within [timeout], else [Unanswered].
     */
    fun call(
        method: String,
        path: String,
        timeout: Duration,
        query: List<Pair<String, String>> = emptyList(),
        token: String? = null,
        body: JsonElement? = null,
        headers: Map<String, String> = emptyMap(),
    ): Answer {
        val shown = path + if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        val request = Request.Builder().url(base + shown).apply {
            header("Accept", "application/json")
            token?.let { header("Authorization", "Bearer $it") }
            headers.forEach { (k, v) -> header(k, v) }
            val content = body?.let { Json.encodeToString(JsonElement.serializer(), it).toRequestBody(JSON) }
            method(method, content ?: if (method == "POST") ByteArray(0).toRequestBody(null) else null)
        }.build()
        val call = client.newCall(request)
        call.timeout().timeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        val started = System.nanoTime()
        return try {
            call.execute().use { response ->
                val text = response.body.string()
                Answer(method, shown, response.code, response.header("Content-Type"), text, (System.nanoTime() - started) / 1_000_000)
            }
        } catch (e: InterruptedIOException) {
            throw Unanswered("$method $shown didn't answer within ${timeout.inWholeSeconds.coerceAtLeast(1)} s (§6.5)")
        } catch (e: IOException) {
            throw Unanswered("$method $shown: nothing answered (${e.message})")
        }
    }

    /** Anywhere else a stream can be (a CDN, another host): trusted as any HTTPS client trusts, with no token of the kit's. */
    private val elsewhere: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(0, TimeUnit.MILLISECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
    }

    /**
     * GETs a stream's [url] (spec §6.7) with its [headers] and nothing of the kit's own, reading at most [maxBytes] of
     * its body, within [timeout], else [Unanswered]. On the connector's own address (its scheme, host and port), its
     * pinned certificate is the one trusted, as on every other call.
     */
    fun fetch(url: String, headers: Map<String, String>, timeout: Duration, maxBytes: Int): Fetched {
        val shown = url.substringBefore('?')
        val ours = runCatching {
            val (a, b) = URI(url) to URI(base)
            a.scheme.equals(b.scheme, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && portOf(a) == portOf(b)
        }.getOrDefault(false)
        val request = try {
            Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.get().build()
        } catch (e: IllegalArgumentException) {
            throw Unanswered("$shown isn't a URL that can be fetched (${e.message})")
        }
        val call = (if (ours) client else elsewhere).newCall(request)
        call.timeout().timeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { response ->
                Fetched(shown, response.code, response.header("Content-Type"), response.body.byteStream().use { it.readNBytes(maxBytes) })
            }
        } catch (e: InterruptedIOException) {
            throw Unanswered("GET $shown didn't answer within ${timeout.inWholeSeconds.coerceAtLeast(1)} s")
        } catch (e: IOException) {
            throw Unanswered("GET $shown: nothing answered (${e.message})")
        }
    }

    private fun portOf(uri: URI) = if (uri.port != -1) uri.port else if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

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
