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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.cert.X509Certificate
import java.net.InetAddress
import java.net.NetworkInterface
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

        /** A gap was caught up as §7 says with `gone`: imports read instead, from the batch whose first event was at [goneBefore]. */
        var gone = false
        var goneBefore: Instant? = null
        val stageChanged: Instant get() = stageAt
        internal var stageAt: Instant = Instant.now()

        fun moveTo(next: Stage) {
            stage = next
            stageAt = Instant.now()
        }
    }

    private val lock = Any()
    private val streams = mutableMapOf<String, StreamLog>()

    /** The connector's own mistakes with a batch it couldn't put to a stream (Couchdog's token, an unreadable batch). */
    val strays = mutableListOf<String>()

    /** Batches from something other than the connector (a token it never gave out): refused, and not counted against it. */
    var noise = 0

    /** Couchdog's token for the connector: a batch sent with it is the connector's mistake. */
    @Volatile var connectorToken: String? = null

    /** Whether its events token was revoked (the kit unpaired): batches with it are `unknown_stream` (spec §7). */
    @Volatile private var revoked = false

    private var paired = false
    /** The source's time at pairing: where imports are caught up from when no event was taken yet (spec §7). */
    var pairedAt: Instant = Instant.now()
        private set

    /** What reading a gap back gave: its events, `gone` (imports read instead, [problem] if that failed), or a failure. */
    sealed class CatchUp {
        class Events(val events: List<JsonObject>) : CatchUp()
        class Gone(val problem: String?) : CatchUp()
        class Failed(val problem: String) : CatchUp()
    }

    /**
     * How Couchdog catches up a gap (spec §7): reads `GET events?stream=&after=` for the source up to the batch's first
     * number, and on `gone` reads `GET imports?since=` instead. Set by the kit once paired; the stand-in calls it
     * outside its lock, while the batch waits.
     */
    @Volatile var catchUp: ((sourceId: String, stream: String, after: Long, first: Long, since: Instant, until: Instant?) -> CatchUp)? = null

    /** The streams pairing gave, all at once, by `SourceId`. Until then, a batch is answered `not_ready`, and resent. */
    fun expect(streamsBySource: Map<String, String>, sourcePairedAt: Instant? = null) = synchronized(lock) {
        streamsBySource.forEach { (sourceId, stream) -> streams[stream] = StreamLog(sourceId, stream) }
        paired = true
        // The source's own time at pairing when it said it (§5), else this machine's less an hour, a margin for clocks (§7).
        pairedAt = sourcePairedAt ?: Instant.now().minus(CLOCK_MARGIN)
    }

    /** Couchdog forgot the pairing: it remembers the events token as revoked (spec §7). */
    fun revoke() {
        revoked = true
    }

    fun log(stream: String): StreamLog = synchronized(lock) { streams.getValue(stream) }

    fun <T> read(block: () -> T): T = synchronized(lock, block)

    /**
     * Where the connector reaches it, its certificate's SHA-256 over HTTPS (sent at pairing, spec §5), and whether it
     * listens on every interface (when [address]'s host isn't one of this machine's own).
     */
    class Started(val address: String, val certificate: String?, val everywhere: Boolean, private val stopping: () -> Unit) {
        constructor(address: String, started: Started) : this(address, started.certificate, started.everywhere, started.stopping)

        fun stop() = stopping()
    }

    /**
     * Listens on [port] (0: any) at [host], the address the connector reaches it at, when that's one of this
     * machine's own (else on every interface: `host.docker.internal` is the host as a container sees it). Over HTTPS
     * when [https], with a certificate of its own naming [host] (an IP address as one), which the connector pins.
     */
    fun start(port: Int, host: String, https: Boolean): Started {
        val ip = runCatching { InetAddress.getByName(host) }.getOrNull()
        val own = ip != null && (ip.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(ip) != null }.getOrDefault(false))
        val literal = host.all { it.isDigit() || it == '.' } || ':' in host
        val keys = if (!https) null else buildKeyStore {
            certificate("couchdog") {
                password = PASSWORD
                if (literal && ip != null) ipAddresses = listOf(ip) else domains = listOf(host)
            }
        }
        val bind = if (own) host else "0.0.0.0"
        val server = embeddedServer(Netty, configure = {
            if (keys == null) {
                connector { this.port = port; this.host = bind }
            } else {
                sslConnector(keys, "couchdog", { PASSWORD.toCharArray() }, { PASSWORD.toCharArray() }) { this.port = port; this.host = bind }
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
        return Started("${if (https) "https" else "http"}://$shownHost:$bound", certificate, !own) { server.stop(0, 0) }
    }

    /** A batch's gap, as [answer] found it: this call's own, never shared with another batch's. */
    private class Gap(val log: StreamLog, val after: Long, val first: Long, val since: Instant, val until: Instant?)

    private suspend fun take(call: ApplicationCall, sourceId: String) {
        val text = call.receiveText()
        val authorization = call.request.header("Authorization")
        var gap: Gap? = null
        var answered = synchronized(lock) { answer(authorization, sourceId, text) { gap = it } }
        var tries = 0
        while (answered.first == GAP && tries++ < CATCH_UPS) {
            val found = gap!!
            gap = null
            val read = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { catchUp!!(found.log.sourceId, found.log.stream, found.after, found.first, found.since, found.until) }
                    .getOrElse { CatchUp.Failed("catching up after ${found.after} failed: $it") }
            }
            answered = synchronized(lock) {
                fill(found, read)
                answer(authorization, sourceId, text) { gap = it }
            }
        }
        // Still a gap after catching up (another batch kept moving the stream): the connector sends it again.
        if (answered.first == GAP) answered = 503 to error("not_ready")
        call.respondText(answered.second.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(answered.first))
    }

    /** What catching up [gap] gave, taken as Couchdog takes it (spec §7): never leaving the stream stuck at the gap. */
    private fun fill(gap: Gap, read: CatchUp) {
        val log = gap.log
        if (log.taken != gap.after) return // another batch moved it meanwhile
        when (read) {
            is CatchUp.Events -> {
                for (e in read.events) {
                    val seq = e.long("seq") ?: break
                    if (seq != log.taken + 1 || seq >= gap.first) break
                    log.taken = seq
                    if (Schemas.problems(e.toString(), "events.json#/\$defs/Event").isEmpty()) log.events[seq] = e
                }
                if (log.taken > gap.after) {
                    log.problems += "a batch from ${gap.first} with ${gap.after} taken, though it still kept ${gap.after + 1}..${log.taken}: " +
                        "it sends from taken + 1, or from the earliest event it keeps (§7)"
                }
                if (log.taken < gap.first - 1) {
                    log.problems += "a batch from ${gap.first} with ${log.taken} taken, and GET events after ${gap.after} didn't give the rest, nor answer gone (§7)"
                    log.taken = gap.first - 1
                }
            }
            is CatchUp.Gone -> {
                log.gone = true
                log.goneBefore = gap.until
                read.problem?.let { log.problems += it }
                log.taken = gap.first - 1
            }
            is CatchUp.Failed -> {
                log.problems += read.problem
                log.taken = gap.first - 1
            }
        }
    }

    /** What Couchdog answers this batch (spec §7), noting what's wrong with it. */
    private fun answer(authorization: String?, sourceId: String, text: String, onGap: (Gap) -> Unit): Pair<Int, JsonObject> {
        when (authorization) {
            "Bearer $eventsToken" -> if (revoked) return 409 to error("unknown_stream")
            "Bearer $connectorToken" -> {
                strays += "a batch for $sourceId sent with Couchdog's token for the connector, not the events token from pairing"
                return 401 to error("unauthorized")
            }
            else -> {
                noise++
                return 401 to error("unauthorized")
            }
        }
        // A batch that isn't one at all: not an object, no stream, no list of events with their numbers, over 100.
        val batch = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        val listed = (batch?.get("events") as? JsonArray)?.map { it as? JsonObject }
        val stream = (batch?.get("stream") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val numbered = listed?.map { e -> (e?.get("seq") as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it >= 1 } }
        if (stream == null || listed == null || numbered == null || numbered.any { it == null } || listed.size > MAX_BATCH) {
            strays += "a batch for $sourceId that isn't an EventBatch (a stream, and at most $MAX_BATCH events each with its seq): ${text.take(QUOTED)}"
            return 400 to error("bad_request")
        }
        if (!paired) return 503 to error("not_ready")
        if (streams.values.none { it.sourceId == sourceId }) {
            strays += "a batch sent to $sourceId's events, a source it wasn't paired for"
            return 403 to error("forbidden")
        }
        val log = streams[stream] ?: run {
            strays += "a batch on stream $stream, which pairing didn't give it"
            return 409 to error("unknown_stream")
        }
        if (log.sourceId != sourceId) {
            log.problems += "a batch on ${log.stream} sent to $sourceId's events, not ${log.sourceId}'s"
            log.batches.add(Batch(Instant.now(), numbered.map { it!! }, 403, log.taken))
            return 403 to error("forbidden")
        }
        val events = listed.map { it!! }
        val seqs = numbered.map { it!! }
        // An event Couchdog can't read is taken and skipped, never blocking the stream (spec §7): noted here.
        val readable = events.map { e ->
            val problems = Schemas.problems(e.toString(), "events.json#/\$defs/Event")
            if (problems.isNotEmpty()) log.problems += "event ${e.long("seq")} isn't a valid Event: ${problems.joinToString("; ")}"
            problems.isEmpty()
        }
        if (seqs.zipWithNext().any { (a, b) -> b != a + 1 }) log.problems += "a batch numbered $seqs, not rising by one"
        val now = Instant.now()
        fun seen(status: Int) = log.batches.add(Batch(now, seqs, status, log.taken))
        fun keep(i: Int) {
            log.taken = seqs[i]
            if (readable[i]) log.events[seqs[i]] = events[i]
        }

        // A batch past taken + 1: caught up first (spec §7), outside the lock; the batch is answered after.
        val first0 = seqs.firstOrNull()
        if (log.stage != Stage.REFUSING && first0 != null && first0 > log.taken + 1 && catchUp != null) {
            val since = log.events.lastEntry()?.value?.string("at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: pairedAt
            val until = events.first().string("at")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            onGap(Gap(log, log.taken, first0, since, until))
            return GAP to error("gap")
        }

        when (log.stage) {
            Stage.REFUSING -> {
                if (log.firstRefused == null) log.firstRefused = now
                seen(401)
                return 401 to error("unauthorized")
            }
            Stage.PARTIAL -> {
                if (log.firstAfterRefusals == null) log.firstAfterRefusals = seqs.firstOrNull()
                if (seqs.size >= 2 && seqs.first() == log.taken + 1) {
                    keep(0)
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
                keep(i)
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

        /** [answer]'s word to [take]: a gap to catch up before the batch is answered. */
        const val GAP = -1

        /** How many times one batch's gap is caught up before it's answered `not_ready` instead. */
        const val CATCH_UPS = 3

        /** How far a source's clock may be behind this machine's, when it didn't say its time at pairing. */
        val CLOCK_MARGIN: java.time.Duration = java.time.Duration.ofHours(1)
        const val MAX_BATCH = 100
        const val QUOTED = 120
    }
}
