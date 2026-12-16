package app.couchdog.conformance

import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/**
 * The events part of a run (spec §7, §8): what the connector sent the [standIn] while it was paired, driven through
 * the stand-in's stages (its token refused, a batch taken in part, then taken), and what its health and its events
 * read say of them.
 */
internal class Events(
    private val wire: Wire,
    private val token: String,
    private val sources: List<Paired>,
    private val standIn: StandIn,
    private val address: String,
    private val options: Options,
    private val report: Report,
) {
    private val timeouts = options.timeouts

    fun run() {
        report.section("Events (§7), through the stand-in Couchdog at $address")
        val logs = sources.associateWith { standIn.log(it.stream) }
        // Test events (§7), asked for while the stand-in still refuses them, so the connector holds several to resend.
        val asked = sources.associateWith { source -> askForTests(source) }
        // Each stream's first batch: within a minute after a test event was written, else whenever something happens
        // in the connector, for as long as asked.
        val wait = if (asked.values.any { it.written > 0 }) maxOf(options.eventsWait, timeouts.retry) else options.eventsWait
        waitUntil(wait) { logs.values.all { log -> standIn.read { log.batches.isNotEmpty() } } }
        val quiet = logs.filterValues { log -> standIn.read { log.batches.isEmpty() } }.keys
        if (quiet.isNotEmpty()) {
            report.note("No events yet on ${quiet.joinToString { "${it.key} (${it.stream})" }}: make something happen in the connector during the run (an import, a download) to have them checked, with --events-wait")
        }
        val active = logs.filterKeys { it !in quiet }
        refusals(active)
        resends(active)
        for ((source, log) in logs) {
            checks(source, log, source in quiet)
            testArrived(source, log, asked.getValue(source))
            importsMatch(source, log, source in quiet)
        }
        standIn.read { standIn.noise }.takeIf { it > 0 }?.let {
            report.note(
                "$it batches came with a token the stand-in never gave out: refused, and not counted against the connector. " +
                    "If they're the connector's, it's sending the wrong events token, or none",
            )
        }
        report.check("events.strays", "§7", "Every batch it sent carried the events token, and was an EventBatch on a stream it was given") {
            standIn.read { standIn.strays.toList() }.forEach { expect(false) { it } }
        }
    }

    /** While the stand-in refuses its token, health says it can't reach Couchdog (spec §8); then the stand-in takes them. */
    private fun refusals(active: Map<Paired, StandIn.StreamLog>) {
        val sawUnreached = mutableSetOf<Paired>()
        waitUntil(timeouts.retry) {
            for ((source, log) in active) {
                if (log.stage != StandIn.Stage.REFUSING || source in sawUnreached) continue
                val health = runCatching { wire.call("GET", root(source) + "health", timeouts.health, token = token) }.getOrNull()
                val reaches = health?.takeIf { it.ok }?.json as? JsonObject
                if (reaches != null && reaches.get("reachesCouchdog")?.toString() != "true") {
                    sawUnreached += source
                    standIn.read { log.moveTo(StandIn.Stage.PARTIAL) }
                }
            }
            sawUnreached.size == active.size
        }
        for ((source, log) in active) {
            report.check("${source.key}.events.unreached", "§8", "While Couchdog refuses its token, health says reachesCouchdog: false") {
                expect(source in sawUnreached) { "health never said reachesCouchdog: false in the ${timeouts.retry.inWholeSeconds} s after its events were first refused" }
            }
            standIn.read { if (log.stage == StandIn.Stage.REFUSING) log.moveTo(StandIn.Stage.PARTIAL) }
        }
    }

    /** It resends after the refusals, from the start; and after a batch taken in part, from just after it (spec §7). */
    private fun resends(active: Map<Paired, StandIn.StreamLog>) {
        // Each stream's next batch comes when it tries again: within a minute (spec §7).
        waitUntil(timeouts.retry) { active.values.all { standIn.read { it.firstAfterRefusals != null } } }
        waitUntil(timeouts.retry) { active.values.all { standIn.read { it.partialTaken == null || it.firstAfterPartial != null } } }
        for ((source, log) in active) {
            report.check("${source.key}.events.resent", "§7", "After its events were refused, it sends them again, from 1, within a minute") {
                val first = standIn.read { log.firstAfterRefusals } ?: fail("no batch in the ${timeouts.retry.inWholeSeconds} s after the refusals ended")
                // Past 1 only for events it no longer keeps, caught up as gone (§7).
                val gone = standIn.read { log.gone }
                expect(first == 1L || gone) { "the first batch taken started at $first, not 1" }
            }
            report.check("${source.key}.events.after-taken", "§7", "After a batch taken only in part, it sends from just after what was taken") {
                val (partial, next) = standIn.read { log.partialTaken to log.firstAfterPartial }
                if (partial == null) skip("its batches had one event each, so none could be taken in part")
                if (next == null) fail("nothing more in the ${timeouts.retry.inWholeSeconds} s after $partial was taken")
                expect(next == partial + 1) { "taken was $partial, and its next batch started at $next" }
            }
        }
    }

    private fun askForTests(source: Paired) = askForTests(wire, token, source, timeouts)

    /**
     * Each `imported` event it sent, and the same import's entry in `GET imports`, carry the identical `at` (spec §6.1,
     * §7): how Couchdog knows an import it already told.
     */
    private fun importsMatch(source: Paired, log: StandIn.StreamLog, quiet: Boolean) {
        report.check("${source.key}.events.imports-match", "§6.1, §7", "Its imported events and GET imports carry the identical at for each import") {
            if (source.givesStream) skip("a stream source brings nothing into the library, so it has no imports (§6.1)")
            if (quiet) skip("no events")
            val imported = standIn.read { log.events.values.filter { it.string("type") == "imported" } }
            if (imported.isEmpty()) skip("it sent no imported event during the run, so there was none to compare")
            val earliest = imported.mapNotNull { runCatching { Instant.parse(it.string("at")) }.getOrNull() }.minOrNull() ?: fail("no readable at")
            val entries = validObject(
                wire.call("GET", root(source) + "imports", timeouts.read, listOf("since" to earliest.toString()), token),
                "calls.json#/\$defs/Imports",
            ).objects("imports")
            for (e in imported) {
                val title = e.int("title")
                val at = e.string("at")
                val episodes = e.objects("episodes")
                // A show's import, episode by episode (its event lists them, §7); a film's, the title.
                if (source.kind == "show" && episodes.isEmpty()) continue
                val wanted = if (episodes.isEmpty()) listOf<Pair<Int?, Int?>>(null to null) else episodes.map { it.int("season") to it.int("number") }
                for ((season, number) in wanted) {
                    val same = entries.filter { it.int("title") == title && it.int("season") == season && it.int("number") == number }
                    val what = "title $title${season?.let { " S${it}E$number" } ?: ""}"
                    if (same.isEmpty()) {
                        expect(false) { "event ${e.long("seq")} imported $what at $at, and GET imports since $earliest has no entry for it" }
                    } else {
                        // The same instant to the millisecond, however each is written (§6.1).
                        val ms = millis(at)
                        expect(ms != null && same.any { millis(it.string("at")) == ms }) { "event ${e.long("seq")} imported $what at $at; GET imports has it at ${same.map { it.string("at") }}" }
                    }
                }
            }
        }
    }

    private fun testArrived(source: Paired, log: StandIn.StreamLog, asked: Asked) {
        report.check("${source.key}.events.test", "§7", "POST events/test answers Said, and its test event arrives") {
            asked.problems.forEach { expect(false) { it } }
            val arrived = standIn.read { log.events.values.count { it.string("type") == "test" } }
            expect(arrived >= asked.written) { "${asked.written} test events were asked for, and $arrived arrived" }
        }
    }

    private fun checks(source: Paired, log: StandIn.StreamLog, quiet: Boolean) {
        report.check("${source.key}.events.delivery", "§7", "Its batches are numbered from 1, rising by one, each from just after what was taken") {
            if (quiet) skip("no events")
            standIn.read { log.problems.distinct() }.forEach { expect(false) { it } }
            val firstSeq = standIn.read { log.batches.firstOrNull()?.seqs?.firstOrNull() }
            if (source.kind == "show") {
                standIn.read { log.events.values.filter { it.string("type") == "imported" && it.objects("episodes").isEmpty() } }.take(SHOWN).forEach { e ->
                    expect(false) { "event ${e.long("seq")}: a show's imported event lists its episodes (§7)" }
                }
            }
            expect(firstSeq == null || firstSeq == 1L || standIn.read { log.gone }) { "its stream's first batch started at $firstSeq: a new stream starts at 1" }
        }
        report.check("${source.key}.events.kept", "§7", "It keeps its events for 7 days: none gone that were written since") {
            if (quiet) skip("no events")
            val (gone, before) = standIn.read { log.gone to log.goneBefore }
            if (!gone) return@check
            // Gone is right only for events older than 7 days, by the source's own clock (its time at pairing).
            val keptFrom = standIn.read { standIn.pairedAt }.minus(java.time.Duration.ofDays(KEPT_DAYS))
            expect(before != null && before.isBefore(keptFrom)) {
                "it answered gone for events before one written at ${before ?: "(no time)"}, less than $KEPT_DAYS days before it paired: a source keeps them $KEPT_DAYS days"
            }
        }
        report.check("${source.key}.events.caught-up", "§7, §8", "Everything it wrote is taken, and its health's eventsSent says so") {
            if (quiet) skip("no events")
            var sent: Long? = null
            var reaches: String? = null
            val settled = waitUntil(timeouts.retry) {
                val health = runCatching { wire.call("GET", root(source) + "health", timeouts.health, token = token) }.getOrNull()
                val json = health?.takeIf { it.ok }?.json as? JsonObject
                sent = json?.obj("eventsSent")?.long(source.stream)
                reaches = json?.get("reachesCouchdog")?.toString()
                sent != null && sent == standIn.read { log.taken } && reaches == "true"
            }
            if (!settled) {
                fail("after ${timeouts.retry.inWholeSeconds} s, health says eventsSent ${sent ?: "(none for ${source.stream})"} and reachesCouchdog ${reaches ?: "false"}; the stand-in has taken ${standIn.read { log.taken }}")
            }
        }
        report.check("${source.key}.events.readable", "§7", "GET events?stream=&after= gives back what it sent, a page at a time") {
            if (quiet) skip("no events")
            val taken = standIn.read { log.events.toMap() }
            val read = mutableListOf<JsonObject>()
            // From just before the first it still keeps, when it pruned some (caught up as gone).
            var after = if (standIn.read { log.gone }) (taken.keys.minOrNull() ?: 1L) - 1 else 0L
            var pages = 0
            while (true) {
                val page = validObject(
                    wire.call("GET", root(source) + "events", timeouts.read, listOf("stream" to source.stream, "after" to "$after"), token),
                    "calls.json#/\$defs/EventPage",
                )
                val events = page.objects("events")
                if (events.size > EVENTS_PAGE) fail("a page of ${events.size} events: at most $EVENTS_PAGE")
                events.firstOrNull()?.long("seq")?.let { expect(it == after + 1) { "after=$after started at $it" } }
                read += events
                val next = page.long("next") ?: break
                if (next <= after) fail("next $next after $after")
                after = next
                if (++pages > MAX_PAGES) fail("more than $MAX_PAGES pages")
            }
            val bySeq = read.associateBy { it.long("seq")!! }
            for ((seq, event) in taken) {
                val again = bySeq[seq]
                if (again == null) {
                    expect(false) { "event $seq was sent, and isn't in its events" }
                } else {
                    // The same time however it's written (`…:00Z`, `…:00.000Z`).
                    val sameTime = runCatching { Instant.parse(again.string("at")) == Instant.parse(event.string("at")) }.getOrDefault(false)
                    expect(again.string("type") == event.string("type") && sameTime) {
                        "event $seq was sent as ${event.string("type")} at ${event.string("at")}, and reads as ${again.string("type")} at ${again.string("at")}"
                    }
                }
            }
        }
    }

    private fun root(source: Paired) = root(source.sourceId)

    private companion object {
        const val KEPT_DAYS = 7L
        const val SHOWN = 5

        fun millis(at: String?): Instant? = at?.let { runCatching { Instant.parse(it).truncatedTo(java.time.temporal.ChronoUnit.MILLIS) }.getOrNull() }
    }
}

/**
 * The events part of a run against a connector whose events are read (spec §7, revision 6): it sends nothing to the
 * [standIn], and Couchdog reads each stream with `GET events`, `after` being what it has taken; its health says it
 * reaches Couchdog, as no delivery of its can fail (§8).
 */
internal class ReadEvents(
    private val wire: Wire,
    private val token: String,
    private val sources: List<Paired>,
    private val standIn: StandIn,
    private val options: Options,
    private val report: Report,
) {
    private val timeouts = options.timeouts

    fun run() {
        report.section("Events (§7), read from the connector")
        val asked = sources.associateWith { askForTests(wire, token, it, timeouts) }
        // Long enough that a connector sending them after all would have, within a minute of writing them (§7).
        Thread.sleep(timeouts.retry.inWholeMilliseconds)
        report.check("events.not-sent", "§7", "It sends Couchdog no events: they're read from it") {
            val sent = standIn.read { sources.associateWith { standIn.log(it.stream).batches.size }.filterValues { it > 0 } }
            expect(sent.isEmpty()) { "its handshake says its events are read, and it sent ${sent.entries.joinToString { "${it.value} batches on ${it.key.stream}" }} to Couchdog (§7)" }
            standIn.read { standIn.strays.toList() }.forEach { expect(false) { it } }
            val noise = standIn.read { standIn.noise }
            expect(noise == 0) { "$noise batches came to Couchdog with a token it never gave out: its events are read, so it sends none (§7)" }
        }
        for (source in sources) {
            val read = report.check("${source.key}.events.read", "§7", "GET events from the start gives its events in order, a page at a time, its test events among them") {
                asked.getValue(source).problems.forEach { expect(false) { it } }
                val events = readFrom(source, 0)
                events.zipWithNext().firstOrNull { (a, b) -> b.long("seq") != a.long("seq")!! + 1 }?.let { (a, b) ->
                    fail("event ${b.long("seq")} came after ${a.long("seq")}: a stream rises by one (§7)")
                }
                events.firstOrNull()?.long("seq")?.let { expect(it == 1L) { "a new stream starts at 1, and this one's first event is $it" } }
                val tests = events.count { it.string("type") == "test" }
                expect(tests >= asked.getValue(source).written) { "${asked.getValue(source).written} test events were asked for, and $tests are in its events" }
                events.lastOrNull()?.long("seq") ?: 0L
            }
            report.check("${source.key}.events.after", "§7", "Read after what was taken, it gives only what's newer") {
                val last = read ?: skip("its events couldn't be read")
                readFrom(source, last).firstOrNull()?.long("seq")?.let { expect(it == last + 1) { "after=$last started at $it" } }
            }
            report.check("${source.key}.events.health", "§7, §8", "Its health says reachesCouchdog: true, and eventsSent is the last event read") {
                val last = read ?: skip("its events couldn't be read")
                val health = validObject(wire.call("GET", root(source.sourceId) + "health", timeouts.health, token = token), "calls.json#/\$defs/Health")
                expect(health["reachesCouchdog"]?.toString() == "true") { "reachesCouchdog is ${health["reachesCouchdog"] ?: "absent, read as false"}: a connector whose events are read sends true, as no delivery of its can fail (§8)" }
                val sent = health.obj("eventsSent")?.long(source.stream)
                // Something it wrote since the read is read now, as Couchdog's next read would.
                val now = if (sent != null && sent > last) last + readFrom(source, last).size else last
                expect(sent == now) { "eventsSent says ${sent ?: "nothing for ${source.stream}"}, and its events read up to $now" }
            }
        }
    }

    /** Its events after [after], every page, as Couchdog reads them. */
    private fun Checking.readFrom(source: Paired, after: Long): List<JsonObject> {
        val read = mutableListOf<JsonObject>()
        var from = after
        repeat(MAX_PAGES) {
            val page = validObject(
                wire.call("GET", root(source.sourceId) + "events", timeouts.read, listOf("stream" to source.stream, "after" to "$from"), token),
                "calls.json#/\$defs/EventPage",
            )
            val events = page.objects("events")
            if (events.size > EVENTS_PAGE) fail("a page of ${events.size} events: at most $EVENTS_PAGE")
            events.firstOrNull()?.long("seq")?.let { expect(it == from + 1) { "after=$from started at $it" } }
            read += events
            val next = page.long("next") ?: return read
            if (next <= from) fail("next $next after $from")
            from = next
        }
        fail("more than $MAX_PAGES pages")
    }
}

private fun root(sourceId: String) = "/couchdog/v1/sources/$sourceId/"

private const val EVENTS_PAGE = 100
private const val MAX_PAGES = 10_000
private const val POLL_MS = 100L

/** Test events asked for on each stream: more than one, so a batch can be taken in part. */
private const val TESTS = 3

/** What asking for test events got: how many were answered as written, and what was wrong. */
internal class Asked(val written: Int, val problems: List<String>)

/** Asks [source] for [TESTS] test events (§7), each an action with a key of its own. */
internal fun askForTests(wire: Wire, token: String, source: Paired, timeouts: Timeouts): Asked {
    var written = 0
    val problems = mutableListOf<String>()
    repeat(TESTS) {
        try {
            val answer = wire.call("POST", root(source.sourceId) + "events/test", timeouts.action, token = token, headers = mapOf("Idempotency-Key" to "kit-test-${java.util.UUID.randomUUID()}"))
            val shape = if (answer.ok) Schemas.problems(answer.text, "types.json#/\$defs/Said") else listOf("not a success")
            if (shape.isEmpty()) written++ else problems += "$answer, not a Said: ${shape.joinToString("; ")}"
        } catch (e: Unanswered) {
            problems += e.message.orEmpty()
        }
    }
    return Asked(written, problems)
}

/** Polls [done] until it's true or [within] passes; whether it came true. */
internal fun waitUntil(within: Duration, done: () -> Boolean): Boolean {
    val end = Instant.now().plus(within.toJavaDuration())
    while (true) {
        if (done()) return true
        if (Instant.now().isAfter(end)) return false
        Thread.sleep(POLL_MS)
    }
}
