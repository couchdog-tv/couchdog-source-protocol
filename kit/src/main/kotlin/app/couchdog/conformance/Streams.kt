package app.couchdog.conformance

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A stream source's own checks (spec §6.7, revision 2): it brings nothing into the library, so the library's calls
 * answer `unsupported`; none of its titles is wanted; and a few of its films ([MAX_FILMS]), or one show's episode,
 * give a `Play` with the title's (or episode's) version whose URL answers as its form says, reached as Couchdog
 * reaches it. Nothing it sends can change anything: `get` and `stop` name a title no catalogue has.
 */
internal class Streams(
    private val wire: Wire,
    private val token: String,
    private val source: Paired,
    options: Options,
    private val report: Report,
    /** The revision the connector says it's written to (§3): from 3, a playable's credit and licence are on both sides. */
    private val revision: Int,
    /** It's still reading its titles, so what it doesn't know is not_ready (§6.1, revision 11). */
    private val unfinished: Boolean,
) {
    private val timeouts = options.timeouts
    private val root = "/couchdog/v1/sources/${source.sourceId}/"

    private fun get(path: String, vararg query: Pair<String, String>) = wire.call("GET", root + path, timeouts.read, query.toList(), token)

    private fun action(path: String, body: JsonElement) = wire.call(
        "POST", root + path, timeouts.action, token = token, body = body, headers = mapOf("Idempotency-Key" to "kit-${UUID.randomUUID()}"),
    )

    private fun id(id: String) = "${source.key}.$id"

    /** [titles]: every title it listed (null when listing them failed). */
    fun run(titles: List<JsonObject>?) {
        report.section("Source \"${source.key}\": a stream source (§6.7)")
        noLibrary(titles)
        notWanted(titles)
        if (source.kind == "movie") films(titles) else shows(titles)
    }

    /** `get`, `stop`, `disk`, `imports` and `titles/{id}/files` are `unsupported` for a stream source (§6.1). */
    private fun noLibrary(titles: List<JsonObject>?) {
        report.check(id("streams.no-library"), "§6.1, §6.7", "get, stop, disk, imports and titles/{id}/files answer unsupported: it brings nothing into the library") {
            val title = titles?.firstOrNull()?.int("id") ?: 1
            val since = Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString()
            each { refused(action("get", NOTHING), "unsupported") }
            each { refused(action("stop", NOTHING), "unsupported") }
            each { refused(get("disk"), "unsupported") }
            each { refused(get("imports", "since" to since), "unsupported") }
            each { refused(get("titles/$title/files"), "unsupported") }
        }
    }

    /** `wanted` is always false (§6.7), and a film with something to play has `hasFile`. */
    private fun notWanted(titles: List<JsonObject>?) {
        report.check(id("streams.not-wanted"), "§6.7", "None of its titles or seasons is wanted, and a film with a playable has hasFile") {
            if (titles == null) skip("GET titles failed")
            for (t in titles) {
                val id = t.int("id")
                expect(t.string("wanted") != "true") { "title $id is wanted: a stream source's titles never are" }
                for (s in t.objects("seasons")) expect(s.string("wanted") != "true") { "title $id's season ${s.int("number")} is wanted" }
                if (t.string("kind") == "movie" && t.obj("playable") != null) {
                    expect(t.string("hasFile") == "true") { "film $id has a playable, and hasFile isn't true" }
                }
            }
        }
    }

    private fun films(titles: List<JsonObject>?) {
        val films = titles.orEmpty().filter { it.string("kind") == "movie" }
        val playable = spread(films.filter { it.obj("playable") != null }, MAX_FILMS)
        if (titles != null) {
            report.note("${films.count { it.obj("playable") != null }} of its ${films.size} films have a playable; checking ${playable.size} of them: ${playable.map { it.int("id") }}")
        }
        report.check(id("streams.film"), "§6.7", "GET titles/{id}/play: a Play with the film's version, its URL answering as its form says") {
            if (titles == null) skip("GET titles failed")
            if (playable.isEmpty()) skip("none of its films has a playable")
            for (t in playable) each {
                val id = t.int("id")!!
                play("titles/$id/play", t.obj("playable")!!, "film $id") {
                    (get("titles/$id").json as? JsonObject)?.obj("playable")
                }
            }
        }
        report.check(id("streams.film.none"), "§6.7", "The play of a film without a playable, and of a title it doesn't have, is not_found") {
            films.firstOrNull { it.obj("playable") == null }?.let { t -> each { refused(get("titles/${t.int("id")}/play"), "not_found") } }
            val have = titles.orEmpty().map { it.int("id")!! }.toSet()
            each { refused(get("titles/${absent(have)}/play"), "not_found", *(if (unfinished) arrayOf("not_ready") else emptyArray())) }
        }
    }

    private fun shows(titles: List<JsonObject>?) {
        // Shows whose seasons say something is playable; at most [MAX_SHOWS] read, till one has a playable episode.
        val counted = titles.orEmpty().filter { t -> t.objects("seasons").any { (it.int("files") ?: 0) > 0 } }
        val candidates = counted.ifEmpty { titles.orEmpty() }.take(MAX_SHOWS)
        val read = mutableListOf<JsonObject>()
        var playable: Pair<JsonObject, JsonObject>? = null
        report.check(id("streams.episodes"), "§6.7", "Its episodes are never wanted, and a season's files counts its playable episodes") {
            if (titles == null) skip("GET titles failed")
            if (candidates.isEmpty()) skip("it keeps no shows")
            for (show in candidates) {
                val id = show.int("id")!!
                val episodes = validObject(get("titles/$id/episodes", "pictures" to "false"), "calls.json#/\$defs/Episodes").objects("episodes")
                read += episodes
                for (e in episodes) expect(e.string("wanted") != "true") { "episode ${e.int("id")} of show $id is wanted: a stream source's episodes never are" }
                for (s in show.objects("seasons")) {
                    val n = s.int("number")
                    val count = episodes.count { it.int("season") == n && it.obj("playable") != null }
                    expect(s.int("files") == count) { "show $id's season $n says files ${s.int("files")}, and $count of its episodes are playable" }
                }
                episodes.firstOrNull { it.obj("playable") != null }?.let { playable = show to it }
                if (playable != null) break
            }
        }
        report.note("Read the episodes of ${read.map { it.int("title") }.distinct().size} of its ${titles.orEmpty().size} shows${playable?.let { (show, e) -> "; checking episode ${e.int("id")} of show ${show.int("id")}" } ?: ""}")
        report.check(id("streams.episode"), "§6.7", "GET episodes/{id}/play: a Play with the episode's version, its URL answering as its form says") {
            val (show, e) = playable ?: when {
                read.isEmpty() -> skip("no episodes read")
                // Nothing playable yet is honest (§6.7); seasons that count playable episodes with none to play aren't.
                counted.isEmpty() -> skip("every season's files is 0: none of its episodes is playable yet")
                else -> fail("its seasons count playable episodes, and none of the ${read.size} episodes read, of shows ${read.map { it.int("title") }.distinct()}, has a playable")
            }
            val showId = show.int("id")!!
            val id = e.int("id")!!
            play("episodes/$id/play", e.obj("playable")!!, "episode $id of show $showId") {
                (get("titles/$showId/episodes", "pictures" to "false").json as? JsonObject)?.objects("episodes")
                    ?.firstOrNull { it.int("id") == id }?.obj("playable")
            }
        }
        report.check(id("streams.episode.none"), "§6.7", "The play of an episode without a playable, and of an episode it doesn't have, is not_found") {
            read.firstOrNull { it.obj("playable") == null }?.let { e -> each { refused(get("episodes/${e.int("id")}/play"), "not_found") } }
            each { refused(get("episodes/${absent(read.map { it.int("id")!! }.toSet())}/play"), "not_found", *(if (unfinished) arrayOf("not_ready") else emptyArray())) }
        }
    }

    /**
     * [path]'s `Play` (§6.7): valid, with the version [listed] has and its credit and licence (revision 3: given in
     * both places, the same; before it, the same where both give them). On a difference, [reread] reads the listing's
     * playable again, and only a difference that stays fails. Then on addresses Couchdog would reach, and answering as
     * its form says when fetched with its headers: a file a range request, a playlist or manifest its start.
     */
    private fun Checking.play(path: String, listed: JsonObject, what: String, reread: () -> JsonObject?) {
        val version = listed.string("version")!!
        val answer = get(path)
        // Its headers may carry a secret: kept out of what's shown before anything quotes the answer.
        (answer.json as? JsonObject)?.obj("headers")?.forEach { (name, value) ->
            (value as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { if (sensitive(name, it)) report.secret(it) }
        }
        val play = validObject(answer, "calls.json#/\$defs/Play")
        val said = play.string("version")
        // The listing as it stands: read again once, on a difference, as it may have changed between the two reads.
        var current = listed
        var readAgain = false
        fun again(): JsonObject? = reread().also { readAgain = true }
        if (said != version) {
            val now = again()
            val nowVersion = now?.string("version")
            expect(said == nowVersion) { "$what's play has version $said, and its listing says $version${if (nowVersion != version) ", then $nowVersion" else ""}: the same, unless it changed between the two reads (§6.7)" }
            if (now != null) current = now
        }
        if (said == current.string("version")) {
            var differ = credits(current, play)
            if (differ.isNotEmpty() && !readAgain) {
                again()?.takeIf { it.string("version") == said }?.let { current = it; differ = credits(current, play) }
            }
            for (field in differ) {
                val inList = current.string(field)
                val inPlay = play.string(field)
                expect(false) {
                    when {
                        inList == null -> "$what's $field is in its play, \"$inPlay\", and not in its listing: from revision 3, in both places (§6.7)"
                        inPlay == null -> "$what's $field is in its listing, \"$inList\", and not in its play: from revision 3, in both places (§6.7)"
                        else -> "$what's $field is \"$inPlay\" in its play and \"$inList\" in its listing: the same in both (§6.7, revision 3)"
                    }
                }
            }
        }
        val headers = play.stringMap("headers")
        val url = play.string("url")!!
        address(url, what)
        play.objects("subtitles").forEach { s -> each { address(s.string("url")!!, "$what's subtitles") } }
        play.obj("previews")?.let { p -> each { address(p.string("url")!!, "$what's previews") } }
        when (val form = play.string("form")) {
            "file" -> file(wire.fetch(url, headers, timeouts.read, MAX_BYTES, range = "bytes=0-1023"), what)
            "hls" -> {
                val got = wire.fetch(url, headers, timeouts.read, MAX_BYTES)
                if (!got.ok) fail("$what's HLS stream: $got")
                expect(text(got).startsWith("#EXTM3U")) { "$what's HLS stream: $got, and its body doesn't start with #EXTM3U: not a playlist" }
            }
            "dash" -> {
                val got = wire.fetch(url, headers, timeouts.read, MAX_BYTES)
                if (!got.ok) fail("$what's DASH stream: $got")
                expect("<MPD" in text(got)) { "$what's DASH stream: $got, and the start of its body has no <MPD: not a manifest" }
            }
            else -> skip("$what's play is a $form, which this kit doesn't know")
        }
    }

    /** A file answers the kit's range of its first 1024 bytes with 206 and its range, or with 200 when it's no bigger (§6.7). */
    private fun Checking.file(got: Fetched, what: String) {
        when (got.status) {
            PARTIAL -> {
                val range = CONTENT_RANGE.matchEntire(got.contentRange.orEmpty())
                    ?: fail("$what's file stream: $got to Range: bytes=0-1023, with Content-Range ${got.contentRange ?: "(none)"}, not bytes 0-N/size")
                val end = range.groupValues[1].toLong()
                val size = range.groupValues[2].toLongOrNull()
                expect(end <= 1023 && (size == null || end < size)) { "$what's file stream: $got to Range: bytes=0-1023, with Content-Range ${got.contentRange}" }
                expect(got.bytes.size.toLong() == minOf(end + 1, MAX_BYTES.toLong())) { "$what's file stream: Content-Range ${got.contentRange}, and ${got.bytes.size} bytes came" }
            }
            OK -> expect(got.contentLength != null && got.contentLength <= 1024 && got.bytes.isNotEmpty()) {
                "$what's file stream: $got to Range: bytes=0-1023, with Content-Length ${got.contentLength ?: "(none)"}: a file answers range requests with 206 (a 200 only for a file of 1024 bytes or fewer) (§6.7)"
            }
            else -> fail("$what's file stream: $got to Range: bytes=0-1023, expected 206")
        }
    }

    /**
     * A Play's address is one Couchdog reaches (§6.7): on the connector's own origin (relative, or the address the kit
     * calls it at), or `https` and not a loopback, link-local or private address.
     */
    private fun Checking.address(url: String, what: String) {
        val uri = runCatching { wire.resolve(url) }.getOrElse { fail("$what's URL ${url.substringBefore('?')} isn't one: ${it.message}") }
        if (wire.isOwn(uri)) return
        val shown = uri.toString().substringBefore('?')
        if (!uri.scheme.equals("https", ignoreCase = true)) fail("$what's URL $shown is on another address than the connector's own, so it must be https (§6.7)")
        val private = privateAddress(uri)
        expect(private == null) { "$what's URL $shown is on another address than the connector's own, and its host is $private, which Couchdog refuses (§6.7)" }
    }

    /**
     * The credit and licence fields [listed] and [play] differ on (§6.7): from revision 3, one given in only one place
     * differs too; before it, a listing never gives them, so they differ only when both do.
     */
    private fun credits(listed: JsonObject, play: JsonObject): List<String> = listOf("credit", "licence").filter { field ->
        val inList = listed.string(field)
        val inPlay = play.string(field)
        if (revision >= 3) inList != inPlay else inList != null && inPlay != null && inList != inPlay
    }

    /** Whether [name] reads like a secret's header and [value] is long enough to be one: only those are kept out of the report. */
    private fun sensitive(name: String, value: String): Boolean {
        val n = name.lowercase()
        return value.length >= MIN_SECRET && (n == "authorization" || n == "cookie" || n.endsWith("-key") || n.endsWith("-token") || "auth" in n)
    }

    /** Spread through [items]: the first, the last, and evenly between, at most [n]. */
    private fun <T> spread(items: List<T>, n: Int): List<T> =
        if (items.size <= n) items else (0 until n).map { items[it * (items.size - 1) / (n - 1)] }.distinct()

    private companion object {
        /** Films checked in a run (each a play read and a fetch), to stay quick. */
        const val MAX_FILMS = 3

        /** Shows whose episodes are read while looking for one with a playable. */
        const val MAX_SHOWS = 3

        /** The most of a stream's body read: enough for a playlist's or a manifest's start. */
        const val MAX_BYTES = 8 * 1024
        const val OK = 200
        const val PARTIAL = 206

        /** The shortest header value taken for a secret: shorter ones (`2`, `en`) would blank ordinary words. */
        const val MIN_SECRET = 8
        val CONTENT_RANGE = Regex("bytes 0-(\\d+)/(\\d+|\\*)")

        /** A title no catalogue has, for `get` and `stop`: even a connector that acted on them would do nothing. */
        val NOTHING = buildJsonObject { put("ids", buildJsonObject { put("couchdogkit", "none") }) }

        fun absent(have: Set<Int>) = generateSequence(Int.MAX_VALUE) { it - 1 }.first { it !in have }

        fun text(got: Fetched) = got.bytes.toString(Charsets.UTF_8).removePrefix("﻿")

        /** The loopback, link-local or private address [uri]'s host is, or names; null when it's none of them. */
        fun privateAddress(uri: URI): String? {
            val host = uri.host?.removeSurrounding("[", "]") ?: return null
            val addresses = runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
            return addresses.firstOrNull { a ->
                a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isAnyLocalAddress ||
                    // IPv6 unique local addresses (fc00::/7), which isSiteLocalAddress doesn't count.
                    (a is java.net.Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc)
            }?.let { "${it.hostAddress}${if (it.hostAddress != host) " ($host)" else ""}" }
        }
    }
}
