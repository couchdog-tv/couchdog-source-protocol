package app.couchdog.conformance

import kotlinx.serialization.json.JsonObject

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
        val paths = titles.map { it.string("path")!! }
        for (root in source.roots) expect(paths.any { isPathIn(root, it) }) { "it paired with $root, and that isn't among the folders it uses: $paths" }
        foldersHold(folders, source.roots)
        with(pages) { changes(folders) }
    }
}

/** A connector sends [field] only from revision 11 on (§1, §3). */
internal fun Checking.comesIn(field: String, revision: Int) {
    if (revision < HEALTH_REVISION) fail("it sends $field, and it's written to revision $revision: $field comes in revision $HEALTH_REVISION, and a sender sends only what its revision defines (§1, §3)")
}

/** [folders] (a `Folders`, §5) step through no `.` or `..`, and none to skip is, or holds, one of its titles' or [roots]. */
internal fun Checking.foldersHold(folders: JsonObject, roots: List<String> = emptyList()) {
    val titles = folders.objects("titles").map { it.string("path")!! }
    val skip = folders.strings("skip")
    for (path in titles + skip) expect(!hasDotSegment(path) && (path.startsWith("/") || isWindowsPath(path))) { "$path isn't absolute, or steps through . or .. (§5)" }
    for (s in skip) for (t in (titles + roots).distinct()) expect(!isPathIn(t, s)) { "it says to skip $s, which holds $t, where its titles are (§5)" }
}

/**
 * The connector's own pages that what it says opens (§5, §8), each [at] the host the kit reached it at, with the
 * handshake's `pairing`'s port and scheme. Not opened when the kit isn't where the household would ([household]).
 */
internal class Pages(private val wire: Wire, private val timeouts: Timeouts, private val at: (String) -> java.net.URI, private val household: Boolean) {
    /** [page] answers as a page, or asks for its sign-in. */
    fun Checking.opens(page: String, what: String) {
        if (!household) return
        val answer = wire.page(at(page), timeouts.read)
        expect(answer.status in 200..399 || answer.status == 401) { "$what: $answer: it answers as a page does, or asks for a sign-in by a redirect or 401 (§8)" }
    }

    /** Where [folders] are changed in the connector, when a page can (§5). */
    fun Checking.changes(folders: JsonObject) {
        folders.obj("change")?.string("page")?.let { opens(it, "the page to change its folders") }
    }
}
