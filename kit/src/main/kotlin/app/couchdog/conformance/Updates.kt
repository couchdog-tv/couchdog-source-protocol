package app.couchdog.conformance

import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A connector's own updates (spec §9, revision 4), as its handshake's `update` says: nothing when it says nothing;
 * `GET /couchdog/v1/update` when it `reports` or `updates_itself`; and, only with [Options.mayUpdate], `POST` to one
 * that `updates_itself`: asked, it gets its update, is asked again until the update is ready, switches (`202`),
 * restarts and comes back, newer or with a problem. Without [Options.mayUpdate] the `POST` is never sent: a `202`
 * restarts the connector.
 */
internal class Updates(
    private val wire: Wire,
    private val token: String,
    /** The handshake's `update`, or null when it has none. */
    private val update: String?,
    /** The handshake's `instance`: the connector that comes back after a `202` is the same one. */
    private val instance: String,
    private val options: Options,
    private val report: Report,
    private val revision: Int,
) {
    private val timeouts = options.timeouts

    /** An answer to `GET` or `POST /couchdog/v1/update`: its status, and its `Update`. */
    private class Asked(val status: Int, val update: JsonObject)

    fun run() {
        report.section("Updates (§9)")
        if (update == null) {
            report.note("It says nothing about its own updates (no update in its handshake): Couchdog never asks, and nothing of §9 is checked")
            return
        }
        if (revision < 4) {
            report.note("It says update at revision $revision, and update comes in revision 4: Couchdog doesn't ask, and nothing more of §9 is checked")
            return
        }
        report.check("update.no-token", "§9, §5", "GET /couchdog/v1/update without a token is refused") {
            refused(wire.call("GET", PATH, timeouts.read), "unauthorized")
        }
        val first = report.check("update.get", "§9", "GET /couchdog/v1/update answers an Update, with the pairing's token") {
            validObject(get(), UPDATE).also { report.note("It runs ${shown(it)}") }
        } ?: return
        report.check("update.consistent", "§9", "Its Update holds together: behind only with a latest, and as its codes say; a download's done at most its total") {
            consistent(first)
        }
        when {
            update != UPDATES_ITSELF -> report.note("It reports its updates, and can't be asked to make one: POST /couchdog/v1/update isn't sent")
            !options.mayUpdate -> report.note("Not asked to update: --may-update sends POST /couchdog/v1/update, and a connector with its update ready restarts")
            else -> updating(first)
        }
    }

    /** Asks it to update, asks again while it gets the update, and, once it switches, waits for it to come back. */
    private fun updating(before: JsonObject) {
        val until = TimeSource.Monotonic.markNow() + options.updateWait
        val posted = report.check("update.post", "§9, §6.5", "POST /couchdog/v1/update answers within 30 s, 202 or 409, with an Update") {
            post()
        } ?: return
        val last = if (posted.status == 409 && posted.update.obj("download") != null) {
            report.check("update.download", "§9", "Getting its update, asked again every few seconds: its download only goes forward and nothing restarts; once ready, asked again, it switches or keeps getting") {
                getting(before, posted, until)
            } ?: return awaitBack()
        } else {
            posted
        }
        if (last.status != 202) {
            val u = last.update
            report.note(
                "Nothing to do, so it isn't switching: " + when {
                    u.string("blocked") != null -> "it's blocked (\"${u.string("blocked")}\")"
                    u.string("problem") != null -> "a problem stands (\"${u.string("problem")}\")"
                    u.boolean("behind") == true -> "it's behind, and getting the update ended (${shown(u)})"
                    else -> "it's up to date"
                },
            )
            return
        }
        val back = report.check("update.back", "§9", "Having answered 202, it goes away and comes back within 10 minutes, the same instance, newer or with a problem") {
            comeBack(before)
        } ?: throw Stop("it didn't come back after answering 202, so nothing more can be checked")
        report.check("update.after", "§9", "Back, GET /couchdog/v1/update with the same token answers a newer version, or the same one with a problem") {
            val after = validObject(get(), UPDATE)
            consistent(after)
            when {
                newer(before, after) -> report.note("It came back newer: ${shown(after)}, having run ${shown(before)}")
                after.string("version") == before.string("version") && after.string("problem") != null ->
                    report.note("It went back to the version before, saying why: \"${after.string("problem")}\"")
                else -> fail("it came back on ${shown(after)}, having run ${shown(before)}: back, it's newer, or on the version before with a problem (§9)")
            }
        }
        report.note("It was away for about ${back.inWholeSeconds} s")
    }

    /**
     * Asks again every [Timeouts.poll] from [start] (a `409` with a `download`) until the update is ready, then
     * `POST`s again; until a `202`, an answer with nothing to get, or [until]. Its `done` never goes back while
     * `downloading`, and it keeps running what it ran ([before]): paired, it restarts only after a `202`.
     */
    private fun Checking.getting(before: JsonObject, start: Asked, until: TimeSource.Monotonic.ValueTimeMark): Asked {
        var asked = start
        var done: Long? = null
        while (true) {
            if (asked.status == 202) return asked
            val download = asked.update.obj("download") ?: return asked
            if (download.string("state") == "downloading") {
                download.long("done")?.let { now ->
                    done?.let { was -> expect(now >= was) { "its download's done went from $was to $now while downloading: it only goes forward (§9)" } }
                    done = now
                }
            } else {
                done = null
            }
            if (download.string("state") == "ready") {
                // A connector already found wrong here isn't made to restart.
                if (problems.isNotEmpty()) return asked
                asked = post()
                continue
            }
            if (until.hasPassedNow()) {
                if (problems.isNotEmpty()) fail("still getting its update after ${options.updateWait}")
                skip("still getting its update after ${options.updateWait} (${shown(asked.update)}): --update-wait waits longer")
            }
            Thread.sleep(timeouts.poll.inWholeMilliseconds)
            val answer = try {
                get()
            } catch (e: Unanswered) {
                fail("it stopped answering after a 409, while it got its update (${e.message}): paired, a connector restarts for an update only after answering 202 (§9)")
            }
            val json = validObject(answer, UPDATE)
            consistent(json)
            if (json.string("version") != before.string("version") || json.long("code") != before.long("code")) {
                fail("it now runs ${shown(json)}, having run ${shown(before)}, and it never answered 202: paired, a connector restarts for an update only after answering 202 (§9)")
            }
            asked = Asked(answer.status, json)
        }
    }

    /**
     * Waits, up to [Timeouts.back], for it to come back after a `202`: its handshake answering again, the same
     * instance, and its update a newer version than [before], or the same with a `problem`. How long it took.
     */
    private fun Checking.comeBack(before: JsonObject): Duration {
        val started = TimeSource.Monotonic.markNow()
        var last = "nothing answered"
        while (started.elapsedNow() < timeouts.back) {
            Thread.sleep(timeouts.poll.inWholeMilliseconds)
            wire.forget()
            val handshake = try {
                wire.call("GET", "/couchdog/source", timeouts.health)
            } catch (e: Unanswered) {
                last = "nothing answered"
                continue
            }
            if (!handshake.ok) {
                last = "its handshake answered ${handshake.status}"
                continue
            }
            val came = (handshake.json as? JsonObject)?.string("instance")
            if (came != instance) fail("it came back as instance $came, having been $instance: an update keeps its instance (§2, §9)")
            val answer = try {
                get()
            } catch (e: Unanswered) {
                last = "its handshake answered, and its update didn't"
                continue
            }
            val after = answer.json as? JsonObject
            if (!answer.ok || after == null) {
                last = "its update answered ${answer.status}"
                continue
            }
            if (newer(before, after) || after.string("problem") != null) return started.elapsedNow()
            last = "it still runs ${shown(after)}, with no problem"
        }
        fail("it didn't come back within ${timeouts.back}, newer or with a problem (§9): $last")
    }

    /** After a check that met it going away: waits for it to answer again, so the rest of the run can go on. */
    private fun awaitBack() {
        val started = TimeSource.Monotonic.markNow()
        while (started.elapsedNow() < timeouts.back) {
            wire.forget()
            val answered = try {
                wire.call("GET", "/couchdog/source", timeouts.health).ok
            } catch (e: Unanswered) {
                false
            }
            if (answered) return
            Thread.sleep(timeouts.poll.inWholeMilliseconds)
        }
        throw Stop("it stopped answering while it got its update, and didn't answer again")
    }

    private fun get() = wire.call("GET", PATH, timeouts.read, token = token)

    /** `POST /couchdog/v1/update`, body `{}` (§9): within [Timeouts.update], `202` or `409` with a valid `Update`. */
    private fun Checking.post(): Asked {
        val answer = wire.call("POST", PATH, timeouts.update, token = token, body = JsonObject(emptyMap()))
        val json = validObject(answer, UPDATE, setOf(202, 409))
        consistent(json)
        if (answer.status == 409 && json.obj("download") == null) {
            expect(json.boolean("behind") != true || json.string("blocked") != null || json.string("problem") != null) {
                "it answered 409 behind, with no download, blocked or problem: asked, a connector that's behind gets its update, and without a download a 409 is nothing to do: up to date, blocked, or a problem that stands (§9)"
            }
        }
        return Asked(answer.status, json)
    }

    /** What every `Update` keeps to (§9). */
    private fun Checking.consistent(u: JsonObject) {
        val behind = u.boolean("behind") == true
        expect(!behind || u.string("latest") != null) { "behind is true with no latest: behind says the newest release it has heard of is newer than this one (§9)" }
        val code = u.long("code")
        val latestCode = u.long("latestCode")
        if (code != null && latestCode != null) {
            expect(behind == latestCode > code) { "behind is ${u["behind"] ?: "absent"} with code $code and latestCode $latestCode: behind is whether that release is newer (§9)" }
        }
        val download = u.obj("download")
        if (download?.string("state") == "downloading") {
            val done = download.long("done")
            val total = download.long("total")
            if (done != null && total != null) expect(done <= total) { "its download's done $done is past its total $total (§9)" }
        }
    }

    /** [after] is a newer version than [before]: by their codes when both have one, else by a version that changed. */
    private fun newer(before: JsonObject, after: JsonObject): Boolean {
        val was = before.long("code")
        val now = after.long("code")
        return if (was != null && now != null) now > was else after.string("version") != before.string("version")
    }

    private fun shown(u: JsonObject) = buildString {
        append(u.string("version"))
        u.long("code")?.let { append(" (code $it)") }
        u.string("latest")?.let { append(", the newest it knows $it") }
        u.long("latestCode")?.let { append(" (code $it)") }
        if (u.boolean("behind") == true) append(", behind")
        u.obj("download")?.let { d ->
            append(", its download ${d.string("state")}")
            d.long("done")?.let { append(" $it") }
            d.long("total")?.let { append(" of $it") }
        }
    }

    private companion object {
        const val PATH = "/couchdog/v1/update"
        const val UPDATE = "calls.json#/\$defs/Update"
        const val UPDATES_ITSELF = "updates_itself"
    }
}
