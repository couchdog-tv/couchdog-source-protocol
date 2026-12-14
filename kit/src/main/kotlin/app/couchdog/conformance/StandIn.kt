package app.couchdog.conformance

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.cert.X509Certificate
import java.time.Instant

/**
 * The stand-in Couchdog (spec §7): it takes a connector's events as Couchdog does, from `taken + 1`, in order, skipping
 * repeats, and answers `taken`. To see that the connector resends, each stream goes through [Stage]s: its token
 * refused at first, then one batch taken only in part, then taken as Couchdog would. What it saw is kept for the
 * checks ([StreamLog]).
 */
class StandIn(private val eventsToken: String) {
    enum class Stage {
        /** Refusing the token (`401`), as a Couchdog that no longer knows it: the connector must keep trying. */
        REFUSING,

        /** The next batch is taken only as far as its first event. */
        PARTIAL,

        /** The batch after the partial one must start just after it. */
        AFTER_PARTIAL,

        /** Taken as Couchdog takes them. */
        TAKING,
    }

    /** One batch as it came: when, its numbers, and what the stand-in answered. */
    class Batch(val at: Instant, val seqs: List<Long>, val status: Int, val taken: Long)

    /** Everything the stand-in saw of one stream, and where it is. */
    class StreamLog(val sourceId: String, val stream: String) {
        @Volatile var stage = Stage.REFUSING
        var taken = 0L
        val batches = mutableListOf<Batch>()
        val events = sortedMapOf<Long, JsonObject>()
        val problems = mutableListOf<String>()
        var firstRefused: Instant? = null

        /** The first number of the first batch taken after the refusals. */
        var firstAfterRefusals: Long? = null
        var partialTaken: Long? = null
        var firstAfterPartial: Long? = null
        val stageChanged: Instant get() = stageAt
        internal var stageAt: Instant = Instant.now()

        fun moveTo(next: Stage) {
            stage = next
            stageAt = Instant.now()
        }
    }

    private val lock = Any()
    private val streams = mutableMapOf<String, StreamLog>()

    /** Problems with a batch the stand-in couldn't put to a stream (another token, an unreadable batch). */
    val strays = mutableListOf<String>()

    /** The streams it was given at pairing. Until then, a batch is answered `not_ready`, and resent. */
    fun expect(sourceId: String, stream: String) = synchronized(lock) { streams[stream] = StreamLog(sourceId, stream) }

    fun log(stream: String): StreamLog = synchronized(lock) { streams.getValue(stream) }

    fun <T> read(block: () -> T): T = synchronized(lock, block)

    /** Where the connector reaches it, and its certificate's SHA-256 over HTTPS (sent at pairing, spec §5). */
    class Started(val address: String, val certificate: String?, private val stopping: () -> Unit) {
        constructor(address: String, certificate: String?, started: Started) : this(address, certificate, started.stopping)

        fun stop() = stopping()
    }

    /**
     * Listens on [port] (0: any) on every interface, over HTTPS with a certificate of its own when [https]; the
     * connector reaches it at [host] (an address of this machine it can reach).
     */
    fun start(port: Int, host: String, https: Boolean): Started {
        val keys = if (https) buildKeyStore { certificate("couchdog") { password = PASSWORD; domains = listOf(host) } } else null
        val server = embeddedServer(Netty, configure = {
            if (keys == null) {
                connector { this.port = port }
            } else {
                sslConnector(keys, "couchdog", { PASSWORD.toCharArray() }, { PASSWORD.toCharArray() }) { this.port = port }
            }
        }) {
            routing {
                post("/couchdog/v1/sources/{sourceId}/events") { take(call, call.parameters["sourceId"]!!) }
            }
        }
        server.start(wait = false)
        val bound = runBlocking { server.engine.resolvedConnectors().first().port }
        val shownHost = if (':' in host) "[$host]" else host
        val certificate = keys?.let { sha256Hex((it.getCertificate("couchdog") as X509Certificate).encoded) }
        return Started("${if (https) "https" else "http"}://$shownHost:$bound", certificate) { server.stop(0, 0) }
    }

    private suspend fun take(call: ApplicationCall, sourceId: String) {
        val text = call.receiveText()
        val (status, body) = synchronized(lock) { answer(call.request.header("Authorization"), sourceId, text) }
        call.respondText(body.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(status))
    }

    /** What Couchdog answers this batch (spec §7), noting what's wrong with it. */
    private fun answer(authorization: String?, sourceId: String, text: String): Pair<Int, JsonObject> {
        if (authorization != "Bearer $eventsToken") {
            strays += "a batch for $sourceId sent ${if (authorization == null) "with no token" else "with a token that isn't the events token from pairing"}"
            return 401 to error("unauthorized")
        }
        val problems = Schemas.problems(text, "events.json#/\$defs/EventBatch")
        if (problems.isNotEmpty()) {
            strays += "a batch for $sourceId that isn't a valid EventBatch: ${problems.joinToString("; ")}"
            return 400 to error("bad_request")
        }
        val batch = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject
        val stream = batch.string("stream")!!
        val log = streams[stream] ?: return if (streams.isEmpty()) {
            503 to error("not_ready")
        } else {
            strays += "a batch on stream $stream, which pairing didn't give it"
            409 to error("unknown_stream")
        }
        if (log.sourceId != sourceId) log.problems += "a batch on ${log.stream} sent to $sourceId's events, not ${log.sourceId}'s"
        val events = batch.objects("events")
        val seqs = events.map { it.long("seq")!! }
        if (seqs.zipWithNext().any { (a, b) -> b != a + 1 }) log.problems += "a batch numbered $seqs, not rising by one"
        val now = Instant.now()
        fun seen(status: Int) = log.batches.add(Batch(now, seqs, status, log.taken))

        when (log.stage) {
            Stage.REFUSING -> {
                if (log.firstRefused == null) log.firstRefused = now
                seen(401)
                return 401 to error("unauthorized")
            }
            Stage.PARTIAL -> {
                if (log.firstAfterRefusals == null) log.firstAfterRefusals = seqs.firstOrNull()
                if (seqs.size >= 2 && seqs.first() == log.taken + 1) {
                    log.taken = seqs.first()
                    log.events[seqs.first()] = events.first()
                    log.partialTaken = log.taken
                    log.moveTo(Stage.AFTER_PARTIAL)
                    seen(200)
                    return 200 to taken(log.taken)
                }
                // One event, or not where it should start: taken as it comes, and the next batch is the partial one.
            }
            Stage.AFTER_PARTIAL -> {
                log.firstAfterPartial = seqs.firstOrNull()
                log.moveTo(Stage.TAKING)
            }
            Stage.TAKING -> Unit
        }
        val first = seqs.firstOrNull()
        if (first != null && first <= log.taken) log.problems += "a batch from $first, after $first..${log.taken} were taken: it resends only what's after taken"
        if (first != null && first > log.taken + 1) log.problems += "a batch from $first, with ${log.taken} taken: events ${log.taken + 1}..${first - 1} were never sent"
        for ((i, seq) in seqs.withIndex()) {
            if (seq == log.taken + 1) {
                log.taken = seq
                log.events[seq] = events[i]
            } else if (seq > log.taken) {
                break
            }
        }
        seen(200)
        return 200 to taken(log.taken)
    }

    private fun error(error: String) = buildJsonObject { put("error", error) }

    private fun taken(taken: Long) = buildJsonObject { put("taken", taken) }

    private companion object {
        const val PASSWORD = "stand-in"
    }
}
