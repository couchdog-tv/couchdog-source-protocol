package app.couchdog.conformance

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.time.Duration

/**
 * One paired source's reads (§6.1), and the reads of its pieces (§6.2): each answer checked against its schema
 * and what the spec says of it, a few titles ([Options.sample]) read one by one.
 */
internal class Reads(
    private val wire: Wire,
    private val token: String,
    private val source: Paired,
    private val options: Options,
    private val report: Report,
    /** The revision the connector says it's written to (§3). */
    private val revision: Int,
    private val pages: Pages,
) {
    private val timeouts = options.timeouts
    private val sampleSize = options.sample
    private val root = "/couchdog/v1/sources/${source.sourceId}/"

    /** Every path it sent, and where: checked against its folders at the end (§5). */
    private val paths = mutableListOf<Pair<String, String>>()

    private fun get(path: String, vararg query: Pair<String, String>, timeout: Duration = timeouts.read) =
        wire.call("GET", root + path, timeout, query.toList(), token)

    private fun post(path: String, body: JsonElement) = wire.call("POST", root + path, timeouts.read, token = token, body = body)

    private fun id(id: String) = "${source.key}.$id"

    /** Its list of titles is `not_ready`: it lost what it had, and hasn't read it all again (§6.1). */
    private var lost = false

    /** [answer] says it has no such title: `not_ready` having [lost] what it had, as it may be one it hasn't read again (§6.1). */
    private fun Checking.noSuch(answer: Answer) {
        if (!lost) return refused(answer, "not_found")
        // It may have read them all since.
        val still = get("titles").status == ERROR_STATUS["not_ready"]
        if (still) refused(answer, "not_ready") else refused(answer, "not_found", "not_ready")
    }

    fun run() {
        report.section("Source \"${source.key}\" (${source.kind}, paired as ${source.sourceId}): core reads (§6.1)")
        val titles = titles()
        val samples = titles?.let(::sample).orEmpty()
        if (titles != null) {
            report.note("It keeps ${titles.size} titles; reading ${samples.size} of them one by one: ${samples.map { it.int("id") }}")
        }
        pages(titles)
        oneByOne(titles, samples)
        byIds(samples)
        if (source.kind == "show") episodes(titles, samples)
        // A stream source has no files, folders or imports (§6.1, §6.7): its own checks instead.
        if (!source.givesStream) files(samples)
        standing()
        if (!source.givesStream) checkPaths()
        if (source.givesStream) Streams(wire, token, source, options, report, revision, lost).run(titles)
        report.section("Source \"${source.key}\": pieces' reads (§6.2), it lists ${source.pieces.sorted().ifEmpty { listOf("none") }}")
        pieces(samples)
    }

    /** Every title, a page at a time with the default limit (§6.1). */
    private fun titles(): List<JsonObject>? = report.check(id("titles.all"), "§6.1", "GET titles: every page, in order of id, of its own kind") {
        val all = mutableListOf<JsonObject>()
        var after: Int? = null
        var pages = 0
        while (true) {
            val answer = get("titles", *listOfNotNull(after?.let { "after" to "$it" }).toTypedArray())
            // Having lost what it had, it can't say what it keeps until it has read it all again (§6.1).
            if (answer.status == ERROR_STATUS["not_ready"]) {
                refused(answer, "not_ready")
                lost = true
                report.titlesNotChecked += source.key
                val health = get("health", timeout = timeouts.health).json as? JsonObject
                if (revision >= HEALTH_REVISION && health?.obj("reading") == null) fail("$answer, and its health has no reading: a list is not_ready only until it has read its titles again, and health says how far it has got (§6.1, §8)")
                skip("it's reading its titles again, having lost what it had: run the kit again once it has them")
            }
            val page = validObject(answer, "calls.json#/\$defs/TitlePage")
            val got = page.objects("titles")
            expect(got.size <= DEFAULT_LIMIT) { "a page of ${got.size} titles with no limit asked: the default is $DEFAULT_LIMIT" }
            inOrder(got, after ?: 0, all.lastOrNull()?.int("id"))
            all += got
            val next = page.int("next") ?: break
            if (after != null && next <= after) fail("pages go back on themselves: next $next after $after")
            after = next
            if (++pages > MAX_PAGES) fail("more than $MAX_PAGES pages")
        }
        for (t in all) expect(t.string("kind") == source.kind) { "title ${t.int("id")} is a ${t.string("kind")} in a ${source.kind} source" }
        for (t in all) {
            t.string("path")?.let { paths += "title ${t.int("id")}'s path" to it }
            t.string("file")?.let { paths += "title ${t.int("id")}'s file" to it }
        }
        all
    }

    /** Ids rising within a page and from the page before, each above [after]. */
    private fun Checking.inOrder(titles: List<JsonObject>, after: Int, last: Int?) {
        var previous = maxOf(after, last ?: 0)
        for (t in titles) {
            val id = t.int("id")!!
            expect(id > previous) { "title $id comes after ${previous.takeIf { it > 0 } ?: "the start"}: titles come in order of id, each once, after `after`" }
            previous = maxOf(previous, id)
        }
    }

    /** Small pages give what one walk gave, in the same order (§6.1); a limit above 1000 is read as 1000. */
    private fun pages(titles: List<JsonObject>?) {
        report.check(id("titles.pages"), "§6.1", "GET titles?limit=2: small pages, each following on from the last") {
            if (titles == null) skip(NO_LIST)
            if (titles.size < 3) skip("needs 3 titles or more; it keeps ${titles.size}")
            // Reading its titles for the first time, it may find one between the two walks: each is walked again.
            var walked = titles.map { it.int("id")!! }
            var wrong: String? = null
            for (attempt in 1..WALKS) {
                wrong = smallPages(walked)
                if (wrong == null) break
                if (attempt < WALKS) walked = validObject(get("titles"), "calls.json#/\$defs/TitlePage").objects("titles").map { it.int("id")!! }
            }
            wrong?.let { fail(it) }
        }
        report.check(id("titles.limit"), "§6.1", "GET titles?limit=1001 is read as 1000, not refused") {
            if (lost) skip(NO_LIST)
            val page = validObject(get("titles", "limit" to "1001"), "calls.json#/\$defs/TitlePage")
            expect(page.objects("titles").size <= MAX_LIMIT) { "${page.objects("titles").size} titles in one page: at most $MAX_LIMIT" }
        }
    }

    /** Pages of 2 against [walked], the ids one walk gave: what's wrong, or null. */
    private fun Checking.smallPages(walked: List<Int>): String? {
        val seen = mutableListOf<Int>()
        var after: Int? = null
        var ended = false
        repeat(SMALL_PAGES) {
            if (ended) return@repeat
            val query = listOfNotNull(after?.let { "after" to "$it" }, "limit" to "2").toTypedArray()
            val page = validObject(get("titles", *query), "calls.json#/\$defs/TitlePage")
            val got = page.objects("titles")
            if (got.size > 2) fail("a page of ${got.size} titles with limit=2")
            seen += got.map { it.int("id")!! }
            val next = page.int("next")
            if (next == null) {
                ended = true
            } else {
                if (after != null && next <= after) fail("pages go back on themselves: next $next after $after")
                after = next
            }
        }
        val expected = walked.take(seen.size)
        return when {
            seen != expected -> "pages of 2 gave $seen, where one walk gave $expected: a title skipped, repeated or out of order"
            ended && seen.size != walked.size -> "pages of 2 ended after ${seen.size} titles; it keeps ${walked.size}"
            else -> null
        }
    }

    private fun absentTitle(titles: List<JsonObject>?): Int {
        val ids = titles.orEmpty().map { it.int("id")!! }.toSet()
        return generateSequence(Int.MAX_VALUE) { it - 1 }.first { it !in ids }
    }

    private fun oneByOne(titles: List<JsonObject>?, samples: List<JsonObject>) {
        report.check(id("title"), "§6.1", "GET titles/{id}: each title, as the list has it") {
            if (samples.isEmpty()) skip("no titles to read")
            for (t in samples) each {
                val id = t.int("id")!!
                val one = validObject(get("titles/$id"), "types.json#/\$defs/Title")
                expect(one.int("id") == id) { "titles/$id answered title ${one.int("id")}" }
                expect(one.string("kind") == t.string("kind")) { "titles/$id is a ${one.string("kind")}, the list says ${t.string("kind")}" }
                expect(one.stringMap("ids") == t.stringMap("ids")) { "titles/$id has ids ${one["ids"]}, the list has ${t["ids"]}" }
            }
        }
        report.check(id("title.not-found"), "§6.6", "GET titles/{id} for a title it doesn't have is not_found") {
            noSuch(get("titles/${absentTitle(titles)}"))
        }
    }

    /** `GET titles?ids=` (§4): by any one id, with ids it doesn't know beside it, and by none it has. */
    private fun byIds(samples: List<JsonObject>) {
        fun ids(vararg pairs: Pair<String, String>) = "ids" to buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }.toString()
        report.check(id("titles.by-ids"), "§4", "GET titles?ids= finds a title by each of its ids, and by one beside an id it doesn't know") {
            if (samples.isEmpty()) skip("no titles to look for")
            for (t in samples) {
                val id = t.int("id")!!
                val known = t.stringMap("ids")
                for ((catalogue, value) in known + ("couchdogkit" to "kit-1")) each {
                    val asked = if (catalogue == "couchdogkit") ids(catalogue to value, known.entries.first().toPair()) else ids(catalogue to value)
                    val found = validObject(get("titles", asked), "calls.json#/\$defs/Titles").objects("titles").map { it.int("id") }
                    expect(id in found) { "${asked.second} found $found, not title $id" }
                }
            }
        }
        report.check(id("titles.by-ids.none"), "§4", "GET titles?ids= by a catalogue it doesn't know finds nothing, and isn't refused") {
            val answer = get("titles", ids("couchdogkit" to "no-such-title"))
            if (lost && answer.status == ERROR_STATUS["not_ready"]) return@check
            val found = validObject(answer, "calls.json#/\$defs/Titles").objects("titles")
            expect(found.isEmpty()) { "found ${found.map { it.int("id") }}" }
        }
        report.check(id("titles.by-ids.malformed"), "§6.6", "GET titles?ids= that isn't a JSON object is bad_request") {
            refused(get("titles", "ids" to "tvdb=121361"), "bad_request")
        }
    }

    private fun episodes(titles: List<JsonObject>?, samples: List<JsonObject>) {
        val episodes = mutableListOf<JsonObject>()
        report.check(id("episodes"), "§6.1", "GET titles/{id}/episodes, with and without pictures: the show's own episodes") {
            if (samples.isEmpty()) skip("no shows to read")
            for (t in samples) for (pictures in listOf(false, true)) each {
                val id = t.int("id")!!
                val got = validObject(get("titles/$id/episodes", "pictures" to "$pictures"), "calls.json#/\$defs/Episodes").objects("episodes")
                for (e in got) expect(e.int("title") == id) { "titles/$id/episodes has episode ${e.int("id")} of title ${e.int("title")}" }
                val ids = got.map { it.int("id") }
                expect(ids.size == ids.toSet().size) { "titles/$id/episodes repeats an episode" }
                if (!pictures) {
                    episodes += got
                    got.forEach { e -> e.string("file")?.let { paths += "episode ${e.int("id")}'s file" to it } }
                }
            }
        }
        report.check(id("episodes.show"), "§6.1", "GET episodes/{id}/show: the show an episode is in") {
            if (episodes.isEmpty()) skip("no episodes to read")
            for (e in episodes.groupBy { it.int("title") }.values.flatMap { listOf(it.first(), it.last()) }.distinct()) each {
                val show = validObject(get("episodes/${e.int("id")}/show"), "calls.json#/\$defs/ShowOf")
                expect(show.int("title") == e.int("title")) { "episodes/${e.int("id")}/show is ${show.int("title")}, not ${e.int("title")}" }
            }
        }
        report.check(id("episodes.not-found"), "§6.6", "Episodes of a title it doesn't have, and the show of an episode it doesn't have, are not_found") {
            each { noSuch(get("titles/${absentTitle(titles)}/episodes", "pictures" to "false")) }
            val have = episodes.map { it.int("id")!! }.toSet()
            each { noSuch(get("episodes/${generateSequence(Int.MAX_VALUE) { it - 1 }.first { it !in have }}/show")) }
        }
    }

    private fun files(samples: List<JsonObject>) {
        report.check(id("files"), "§6.1", "GET titles/{id}/files: a title's files") {
            if (samples.isEmpty()) skip("no titles to read")
            for (t in samples) each {
                val id = t.int("id")!!
                val files = validObject(get("titles/$id/files"), "calls.json#/\$defs/Files").objects("files")
                files.forEach { f -> paths += "title $id's file ${f.int("id")}" to f.string("path")!! }
            }
        }
    }

    /** What doesn't depend on a title: disk and imports (not a stream source's, §6.1), upcoming, health, events. */
    private fun standing() {
        if (!source.givesStream) library()
        upcomingHealthEvents()
    }

    private fun library() {
        report.check(id("disk"), "§6.1", "GET disk: its free and total space, or 404 when it can't say") {
            val answer = get("disk")
            if (answer.status == 404) {
                refused(answer, "not_found")
            } else {
                val disk = validObject(answer, "calls.json#/\$defs/Disk")
                expect(disk.long("freeBytes")!! <= disk.long("totalBytes")!!) { "more free (${disk.long("freeBytes")}) than in all (${disk.long("totalBytes")})" }
            }
        }
        val since = Instant.now().minus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).plusMillis(250)
        report.check(id("imports"), "§6.1", "GET imports?since= (a time with a fraction, percent-encoded): what came in since then") {
            val imports = validObject(get("imports", "since" to since.toString()), "calls.json#/\$defs/Imports").objects("imports")
            for (i in imports) expect(!Instant.parse(i.string("at")).isBefore(since)) { "an import at ${i.string("at")}, before $since" }
        }
        val until = since.plus(4, ChronoUnit.DAYS)
        report.check(id("imports.until"), "§6.1", "GET imports?since=&until=: only what came in between") {
            val imports = validObject(get("imports", "since" to since.toString(), "until" to until.toString()), "calls.json#/\$defs/Imports").objects("imports")
            for (i in imports) {
                val at = Instant.parse(i.string("at"))
                expect(!at.isBefore(since) && at.isBefore(until)) { "an import at $at, outside $since to $until" }
            }
        }
        report.check(id("imports.since"), "§6.1", "GET imports?since= is inclusive: an import at exactly since is in it") {
            val all = validObject(get("imports", "since" to since.toString()), "calls.json#/\$defs/Imports").objects("imports")
            val one = all.firstOrNull() ?: skip("it has no imports since $since to read again")
            val at = one.string("at")!!
            val again = validObject(get("imports", "since" to at), "calls.json#/\$defs/Imports").objects("imports")
            expect(again.any { it.int("title") == one.int("title") && it.int("season") == one.int("season") && it.int("number") == one.int("number") && it.string("at") == at }) {
                "an import of title ${one.int("title")} at $at isn't in GET imports?since=$at"
            }
        }
        report.check(id("imports.bad-time"), "§6.6", "GET imports?since=yesterday (not a time) is bad_request") {
            refused(get("imports", "since" to "yesterday"), "bad_request")
        }
    }

    private fun upcomingHealthEvents() {
        val from = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        val to = from.plus(31, ChronoUnit.DAYS)
        report.check(id("upcoming"), "§6.1", "GET upcoming?from=&to=: what it expects then") {
            val upcoming = validObject(get("upcoming", "from" to "$from", "to" to "$to"), "calls.json#/\$defs/UpcomingList").objects("upcoming")
            for (u in upcoming) {
                val at = Instant.parse(u.string("at"))
                expect(!at.isBefore(from) && !at.isAfter(to)) { "title ${u.int("title")} at $at, outside $from to $to" }
            }
        }
        report.check(id("health"), "§8, §6.5", "GET health, within ${timeouts.health.inWholeMilliseconds} ms") {
            validObject(get("health", timeout = timeouts.health), "calls.json#/\$defs/Health")
        }?.let { Health(it, source, pages, report, revision).run() }
        report.check(id("events"), "§7", "GET events?stream=&after=0: its stream's events, in order (or gone, for events it no longer keeps)") {
            val answer = get("events", "stream" to source.stream, "after" to "0")
            if (answer.status == 410) {
                refused(answer, "gone")
                return@check
            }
            val page = validObject(answer, "calls.json#/\$defs/EventPage")
            val seqs = page.objects("events").map { it.long("seq")!! }
            expect(seqs.size <= EVENTS_PAGE) { "${seqs.size} events in a page: at most $EVENTS_PAGE" }
            expect(seqs.zipWithNext().all { (a, b) -> b == a + 1 }) { "numbers not rising by one: $seqs" }
        }
    }

    /** Every path it sent is inside the folders it answered with at pairing, by whole segments (§5). */
    private fun checkPaths() {
        report.check(id("paths"), "§5", "Every path it sends is inside the folders it paired with (${source.roots.joinToString()})") {
            if (paths.isEmpty()) skip("it sent no paths")
            for ((where, path) in paths) {
                expect(insideRoots(path, source.roots)) { "$where, $path, isn't inside ${source.roots}, or steps through . or .." }
            }
        }
    }

    /** When what `lookup` [found] came out (§6.2, revision 10): a film's `released`, a show's `firstAired`, neither before. */
    private fun Checking.datesOf(found: List<JsonObject>) {
        for (f in found) for (date in listOf("released", "firstAired").filter { f[it] != null }) {
            val name = f.string("name")
            expect(revision >= 10) { "$name has $date, and it's written to revision $revision: it comes in revision 10, and a connector doesn't send what a later revision than the one it says adds (§3)" }
            expect(date == if (f.string("kind") == "movie") "released" else "firstAired") { "$name, a ${f.string("kind")}, has $date: a film's date is released, a show's firstAired" }
        }
    }

    private fun pieces(samples: List<JsonObject>) {
        val has = source.pieces
        val first = samples.firstOrNull()
        if ("downloads" in has) downloads(samples)
        if ("deletes" in has) report.check(id("recycle-bin"), "§6.2 deletes", "GET recycle-bin") {
            validObject(get("recycle-bin"), "calls.json#/\$defs/RecycleBin")
        }
        if ("changes_quality" in has) report.check(id("qualities"), "§6.2 changes_quality", "GET qualities") {
            validObject(get("qualities"), "calls.json#/\$defs/Qualities")
        }
        if ("finds_titles" in has) report.check(id("lookup"), "§6.2 finds_titles", "GET lookup?q=&kind=: titles found by name, any date a film's released or a show's firstAired; from revision 10, within 10 s") {
            val name = first?.obj("description")?.string("name") ?: "the"
            val answer = get("lookup", "q" to name, "kind" to source.kind, timeout = if (revision >= 10) timeouts.lookup else timeouts.read)
            val found = validObject(answer, "calls.json#/\$defs/FoundList").objects("titles")
            for (f in found) expect(f.string("kind") == source.kind) { "looking for ${source.kind}s found a ${f.string("kind")}" }
            datesOf(found)
        }
        if ("follows_tvdb" in has) report.check(id("lookup-tvdb"), "§6.2 follows_tvdb", "GET lookup?tvdb=: a show by TheTVDB's id, any date its firstAired") {
            val tvdb = samples.firstNotNullOfOrNull { it.stringMap("ids")["tvdb"] } ?: skip("none of the titles read has a tvdb id")
            datesOf(validObject(get("lookup", "tvdb" to tvdb), "calls.json#/\$defs/FoundList").objects("titles"))
        }
        val unlisted = UNSUPPORTED_READS.filterKeys { it !in has }
        report.check(id("unsupported"), "§6.2", "Reads of pieces it doesn't list answer unsupported") {
            if (unlisted.isEmpty()) skip("it lists every piece with reads")
            val title = first?.int("id") ?: 1
            for ((piece, calls) in unlisted) for (call in calls(title)) each {
                val answer = if (call.body == null) get(call.path, *call.query.toTypedArray()) else post(call.path, call.body)
                try {
                    refused(answer, "unsupported")
                } catch (e: CheckFailed) {
                    fail("$piece isn't listed: ${e.message}")
                }
            }
        }
    }

    private fun downloads(samples: List<JsonObject>) {
        val refs = samples.map { t ->
            buildJsonObject {
                put("title", t.int("id")!!)
                t.objects("seasons").firstOrNull()?.int("number")?.let { put("seasons", JsonArray(listOf(JsonPrimitive(it)))) }
            }
        }
        val statuses = report.check(id("downloads.status"), "§6.2 downloads, §6.3", "POST downloads/status: where its downloads stand, a read needing no Idempotency-Key") {
            if (refs.isEmpty()) skip("no titles to ask about")
            val answer = validObject(post("downloads/status", buildJsonObject { put("refs", JsonArray(refs)) }), "calls.json#/\$defs/Statuses")
            val asked = refs.map { it.int("title") }.toSet()
            for (s in answer.objects("statuses")) {
                expect(s.obj("ref")?.int("title") in asked) { "a status for title ${s.obj("ref")?.int("title")}, not asked about" }
            }
            answer
        }
        report.check(id("downloads.items"), "§6.3, §3", "Its statuses' queue items: none before revision 7, and each named once in a status") {
            val answer = statuses ?: skip("no statuses to ask about")
            val listed = answer.objects("statuses").filter { "items" in it }
            if (revision < 7) {
                if (listed.isNotEmpty()) fail("a status lists items, and it's written to revision $revision: items come in revision 7, and a sender sends only what its revision defines (§1, §3)")
                skip("it's written to revision $revision, before queue items (revision 7)")
            }
            for (s in listed) {
                val ids = s.objects("items").map { it.int("id") }
                expect(ids.size == ids.toSet().size) { "title ${s.obj("ref")?.int("title")}'s status names a queue item twice: $ids" }
            }
            // The queue decides which statuses have items (§6.3), and the kit can't see the queue.
            if (listed.none { it.objects("items").isNotEmpty() }) skip("no status asked about has queue items: nothing of theirs may be in its queue")
        }
        report.check(id("downloads.progress"), "§6.2 downloads, §6.3", "POST downloads/progress: the same statuses, moved on, with no queue item it no longer has") {
            val body = statuses ?: skip("no statuses to ask about")
            // Sent with an item that's left its queue (or was never in it): where it answers items, they're the ones
            // it has now, as downloads/status would give them, so never that one. It may leave items out (§6.3).
            // Couchdog sends items to no connector written before revision 7 (§3).
            if (revision < 7) {
                val bare = buildJsonObject { put("statuses", JsonArray(body.objects("statuses").map { JsonObject(it - "items") })) }
                validObject(post("downloads/progress", bare), "calls.json#/\$defs/Statuses")
                return@check
            }
            val listed = body.objects("statuses").flatMap { s -> s.objects("items").mapNotNull { it.int("id") } }.toSet()
            val left = generateSequence(Int.MAX_VALUE) { it - 1 }.first { it !in listed }
            val sent = buildJsonObject {
                put("statuses", JsonArray(body.objects("statuses").map { s ->
                    JsonObject(s + ("items" to JsonArray(s.objects("items") + buildJsonObject { put("id", left) })))
                }))
            }
            val answer = validObject(post("downloads/progress", sent), "calls.json#/\$defs/Statuses")
            for (s in answer.objects("statuses").filter { "items" in it }) {
                val ids = s.objects("items").map { it.int("id") }
                expect(left !in ids) {
                    "title ${s.obj("ref")?.int("title")}'s status answers queue item $left, sent to it and in no status it gave: where downloads/progress answers items, they're the ones the source has now, as downloads/status would give them, whatever the request carried (§6.3)"
                }
                expect(ids.size == ids.toSet().size) { "title ${s.obj("ref")?.int("title")}'s status names a queue item twice: $ids" }
            }
        }
        report.check(id("downloads.describe"), "§6.2 downloads", "POST downloads/describe: a download named") {
            val ref = refs.firstOrNull() ?: skip("no titles to ask about")
            val described = validObject(post("downloads/describe", buildJsonObject { put("ref", ref) }), "types.json#/\$defs/DownloadRef")
            expect(described.int("title") == ref.int("title")) { "described title ${described.int("title")}, asked about ${ref.int("title")}" }
        }
        report.check(id("downloads.card"), "§6.2 downloads", "GET titles/{id}/card") {
            val t = samples.firstOrNull() ?: skip("no titles to ask about")
            validObject(get("titles/${t.int("id")}/card"), "calls.json#/\$defs/Card")
        }
    }

    /** Spread through what it keeps: the first, the last, and evenly between. */
    private fun sample(titles: List<JsonObject>): List<JsonObject> {
        if (titles.size <= sampleSize) return titles
        if (sampleSize <= 1) return titles.take(sampleSize)
        return (0 until sampleSize).map { titles[it * (titles.size - 1) / (sampleSize - 1)] }.distinct()
    }

    private class Call(val path: String, val query: List<Pair<String, String>> = emptyList(), val body: JsonObject? = null)

    private companion object {
        const val DEFAULT_LIMIT = 500
        const val MAX_LIMIT = 1000
        const val MAX_PAGES = 10_000
        const val SMALL_PAGES = 5

        /** How many times the two walks of its titles are made before they're taken to differ. */
        const val WALKS = 3
        const val NO_LIST = "its titles weren't listed"
        const val EVENTS_PAGE = 100

        /** The reads of each piece, for a source that doesn't list it (§6.2). */
        val UNSUPPORTED_READS: Map<String, (Int) -> List<Call>> = mapOf(
            "downloads" to { title ->
                listOf(
                    Call("downloads/status", body = buildJsonObject { put("refs", JsonArray(emptyList())) }),
                    Call("downloads/progress", body = buildJsonObject { put("statuses", JsonArray(emptyList())) }),
                    Call("downloads/describe", body = buildJsonObject { put("ref", buildJsonObject { put("title", title) }) }),
                    Call("titles/$title/card"),
                )
            },
            "deletes" to { _ -> listOf(Call("recycle-bin")) },
            "changes_quality" to { _ -> listOf(Call("qualities")) },
            "finds_titles" to { _ -> listOf(Call("lookup", listOf("q" to "kit", "kind" to "show"))) },
            "follows_tvdb" to { _ -> listOf(Call("lookup", listOf("tvdb" to "121361"))) },
        )
    }
}
