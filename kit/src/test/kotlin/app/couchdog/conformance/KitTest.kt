package app.couchdog.conformance

import app.couchdog.conformance.fake.Breakage
import app.couchdog.conformance.fake.CANNOT_RUN
import app.couchdog.conformance.fake.FakeSource
import app.couchdog.conformance.fake.checkedAddress
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/** The kit passes a connector that keeps to the spec, and fails one broken in each way it checks. */
class KitTest {
    // read and back have room for a busy machine starting HTTPS: only a breakage that never answers waits them out.
    private val quick = Timeouts(
        health = 700.milliseconds, read = 20.seconds, lookup = 1500.milliseconds, action = 5.seconds, retry = 2.seconds,
        update = 1500.milliseconds, back = 20.seconds, poll = 50.milliseconds,
    )

    /** A fake that sends its events again quickly, and is slow (when broken so) past what the kit waits for. */
    private fun fake(
        breakages: Set<Breakage> = emptySet(),
        revision: Int = Kit.REVISION,
        pruned: Int = 0,
        eventsAge: kotlin.time.Duration = kotlin.time.Duration.ZERO,
        streams: Boolean = false,
        library: Boolean = true,
        playHeaders: Map<String, String> = emptyMap(),
        showsPlayable: Boolean = true,
        needsSetup: Boolean = false,
        update: String? = "updates_itself",
        behind: Boolean = true,
        downloadStartsAgain: Boolean = false,
        cannotReadReleases: Boolean = false,
        pageSignIn: String? = null,
        pageOwnPort: Boolean = false,
        events: String? = null,
        eachVisitor: Boolean = false,
        progressWithoutItems: Boolean = false,
        problems: Boolean = false,
        reading: Boolean = false,
        lost: Boolean = false,
        unmapped: String? = null,
        fixPage: String = "/fix",
        fixRedirect: String? = null,
    ) = FakeSource(
        breakages, slow = 3.seconds, streams = streams, library = library, revision = revision,
        retry = 50.milliseconds, pruned = pruned, eventsAge = eventsAge, playHeaders = playHeaders, showsPlayable = showsPlayable,
        needsSetup = needsSetup, update = update, behind = behind, updateTakes = 300.milliseconds, restartTakes = 200.milliseconds,
        downloadStartsAgain = downloadStartsAgain, cannotReadReleases = cannotReadReleases, pageSignIn = pageSignIn, pageOwnPort = pageOwnPort,
        events = events, eachVisitor = eachVisitor, progressWithoutItems = progressWithoutItems,
        problems = problems, reading = reading, lost = lost, unmapped = unmapped, fixPage = fixPage, fixRedirect = fixRedirect,
    )

    /** A run that may ask the connector to update itself (§9). */
    private val updating: (Options) -> Options = { it.copy(mayUpdate = true) }

    /** A run that acts on nothing: a fake of stream sources alone has no titles to get. */
    private val noActing: (Options) -> Options = { it.copy(mayAct = false, mayDelete = false, actOn = emptyList()) }

    /**
     * Runs the kit against [fake], and holds every run to the kit's two promises: it leaves no pairing behind, and
     * never shows a token, in what it prints or in its JSON.
     */
    private fun run(
        fake: FakeSource,
        https: Boolean = false,
        options: (Options) -> Options = { it },
        check: (String?) -> String? = { it },
        /** A connector that keeps a pairing it was told to forget: the one the kit can't help. */
        keepsPairings: Boolean = false,
        host: String = "127.0.0.1",
        /** The code the run is given: the one it shows, or one its page gives a visitor. */
        code: (FakeSource) -> String = { it.code },
    ): Report {
        val started = fake.start(https = https, host = host)
        val lines = mutableListOf<String>()
        try {
            val report = Report { lines += it }
            val acting = Options(
                started.address, code(fake), check = check(started.check), timeouts = quick,
                mayAct = true, mayDelete = true, actOn = listOf(ActOn("films", "tmdb", "70040"), ActOn("shows", "tvdb", "300055")),
            )
            Kit(options(acting), report).run()
            if (!keepsPairings) assertEquals(0, fake.pairingCount, "pairings left behind")
            val shown = lines.joinToString("\n") + report.json()
            // Not even part of one: any 12 characters of a token in a row.
            for (token in fake.issued) for (part in token.windowed(12)) assertFalse(part in shown, "part of a token was shown")
            return report
        } finally {
            started.stop()
            println(lines.joinToString("\n"))
        }
    }

    private val PAIRING_BREAKAGES = setOf(
        Breakage.HANDSHAKE_NO_PAIRING, Breakage.PAIRING_REVISION_4, Breakage.PAGE_NOT_THERE, Breakage.PAGE_WITHOUT_CODE,
        Breakage.PAGE_FORBIDDEN, Breakage.PAGE_CODE_IN_SCRIPT, Breakage.EVENTS_TO_ANY_HOST,
    )

    private fun Report.outcome(id: String) = results.filter { it.id == id || it.id.endsWith(".$id") }.map { it.outcome }

    @Test
    fun `a connector that keeps to the spec passes every check`() {
        val report = run(fake())
        val failed = report.results.filter { it.outcome == Outcome.FAIL }
        assertTrue(failed.isEmpty(), "failed: ${failed.joinToString { "${it.id} ${it.problems}" }}")
        // Everything ran: both sources' reads, the pieces each lists and doesn't, tokens and unpairing.
        for (id in listOf("handshake.answers", "pairing.page", "pairing.events-host", "pairing.pairs", "pairing.answer-lost", "pairing.code-used-once", "shows.titles.pages",
            "shows.episodes.show", "films.disk", "shows.downloads.status", "films.qualities", "films.lookup", "shows.lookup-tvdb",
            "shows.unsupported", "films.unsupported", "shows.paths", "auth.other-source", "pairing.unpair", "shows.events.unreached",
            "shows.events.resent", "shows.events.after-taken", "shows.events.caught-up", "shows.events.readable", "films.events.test",
            "films.events.after-taken", "events.strays", "shows.events.imports-match", "shows.actions.key-missing", "films.actions.key-too-long",
            "shows.actions.unsupported", "films.actions.unsupported-first", "shows.actions.forbidden-first", "films.actions.not-found", "shows.idempotency.repeat", "films.idempotency.conflict",
            "shows.idempotency.concurrent", "films.act.get", "films.act.get.claim", "shows.act.get.claim", "films.act.get.repeat", "shows.act.get.again", "shows.act.search",
            "shows.act.rename", "shows.act.choose", "shows.act.get.all", "shows.act.get.future", "shows.actions.future", "films.actions.future", "films.act.quality", "shows.act.stop", "films.act.stop", "films.act.delete", "films.act.delete.downloads",
            "pairing.folders", "pairing.folders-after-code", "pairing.folders-had", "shows.health.folders", "films.health.folders", "folders.call",
            "handshake.update", "update.no-token", "update.get", "update.consistent")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
    }

    @Test
    fun `a delete's downloads check is skipped before revision 9`() {
        val older = run(fake(revision = 8))
        assertEquals(listOf(Outcome.SKIP), older.outcome("films.act.delete.downloads"))
    }

    @Test
    fun `over HTTPS, it pairs once the certificate's check is the one shown`() {
        val report = run(fake(), https = true)
        assertEquals(listOf(Outcome.PASS), report.outcome("transport.certificate"))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
    }

    @Test
    fun `over HTTPS, another check stops it before anything is sent`() {
        val report = run(fake(), https = true, check = { "AAAAAAAA" })
        assertEquals(listOf(Outcome.FAIL), report.outcome("transport.certificate"))
        // Its certificate is its own, so not checked by name: nothing else was asked.
        assertEquals(listOf("transport.by-name" to Outcome.SKIP, "transport.certificate" to Outcome.FAIL), report.results.map { it.id to it.outcome })
    }

    @Test
    fun `a revision-2 stream connector, its credits only in its plays, passes`() {
        val report = run(fake(streams = true, library = false, revision = 2), options = noActing)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-films.streams.film"))
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-shows.streams.episode"))
    }

    @Test
    fun `a connector written to a later revision is one the kit can't judge, not a failure`() {
        val report = run(fake(revision = Kit.REVISION + 1))
        assertTrue(report.cannotRun!!.contains("newer kit"))
        assertEquals(0, report.failed)
    }

    @Test
    fun `events reach a stand-in Couchdog over HTTPS, its certificate pinned`() {
        val report = run(fake(), options = { it.copy(couchdogHttps = true) })
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("films.events.test"))
    }

    @Test
    fun `paths are compared as Couchdog compares them`() {
        assertTrue(insideRoots("/data/tv/Anime/x.mkv", listOf("/data/tv")))
        assertFalse(insideRoots("/data/tv2/x.mkv", listOf("/data/tv")))
        assertTrue(insideRoots("/anything", listOf("/")))
        assertFalse(insideRoots("data/tv", listOf("/")))
        assertFalse(insideRoots("""C:\Media\x.mkv""", listOf("/")))
        assertTrue(insideRoots("d:/media/TV/x.mkv", listOf("""D:\Media""")))
        assertFalse(insideRoots("/data/tv/../x.mkv", listOf("/data/tv")))
        assertFalse(insideRoots("""D:\Media\..\x.mkv""", listOf("""D:\Media""")))
    }

    @Test
    fun `an event it can't read is noted, and the rest of its events still go through`() {
        val report = run(fake(setOf(Breakage.MALFORMED_EVENT)))
        assertEquals(listOf(Outcome.FAIL), report.outcome("shows.events.delivery"))
        assertEquals(listOf(Outcome.PASS), report.outcome("shows.events.caught-up"))
        assertEquals(listOf(Outcome.PASS), report.outcome("shows.events.test"))
    }

    @Test
    fun `without --may-act, nothing it sends changes anything`() {
        val fake = fake()
        val report = run(fake, options = { it.copy(mayAct = false, mayDelete = false, actOn = emptyList()) })
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertFalse(fake.changed, "the fake was changed")
        assertTrue(report.results.none { ".act." in it.id })
    }

    @Test
    fun `a title it already keeps isn't acted on, and the run stops touching nothing`() {
        val fake = fake()
        val report = run(fake, options = { it.copy(actOn = listOf(ActOn("films", "tmdb", "70004"))) })
        assertTrue(report.cannotRun!!.contains("already keeps"))
        assertFalse(fake.changed, "the fake was changed")
    }

    @Test
    fun `a connector that no longer keeps untaken events still gets its stream taken`() {
        // Its first 50 events, written 8 days ago by its clock, pruned: it sends from 51, the stand-in reads events after
        // 0 (gone) and imports between, and takes on.
        val report = run(fake(pruned = 50, eventsAge = 8.days))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        for (id in listOf("shows.events.resent", "shows.events.delivery", "shows.events.caught-up", "shows.events.readable", "shows.events.test", "shows.events.kept")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
    }

    @Test
    fun `a connector with stream sources beside its library sources passes every check`() {
        val report = run(fake(streams = true))
        val failed = report.results.filter { it.outcome == Outcome.FAIL }
        assertTrue(failed.isEmpty(), "failed: ${failed.joinToString { "${it.id} ${it.problems}" }}")
        for (id in listOf("handshake.streams", "pairing.pairs", "pairing.path-mismatch", "stream-films.streams.no-library",
            "stream-shows.streams.no-library", "stream-films.streams.not-wanted", "stream-shows.streams.not-wanted", "stream-films.streams.film",
            "stream-films.streams.film.none", "stream-shows.streams.episodes", "stream-shows.streams.episode", "stream-shows.streams.episode.none",
            "stream-shows.episodes", "stream-films.upcoming", "stream-shows.lookup", "stream-films.events.test", "stream-shows.events.delivery",
            "stream-shows.events.caught-up", "stream-films.actions.key-missing", "stream-films.idempotency.conflict", "films.act.get", "shows.paths")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
        // Nothing of the library's is asked of a stream source but to see it unsupported.
        for (id in listOf("files", "disk", "imports", "paths", "act.get")) {
            assertTrue(report.results.none { it.id == "stream-films.$id" || it.id == "stream-shows.$id" }, id)
        }
        assertEquals(listOf(Outcome.SKIP), report.outcome("stream-films.actions.not-found"))
        assertEquals(listOf(Outcome.SKIP), report.outcome("stream-shows.events.imports-match"))
    }

    @Test
    fun `a connector of stream sources alone passes, with no folders to mismatch`() {
        val report = run(fake(streams = true, library = false), options = noActing)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.SKIP), report.outcome("pairing.path-mismatch"))
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-films.streams.film"))
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-films.events.caught-up"))
    }

    @Test
    fun `over HTTPS, a stream on the connector's own address is fetched with its pinned certificate`() {
        val report = run(fake(streams = true, library = false), https = true, options = noActing)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-shows.streams.episode"))
    }

    @Test
    fun `a play's ordinary headers don't blank the report, and its secret one is never shown`() {
        val lines = mutableListOf<String>()
        val fake = fake(streams = true, library = false, playHeaders = mapOf("Referer" to "https://example.org/", "X-Api-Version" to "2"))
        val started = fake.start()
        try {
            val report = Report { lines += it }
            Kit(noActing(Options(started.address, fake.code, timeouts = quick)), report).run()
            assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
            val shown = lines.joinToString("\n") + report.json()
            assertFalse("not shown)" in shown, "something was blanked as a secret")
            assertTrue("checking episode 2201 of show 22" in shown, "the report lost its numbers")
        } finally {
            started.stop()
        }
    }

    @Test
    fun `shows with nothing playable yet, every season's files 0, are skipped, not failed`() {
        val report = run(fake(streams = true, library = false, showsPlayable = false), options = noActing)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.SKIP), report.outcome("stream-shows.streams.episode"))
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-shows.streams.episodes"))
    }

    @Test
    fun `acting on a stream source's title is one the kit can't do, touching nothing`() {
        val fake = fake(streams = true, library = false)
        val report = run(fake, options = { it.copy(actOn = listOf(ActOn("stream-films", "tmdb", "71007"))) })
        assertTrue(report.cannotRun!!.contains("gives a stream"), report.cannotRun)
        assertFalse(fake.changed, "the fake was changed")
    }

    @Test
    fun `a revision-1 connector isn't asked for revision 2's seasons or future`() {
        val report = run(fake(revision = 1))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertTrue(report.results.none { it.id.endsWith(".act.get.all") || it.id.endsWith(".actions.future") })
    }

    @Test
    fun `a revision-4 connector, with no pairing page to say, isn't held to revision 5's`() {
        val report = run(fake(revision = 4))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.SKIP), report.outcome("pairing.page"))
        assertEquals(listOf(Outcome.SKIP), report.outcome("pairing.events-host"))
    }

    @Test
    fun `a revision-9 connector isn't held to revision 10's lookup`() {
        val older = run(fake(setOf(Breakage.SLOW_LOOKUP), revision = 9))
        assertEquals(listOf(Outcome.PASS), older.outcome("films.lookup"))
    }

    @Test
    fun `a wrong date fails the lookup by TheTVDB's id too`() {
        for (breakage in listOf(Breakage.LOOKUP_DATE_OF_THE_OTHER, Breakage.LOOKUP_DATES_REVISION_9)) {
            assertEquals(listOf(Outcome.FAIL), run(fake(setOf(breakage))).outcome("shows.lookup-tvdb"), breakage.flag)
        }
    }

    @Test
    fun `a connector at revision 7 lists its shows' queue items, and a revision-6 one isn't held to them`() {
        val current = run(fake())
        assertEquals(0, current.failed, current.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), current.outcome("shows.downloads.items"))
        val older = run(fake(revision = 6))
        assertEquals(0, older.failed, older.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.SKIP), older.outcome("shows.downloads.items"))
    }

    @Test
    fun `downloads progress may leave its statuses' queue items out, and answers none it no longer has where it gives them`() {
        for (without in listOf(false, true)) {
            val report = run(fake(progressWithoutItems = without))
            assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
            assertEquals(listOf(Outcome.PASS), report.outcome("shows.downloads.progress"), "without items: $without")
        }
    }

    @Test
    fun `a pairing page behind the connector's own sign-in, by a redirect or a 401, is one the kit can't see into, and that's no failure`() {
        for (signIn in listOf("redirect", "401")) {
            val report = run(fake(pageSignIn = signIn))
            assertEquals(0, report.failed, "$signIn: " + report.results.filter { it.outcome == Outcome.FAIL }.toString())
            assertEquals(listOf(Outcome.SKIP), report.outcome("pairing.page"), signIn)
        }
    }

    @Test
    fun `a pairing page on a port of its own, plain HTTP beside the connector's HTTPS, shows the code`() {
        val report = run(fake(pageOwnPort = true), https = true)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("pairing.page"))
    }

    @Test
    fun `a pairing's Couchdog is where it came from, by its address or a name, and from this machine any of its own`() {
        val checked = ::checkedAddress
        assertEquals("127.0.0.1", checked("127.0.0.1", "127.0.0.1")?.hostAddress)
        assertTrue(checked("localhost", "127.0.0.1")?.isLoopbackAddress == true)
        assertTrue(checked("::1", "127.0.0.1")?.isLoopbackAddress == true)
        // Java reads an IPv4-mapped IPv6 address as its IPv4 address.
        assertEquals("127.0.0.1", checked("127.0.0.1", "::ffff:127.0.0.1")?.hostAddress)
        assertEquals(null, checked("192.0.2.1", "127.0.0.1"))
        assertEquals(null, checked("192.0.2.1", "192.0.2.2"))
        assertEquals(null, checked("127.0.0.1", "192.0.2.2"))
    }

    @Test
    fun `a page shows its code as text, through tags and spaces, and not in a script or inside a longer number`() {
        for (html in listOf("<b>482913</b>", "482 913", "<span>482</span> <span>913</span>", "<b>4</b><b>8</b><b>2</b><b>9</b><b>1</b><b>3</b>",
            "482&nbsp;913", "482&#xA0;913", "482 913", "482&thinsp;913"))
            assertTrue(showsCode(html, "482913"), html)
        for (html in listOf("<script>show('482913')</script>", "<style>/* 482913 */</style>", "1482913", "4829130", "the log has it"))
            assertFalse(showsCode(html, "482913"), html)
    }

    @Test
    fun `a page may show its code with a dash in the middle, and a phone number isn't a code`() {
        for (html in listOf("482-913", "<b>482</b>-<b>913</b>", "482\u2010913", "482\u2011913", "482\u2013913", "482&#8209;913", "482&#x2011;913", "482&ndash;913")) {
            assertTrue(showsCode(html, "482913"), html)
            assertTrue(showsAnyCode(html), html)
        }
        for (html in listOf("482-9130", "1482-913", "482-913-5555", "1-482-913", "1-482-913-5555", "482913-5555", "555 482-9130", "482&#8209;913&#8209;5555",
            "48-29-13", "4-82913", "482--913", "<script>show('482-913')</script>")) {
            assertFalse(showsCode(html, "482913"), html)
            assertFalse(showsAnyCode(html), html)
        }
    }

    @Test
    fun `the household's networks are private, and the internet isn't`() {
        for (a in listOf("127.0.0.1", "::1", "10.1.2.3", "172.16.0.9", "192.168.1.20", "169.254.3.4", "100.64.0.1", "100.127.255.254", "fd7a:115c:a1e0::1", "fe80::1"))
            assertTrue(isPrivate(java.net.InetAddress.getByName(a)), a)
        for (a in listOf("8.8.8.8", "100.63.255.255", "100.128.0.1", "172.32.0.1", "2001:4860:4860::8888"))
            assertFalse(isPrivate(java.net.InetAddress.getByName(a)), a)
    }

    @Test
    fun `a source that needs setting up says so in its health, and that's no failure`() {
        val report = run(fake(needsSetup = true))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
    }

    @Test
    fun `problems with what to do about them pass, beside what it still needs to be set up`() {
        for (needsSetup in listOf(false, true)) {
            val report = run(fake(problems = true, needsSetup = needsSetup))
            assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
            assertEquals(listOf(Outcome.PASS), report.outcome("films.health.problems"))
            assertEquals(listOf(Outcome.PASS), report.outcome("health.shared-problems"))
        }
    }

    @Test
    fun `a connector reading its titles for the first time passes, listing what it has found so far, one found as it's asked`() {
        for (revision in listOf(8, Kit.REVISION)) {
            val report = run(fake(reading = true, revision = revision), options = noActing)
            assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
            for (id in listOf("films.titles.all", "shows.titles.pages", "films.titles.limit", "films.title.not-found", "shows.episodes")) {
                assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
            }
        }
    }

    @Test
    fun `a connector that lost its titles passes, its list not ready and its titles' checks skipped`() {
        for (revision in listOf(8, Kit.REVISION)) for (streams in listOf(false, true)) {
            val report = run(fake(lost = true, revision = revision, streams = streams, library = !streams), options = noActing)
            assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
            assertEquals(setOf(Outcome.SKIP), (report.outcome("titles.all") + report.outcome("titles.pages")).toSet())
            val whose = if (streams) "stream-films, stream-shows" else "shows, films"
            assertTrue(report.summary().endsWith("NOT CHECKED, as their list is not_ready: the titles of $whose"), report.summary())
            assertEquals(setOf(Outcome.PASS), report.outcome("title.not-found").toSet())
        }
    }

    @Test
    fun `a problem two sources share may say it isn't retrying in one and leave that out in the other`() {
        fun outcome(films: String, shows: String): Outcome {
            val sources = listOf("films" to "movie", "shows" to "show").map { (key, kind) -> Paired(key, kind, "library_file", emptySet(), key, key, emptyList()) }
            val said = mapOf("films" to films, "shows" to shows).mapValues { (_, retrying) ->
                Json.parseToJsonElement("""{"problems":[{"id":"disk-low","said":"Almost out of space."$retrying}]}""").jsonObject
            }
            val report = Report {}
            sharedProblems(report, Kit.REVISION, sources) { said[it.key] }
            return report.results.single().outcome
        }
        assertEquals(Outcome.PASS, outcome("", ""))
        assertEquals(Outcome.PASS, outcome(""","retrying":false""", ""))
        assertEquals(Outcome.PASS, outcome(""","retrying":true""", ""","retrying":true"""))
        assertEquals(Outcome.FAIL, outcome(""","retrying":true""", ""))
        assertEquals(Outcome.FAIL, outcome(""","retrying":true""", ""","retrying":false"""))
    }

    @Test
    fun `a folder it couldn't map, and says so, passes beside those it could`() {
        val report = run(fake(unmapped = "/downloads/films"))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        for (id in listOf("pairing.folders", "pairing.folders-had", "films.health.folders")) assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
    }

    @Test
    fun `a problem's page is opened whatever characters the spec lets it have, and may ask for its sign-in on another site`() {
        for (page in listOf("/fix?a=x|y", "/fix?q={id}", "/fix?a=100%", "/fix?a=%7Cb", "/fix#a#b")) {
            val report = run(fake(problems = true, fixPage = page), options = noActing)
            assertEquals(listOf(Outcome.PASS), report.outcome("films.health.problems"), page)
        }
        assertEquals("/fix?a=x%7Cy&b=%25&c=%7C", asRequested("/fix?a=x|y&b=%&c=%7C#d#e"))
        val away = run(fake(problems = true, fixRedirect = "https://sign-in.example/"), options = noActing)
        assertEquals(listOf(Outcome.PASS), away.outcome("films.health.problems"))
    }

    @Test
    fun `a stream connector reading its titles for the first time passes, with no folders to say or be told of`() {
        val report = run(fake(streams = true, library = false, reading = true), options = noActing)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-films.health.reading"))
        for (id in listOf("stream-films.health.folders", "pairing.folders", "pairing.folders-after-code", "pairing.folders-had", "folders.call")) {
            assertEquals(listOf(Outcome.SKIP), report.outcome(id), id)
        }
    }

    @Test
    fun `a revision-10 connector, saying in words alone what's wrong, isn't held to revision 11's`() {
        val report = run(fake(revision = 10, problems = true))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        for (id in listOf("films.health.problems", "films.health.folders", "films.health.reading", "pairing.folders", "pairing.folders-after-code", "folders.call")) {
            assertEquals(listOf(Outcome.SKIP), report.outcome(id), id)
        }
    }

    @Test
    fun `without --may-update, it never asks the connector to update`() {
        val fake = fake()
        val report = run(fake)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertFalse(fake.updateAsked, "the kit asked it to update")
        assertEquals("1.4.0", fake.version)
        assertTrue(report.results.none { it.id in setOf("update.post", "update.download", "update.back", "update.after") })
    }

    @Test
    fun `with --may-update, it gets its update, switches, and comes back newer`() {
        val fake = fake()
        val report = run(fake, options = updating)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        for (id in listOf("update.get", "update.post", "update.download", "update.back", "update.after", "auth.no-token", "pairing.unpair")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
        assertEquals("1.5.0", fake.version)
    }

    @Test
    fun `over HTTPS, it comes back from its update with the certificate it was paired with`() {
        val fake = fake()
        val report = run(fake, https = true, options = updating)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("update.after"))
        assertEquals(listOf(Outcome.PASS), report.outcome("pairing.unpair"))
    }

    @Test
    fun `a download that starts again, its done going back, is no failure`() {
        val fake = fake(downloadStartsAgain = true)
        val report = run(fake, options = updating)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("update.download"))
        assertEquals("1.5.0", fake.version)
    }

    @Test
    @Timeout(30)
    fun `a connector that can't read its releases is asked until --update-wait, then skipped, never switched`() {
        val fake = fake(cannotReadReleases = true)
        val report = run(fake, options = { it.copy(mayUpdate = true, updateWait = 1.seconds) })
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.SKIP), report.outcome("update.download"))
        assertTrue(report.results.none { it.id == "update.back" })
        assertEquals("1.4.0", fake.version)
    }

    @Test
    fun `a connector that's up to date has nothing to do, and that's no failure`() {
        val fake = fake(behind = false)
        val report = run(fake, options = updating)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("update.post"))
        assertTrue(report.results.none { it.id == "update.download" || it.id == "update.back" })
    }

    @Test
    fun `a connector that says nothing of its updates, or only reports them, is never asked to update`() {
        val silent = fake(update = null)
        val report = run(silent, options = updating)
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertTrue(report.results.none { it.id.startsWith("update.") || it.id == "handshake.update" })

        val reports = fake(update = "reports")
        val reported = run(reports, options = updating)
        assertEquals(0, reported.failed, reported.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), reported.outcome("update.get"))
        assertFalse(reports.updateAsked, "a connector that only reports was asked to update")
    }

    /** A connector whose events are read (revision 6), its page giving each visitor a code of their own. */
    private fun reader(breakages: Set<Breakage> = emptySet(), streams: Boolean = false, library: Boolean = true) =
        fake(breakages, streams = streams, library = library, events = "read", eachVisitor = true)

    @Test
    fun `a connector whose events are read, each visitor given a code of their own, passes`() {
        val report = run(reader(), code = { it.visit() })
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        for (id in listOf("handshake.events", "pairing.page", "pairing.pairs", "events.not-sent", "shows.events.read", "films.events.read",
            "shows.events.after", "shows.events.health", "films.events.health")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
        // It takes a pairing from any address, so the kit doesn't try one elsewhere.
        assertEquals(listOf(Outcome.SKIP), report.outcome("pairing.events-host"))
    }

    @Test
    fun `a connector of stream sources alone whose events are read, as one on the internet would be, passes`() {
        val report = run(reader(streams = true, library = false), options = noActing, code = { it.visit() })
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
        assertEquals(listOf(Outcome.PASS), report.outcome("stream-films.events.read"))
    }

    @Test
    fun `a certificate valid for the connector's name is checked by that name, with no check asked for`() {
        // The fake's own certificate stands in for a public certificate authority's, for the name localhost.
        val report = run(reader(), https = true, host = "localhost", code = { it.visit() }, check = { null }, options = { it.copy(publicTrust = trusting(it.address)) })
        assertEquals(listOf(Outcome.PASS), report.outcome("transport.by-name"))
        assertEquals(emptyList(), report.outcome("transport.certificate"))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
    }

    @Test
    fun `a certificate of its own is pinned after its check, not checked by name`() {
        val report = run(fake(), https = true, host = "localhost")
        assertEquals(listOf(Outcome.SKIP), report.outcome("transport.by-name"))
        assertEquals(listOf(Outcome.PASS), report.outcome("transport.certificate"))
    }

    @Test
    fun `a connector whose events are read, at https with a certificate of its own, fails`() {
        val report = run(reader(), https = true, host = "localhost")
        assertEquals(listOf(Outcome.SKIP), report.outcome("transport.by-name"))
        assertEquals(listOf(Outcome.FAIL), report.outcome("handshake.events"))
    }

    /** Trusts, as a certificate authority, the certificate [address] shows. */
    private fun trusting(address: String): javax.net.ssl.X509TrustManager {
        val der = certificateAt(address)
        val certificate = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        val store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("ca", certificate) }
        return javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            .trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
    }

    @ParameterizedTest
    @EnumSource(Breakage::class)
    fun `a broken connector fails the check for what's broken`(breakage: Breakage) {
        val fake = when {
            breakage.streams -> fake(setOf(breakage), streams = true, library = false)
            breakage.reads -> reader(setOf(breakage))
            breakage.problems -> fake(setOf(breakage), problems = true)
            breakage.reading -> fake(setOf(breakage), lost = true)
            // A gone comes only from events it no longer keeps.
            breakage == Breakage.GONE_WITHOUT_FROM -> fake(setOf(breakage), pruned = 30, eventsAge = 8.days)
            else -> fake(setOf(breakage))
        }
        val options = when {
            breakage.streams || breakage.reading -> noActing
            breakage.updates -> updating
            else -> { it -> it }
        }
        val report = run(
            fake, options = options, keepsPairings = breakage == Breakage.UNPAIR_KEEPS_TOKEN || breakage == Breakage.UPDATE_NEVER_BACK,
            code = { if (breakage.reads) it.visit() else it.code },
        )
        if (breakage.fails == CANNOT_RUN) {
            assertTrue(report.cannotRun != null, "${breakage.flag} should stop the run, exit 2")
            if (breakage == Breakage.GET_WRONG_TITLE) {
                // It says what get claimed, and that it's still wanted, to be stopped by hand.
                val said = report.cannotRun!!
                assertTrue("answered title 2" in said && "tmdb" in said && "still wanted on kit-films" in said && "by hand" in said, said)
            }
            return
        }
        val outcomes = report.outcome(breakage.fails)
        if (breakage in PAIRING_BREAKAGES) {
            // Revision 5's pairing checks: each breakage fails its own check, and nothing after it.
            assertEquals(listOf(breakage.fails), report.results.filter { it.outcome == Outcome.FAIL }.map { it.id }, breakage.flag)
        }
        if (breakage == Breakage.PRUNES_YOUNG) {
            // The stand-in still recovers, as Couchdog would: keeping too little is the one thing wrong.
            assertEquals(listOf("shows.events.kept"), report.results.filter { it.outcome == Outcome.FAIL }.map { it.id })
        }
        assertTrue(Outcome.FAIL in outcomes, "${breakage.flag} should fail ${breakage.fails}, got $outcomes")
    }
}
