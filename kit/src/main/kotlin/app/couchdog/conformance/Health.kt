package app.couchdog.conformance

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The revision that adds `problems`, `folders` and `reading` to health, and `folders` to a `path_mismatch` (§3). */
internal const val HEALTH_REVISION = 11

/**
 * What a source's [health] says from revision 11 on (§8): its problems with what to do about each, its folders and how
 * far its first read has got. All of it is optional, so what it leaves out is skipped.
 */
internal class Health(
    private val health: JsonObject,
    private val source: Paired,
    private val pages: Pages,
    private val report: Report,
    private val revision: Int,
) {
    fun run() {
        part("problems", "Its problems, each in said too, named once, its action's page there") { problems() }
        part("folders", "Its folders: its roots among them, of its own kind, and none to skip that holds them") { folders() }
        part("reading", "How far its first read has got: no more looked at than there are") {
            val reading = health.obj("reading")!!
            val total = reading.long("total") ?: return@part
            expect(reading.long("done")!! <= total) { "it has looked at ${reading.long("done")} of $total" }
        }
    }

    private fun part(field: String, what: String, body: Checking.() -> Unit) {
        report.check("${source.key}.health.$field", "§8, §3", what) {
            if (health[field] == null) skip("its health has no $field, which is optional")
            comesIn(field, revision)
            body()
        }
    }

    private fun Checking.problems() {
        val problems = health.objects("problems")
        val said = health.strings("said")
        expect(problems.isEmpty() || health.string("state") != "fine") { "its state is fine, with problems: ${problems.map { it.string("id") }}" }
        val ids = problems.map { it.string("id") }
        expect(ids.size == ids.toSet().size) { "an id is in one answer once: $ids" }
        for (p in problems) expect(p.string("said") in said) {
            "${p.string("id")} says \"${p.string("said")}\", and said hasn't that line: a Couchdog before revision 11 would never hear of it"
        }
        if (problems.isNotEmpty()) for (line in said - problems.mapNotNull { it.string("said") }.toSet()) {
            problem("said has \"$line\", and problems doesn't: from revision 11 Couchdog goes by problems, and would never show it")
        }
        for (p in problems) plainWords(p.string("said")!!, p.string("id")!!)
        for (p in problems) p.obj("action")?.let { action ->
            each { with(pages) { opens(action.string("page")!!, "${p.string("id")}'s page") } }
        }
    }

    private fun Checking.problem(what: String) = expect(false) { what }

    private fun Checking.folders() {
        if (source.givesStream) fail("it gives a stream, and has no folders (§6.7)")
        val folders = health.obj("folders")!!
        val titles = folders.objects("titles")
        for (f in titles) expect(f.string("kind") == source.kind) { "${f.string("path")} is a ${f.string("kind")}'s folder, in a ${source.kind} source" }
        // Each as itself: named by a folder that holds it, Couchdog would offer its owner that whole one.
        val paths = titles.filter { it.boolean("unmapped") != true }.map { it.string("path")!! }
        for (root in source.roots) expect(paths.any { samePath(root, it) }) { "it paired with $root, and that isn't among the folders it uses: $paths" }
        foldersHold(folders, source.roots)
        with(pages) { changes(folders) }
    }
}

/** A connector sends [field] only from revision 11 on (§1, §3). */
internal fun Checking.comesIn(field: String, revision: Int) {
    if (revision < HEALTH_REVISION) fail("it sends $field, and it's written to revision $revision: $field comes in revision $HEALTH_REVISION, and a sender sends only what its revision defines (§1, §3)")
}

/** [said], of [whose], names no web address (§8): an action's page is where to go. */
internal fun Checking.plainWords(said: String, whose: String) =
    expect(!WEB_ADDRESS.containsMatchIn(said)) { "$whose says \"$said\", with a web address: where to go is an action's page, or change's (§8)" }

private val WEB_ADDRESS = Regex("(?i)\\bhttps?://|\\bwww\\.")

/**
 * [folders] (a `Folders`, §5) step through no `.` or `..`, none to skip is, or holds, one of its titles' or [roots], and
 * one it couldn't map into Couchdog's space comes with where to change it.
 */
internal fun Checking.foldersHold(folders: JsonObject, roots: List<String> = emptyList()) {
    val (unmapped, mapped) = folders.objects("titles").partition { it.boolean("unmapped") == true }
    expect(unmapped.isEmpty() || folders.obj("change") != null) {
        "${unmapped.map { it.string("path") }} unmapped, with no change: Couchdog can't offer to add one, so it says where to change it in the connector (§5)"
    }
    folders.obj("change")?.string("said")?.let { plainWords(it, "change") }
    val titles = mapped.map { it.string("path")!! }
    val skip = folders.strings("skip")
    for (path in titles + skip) expect(!hasDotSegment(path) && (path.startsWith("/") || isWindowsPath(path))) { "$path isn't absolute, or steps through . or .. (§5)" }
    for (s in skip) for (t in (titles + roots).distinct()) expect(!isPathIn(t, s)) { "it says to skip $s, which holds $t, where its titles are (§5)" }
}

/**
 * The connector's own pages that what it says opens (§5, §8), each [at] the host the kit reached it at, with the
 * handshake's `pairing`'s port and scheme. Not opened when the kit isn't where the household would ([household]),
 * which [report] says.
 */
internal class Pages(
    private val wire: Wire,
    private val timeouts: Timeouts,
    private val at: (String) -> java.net.URI,
    private val household: Boolean,
    private val report: Report,
) {
    /** [page] answers as a page, or asks for its sign-in. One that goes to another host is told: only a sign-in may (§8). */
    fun Checking.opens(page: String, what: String) {
        val url = at(page)
        if (!household) {
            report.note("$what, $url, wasn't opened: the kit doesn't reach the connector from a private network or a tailnet, as the household would")
            return
        }
        val answer = wire.page(url, timeouts.read)
        val goes = answer.location?.takeIf { answer.status in 300..399 }?.let { to -> runCatching { url.resolve(to) }.getOrNull() }
        if (goes?.host != null && !goes.host.equals(url.host, ignoreCase = true)) {
            report.note("$what, $url, redirects to ${goes.scheme}://${goes.host}: only its sign-in may be on another site (§8)")
        }
        expect(answer.status in 200..399 || answer.status == 401) { "$what: $answer: it answers as a page does, or asks for a sign-in by a redirect or 401 (§8)" }
    }

    /** Where [folders] are changed in the connector, when a page can (§5). */
    fun Checking.changes(folders: JsonObject) {
        folders.obj("change")?.string("page")?.let { opens(it, "the page to change its folders") }
    }
}

/**
 * What two sources share, the disk say, is one problem (§8): one `id`, said in the same words with the same `retrying` and
 * action, so Couchdog shows it once. Read again when they differ, as a problem's words may change between one source's answer and
 * the next's.
 */
internal fun sharedProblems(report: Report, revision: Int, sources: List<Paired>, health: (Paired) -> JsonObject?) {
    report.check("health.shared-problems", "§8", "A problem two of its sources have is the same in both: its words, its retrying and its action") {
        if (revision < HEALTH_REVISION) skip("it's written to revision $revision, before problems (revision $HEALTH_REVISION)")
        if (sources.size < 2) skip("it has one source")
        fun shared() = sources.flatMap { s -> health(s)?.objects("problems").orEmpty().map { s.key to it.withoutFalseRetrying() } }
            .groupBy { (_, p) -> p.string("id") }.filterValues { it.size > 1 }
        fun differing(of: Map<String?, List<Pair<String, JsonObject>>>) = of.filterValues { said -> said.map { it.second }.distinct().size > 1 }
        val first = shared()
        if (first.isEmpty()) skip("no problem is in two of its sources now")
        val differ = generateSequence(differing(first)) { if (it.isEmpty()) null else differing(shared()) }.take(READS).last()
        for ((id, said) in differ) expect(false) { "$id isn't the same in each: ${said.joinToString { (source, p) -> "$source has $p" }}" }
    }
}

/** `retrying: false` says what leaving it out does (§1). */
private fun JsonObject.withoutFalseRetrying() = if (this["retrying"] == JsonPrimitive(false)) JsonObject(this - "retrying") else this

/** How many times sources' shared problems are read before they're taken to differ. */
private const val READS = 3
