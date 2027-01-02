package app.couchdog.conformance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.SecureRandom
import java.util.Base64
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What a run is told: the connector's [address] and the [code] it shows, and how to pair with it. */
data class Options(
    val address: String,
    val code: String,
    /** The certificate check the connector shows, over HTTPS (§5). */
    val check: String? = null,
    /** Asks the person whether a certificate check is the one the connector shows (interactive runs only). */
    val confirm: ((String) -> Boolean)? = null,
    /** Couchdog's path space and its roots (§5): `/` holds every absolute path. */
    val space: String = "library",
    val roots: List<String> = listOf("/"),
    /**
     * The address the connector sends events to, which reaches the stand-in Couchdog: by default this machine's
     * address on the way to the connector, at [listen].
     */
    val couchdogAddress: String? = null,
    /** The port the stand-in Couchdog listens on (0: any free one, or [couchdogAddress]'s). */
    val listen: Int = 0,
    /** The stand-in Couchdog is reached over HTTPS, with a certificate of its own that the connector pins (spec §5). */
    val couchdogHttps: Boolean = false,
    /** How long to wait for a connector's first events, when none have come by the time its reads are done. */
    val eventsWait: Duration = Duration.ZERO,
    /** Whether the run may act: only on [actOn]'s titles, and deleting them only with [mayDelete] too. */
    val mayAct: Boolean = false,
    val actOn: List<ActOn> = emptyList(),
    val mayDelete: Boolean = false,
    /** Whether the run may ask a connector that updates itself to update (§9): a `202` restarts it. */
    val mayUpdate: Boolean = false,
    /** How long to keep asking, with [mayUpdate], while it gets its update. */
    val updateWait: Duration = 15.minutes,
    /** How many of each source's titles are read one by one. */
    val sample: Int = 5,
    val timeouts: Timeouts = Timeouts(),
    /** The certificate authorities a connector checked by its name is checked against (§5): null, this machine's. */
    val publicTrust: javax.net.ssl.X509TrustManager? = null,
)

/** A source as paired: its key, kind and what it gives from the handshake, the id the kit gave it, its stream and folders. */
class Paired(val key: String, val kind: String, val gives: String, val pieces: Set<String>, val sourceId: String, val stream: String, val roots: List<String>) {
    /** It gives a stream Couchdog's player plays (§6.7), and brings nothing into the library. */
    val givesStream get() = gives == STREAM
}

/** What a stream source gives (§6.7, revision 2). */
const val STREAM = "stream"

/**
 * The conformance kit's run against one connector, as Couchdog meets it: its certificate (over HTTPS), its handshake,
 * pairing, every core read and the reads of the pieces it lists, its tokens, and unpairing. Each check goes to
 * [report]; a run that can't go on (no handshake, no pairing) stops, keeping what it found.
 */
class Kit(private val options: Options, private val report: Report) {
    private val timeouts = options.timeouts
    private val address = options.address.trimEnd('/')
    private lateinit var wire: Wire
    private var token: String? = null

    /** The revision the connector says it's written to (§3): what's checked of it is what that revision defines. */
    private var revision = 1
    private val eventsToken = randomToken()
    private val standIn = StandIn(eventsToken)
    private var couchdog: StandIn.Started? = null

    /** Its events are read by Couchdog, not sent (§7, revision 6): its handshake says `events: read`. */
    private var read = false

    /** It gives a code on request (§5, revision 8): its handshake's `pairing` says `on_request`. */
    private var onRequest = false

    /** The `SourceId`s of the sources that give a stream, which have no imports to catch up (§6.1, §7). */
    @Volatile private var streamSources = emptySet<String>()

    /** Every token a pairing answer gave, whatever its check concluded: each is unpaired at the end. */
    private val issued = linkedSetOf<String>()

    init {
        report.secret(eventsToken)
    }

    fun run() {
        try {
            val handshake = meet()
            couchdog = startStandIn()
            val paired = pair(handshake)
            val pages = pages(handshake.obj("pairing"))
            for (source in paired) Reads(wire, token!!, source, options, report, revision, pages).run()
            report.section("Its sources together (§8)")
            sharedProblems(report, revision, paired) {
                wire.call("GET", "/couchdog/v1/sources/${it.sourceId}/health", timeouts.health, token = token).json as? JsonObject
            }
            FoldersCall(wire, token!!, paired, options, report, revision).run()
            if (read) ReadEvents(wire, token!!, paired, standIn, options, report).run() else Events(wire, token!!, paired, standIn, couchdog!!.address, options, report).run()
            Actions(wire, token!!, paired, options, report, revision).run()
            // Last before its tokens: with --may-update, the connector restarts.
            Updates(wire, token!!, handshake.string("update"), handshake.string("instance")!!, options, report, revision).run()
            tokens(paired.first())
            unpair(paired.first())
        } catch (e: CannotRun) {
            report.cannotRun = e.message
            report.note("The kit can't judge this connector: ${e.message}")
        } catch (e: Stop) {
            report.note("Stopped: ${e.message}")
        } finally {
            // Never leave a pairing behind, whatever happened: every token any pairing answer gave.
            for (t in issued) runCatching { wire.call("DELETE", "/couchdog/pair", timeouts.read, token = t) }
            couchdog?.stop()
        }
        report.section("Not checked by this part of the kit")
        NOT_CHECKED.forEach { report.note("- $it") }
    }

    /** The connector's certificate (over HTTPS) and its handshake (§2, §3). */
    private fun meet(): JsonObject {
        report.section("Transport (§5)")
        val publicTrust = options.publicTrust ?: systemTrust()
        val byName = address.startsWith("https://") && report.check("transport.by-name", "§5", "Its certificate is valid for its name, so it's checked by that name, with nothing pinned (revision 6)") {
            val host = URI(address).host.removeSurrounding("[", "]")
            if (isIpAddress(host)) skip("$host is an IP address: its certificate is pinned, after its check (§5)")
            if (!validForName(address, publicTrust)) skip("its certificate isn't one a public certificate authority issued for $host: it's pinned, after its check (§5)")
            report.note("Checked by its name, as the web is: nothing is pinned, and no check is asked for")
            true
        } == true
        val pinned = if (address.startsWith("https://") && !byName) {
            report.check("transport.certificate", "§5", "Its certificate's check is the one the connector shows") {
                val der = certificateAt(address)
                val check = certificateCheck(der)
                report.note("The certificate's check, as Couchdog shows it: $check")
                when {
                    options.check != null -> if (!options.check.equals(check, ignoreCase = true)) {
                        fail("the certificate's check is $check, not ${options.check}: the connector must show the first 8 characters of its certificate's SHA-256 in base32 (§5)")
                    }
                    options.confirm != null -> if (!options.confirm(check)) fail("not confirmed: the connector shows another check")
                    else -> fail("over HTTPS, pass the check the connector shows with --check (the kit sees $check)")
                }
                sha256Hex(der)
            } ?: throw Stop("the certificate wasn't confirmed, so nothing else can be trusted")
        } else {
            report.note("Plain HTTP: allowed on the same machine, the containers' own network or a tailnet; across a LAN, HTTPS (§5)")
            null
        }
        wire = Wire(address, pinned, if (byName) publicTrust else null)

        report.section("Handshake (§2, §3)")
        val handshake = report.check("handshake.answers", "§2", "GET /couchdog/source answers the handshake, with no token") {
            validObject(wire.call("GET", "/couchdog/source", timeouts.read), "handshake.json")
        } ?: throw Stop("no handshake")
        report.check("handshake.keys", "§2", "Each source's key is unique") {
            val keys = handshake.objects("sources").map { it.string("key")!! }
            expect(keys.size == keys.toSet().size) { "keys repeat: $keys" }
        }
        // A connector newer than the kit isn't wrong (§3): the kit can't judge it, and says so.
        val majors = report.check("handshake.versions", "§3", "Its versions read") { handshake.ints("protocol") to handshake.int("revision")!! }
            ?: throw Stop("its versions can't be read")
        if (1 !in majors.first) throw CannotRun("it speaks majors ${majors.first}, and this kit checks major 1: use a newer kit")
        if (majors.second > REVISION) throw CannotRun("it's written to revision ${majors.second}, and this kit knows revision $REVISION: use a newer kit")
        revision = majors.second
        (majors.first - 1).takeIf { it.isNotEmpty() }?.let { report.note("It also lists majors $it, which this kit doesn't check: use a newer kit for those") }
        val streams = handshake.objects("sources").filter { it.string("gives") == STREAM }
        if (streams.isNotEmpty()) report.check("handshake.streams", "§3, §6.7", "Its stream sources are right_away, list none of the library's pieces, and it's written to revision 2 or later") {
            for (s in streams) {
                expect(s.string("speed") == "right_away") {
                    "${s.string("key")} gives a stream, and its speed is ${s.string("speed")}: a stream source's titles are ready as soon as they're listed, right_away (§6.7)"
                }
                val library = s.strings("pieces").filter { it in LIBRARY_PIECES }
                expect(library.isEmpty()) { "${s.string("key")} gives a stream, and lists $library: a stream source lists only reads_ahead and finds_titles (§6.7)" }
            }
            expect(majors.second >= 2) { "it's written to revision ${majors.second}, and gives: stream comes in revision 2: a sender sends only what its revision defines (§1, §3)" }
        }
        handshake.string("update")?.let { update ->
            report.check("handshake.update", "§3, §9", "It says what it does about its own updates ($update), and it's written to revision 4 or later") {
                expect(majors.second >= 4) { "it's written to revision ${majors.second}, and update comes in revision 4: a sender sends only what its revision defines (§1, §3)" }
            }
        }
        handshake.obj("pairing")?.let {
            report.check("handshake.pairing", "§3, §5", "It says where its pairing page is, and it's written to revision 5 or later") {
                expect(majors.second >= 5) { "it's written to revision ${majors.second}, and pairing comes in revision 5: a sender sends only what its revision defines (§1, §3)" }
            }
        }
        handshake.string("events")?.let { events ->
            report.check("handshake.events", "§3, §7", "It says how its events are delivered ($events), and it's written to revision 6 or later") {
                expect(majors.second >= 6) { "it's written to revision ${majors.second}, and events comes in revision 6: a sender sends only what its revision defines (§1, §3)" }
                expect(events != "read" || !address.startsWith("https://") || byName) {
                    "its events are read, and its certificate isn't checked by its name: Couchdog never pins a connector whose events are read, and pairs with one at https only when checked by its name (§5)"
                }
            }
            read = events == "read"
        }
        if (handshake.obj("pairing")?.boolean("on_request") == true) {
            report.check("handshake.on-request", "§3, §5", "It gives a code on request, it's written to revision 8 or later, and its events are read") {
                expect(majors.second >= 8) { "it's written to revision ${majors.second}, and on_request comes in revision 8: a sender sends only what its revision defines (§1, §3)" }
                expect(read) { "it gives a code on request, and its events aren't read: only an open connector gives one to whoever asks (§5)" }
            }
            onRequest = true
        }
        report.check("handshake.stable", "§2", "Asked again, it's the same instance with the same sources") {
            val again = validObject(wire.call("GET", "/couchdog/source", timeouts.read), "handshake.json")
            expect(again.string("instance") == handshake.string("instance")) { "instance ${handshake.string("instance")}, then ${again.string("instance")}" }
            val keys = { h: JsonObject -> h.objects("sources").map { it.string("key") }.toSet() }
            expect(keys(again) == keys(handshake)) { "sources ${keys(handshake)}, then ${keys(again)}" }
        }
        return handshake
    }

    /**
     * Starts the stand-in Couchdog the connector will send its events to (spec §7), at [Options.couchdogAddress] or,
     * by default, at this machine's address on the way to the connector.
     */
    private fun startStandIn(): StandIn.Started {
        val given = options.couchdogAddress?.let(::URI)
        val port = if (options.listen == 0 && given != null && given.port != -1) given.port else options.listen
        val host = given?.host?.removeSurrounding("[", "]") ?: localAddressToward(URI(address).host)
        val started = standIn.start(port, host, https = options.couchdogHttps || given?.scheme == "https")
        if (started.everywhere) report.note("The stand-in Couchdog listens on every interface: $host isn't one of this machine's own addresses")
        return if (given == null) started else StandIn.Started(options.couchdogAddress.trimEnd('/'), started)
    }

    /** Pairing (§5), and what each refusal before it looks like: the code is used once, by the last request. */
    private fun pair(handshake: JsonObject): List<Paired> {
        report.section("Pairing (§5)")
        val sources = handshake.objects("sources")
        val keys = sources.map { it.string("key")!! }
        val ours = UUID.randomUUID().toString()
        val code = options.code
        val couchdog = couchdog!!
        fun request(code: String, keys: List<String>, roots: List<String> = options.roots, instance: String = ours, at: String = couchdog.address) = buildJsonObject {
            put("code", code)
            putJsonObject("couchdog") {
                put("instance", instance)
                put("address", at)
                couchdog.certificate?.let { put("certificate", it) }
            }
            put("revision", REVISION)
            put("eventsToken", eventsToken)
            putJsonArray("sources") {
                keys.forEach { key -> add(buildJsonObject { put("key", key); put("sourceId", sourceIdOf(key)) }) }
            }
            putJsonObject("space") {
                put("kind", options.space)
                put("roots", buildJsonArray { roots.forEach { add(JsonPrimitive(it)) } })
            }
        }
        fun post(body: JsonObject): Answer {
            // The kit's own mistakes never read as the connector's.
            Schemas.problems(body.toString(), "pairing.json#/\$defs/Request").takeIf { it.isNotEmpty() }?.let {
                throw CannotRun("the kit's own pairing request isn't valid: ${it.joinToString("; ")}")
            }
            val answer = wire.call("POST", "/couchdog/pair", timeouts.read, body = body)
            // Whatever the check makes of it, a token answered is a pairing made: kept to unpair, never shown.
            if (answer.ok) ((answer.json as? JsonObject)?.get("token") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                report.secret(it)
                issued += it
            }
            return answer
        }

        // First, while the code it's given is still the one it shows: pairing makes a new one.
        pairingPage(handshake.obj("pairing"), code)
        codeOnRequest()
        val gives = sources.associate { it.string("key")!! to it.string("gives") }
        var pairedElsewhere = false
        report.check("pairing.events-host", "§5", "A Couchdog address on another host than the request came from is refused, without using the code up") {
            if (revision < 5) skip("it's written to revision $revision, and events going back only to the address a pairing came from is revision 5's")
            if (read) skip("its events are read, so it takes a pairing from any address (§5, revision 6)")
            // 192.0.2.1 is documentation's address (RFC 5737): never this machine's, nor any Couchdog's.
            val own = URI(couchdog.address)
            val elsewhere = URI(own.scheme, null, "192.0.2.1", own.port, own.path, null, null).toString()
            val answer = post(request(code, keys, at = elsewhere))
            if (answer.ok) {
                pairedElsewhere = true
                fail("$answer: it paired with a Couchdog on 192.0.2.1, another host than the request came from, and used the code up. From revision 5 that's bad_request, and leaves the code unused (§5)")
            }
            refused(answer, "bad_request")
        }
        // Its code is used up, and its events are going to 192.0.2.1: nothing after can be judged (the pairing is undone).
        if (pairedElsewhere) throw Stop("it paired with a Couchdog on another host; run the kit again with the code it shows now")
        // The folders it named when Couchdog had none of them (§5, revision 11).
        var mismatch: JsonObject? = null
        val filesSomewhere = gives.values.any { it != STREAM }
        // From revision 11 the one wrong code comes with folders Couchdog doesn't have, so it's seen to name none, and the
        // connector counts one fewer against its code. Before, which of the two it's refused for wasn't said.
        val both = revision >= HEALTH_REVISION && filesSomewhere
        var refusedCode: Answer? = null
        val wrong = ((code.toIntOrNull() ?: 0) + 1).mod(1_000_000).toString().padStart(6, '0')
        report.check("pairing.wrong-code", "§5", "A wrong code is refused") {
            val answer = post(request(wrong, keys, roots = if (both) NOWHERE else options.roots))
            refusedCode = answer
            refused(answer, "wrong_code")
        }
        report.check("pairing.unknown-source", "§5", "A source it doesn't have is refused, without using the code up") {
            refused(post(request(code, keys + "couchdog-kit-nowhere")), "unknown_source")
        }
        report.check("pairing.path-mismatch", "§5", "Folders outside Couchdog's roots are refused, without using the code up") {
            if (!filesSomewhere) skip("its sources all give streams, with no folders to be outside Couchdog's roots (§5)")
            val answer = post(request(code, keys, roots = NOWHERE))
            mismatch = answer.json as? JsonObject
            refused(answer, "path_mismatch")
        }
        report.check("pairing.folders-after-code", "§5", "A wrong code with folders outside Couchdog's roots is refused as a wrong code, naming no folder") {
            if (revision < HEALTH_REVISION) skip("it's written to revision $revision, before a refusal names folders (revision $HEALTH_REVISION)")
            if (!filesSomewhere) skip("its sources all give streams, with no folders to name (§5)")
            val answer = refusedCode ?: skip("a wrong code wasn't answered")
            expect((answer.json as? JsonObject)?.get("folders") == null) { "$answer, naming its folders to someone without the code" }
            refused(answer, "wrong_code")
        }
        report.check("pairing.folders-had", "§5", "Refused with Couchdog having one of its folders, it names only the others") {
            val named = mismatch?.obj("folders")?.objects("titles") ?: skip("its path_mismatch has no folders, which is optional")
            val mapped = named.filter { it.boolean("unmapped") != true }.map { it.string("path")!! }.distinct()
            val had = mapped.firstOrNull { one -> mapped.any { !isPathIn(it, one) } } ?: skip("it named $mapped, with none outside the first for Couchdog not to have")
            val answer = post(request(code, keys, roots = listOf(had)))
            refused(answer, "path_mismatch")
            val now = (answer.json as? JsonObject)?.obj("folders")?.objects("titles").orEmpty().filter { it.boolean("unmapped") != true }.map { it.string("path")!! }
            for (path in now) expect(!isPathIn(path, had)) { "it named $path with Couchdog having $had: only folders Couchdog doesn't have are named" }
            for (path in mapped.filter { !isPathIn(it, had) }) expect(now.any { samePath(it, path) }) { "with Couchdog having only $had it named $now, and not $path: every missing folder is named" }
        }
        val asked = request(code, keys)
        val answer = report.check("pairing.pairs", "§5", "The code pairs it: a token, and for each source a stream and its folders") {
            val answer = post(asked)
            if (answer.status == 401 || answer.status == 410) {
                fail("$answer: the code was refused. Is it the one the connector shows now, and was it used up by a refusal above? (§5: a refusal for anything but the code doesn't use it)")
            }
            if (answer.status == 400 && revision >= 5) {
                fail("$answer: from revision 5, a connector takes only a Couchdog address that's where the request came from, or one its settings allow (§5). Does ${couchdog.address} name this machine as the connector sees it? (--couchdog-address names another)")
            }
            val json = validObject(answer, "pairing.json#/\$defs/Answer")
            val answered = json.objects("sources")
            expect(answered.map { it.string("key") }.sortedBy { it } == keys.sorted()) {
                "it answered for ${answered.map { it.string("key") }}, asked for $keys"
            }
            val streams = answered.map { it.string("stream") }
            expect(streams.size == streams.toSet().size) { "streams repeat: $streams" }
            for (s in answered) {
                // A stream source has no files, so no folders; every other source has at least one (§5).
                val roots = s.strings("roots")
                if (gives[s.string("key")] == STREAM) {
                    expect(roots.isEmpty()) { "${s.string("key")} gives a stream and answered folders $roots: a stream source answers with no roots" }
                } else {
                    expect(roots.isNotEmpty()) { "${s.string("key")} answered no folders: only a stream source answers with no roots, every other at least one" }
                }
            }
            for (s in answered) for (root in s.strings("roots")) {
                expect(insideRoots(root, options.roots)) {
                    "${s.string("key")}'s folder $root isn't inside Couchdog's roots ${options.roots} (or steps through . or ..): that's path_mismatch"
                }
            }
            json
        } ?: throw Stop("not paired")
        token = answer.string("token")
        // Every stream at once, so no batch can find one registered and another not yet (answered not_ready till then).
        standIn.connectorToken = token
        val pairedAt = answer.string("pairedAt")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
        standIn.expect(answer.objects("sources").associate { sourceIdOf(it.string("key")!!) to it.string("stream")!! }, pairedAt)
        streamSources = answer.objects("sources").filter { gives[it.string("key")] == STREAM }.map { sourceIdOf(it.string("key")!!) }.toSet()
        standIn.catchUp = ::catchUp

        report.check("pairing.folders", "§5", "Its refusal of folders outside Couchdog's roots names every one, with its kind") {
            val folders = mismatch?.obj("folders") ?: skip("its path_mismatch has no folders, which is optional")
            comesIn("folders", revision)
            val kinds = sources.associate { it.string("key") to it.string("kind") }
            val named = folders.objects("titles").groupBy({ it.string("kind") }, { it.string("path") })
            val has = answer.objects("sources").flatMap { s -> s.strings("roots").map { kinds[s.string("key")] to it } }.groupBy({ it.first }, { it.second })
            // By how many: one it can't map into Couchdog's space is named as the connector sees it.
            for ((kind, roots) in has) expect(named[kind].orEmpty().toSet().size >= roots.toSet().size) {
                "it paired with ${roots.toSet()} for its ${kind}s, and with Couchdog having none of them it named ${named[kind].orEmpty()}: every missing folder is named"
            }
            val said = mismatch?.string("said").orEmpty()
            for (path in folders.objects("titles").map { it.string("path")!! }) expect(path in said) {
                "it said \"$said\", without $path: said names every folder too, for a Couchdog before revision 11"
            }
            foldersHold(folders)
            with(pages(handshake.obj("pairing"))) { changes(folders) }
        }
        report.check("pairing.answer-lost", "§5", "The same request again (an answer that was lost) gets the same answer") {
            val again = validObject(post(asked), "pairing.json#/\$defs/Answer")
            expect(again.string("token") == answer.string("token")) { "another token" }
            expect(again.objects("sources").toSet() == answer.objects("sources").toSet()) { "other sources: ${again["sources"]}" }
        }
        report.check("pairing.code-used-once", "§5", "The code is used once: another Couchdog can't pair with it") {
            refused(post(request(code, keys, instance = UUID.randomUUID().toString())), "wrong_code")
        }

        val bySource = sources.associateBy { it.string("key")!! }
        return answer.objects("sources").map { s ->
            val key = s.string("key")!!
            val described = bySource.getValue(key)
            Paired(key, described.string("kind")!!, described.string("gives")!!, described.strings("pieces").toSet(), sourceIdOf(key), s.string("stream")!!, s.strings("roots"))
        }
    }

    /**
     * Its pairing page (§5, revision 5): where the handshake's [pairing] says, on the host the kit reached it at, it
     * shows [code] to the household. Checked only from a private address, as the household would reach it; a page
     * behind its sign-in is one the kit can't see into. Called at this machine's loopback, the page is read again as
     * another machine on the network would read it, since a page shown only to its own machine passes over loopback.
     */
    /**
     * A code on request (§5, revision 8): asked with Couchdog's revision, a code of its own and until when; asked with a
     * body that isn't JSON, as a page on another site could send it without the browser asking first, refused.
     */
    private fun codeOnRequest() {
        report.check("pairing.code-on-request", "§5", "Asked for a code (revision 8), it gives one, only to a request of JSON, and answers no CORS") {
            if (!onRequest) skip("its handshake doesn't say it gives a code on request")
            val body = buildJsonObject { put("revision", REVISION) }
            val answer = wire.call("POST", "/couchdog/pair/code", timeouts.read, body = body)
            expect(answer.ok) { "$answer: asked for a code, it gives one (§5)" }
            valid(answer, "pairing.json#/\$defs/CodeAnswer")
            expect(answer.headerNames.none { it.startsWith("access-control-allow") }) { "$answer with CORS: no page may read a code (§5)" }
            // The same body as a page on another site can send it without a CORS preflight: refused, no code.
            val raw = Json.encodeToString(JsonObject.serializer(), body)
            for (type in listOf("text/plain", "application/x-www-form-urlencoded", null)) {
                val sent = wire.call("POST", "/couchdog/pair/code", timeouts.read, raw = raw, rawType = type)
                val shown = type ?: "no Content-Type"
                expect(sent.status in 400..499) { "$sent to its body as $shown: a page on another site can send that without a CORS preflight, so it's refused (§5)" }
                expect((sent.json as? JsonObject)?.get("code") == null) { "$sent to its body as $shown, with a code (§5)" }
            }
            // Nor does it answer a preflight, which would let a page send JSON.
            val preflight = wire.call(
                "OPTIONS", "/couchdog/pair/code", timeouts.read,
                headers = mapOf("Origin" to "https://another.example", "Access-Control-Request-Method" to "POST", "Access-Control-Request-Headers" to "content-type"),
            )
            expect(preflight.headerNames.none { it.startsWith("access-control-allow") }) { "$preflight to a CORS preflight from another site, allowing it: no page may ask for a code (§5)" }
        }
    }

    /** One of the connector's [page]s on [host], where its handshake's [pairing] says they are (§5). */
    private fun pageAt(pairing: JsonObject?, page: String, host: String): URI {
        val own = URI(address)
        val https = pairing?.boolean("tls") ?: own.scheme.equals("https", ignoreCase = true)
        val port = pairing?.int("port") ?: own.port.takeIf { it != -1 } ?: if (own.scheme.equals("https", ignoreCase = true)) 443 else 80
        return URI("${if (https) "https" else "http"}://$host:$port${asRequested(page)}")
    }

    /** Whether the kit is where the household would open its pages from; one whose events are read may show them to anyone. */
    private fun asTheHousehold(): Boolean =
        read || isPrivate(InetAddress.getByName(localAddressToward(URI(address).host.removeSurrounding("[", "]"))))

    private fun pages(pairing: JsonObject?) = Pages(wire, timeouts, { pageAt(pairing, it, URI(address).host) }, asTheHousehold(), report)

    private fun pairingPage(pairing: JsonObject?, code: String) {
        report.check("pairing.page", "§5", "Its pairing page shows the code to the household") {
            if (revision < 5 || pairing == null) skip("it's written to revision $revision, before the pairing page (revision 5)")
            val own = URI(address)
            fun at(host: String) = pageAt(pairing, pairing.string("page")!!, host)
            val host = own.host.removeSurrounding("[", "]")
            if (!asTheHousehold()) skip("the kit doesn't reach it from a private network or a tailnet, so it isn't where the household would open ${at(own.host)}")

            fun shows(start: URI) {
                var page = start
                var fetched = wire.page(page, timeouts.read)
                // A redirect that keeps the page (a slash added, http to https) is followed; any other is to its sign-in.
                for (hop in 1..MAX_PAGE_HOPS) {
                    val next = fetched.location?.takeIf { fetched.status in 300..399 }?.let(page::resolve) ?: break
                    if (!next.host.equals(page.host, ignoreCase = true) || next.path.trimEnd('/') != page.path.trimEnd('/')) break
                    page = next
                    fetched = wire.page(page, timeouts.read)
                }
                when {
                    fetched.status in 300..399 || fetched.status == 401 -> skip("$page asks for its sign-in ($fetched): the kit can't sign in to see the code")
                    fetched.status == 403 -> fail("$fetched: a page behind a sign-in asks for it by a redirect or 401; a 403 refuses the household the code (§5)")
                    fetched.status != 200 -> fail("$fetched: its pairing page is where the handshake says (§5)")
                }
                val html = fetched.bytes.toString(Charsets.UTF_8)
                // Its events read, it may give each visitor a code of their own (§5, revision 6): any code will do.
                if (read) {
                    expect(showsAnyCode(html)) { "$page doesn't show a code as text: shown only by a script? (§5)" }
                } else {
                    expect(showsCode(html, code)) {
                        "$page doesn't show the code $code as text, and it's the one the connector shows now: shown only by a script, or only to its own machine? (§5)"
                    }
                }
            }
            shows(at(own.host))
            if (InetAddress.getByName(host).isLoopbackAddress) {
                // The route toward documentation's address leaves by this machine's network interface.
                val lan = InetAddress.getByName(localAddressToward("192.0.2.1"))
                if (lan.isLoopbackAddress || !isPrivate(lan)) {
                    report.note("Its page was read over loopback only: run the kit from another machine to see it as the household does")
                } else {
                    val other = at(if (lan is java.net.Inet6Address) "[${lan.hostAddress}]" else lan.hostAddress)
                    try {
                        shows(other)
                    } catch (e: Unanswered) {
                        report.note("$other doesn't answer, so it listens on this machine alone, and its page was read over loopback only")
                    }
                }
            }
        }
    }

    /**
     * How Couchdog catches up a gap in a stream (spec §7): its events after [after], up to [first]; answered `gone`,
     * what came into the library since [since] instead.
     */
    private fun catchUp(sourceId: String, stream: String, after: Long, first: Long, since: java.time.Instant, until: java.time.Instant?): StandIn.CatchUp {
        val root = "/couchdog/v1/sources/$sourceId/"
        val events = mutableListOf<JsonObject>()
        var from = after
        while (from < first - 1) {
            val page = wire.call("GET", root + "events", timeouts.read, listOf("stream" to stream, "after" to "$from"), token)
            if (page.status == 410) {
                val query = listOfNotNull("since" to since.toString(), until?.let { "until" to it.toString() })
                val imports = wire.call("GET", root + "imports", timeouts.read, query, token)
                // A stream source brings nothing into the library: its imports are unsupported, and there are none to catch up.
                val none = sourceId in streamSources && imports.status == ERROR_STATUS.getValue("unsupported")
                val problem = when {
                    // From revision 6, a gone names the first event the stream still keeps (§7).
                    revision >= 6 && (page.json as? JsonObject)?.long("from") == null ->
                        "GET events after $from answered gone without from, the first event it still keeps: from revision 6 a gone names it (§7)"
                    imports.ok || none -> null
                    else -> "after events answered gone, imports since $since${until?.let { " until $it" } ?: ""} answered $imports"
                }
                return StandIn.CatchUp.Gone(problem)
            }
            val json = page.json as? JsonObject ?: return StandIn.CatchUp.Failed("catching up after $after: $page")
            val got = json.objects("events")
            if (got.isEmpty()) break
            events += got
            from = json.long("next") ?: break
        }
        return StandIn.CatchUp.Events(events)
    }

    /** Who may call what (§5): a token, the token's own sources, nothing else. */
    private fun tokens(source: Paired) {
        report.section("Tokens (§5)")
        val health = "/couchdog/v1/sources/${source.sourceId}/health"
        report.check("auth.no-token", "§5", "A call without a token is refused") {
            refused(wire.call("GET", health, timeouts.read), "unauthorized")
        }
        report.check("auth.wrong-token", "§5", "A call with a token it doesn't know is refused") {
            refused(wire.call("GET", health, timeouts.read, token = randomToken()), "unauthorized")
        }
        report.check("auth.other-source", "§5", "A call for a source the token wasn't paired for is forbidden") {
            refused(wire.call("GET", "/couchdog/v1/sources/couchdog-kit-unpaired/health", timeouts.read, token = token), "forbidden")
        }
    }

    private fun unpair(source: Paired) {
        report.section("Unpairing (§5)")
        val old = token ?: return
        report.check("pairing.unpair", "§5", "DELETE /couchdog/pair forgets the pairing, and its token is refused after") {
            val answer = wire.call("DELETE", "/couchdog/pair", timeouts.read, token = old)
            if (answer.status != 204) fail("$answer, expected 204")
            issued -= old
            standIn.revoke()
            token = null
            refused(wire.call("GET", "/couchdog/v1/sources/${source.sourceId}/health", timeouts.read, token = old), "unauthorized")
        }
    }

    companion object {
        /** The revision of the spec this kit checks (§3). */
        const val REVISION = 11

        /** How many redirects that keep its pairing page the kit follows (a slash added, http to https). */
        private const val MAX_PAGE_HOPS = 3

        fun sourceIdOf(key: String) = "kit-$key"

        /** The pieces only a source that brings files into the library lists: never a stream source (§6.7). */
        val LIBRARY_PIECES = setOf(
            "downloads", "replaces_copies", "searches_again", "deletes", "changes_quality", "chooses_episodes",
            "fixes_stuck", "renames", "controls_downloads", "follows_tvdb",
        )

        private val random = SecureRandom()

        fun randomToken(): String = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

        val NOT_CHECKED = listOf(
            "finding connectors: their default ports (8789 and 8790, 8810 and 8811) and mDNS advertising (§5); the kit is given the address",
            "a season's delete stopping its downloads, and one that stops what a pack held of other seasons: the kit deletes only the title it got, and only when it found a download in flight (§6.2)",
            "that what a lookup finds says when it came out, which is optional, and that the day is right; the order it's in, and that ids has every id the source knows (§6.2)",
            "a problem's id staying the same while it lasts and when it comes back, one id for what two sources share (only that one id is the same in both), retrying left out once it has gone on too long, needs_setup said while something else is wrong, and a page changing nothing by being opened, or redirecting only to its sign-in (§8)",
            "that a path_mismatch and health name folders at all, which is optional; that a folder it couldn't map says so; that what it says to skip is written by the connector itself, and is all there is; and new titles going on where Couchdog looks until it has a new folder (§5)",
            "a first read moving on and ending: the kit reads how far it has got once (§8)",
            "the actions that need a download in flight or files to act on: replace, delete-files, fix and follow (§6.2)",
            "controls_downloads: never sent, since a connector that mistook its item would pause every download; and fix and control on the items a status lists, which act on downloads in flight (§6.2, §6.3)",
            "which statuses list queue items, their ids the same in stuck events, and what paused says: the kit can't see the source's queue (§6.3)",
            "not_ready and too_many never kept under their key: the kit can't make a source not ready or busy (§6.4)",
            "in_progress when the source is slow (the kit accepts it, or the first answer, for the same key sent twice at once), and keys kept 24 hours (§6.4)",
            "a code expiring after 10 minutes, a new code after 5 wrong ones, and at most 20 wrong codes an hour (§5)",
            "adopting an id (cannot_adopt), and pairing again from the same Couchdog replacing the old pairing (§5)",
            "a connector refusing a Couchdog certificate other than the one it pinned (§5)",
            "unknown_stream ending a stream, gone for events older than it keeps, and a new stream after pairing again (§7)",
            "a stream source's refusals play_limit, not_in_region and not_ready; a play lasting expiresIn; its headers on what a playlist or manifest names; its subtitles, previews and tracks against the stream itself (their addresses are checked, not fetched); positions the same within a version, and a version changing only when the stream does (§6.7)",
            "reads_ahead: a piece with no calls of its own, accepted as listed (§6.7)",
            "the play calls of a source that doesn't give a stream (Couchdog never sends them) (§6.7)",
            "a pairing naming only some of its sources, answered for those alone (the kit names them all, and checks it's answered for exactly those) (§5)",
            "adopting a stream source's id from the same Couchdog instance (§5)",
            "a pairing page from another machine than the kit's (it reads it from this machine's own addresses); what it shows once signed in; that it says the code changes every 10 minutes and, over HTTPS, shows the certificate's check (§5)",
            "a connector open to anyone: each visitor's code of their own, its limits per address, and pairings never used being forgotten; that it serves every Couchdog it's paired with the same and keeps each pairing's state apart, has only stream sources, never updates itself at a Couchdog's asking, refuses a pairing without revision 6, and never ends a pairing for another naming the same instance (§5)",
            "a connector never sending events on a pairing made to be read, and one that changes its events keeping each pairing as it was made (§7)",
            "a pairing checked by its name staying so, and one pinned staying pinned; a connector checked by its name refusing a pairing without revision 6 (§5)",
            "events sent to the address checked at pairing, never the name looked up again; a connector behind its own proxy judging where a pairing came from; the addresses its settings allow (§5)",
            "a connector's update: tries again after a network failure at most an hour apart, a download that isn't what its release says as a problem, the update it switches to being the one it said was ready and still its newest, a new version that doesn't start well gone back from and not tried again, and a blocked connector never asked (§9); POST /couchdog/v1/update only with --may-update",
        )
    }
}

/** The kit can't judge this connector (it's newer than the kit), or made a mistake of its own: the run exits 2. */
class CannotRun(message: String) : Stop(message)
/**
 * [page] (a path, its query and fragment) as it's asked for: its fragment stays with whoever opens it, and what a URL
 * doesn't allow as it stands (`|`, `{`, a `%` on its own) is escaped, as a browser would or may.
 */
internal fun asRequested(page: String): String {
    val sent = page.substringBefore('#')
    return buildString {
        sent.forEachIndexed { i, c ->
            val escape = c == '%' && ESCAPED.matchAt(sent, i) != null
            if (escape || c.isLetterOrDigit() && c.code < 128 || c in "-._~:/?@!$&'()*+,;=") append(c) else append("%%%02X".format(c.code))
        }
    }
}

private val ESCAPED = Regex("%[0-9A-Fa-f]{2}")

/**
 * Whether a pairing page's [html] shows [code] as text (§5): tags and spaces may stand between its digits, and one dash
 * in the middle; what a script or style holds doesn't count; no part of a longer number, or of a longer run of digits
 * and dashes such as a phone number.
 */
internal fun showsCode(html: String, code: String): Boolean =
    shownCode(code.map { Regex.escape("$it") }).containsMatchIn(pageText(html))

/** Whether a pairing page's [html] shows some 6-digit code as text, as [showsCode] reads it. */
internal fun showsAnyCode(html: String): Boolean = shownCode(List(6) { "\\d" }).containsMatchIn(pageText(html))

/** A hyphen, and what looks like one: the Unicode hyphen, the non-breaking one and the en dash. */
private const val DASH = "[-\u2010\u2011\u2013]"

/** The six [digits] of a code, each a pattern, as a page may show them. */
private fun shownCode(digits: List<String>): Regex {
    val space = "[\\s\\p{Z}]*"
    val (first, last) = digits.chunked(3) { it.joinToString(space) }
    return Regex("(?<!\\d$DASH?)$first(?:$space|$DASH)$last(?!$DASH?\\d)")
}

/** A page's text as a person reads it: no tags, nothing a script or style holds, its spaces' and dashes' entities as those. */
private fun pageText(html: String) = html
    .replace(Regex("(?is)<(script|style)\\b.*?</\\1\\s*>"), " ")
    .replace(Regex("<[^>]*>"), "")
    .replace(Regex("&(?:nbsp|#160|#x[aA]0|#8239|#x202[fF]|#8201|#x2009|thinsp);"), " ")
    .replace(Regex("&(?:#45|#x2[dD]|hyphen|dash|#8208|#x2010|#8209|#x2011|ndash|#8211|#x2013);"), "-")

/**
 * Whether [address] is where the household reaches a connector from (§5): this machine, a private network (RFC 1918,
 * link-local, IPv6 unique local) or a tailnet (100.64.0.0/10).
 */
internal fun isPrivate(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
    val b = address.address
    return when (b.size) {
        4 -> b[0].toInt() and 0xff == 100 && b[1].toInt() and 0xc0 == 64
        16 -> b[0].toInt() and 0xfe == 0xfc
        else -> false
    }
}

/** This machine's address that [host] is reached from (no packet is sent: a datagram socket only picks its route). */
internal fun localAddressToward(host: String): String = try {
    DatagramSocket().use { socket ->
        socket.connect(InetAddress.getByName(host), 9)
        socket.localAddress.hostAddress.substringBefore('%')
    }
} catch (e: java.io.IOException) {
    "127.0.0.1"
}
