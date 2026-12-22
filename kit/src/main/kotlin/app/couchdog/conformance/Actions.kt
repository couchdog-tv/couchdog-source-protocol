package app.couchdog.conformance

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** A title the run may act on (`--act-on shows:tvdb:121361`): in that source, by that catalogue's id. */
data class ActOn(val source: String, val catalogue: String, val id: String) {
    companion object {
        /** `source:catalogue:id`, or null when it isn't one. */
        fun parse(text: String): ActOn? {
            val parts = text.trim().split(':')
            if (parts.size != 3 || parts.any { it.isBlank() }) return null
            return ActOn(parts[0], parts[1], parts[2])
        }
    }
}

/**
 * Actions (spec §6.4). Without [Options.mayAct], nothing it sends can change anything: a missing or too-long key, a
 * piece the source doesn't list, or something the source doesn't have; and idempotency through `POST events/test`,
 * which only writes a test event. With it, it acts on the titles [Options.actOn] names alone, and says what it did.
 */
internal class Actions(
    private val wire: Wire,
    private val token: String,
    private val sources: List<Paired>,
    private val options: Options,
    private val report: Report,
    /** The connector's revision: `"all"` and `future` come in revision 2 (§6.1). */
    private val revision: Int = 1,
) {
    private val timeouts = options.timeouts

    /** An action: its method, path under the source, and body (null: none). */
    private class Call(val method: String, val path: String, val body: JsonObject? = null) {
        override fun toString() = "$method $path${body?.let { " $it" } ?: ""}"
    }

    private fun send(source: Paired, call: Call, key: String? = newKey()): Answer = wire.call(
        call.method, root(source) + call.path, timeouts.action, token = token, body = call.body,
        headers = key?.let { mapOf("Idempotency-Key" to it) }.orEmpty(),
    )

    fun run() {
        for (source in sources) {
            report.section("Source \"${source.key}\": actions (§6.4), changing nothing")
            safe(source)
            idempotency(source)
        }
        acting()
    }

    /** What every source must refuse, aimed at nothing that exists, so even a connector that acted would do nothing. */
    private fun safe(source: Paired) {
        val listed = PIECE_ACTIONS.filterKeys { it in source.pieces }.values.flatten()
        val unlisted = PIECE_ACTIONS.filterKeys { it !in source.pieces }
        report.check("${source.key}.actions.key-missing", "§6.4", "Every action without an Idempotency-Key is bad_request") {
            for (call in CORE_ACTIONS + Call("POST", "events/test") + listed) each { refused(send(source, call, key = null), "bad_request") }
        }
        report.check("${source.key}.actions.key-too-long", "§6.4", "An Idempotency-Key over 64 characters is bad_request") {
            refused(send(source, CORE_ACTIONS.first(), key = "k".repeat(MAX_KEY + 1)), "bad_request")
        }
        report.check("${source.key}.actions.unsupported", "§6.2", "Actions of pieces it doesn't list answer unsupported") {
            if (unlisted.values.flatten().isEmpty()) skip("it lists every piece with actions")
            for ((piece, calls) in unlisted) for (call in calls) each {
                try {
                    refused(send(source, call), "unsupported")
                } catch (e: CheckFailed) {
                    fail("$piece isn't listed: ${e.message}")
                }
            }
        }
        report.check("${source.key}.actions.forbidden-first", "§6.4, §5", "An action for a source the token wasn't paired for is forbidden, before its key, and nothing is kept under the key") {
            val elsewhere = "/couchdog/v1/sources/couchdog-kit-unpaired/"
            val call = CORE_ACTIONS.first()
            each { refused(wire.call(call.method, elsewhere + call.path, timeouts.action, token = token, body = call.body), "forbidden") }
            val key = newKey()
            each { refused(wire.call(call.method, elsewhere + call.path, timeouts.action, token = token, body = call.body, headers = mapOf("Idempotency-Key" to key)), "forbidden") }
            // The same key on its own source's call: nothing was kept, so no conflict.
            each {
                val again = send(source, Call(call.method, call.path, JsonObject(call.body!! + ("kitOther" to JsonPrimitive(true)))), key)
                expect((again.json as? JsonObject)?.string("error") != "idempotency_conflict") { "after a forbidden answer, the same key on its own source is idempotency_conflict: the forbidden one was kept" }
            }
        }
        report.check("${source.key}.actions.unsupported-first", "§6.4", "Unsupported comes before the key's earlier use: the same key with another body is still unsupported") {
            // §6.4's order: the call is refused as unsupported before any key is looked up, so none is kept for it.
            val call = (unlisted.values.flatten() + if (source.givesStream) CORE_ACTIONS else emptyList()).firstOrNull { it.body != null }
                ?: skip("it lists every piece with actions, and has get and stop")
            val key = newKey()
            each { refused(send(source, call, key), "unsupported") }
            val other = Call(call.method, call.path, JsonObject(call.body!! + ("kitOther" to JsonPrimitive(true))))
            each { refused(send(source, other, key), "unsupported") }
        }
        if (revision >= 2 && !source.givesStream) {
            val follows = "follows_future" in source.pieces
            report.check(
                "${source.key}.actions.future", "§6.1, §6.4",
                if (follows) "get with future, from a source listing follows_future, reaches the title: not_found for none" else "get with future, from a source not listing follows_future, is unsupported",
            ) {
                val body = buildJsonObject { put("ids", buildJsonObject { put("couchdogkit", "none") }); put("future", true) }
                refused(send(source, Call("POST", "get", body)), if (follows) "not_found" else "unsupported")
            }
        }
        report.check("${source.key}.actions.not-found", "§6.4", "An action on something it doesn't have is not_found") {
            // A stream source's get and stop are unsupported, checked with its streams (§6.1, §6.7).
            val calls = if (source.givesStream) listed else CORE_ACTIONS + listed
            if (calls.isEmpty()) skip("a stream source's get and stop are unsupported, and it lists no piece with actions")
            for (call in calls) each { refused(send(source, call), "not_found") }
        }
    }

    /** Where its stream is now: the last number it has written (its health's `eventsSent`, else its events read to the end). */
    private fun marker(source: Paired): Long {
        val health = wire.call("GET", root(source) + "health", timeouts.health, token = token)
        ((health.json as? JsonObject)?.obj("eventsSent"))?.long(source.stream)?.let { return it }
        return events(source, 0).maxOfOrNull { it.long("seq")!! } ?: 0
    }

    /** Its stream's events after [after], every page. */
    private fun events(source: Paired, after: Long): List<JsonObject> {
        val all = mutableListOf<JsonObject>()
        var from = after
        repeat(MAX_PAGES) {
            val page = wire.call("GET", root(source) + "events", timeouts.read, listOf("stream" to source.stream, "after" to "$from"), token).json as? JsonObject
                ?: return all
            all += page.objects("events")
            from = page.long("next") ?: return all
        }
        return all
    }

    /** The test events written after [marker]: other events (an import, a download changing) don't count. */
    private fun testsSince(source: Paired, marker: Long) = events(source, marker).count { it.string("type") == "test" }

    /** Idempotency (spec §6.4) through `POST events/test`, which does nothing but write a test event. */
    private fun idempotency(source: Paired) {
        val test = Call("POST", "events/test")
        report.check("${source.key}.idempotency.repeat", "§6.4", "The same key again gets the first answer, and does nothing more") {
            val marker = marker(source)
            val key = newKey()
            val first = send(source, test, key)
            if (!first.ok) fail("$first, expected Said")
            val again = send(source, test, key)
            expect(again.status == first.status && again.json == first.json) { "the same key answered ${first.status} ${first.text}, then ${again.status} ${again.text}" }
            val written = testsSince(source, marker)
            expect(written == 1) { "one test event asked for twice with one key wrote $written" }
        }
        report.check("${source.key}.idempotency.conflict", "§6.4", "The same key on another call, or with another body, is idempotency_conflict") {
            val key = newKey()
            if (!send(source, test, key).ok) fail("POST events/test didn't answer")
            // A stream source's get is unsupported (§6.1), which is checked before the key's earlier use (§6.4's order).
            each { refused(send(source, Call("POST", "get", nothing()), key), if (source.givesStream) "unsupported" else "idempotency_conflict") }
            each { refused(send(source, Call("POST", "events/test", buildJsonObject { put("other", true) }), key), "idempotency_conflict") }
        }
        report.check("${source.key}.idempotency.concurrent", "§6.4", "The same key twice at once acts once: the first answer, or in_progress") {
            val marker = marker(source)
            val key = newKey()
            val pool = Executors.newFixedThreadPool(2)
            val answers = try {
                pool.invokeAll(List(2) { Callable { send(source, test, key) } }).map { it.get() }
            } finally {
                pool.shutdown()
            }
            for (a in answers) expect(a.ok || (a.status == 409 && (a.json as? JsonObject)?.string("error") == "in_progress")) { "$a (${a.text.take(80)}), expected Said or in_progress" }
            // Once the first is done, the same key gets its answer.
            val settled = send(source, test, key)
            expect(settled.ok) { "after both, the same key answered $settled" }
            val written = testsSince(source, marker)
            expect(written == 1) { "the same key sent twice at once wrote $written test events" }
        }
    }

    /** With `--may-act`: Get, Stop and the pieces' harmless actions on each title the run names, said as it goes. */
    private fun acting() {
        if (!options.mayAct) {
            report.note("Nothing was acted on: --may-act, with --act-on naming titles, checks get, stop and the pieces' actions on those titles")
            return
        }
        for (target in options.actOn) {
            val source = sources.firstOrNull { it.key == target.source } ?: throw CannotRun("--act-on names ${target.source}, which isn't one of its sources")
            if (source.givesStream) throw CannotRun("--act-on names ${target.source}, which gives a stream: it has nothing to get or stop (§6.7)")
            report.section("Source \"${source.key}\": acting on ${target.catalogue} ${target.id} (--may-act)")
            act(source, target)
        }
    }

    private fun did(source: Paired, call: Call, answer: Answer) = report.note("Did: $call on ${source.sourceId}: ${answer.status} ${answer.text.take(DID_SHOWN)}")

    private fun act(source: Paired, target: ActOn) {
        val ids = buildJsonObject { put(target.catalogue, target.id) }
        val show = source.kind == "show"
        // Only a title it doesn't keep or want yet, so stop and delete only undo what this run got.
        val kept = (wire.call("GET", root(source) + "titles", timeouts.read, listOf("ids" to ids.toString()), token).json as? JsonObject)?.objects("titles")
            ?: throw CannotRun("it didn't answer whether it keeps ${target.catalogue} ${target.id}, so nothing was acted on")
        if (kept.isNotEmpty()) {
            throw CannotRun("${source.key} already keeps ${target.catalogue} ${target.id} (title ${kept.first().int("id")}): --act-on names titles it doesn't keep or want yet, so nothing was acted on")
        }
        val getBody = buildJsonObject {
            put("ids", ids)
            if (show) put("seasons", JsonArray(listOf(JsonPrimitive(1))))
        }
        val getKey = newKey()
        val got = report.check("${source.key}.act.get", "§6.1", "POST get: the title, the episodes it now wants, and its claim") {
            val answer = send(source, Call("POST", "get", getBody), getKey).also { did(source, Call("POST", "get", getBody), it) }
            validObject(answer, "calls.json#/\$defs/GetAnswer")
        } ?: return
        val title = got.int("title")!!
        // Nothing more on a title other than the one named: a connector that matched loosely stops the run here.
        val named = (wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token).json as? JsonObject)?.stringMap("ids")
        if (named?.get(target.catalogue) != target.id) {
            val seasons = got.obj("claim")?.ints("seasons").orEmpty()
            throw CannotRun(
                "get for ${target.catalogue} ${target.id} answered title $title, whose ids are ${named ?: "unreadable"}" +
                    "${if (seasons.isEmpty()) "" else ", claiming seasons $seasons"}: nothing more was done to it. " +
                    "Whatever get asked for is still wanted on ${source.sourceId}: stop it there by hand",
            )
        }
        report.check("${source.key}.act.get.claim", "§6.1", "It claims what it didn't keep or want before") {
            val claim = got.obj("claim")!!
            if (show) expect(1 in claim.ints("seasons")) { "a show it didn't keep, asked for season 1, claims seasons ${claim.ints("seasons")}" }
            expect(claim.string("alreadyWanted") != "true") { "a title it didn't keep or want is claimed as alreadyWanted" }
        }
        report.check("${source.key}.act.get.repeat", "§6.4", "The same get with the same key: the first answer again") {
            val again = send(source, Call("POST", "get", getBody), getKey).also { did(source, Call("POST", "get", getBody), it) }
            expect(again.ok && again.json == got) { "the first answer was $got, then ${again.status} ${again.text}" }
        }
        report.check("${source.key}.act.get.again", "§6.1", "Asked again with a new key, it claims nothing new") {
            val answer = send(source, Call("POST", "get", getBody)).also { did(source, Call("POST", "get", getBody), it) }
            val claim = validObject(answer, "calls.json#/\$defs/GetAnswer").obj("claim")!!
            expect(claim.ints("seasons").isEmpty()) { "it claims seasons ${claim.ints("seasons")} again" }
            expect(claim.string("alreadyWanted") == "true" || claim.string("alreadyHere") == "true") { "neither alreadyWanted nor alreadyHere: $claim" }
        }
        if (show && revision >= 2) seasonsAndFuture(source, ids, title)
        val current = runCatching { (wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token).json as? JsonObject) }.getOrNull()
        fun piece(piece: String, id: String, what: String, call: Call) {
            if (piece !in source.pieces) return
            report.check("${source.key}.act.$id", "§6.2 $piece", what) {
                validObject(send(source, call).also { did(source, call, it) }, "types.json#/\$defs/Said")
            }
        }
        piece("searches_again", "search", "POST titles/{id}/search${if (show) ", season 1" else ""}", Call("POST", "titles/$title/search", buildJsonObject { if (show) put("season", 1) }))
        piece("renames", "rename", "POST titles/{id}/rename, as a preview", Call("POST", "titles/$title/rename", buildJsonObject { put("apply", false) }))
        current?.obj("quality")?.string("name")?.let { quality ->
            piece("changes_quality", "quality", "POST titles/{id}/quality, to the quality it has", Call("POST", "titles/$title/quality", buildJsonObject { put("quality", quality); put("search", false) }))
        }
        if (show) piece("chooses_episodes", "choose", "POST titles/{id}/seasons/1/choose, wanted as it is", Call("POST", "titles/$title/seasons/1/choose", buildJsonObject { put("wanted", true); put("search", false) }))

        report.check("${source.key}.act.stop", "§6.1", "POST stop: it's no longer wanted, and stays") {
            // The whole title: everything this run got for it.
            val body = buildJsonObject { put("ids", ids) }
            validObject(send(source, Call("POST", "stop", body)).also { did(source, Call("POST", "stop", body), it) }, "types.json#/\$defs/Said")
            val after = validObject(wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token), "types.json#/\$defs/Title")
            expect(after.string("wanted") != "true") { "it's still wanted after stop" }
            expect(after.string("future") != "true") { "it still follows the seasons to come after stop (future: true): stop without a season ends it" }
        }
        if (options.mayDelete && "deletes" in source.pieces) {
            // What it was downloading for the title before the delete: with --may-act, the get above may have started one.
            val inFlight = "downloads" in source.pieces && downloadState(source, title) in IN_FLIGHT
            report.check("${source.key}.act.delete", "§6.2 deletes", "DELETE titles/{id} (--may-delete): it's gone from its titles") {
                validObject(send(source, Call("DELETE", "titles/$title")).also { did(source, Call("DELETE", "titles/$title"), it) }, "types.json#/\$defs/Said")
                refused(wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token), "not_found")
            }
            report.check("${source.key}.act.delete.downloads", "§6.2 deletes, §6.3", "A delete stops the title's downloads: they read gone afterwards (revision 9)") {
                if (revision < 9) skip("it's written to revision $revision; a delete stopping the title's downloads is asked of revision 9")
                if ("downloads" !in source.pieces) skip("it doesn't list downloads")
                if (!inFlight) skip("couldn't count on a download being in flight")
                val after = downloadState(source, title)
                expect(after == "gone") { "a download was in flight when the title was deleted, and its downloads status then says ${after ?: "nothing"}, not gone" }
            }
        }
    }

    /** The state its `downloads/status` gives the title, or null when it gives none. */
    private fun downloadState(source: Paired, title: Int): String? {
        val body = buildJsonObject { put("refs", JsonArray(listOf(buildJsonObject { put("title", title) }))) }
        val answer = runCatching { wire.call("POST", root(source) + "downloads/status", timeouts.read, token = token, body = body).json as? JsonObject }.getOrNull()
        return answer?.objects("statuses")?.firstOrNull { it.obj("ref")?.int("title") == title }?.string("state")
    }

    /** Revision 2's `seasons: "all"` and `future` (§6.1), on a show the run got. */
    private fun seasonsAndFuture(source: Paired, ids: JsonObject, title: Int) {
        fun Checking.seasons() = validObject(wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token), "types.json#/\$defs/Title").objects("seasons")
        report.check("${source.key}.act.get.all", "§6.1", "POST get with seasons \"all\": every regular season its catalogue lists, claimed as numbers, specials not") {
            val before = seasons()
            // Every regular season with an episode aired now: never specials, never seasons to come (§6.1).
            val regular = before.filter { (it.int("number") ?: 0) > 0 && (it.int("aired") ?: 0) > 0 }.mapNotNull { it.int("number") }.toSet()
            val wanted = before.filter { it.string("wanted") == "true" }.mapNotNull { it.int("number") }.toSet()
            val body = buildJsonObject { put("ids", ids); put("seasons", "all") }
            val claim = validObject(send(source, Call("POST", "get", body)).also { did(source, Call("POST", "get", body), it) }, "calls.json#/\$defs/GetAnswer").obj("claim")!!
            val claimed = claim.ints("seasons").toSet()
            expect(0 !in claimed) { "\"all\" claimed specials (season 0)" }
            expect(claimed == regular - wanted) { "\"all\" claimed $claimed; its regular seasons with an episode aired are $regular, of which $wanted were wanted" }
            val notWanted = seasons().filter { it.int("number") in regular && it.string("wanted") != "true" }.map { it.int("number") }
            expect(notWanted.isEmpty()) { "after \"all\", seasons $notWanted aren't wanted" }
        }
        if ("follows_future" in source.pieces) {
            report.check("${source.key}.act.get.future", "§6.1 follows_future", "POST get with future, from a source listing follows_future: taken") {
                val body = buildJsonObject { put("ids", ids); put("seasons", JsonArray(emptyList())); put("future", true) }
                validObject(send(source, Call("POST", "get", body)).also { did(source, Call("POST", "get", body), it) }, "calls.json#/\$defs/GetAnswer")
                val after = validObject(wire.call("GET", root(source) + "titles/$title", timeouts.read, token = token), "types.json#/\$defs/Title")
                expect(after.string("future") == "true") { "after get with future, its title says future ${after.string("future") ?: "(absent)"}, not true" }
            }
        } else {
            report.check("${source.key}.act.get.future", "§6.1, §6.4", "POST get with future, from a source not listing follows_future: unsupported, nothing done") {
                val before = seasons().map { it.int("number") to it.string("wanted") }
                val body = buildJsonObject { put("ids", ids); put("future", true) }
                refused(send(source, Call("POST", "get", body)).also { did(source, Call("POST", "get", body), it) }, "unsupported")
                expect(seasons().map { it.int("number") to it.string("wanted") } == before) { "its seasons changed, though it answered unsupported" }
            }
        }
    }

    private fun root(source: Paired) = "/couchdog/v1/sources/${source.sourceId}/"

    private companion object {
        const val MAX_KEY = 64
        const val DID_SHOWN = 200
        const val NONE = Int.MAX_VALUE

        /** States of a download that is under way, so a delete has something to stop. */
        val IN_FLIGHT = setOf("queued", "downloading")
        const val MAX_PAGES = 10_000

        fun newKey() = "kit-${UUID.randomUUID()}"

        /** `ids` no catalogue has: a title nothing can find. */
        fun nothing(): JsonObject = buildJsonObject { put("ids", buildJsonObject { put("couchdogkit", "none") }) }

        val CORE_ACTIONS = listOf(Call("POST", "get", nothing()), Call("POST", "stop", nothing()))

        /** Each piece's actions, aimed at nothing it has (spec §6.2). */
        val PIECE_ACTIONS: Map<String, List<Call>> = mapOf(
            "replaces_copies" to listOf(Call("POST", "titles/$NONE/replace", buildJsonObject {})),
            "searches_again" to listOf(Call("POST", "titles/$NONE/search", buildJsonObject {})),
            "deletes" to listOf(
                Call("DELETE", "titles/$NONE"),
                Call("DELETE", "titles/$NONE/seasons/1"),
                Call("POST", "titles/$NONE/delete-files", buildJsonObject { put("episodeFiles", JsonArray(listOf<JsonElement>(JsonPrimitive(NONE)))) }),
            ),
            "changes_quality" to listOf(Call("POST", "titles/$NONE/quality", buildJsonObject { put("quality", "couchdog-kit-none") })),
            "chooses_episodes" to listOf(
                Call("POST", "episodes/choose", buildJsonObject { put("episodes", JsonArray(listOf<JsonElement>(JsonPrimitive(NONE)))); put("wanted", false) }),
                Call("POST", "titles/$NONE/seasons/1/choose", buildJsonObject { put("wanted", false) }),
            ),
            "fixes_stuck" to listOf(Call("POST", "queue/$NONE/fix", buildJsonObject { put("action", "import") })),
            "renames" to listOf(Call("POST", "titles/$NONE/rename", buildJsonObject { put("apply", false) })),
            "follows_tvdb" to listOf(Call("POST", "follow", nothing())),
        )
    }
}
