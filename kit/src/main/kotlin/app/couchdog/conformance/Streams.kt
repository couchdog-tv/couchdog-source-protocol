package app.couchdog.conformance

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * A stream source's own checks (spec §6.7, revision 2): it brings nothing into the library, so the library's calls
 * answer `unsupported`; none of its titles is wanted; and a few of its films ([MAX_FILMS]), or one show's episodes,
 * give a `Stream` with the title's (or episode's) version whose URL answers as its form says. Nothing it sends can
 * change anything: `get` and `stop` name a title no catalogue has.
 */
internal class Streams(
    private val wire: Wire,
    private val token: String,
    private val source: Paired,
    options: Options,
    private val report: Report,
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

    /** `wanted` is always false (§6.7), and a film with a stream has a file to play. */
    private fun notWanted(titles: List<JsonObject>?) {
        report.check(id("streams.not-wanted"), "§6.7", "None of its titles or seasons is wanted, and a film with a stream has hasFile") {
            if (titles == null) skip("GET titles failed")
            for (t in titles) {
                val id = t.int("id")
                expect(t.string("wanted") != "true") { "title $id is wanted: a stream source's titles never are" }
                for (s in t.objects("seasons")) expect(s.string("wanted") != "true") { "title $id's season ${s.int("number")} is wanted" }
                if (t.string("kind") == "movie" && t.obj("stream") != null) {
                    expect(t.string("hasFile") == "true") { "film $id has a stream, and hasFile isn't true" }
                }
            }
        }
    }

    private fun films(titles: List<JsonObject>?) {
        val films = titles.orEmpty().filter { it.string("kind") == "movie" }
        val playable = spread(films.filter { it.obj("stream") != null }, MAX_FILMS)
        if (titles != null) {
            report.note("${films.count { it.obj("stream") != null }} of its ${films.size} films have a stream; checking ${playable.size} of them: ${playable.map { it.int("id") }}")
        }
        report.check(id("streams.film"), "§6.7", "GET titles/{id}/stream: a Stream with the film's version, its URL answering as its form says") {
            if (titles == null) skip("GET titles failed")
            if (playable.isEmpty()) skip("none of its films has a stream")
            for (t in playable) each { stream("titles/${t.int("id")}/stream", t.obj("stream")!!.string("version")!!, "film ${t.int("id")}") }
        }
        report.check(id("streams.film.none"), "§6.7", "The stream of a film without one, and of a title it doesn't have, is not_found") {
            films.firstOrNull { it.obj("stream") == null }?.let { t -> each { refused(get("titles/${t.int("id")}/stream"), "not_found") } }
            val have = titles.orEmpty().map { it.int("id")!! }.toSet()
            each { refused(get("titles/${absent(have)}/stream"), "not_found") }
        }
    }

    private fun shows(titles: List<JsonObject>?) {
        // The shows that say they have something to play first; at most [MAX_SHOWS] read, till one has an episode with a stream.
        val candidates = titles.orEmpty().sortedByDescending { it.string("hasFile") == "true" }.take(MAX_SHOWS)
        val read = mutableListOf<JsonObject>()
        var playable: Pair<JsonObject, JsonObject>? = null
        report.check(id("streams.episodes"), "§6.7", "Its episodes are never wanted, and a season's files counts its episodes with a stream") {
            if (titles == null) skip("GET titles failed")
            if (candidates.isEmpty()) skip("it keeps no shows")
            for (show in candidates) {
                val id = show.int("id")!!
                val episodes = validObject(get("titles/$id/episodes", "pictures" to "false"), "calls.json#/\$defs/Episodes").objects("episodes")
                read += episodes
                for (e in episodes) expect(e.string("wanted") != "true") { "episode ${e.int("id")} of show $id is wanted: a stream source's episodes never are" }
                for (s in show.objects("seasons")) {
                    val n = s.int("number")
                    val streams = episodes.count { it.int("season") == n && it.obj("stream") != null }
                    expect(s.int("files") == streams) { "show $id's season $n says files ${s.int("files")}, and $streams of its episodes have a stream" }
                }
                episodes.firstOrNull { it.obj("stream") != null }?.let { playable = show to it }
                if (playable != null) break
            }
        }
        report.note("Read the episodes of ${read.map { it.int("title") }.distinct().size} of its ${titles.orEmpty().size} shows${playable?.let { (show, e) -> "; checking episode ${e.int("id")} of show ${show.int("id")}" } ?: ""}")
        report.check(id("streams.episode"), "§6.7", "GET episodes/{id}/stream: a Stream with the episode's version, its URL answering as its form says") {
            val (show, e) = playable ?: skip(if (read.isEmpty()) "no episodes read" else "none of the episodes read has a stream")
            stream("episodes/${e.int("id")}/stream", e.obj("stream")!!.string("version")!!, "episode ${e.int("id")} of show ${show.int("id")}")
        }
        report.check(id("streams.episode.none"), "§6.7", "The stream of an episode without one, and of an episode it doesn't have, is not_found") {
            read.firstOrNull { it.obj("stream") == null }?.let { e -> each { refused(get("episodes/${e.int("id")}/stream"), "not_found") } }
            each { refused(get("episodes/${absent(read.map { it.int("id")!! }.toSet())}/stream"), "not_found") }
        }
    }

    /**
     * [path]'s `Stream` (§6.7): valid, with [version] (as the title or episode has it), an `expires` at least 10 minutes
     * away, and a URL that answers, fetched with its headers: a file a range request, a playlist or manifest its start.
     */
    private fun Checking.stream(path: String, version: String, what: String) {
        val asked = Instant.now()
        val stream = validObject(get(path), "calls.json#/\$defs/Stream")
        expect(stream.string("version") == version) {
            "$what's stream has version ${stream.string("version")}, and its listing says $version: the same, unless it changed between the two reads (§6.7)"
        }
        stream.string("expires")?.let { expires ->
            expect(!Instant.parse(expires).isBefore(asked.plus(MIN_EXPIRY).minus(CLOCK_SLACK))) {
                "$what's stream expires at $expires, less than ${MIN_EXPIRY.toMinutes()} minutes after it was answered (§6.7)"
            }
        }
        // Its headers may carry a secret of the stream's: never shown.
        val headers = stream.stringMap("headers").onEach { (_, value) -> report.secret(value) }
        val url = stream.string("url")!!
        when (val form = stream.string("form")) {
            "file" -> {
                val got = wire.fetch(url, headers + ("Range" to "bytes=0-1023"), timeouts.read, MAX_BYTES)
                expect(got.status == PARTIAL || (got.status == OK && got.bytes.isNotEmpty())) {
                    "$what's file stream: $got to Range: bytes=0-1023${if (got.status == OK) " with no bytes" else ""}; a file answers range requests, 206 (or 200 with its bytes) (§6.7)"
                }
            }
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
            else -> skip("$what's stream is a $form, which this kit doesn't know")
        }
    }

    /** Spread through [items]: the first, the last, and evenly between, at most [n]. */
    private fun <T> spread(items: List<T>, n: Int): List<T> =
        if (items.size <= n) items else (0 until n).map { items[it * (items.size - 1) / (n - 1)] }.distinct()

    private companion object {
        /** Films checked in a run (each a stream read and a fetch), to stay quick. */
        const val MAX_FILMS = 3

        /** Shows whose episodes are read while looking for one with a stream. */
        const val MAX_SHOWS = 3

        /** The most of a stream's body read: enough for a playlist's or a manifest's start. */
        const val MAX_BYTES = 8 * 1024
        const val OK = 200
        const val PARTIAL = 206
        val MIN_EXPIRY: java.time.Duration = java.time.Duration.ofMinutes(10)

        /** How far the connector's clock may be from this machine's before an `expires` reads as too soon. */
        val CLOCK_SLACK: java.time.Duration = java.time.Duration.ofMinutes(1)

        /** A title no catalogue has, for `get` and `stop`: even a connector that acted on them would do nothing. */
        val NOTHING = buildJsonObject { put("ids", buildJsonObject { put("couchdogkit", "none") }) }

        fun absent(have: Set<Int>) = generateSequence(Int.MAX_VALUE) { it - 1 }.first { it !in have }

        fun text(got: Fetched) = got.bytes.toString(Charsets.UTF_8).removePrefix("﻿")
    }
}
