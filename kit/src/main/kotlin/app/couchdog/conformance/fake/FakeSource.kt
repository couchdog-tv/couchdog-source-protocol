package app.couchdog.conformance.fake

import app.couchdog.conformance.Schemas
import app.couchdog.conformance.certificateCheck
import app.couchdog.conformance.insideRoots
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.port
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.network.tls.certificates.buildKeyStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import app.couchdog.conformance.PinnedTrust
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The address a pairing that came from [remote] may send its events to, for the [host] it names (§5, revision 5):
 * [host] itself or one it resolves to that is [remote], or, for a pairing from this machine, any of this machine's own
 * addresses it names. Null when there's none. Events then go to this address, never to [host] looked up again.
 */
internal fun checkedAddress(host: String, remote: String): java.net.InetAddress? {
    val from = runCatching { java.net.InetAddress.getByName(remote) }.getOrNull() ?: return null
    val named = runCatching { java.net.InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
    return named.firstOrNull { it == from } ?: if (isThisMachine(from)) named.firstOrNull(::isThisMachine) else null
}

private fun isThisMachine(address: java.net.InetAddress) =
    address.isLoopbackAddress || runCatching { java.net.NetworkInterface.getByInetAddress(address) != null }.getOrDefault(false)

/** A breakage the kit meets by refusing to go on (exit 2), not by failing a check. */
const val CANNOT_RUN = "cannot-run"

/**
 * The ways a [FakeSource] can be broken, each against one rule of the spec, and the check ([fails], a check id or the
 * end of one) the kit fails it with. The kit's own tests break the fake each way in turn.
 */
enum class Breakage(
    val flag: String,
    val fails: String,
    val what: String,
    /** Broken in its stream sources: met by a fake of stream sources alone ([FakeSource]'s `streams`, no `library`). */
    val streams: Boolean = false,
    /** Broken in how it updates itself: met only by a run that may ask it to (`--may-update`, §9). */
    val updates: Boolean = false,
    /** Broken in a connector whose events are read (revision 6, §7): met by a fake with `events = "read"`. */
    val reads: Boolean = false,
    /** Broken in what its health says of its problems (revision 11, §8): met by a fake with `problems`. */
    val problems: Boolean = false,
    /** Broken in reading its titles again, having lost them (revision 11, §6.1): met by a fake that `lost` them. */
    val reading: Boolean = false,
) {
    HANDSHAKE_NEEDS_TOKEN("handshake-needs-token", "handshake.answers", "the handshake asks for a token"),
    HANDSHAKE_NO_REVISION("handshake-no-revision", "handshake.answers", "the handshake leaves out revision"),
    NOT_JSON_TYPE("not-json-type", "handshake.answers", "answers are sent as text/plain"),
    WRONG_CODE_ACCEPTED("wrong-code-accepted", "pairing.wrong-code", "any code pairs"),
    TOKEN_AT_CUT("token-at-cut", "pairing.wrong-code", "any code pairs, its answer's token where a quote of it is cut short"),
    UNKNOWN_SOURCE_IGNORED("unknown-source-ignored", "pairing.unknown-source", "pairing ignores keys it doesn't have"),
    PATH_MISMATCH_IGNORED("path-mismatch-ignored", "pairing.path-mismatch", "pairing ignores Couchdog's roots"),
    SHORT_TOKEN("short-token", "pairing.pairs", "its token is 16 characters"),
    LOST_ANSWER_REFUSED("lost-answer-refused", "pairing.answer-lost", "a pairing request repeated is refused"),
    CODE_REUSABLE("code-reusable", "pairing.code-used-once", "a used code pairs again"),
    LIMIT_IGNORED("limit-ignored", "titles.pages", "titles ignores limit"),
    PAGES_GO_BACK("pages-go-back", "titles.pages", "titles' next goes back"),
    PAGES_SKIP("pages-skip", "titles.pages", "titles' next skips a title"),
    LIMIT_REFUSED("limit-refused", "titles.limit", "a limit above 1000 is refused"),
    NUMERIC_IDS("numeric-ids", "titles.all", "ids' values are numbers"),
    WRONG_KIND("wrong-kind", "titles.all", "films kept by the shows source"),
    NOT_FOUND_EMPTY("not-found-empty", "title.not-found", "a title it doesn't have answers 200 {}"),
    ERRORS_AS_TEXT("errors-as-text", "title.not-found", "errors are plain text"),
    UNKNOWN_CATALOGUE_REFUSED("unknown-catalogue-refused", "titles.by-ids", "ids naming a catalogue it doesn't know are refused"),
    IDS_BY_TMDB_ONLY("ids-by-tmdb-only", "titles.by-ids", "titles are found by TMDB's id alone"),
    EPISODES_WRONG_TITLE("episodes-wrong-title", "episodes", "episodes name another title"),
    PATH_OUTSIDE_ROOTS("path-outside-roots", "paths", "a file outside its folders"),
    OFFSET_TIME("offset-time", "imports", "imports' times have an offset, not Z"),
    NO_FRACTIONS("no-fractions", "imports", "since can't have a fraction of a second"),
    BAD_TIME_ACCEPTED("bad-time-accepted", "imports.bad-time", "since that isn't a time is taken as the start"),
    SLOW_HEALTH("slow-health", "health", "health takes longer than 5 s"),
    EVENTS_OUT_OF_ORDER("events-out-of-order", "events", "events out of order"),
    READY_STATE("ready-state", "downloads.status", "a download says ready"),
    DOWNLOADS_NEED_KEY("downloads-need-key", "downloads.status", "downloads/status asks for an Idempotency-Key"),
    UNLISTED_PIECE_ANSWERS("unlisted-piece-answers", "unsupported", "pieces it doesn't list answer anyway"),
    NO_AUTH("no-auth", "auth.no-token", "calls need no token"),
    ANY_SOURCE("any-source", "auth.other-source", "a token reaches any source id"),
    UNPAIR_KEEPS_TOKEN("unpair-keeps-token", "pairing.unpair", "unpairing keeps the token"),
    UNPAIR_200("unpair-200", "pairing.unpair", "unpairing answers 200, not 204"),
    HUGE_IDS("huge-ids", "titles.all", "a title's id is past 2147483647"),
    FRACTION_IDS("fraction-ids", "titles.all", "ids are written 3.0"),
    LOWERCASE_T("lowercase-t", "imports", "imports' times have a lower case t"),
    DOT_PATH("dot-path", "paths", "a file's path steps through .."),
    NUMBERING_SKIPS("numbering-skips", "events.delivery", "its events' numbers skip one"),
    MALFORMED_EVENT("malformed-event", "events.delivery", "one of its events is an imported with no title"),
    EVENTS_TO_OTHER_SOURCE("events-to-other-source", "events.delivery", "it sends the films' events to the shows' path"),
    BATCH_TOO_BIG("batch-too-big", "events.strays", "it sends all its events in one batch, over 100"),
    WRONG_EVENTS_TOKEN("wrong-events-token", "events.strays", "it sends events with Couchdog's token for it, not the events token"),
    REACHES_ALWAYS("reaches-always", "events.unreached", "health always says reachesCouchdog: true"),
    NO_RESEND("no-resend", "events.resent", "events refused are dropped, not sent again"),
    SLOW_RESEND("slow-resend", "events.resent", "it waits too long to send again"),
    IGNORES_TAKEN("ignores-taken", "events.after-taken", "it goes on after its last batch, whatever was taken"),
    EVENTS_SENT_WRONG("events-sent-wrong", "events.caught-up", "health's eventsSent is one too many"),
    EVENTS_PAGE_TOO_BIG("events-page-too-big", "events.readable", "the events read answers more than 100 in a page"),
    IMPORT_AT_DIFFERS("import-at-differs", "events.imports-match", "an import's time in imports is a second off its event's"),
    SHOW_IMPORT_NO_EPISODES("show-import-no-episodes", "events.delivery", "a show's imported events list no episodes"),
    SINCE_EXCLUSIVE("since-exclusive", "imports.since", "imports leaves out an import at exactly since"),
    PRUNES_YOUNG("prunes-young", "events.kept", "it no longer keeps its first 50 events, written minutes ago"),
    ALL_TAKES_SPECIALS("all-takes-specials", "act.get.all", "seasons \"all\" wants the specials too"),
    ALL_TAKES_UNAIRED("all-takes-unaired", "act.get.all", "seasons \"all\" wants an announced season with nothing aired"),
    STOP_KEEPS_FUTURE("stop-keeps-future", "act.stop", "stop leaves the title following the seasons to come"),
    UNSUPPORTED_AFTER_KEY("unsupported-after-key", "actions.unsupported-first", "unsupported is answered inside the key's handling, so the same key with another body is a conflict"),
    FORBIDDEN_AFTER_KEY("forbidden-after-key", "actions.forbidden-first", "an action for an unpaired source checks the key before the token's sources"),
    FUTURE_WITHOUT_PIECE("future-without-piece", "actions.future", "the films take future though they don't list follows_future"),
    NO_TEST_EVENT("no-test-event", "events.test", "events/test answers, and writes no event"),
    KEY_NOT_REQUIRED("key-not-required", "actions.key-missing", "actions need no Idempotency-Key"),
    LONG_KEY_ACCEPTED("long-key-accepted", "actions.key-too-long", "an Idempotency-Key over 64 characters is taken"),
    UNLISTED_ACTIONS_ANSWER("unlisted-actions-answer", "actions.unsupported", "actions of pieces it doesn't list answer anyway"),
    ACTION_NOT_FOUND_SAID("action-not-found-said", "actions.not-found", "an action on something it doesn't have answers Said"),
    REPEAT_ACTS_AGAIN("repeat-acts-again", "idempotency.repeat", "the same key again acts again"),
    CONFLICT_IGNORED("conflict-ignored", "idempotency.conflict", "the same key on another call or body answers the first answer"),
    CONCURRENT_TWICE("concurrent-twice", "idempotency.concurrent", "the same key twice at once acts twice"),
    GET_CLAIMS_AGAIN("get-claims-again", "act.get.again", "get claims what it already wanted"),
    STOP_KEEPS_WANTED("stop-keeps-wanted", "act.stop", "stop leaves the title wanted"),
    DELETE_KEEPS("delete-keeps", "act.delete", "a deleted title is still listed"),
    DELETE_KEEPS_DOWNLOAD("delete-keeps-download", "act.delete.downloads", "a deleted title's download keeps downloading"),
    GET_WRONG_TITLE("get-wrong-title", CANNOT_RUN, "get answers with a title it already kept, not the one asked for"),
    TEST_EVENT_NO_SAID("test-event-no-said", "events.test", "events/test answers 204 with no Said"),
    EMPTY_ROOTS("empty-roots", "pairing.pairs", "its library sources answer pairing with no folders"),
    STREAM_SPEED_LATER("stream-speed-later", "handshake.streams", "its stream sources' speed is later", streams = true),
    STREAM_WANTED("stream-wanted", "streams.not-wanted", "a stream source's film is wanted", streams = true),
    STREAM_GET_ANSWERS("stream-get-answers", "streams.no-library", "a stream source's get answers as a library's does (not_found), not unsupported", streams = true),
    STREAM_VERSION_DIFFERS("stream-version-differs", "streams.film", "a film's play has another version than the film", streams = true),
    STREAM_URL_DEAD("stream-url-dead", "streams.film", "a play's URL answers 404", streams = true),
    STREAM_ROOTS("stream-roots", "pairing.pairs", "a stream source answers pairing with a folder", streams = true),
    STREAM_REVISION_1("stream-revision-1", "handshake.streams", "it has stream sources and says revision 1", streams = true),
    STREAM_LIBRARY_PIECE("stream-library-piece", "handshake.streams", "a stream source lists downloads", streams = true),
    FILM_WITHOUT_PLAYABLE_PLAYS("film-without-playable-plays", "streams.film.none", "a film without a playable answers a Play", streams = true),
    EPISODE_VERSION_DIFFERS("episode-version-differs", "streams.episode", "an episode's play has another version than the episode", streams = true),
    SEASON_FILES_MISCOUNTED("season-files-miscounted", "streams.episodes", "a season's files counts an episode that isn't playable", streams = true),
    EPISODE_WANTED("episode-wanted", "streams.episodes", "a stream source's episode is wanted", streams = true),
    HLS_NOT_PLAYLIST("hls-not-playlist", "streams.film", "an HLS play's URL answers without #EXTM3U", streams = true),
    DASH_NOT_MANIFEST("dash-not-manifest", "streams.film", "a DASH play's URL answers without <MPD", streams = true),
    FILE_IGNORES_RANGE("file-ignores-range", "streams.film", "a file play answers a range with the whole file, 200", streams = true),
    SHORT_EXPIRY("short-expiry", "streams.film", "a play's expiresIn is 599", streams = true),
    FORBIDDEN_HEADER("forbidden-header", "streams.film", "a play's headers name Connection", streams = true),
    EPISODES_NOT_PLAYABLE("episodes-not-playable", "streams.episode", "a show's seasons count playable episodes, and none has a playable", streams = true),
    NON_OWN_HTTP("non-own-http", "streams.film", "a play's URL is plain http on another address than the connector's", streams = true),
    CREDIT_DIFFERS("credit-differs", "streams.film", "a film's credit in its play differs from its listing's", streams = true),
    CREDIT_ONLY_IN_PLAY("credit-only-in-play", "streams.film", "at revision 3, its films' credit and licence are in their plays and not their listings", streams = true),
    UPDATE_REVISION_3("update-revision-3", "handshake.update", "its handshake says update, and revision 3"),
    HANDSHAKE_NO_PAIRING("handshake-no-pairing", "handshake.answers", "at revision 5, its handshake doesn't say where its pairing page is"),
    PAIRING_REVISION_4("pairing-revision-4", "handshake.pairing", "its handshake says where its pairing page is, and revision 4"),
    PAGE_NOT_THERE("page-not-there", "pairing.page", "its handshake names /pair, and its page is at /"),
    PAGE_WITHOUT_CODE("page-without-code", "pairing.page", "its page says the code is in its log, and doesn't show it"),
    PAGE_FORBIDDEN("page-forbidden", "pairing.page", "its page answers 403, as a page shown only on its own machine would"),
    PAGE_CODE_IN_SCRIPT("page-code-in-script", "pairing.page", "its page holds the code only in a script that draws it"),
    EVENTS_TO_ANY_HOST("events-to-any-host", "pairing.events-host", "pairing takes a Couchdog address on any host"),
    UPDATE_GET_NO_TOKEN("update-get-no-token", "update.no-token", "GET /couchdog/v1/update answers without a token"),
    UPDATE_INVALID("update-invalid", "update.get", "its Update has no version"),
    UPDATE_BEHIND_WITHOUT_LATEST("update-behind-without-latest", "update.consistent", "its Update says behind, with no latest"),
    UPDATE_SLOW_POST("update-slow-post", "update.post", "POST /couchdog/v1/update takes longer than 30 s", updates = true),
    UPDATE_409_BEHIND_NOTHING("update-409-behind-nothing", "update.post", "asked to update while behind, it answers 409 with no download, blocked or problem", updates = true),
    UPDATE_POST_200("update-post-200", "update.post", "asked to update, it answers 200", updates = true),
    UPDATE_RESTARTS_ON_409("update-restarts-on-409", "update.download", "having answered 409, it restarts into its update as soon as it has it", updates = true),
    UPDATE_NEVER_BACK("update-never-back", "update.back", "it answers 202, restarts, and never comes back", updates = true),
    GONE_WITHOUT_FROM("gone-without-from", "events.delivery", "its events answered gone, with no from"),
    EVENTS_REVISION_5("events-revision-5", "handshake.events", "it says its events are read, and that it's written to revision 5", reads = true),
    READ_SENDS("read-sends", "events.not-sent", "it says its events are read, and sends them too", reads = true),
    READ_UNREACHED("read-unreached", "events.health", "its events read, its health says reachesCouchdog: false", reads = true),
    READ_SKIPS_TESTS("read-skips-tests", "events.read", "its events read, events/test writes no event", reads = true),
    CODE_FOR_ANY_BODY("code-for-any-body", "pairing.code-on-request", "it gives a code on request whatever the Content-Type, as a page on another site could send it", reads = true),
    CORS_ON_CODE("cors-on-code", "pairing.code-on-request", "it answers CORS on the code route, as a proxy adding it site-wide would", reads = true),
    ON_REQUEST_REVISION_7("on-request-revision-7", "handshake.on-request", "it says it gives a code on request, and revision 7", reads = true),
    PROGRESS_ECHOES_ITEMS("progress-echoes-items", "downloads.progress", "downloads/progress answers the queue items it was sent, one gone from its queue too"),
    ITEM_TWICE("item-twice", "downloads.items", "a status names the same queue item twice"),
    ITEMS_REVISION_6("items-revision-6", "downloads.items", "its statuses list queue items, and it says revision 6"),
    SLOW_LOOKUP("slow-lookup", "lookup", "lookup takes longer than 10 s"),
    LOOKUP_DATES_REVISION_9("lookup-dates-revision-9", "lookup", "what lookup finds says when it came out, and it says revision 9"),
    LOOKUP_DATE_OF_THE_OTHER("lookup-date-of-the-other", "lookup", "a film lookup finds has firstAired, and a show released: each the other's date"),
    PROBLEMS_REVISION_10("problems-revision-10", "health.problems", "its health has problems, and it says revision 10", problems = true),
    PROBLEM_NOT_SAID("problem-not-said", "health.problems", "a problem of its health's isn't in said", problems = true),
    SAID_NOT_A_PROBLEM("said-not-a-problem", "health.problems", "its health's said has a line none of its problems says", problems = true),
    PROBLEM_TWICE("problem-twice", "health.problems", "its health has the same problem's id twice", problems = true),
    PROBLEMS_FINE("problems-fine", "health.problems", "its health is fine, with problems", problems = true),
    PROBLEM_PAGE_GONE("problem-page-gone", "health.problems", "a problem's page isn't there", problems = true),
    PROBLEM_WITH_ADDRESS("problem-with-address", "health.problems", "a problem's words have a web address", problems = true),
    SHARED_PROBLEM_DIFFERS("shared-problem-differs", "health.shared-problems", "two of its sources have one problem's id, in other words", problems = true),
    SHARED_PROBLEM_RETRYING("shared-problem-retrying", "health.shared-problems", "two of its sources have one problem's id, retrying in one of them alone", problems = true),
    FOLDERS_REVISION_10("folders-revision-10", "health.folders", "its health has folders, and it says revision 10"),
    FOLDERS_OTHER_KIND("folders-other-kind", "health.folders", "its health says its folders are the other kind's"),
    FOLDERS_WITHOUT_ROOT("folders-without-root", "health.folders", "its health's folders leave out the one it paired with"),
    FOLDERS_ABOVE_ROOT("folders-above-root", "health.folders", "its health names the folder that holds the one it paired with, and not that one"),
    UNMAPPED_WITHOUT_CHANGE("unmapped-without-change", "health.folders", "its health has a folder it couldn't map, and doesn't say where to change it"),
    SKIP_HOLDS_TITLES("skip-holds-titles", "health.folders", "it says to skip a folder that holds its titles'"),
    FIRST_FOLDER_ONLY("first-folder-only", "pairing.folders", "refusing folders Couchdog doesn't have, it names only the first"),
    FOLDERS_NOT_SAID("folders-not-said", "pairing.folders", "refusing folders Couchdog doesn't have, its words name none"),
    NAMES_FOLDERS_HAD("names-folders-had", "pairing.folders-had", "refusing folders Couchdog doesn't have, it names the ones it has too"),
    FOLDERS_BEFORE_CODE("folders-before-code", "pairing.folders-after-code", "it names its folders to a request with a wrong code"),
    NO_FOLDERS_CALL("no-folders-call", "folders.call", "its health has folders, and it doesn't take POST /couchdog/v1/folders"),
    FOLDERS_CALL_IGNORED("folders-call-ignored", "folders.call", "told Couchdog's folders, it answers the ones it paired with whatever they are"),
    READING_PAST_TOTAL("reading-past-total", "health.reading", "its first read has looked at more than there are", reading = true),
    LOST_NOT_SAID("lost-not-said", "titles.all", "having lost its titles, its list is not_ready, and its health says nothing of reading them again", reading = true),
    LOST_NOT_FOUND("lost-not-found", "title.not-found", "having lost its titles, one it hasn't read again is not_found", reading = true),
}

/**
 * A connector with two library sources, `shows` and `films` (unless not [library]), and with [streams] two stream
 * sources (spec §6.7), `stream-films` and `stream-shows`, that keeps to the spec (unless [breakages] says otherwise):
 * the kit's tests run against it, and `couchdog-conformance fake-source` serves it so a connector's author can see a
 * run pass, or fail in one way. Its titles are made up; it keeps everything in memory, and serves its streams itself.
 */
class FakeSource(
    private val breakages: Set<Breakage> = emptySet(),
    private val slow: Duration = 90.seconds,
    /** Whether it has stream sources (revision 2), and whether it has its library sources. */
    private val streams: Boolean = false,
    private val library: Boolean = true,
    /** The spec's revision it says it's written to: a later one than the kit knows is the kit's to say it can't judge. */
    private val revision: Int = 11,
    /** Headers its plays carry beside the one their URLs need (a `Referer`, an API version). */
    private val playHeaders: Map<String, String> = emptyMap(),
    /** Whether its streamed shows have anything to play yet: without, every season's files is 0, which is honest (§6.7). */
    private val showsPlayable: Boolean = true,
    /** How soon it sends its events again after a failed delivery (spec §7: within a minute). */
    private val retry: Duration = 5.seconds,
    /**
     * How many of the shows' first events it no longer keeps by the time it delivers (as after Couchdog was away more
     * than 7 days): it sends from the earliest it keeps, and answers `gone` for the rest (spec §7). Not a breakage.
     */
    private val pruned: Int = 0,
    /** How long ago by its clock its first events were written (the shows' busy spell): past 7 days, pruning them is right. */
    private val eventsAge: Duration = Duration.ZERO,
    /** Its health says it needs setting up (revision 2): it works, and needs an account from the household. Not a breakage. */
    private val needsSetup: Boolean = false,
    /** What its handshake says about its own updates (revision 4, §9): `updates_itself`, `reports`, or null for nothing. */
    private val update: String? = "updates_itself",
    /** Whether it's a release behind: without, it's up to date, and asked to update has nothing to do. */
    private val behind: Boolean = true,
    /** How long getting its update takes, once asked, and how long it's away restarting into it. */
    private val updateTakes: Duration = 10.seconds,
    private val restartTakes: Duration = 3.seconds,
    /** Its download starts again halfway, its done going back: allowed (§9). Not a breakage. */
    private val downloadStartsAgain: Boolean = false,
    /**
     * Once it has its update, it can't read its releases: asked to switch, it answers `409` with its download
     * `waiting` and a `retryAt`, for good (§9). Not a breakage: the kit asks until `--update-wait`, then skips.
     */
    private val cannotReadReleases: Boolean = false,
    /**
     * Its pairing page is behind a sign-in of its own (§5), asked for by a redirect (`"redirect"`) or a `401`
     * (`"401"`): the kit can't see into it. Not a breakage.
     */
    private val pageSignIn: String? = null,
    /** Its pairing page is on a port of its own, plain HTTP, as Relayarr's is beside its HTTPS protocol. Not a breakage. */
    private val pageOwnPort: Boolean = false,
    /** How its events are delivered (revision 6, §7): `send`, `read`, or null to say nothing (sent). */
    private val events: String? = null,
    /** Its page gives each visitor a code of their own (§5, revision 6), as a connector whose events are read may. */
    private val eachVisitor: Boolean = false,
    /** Its `downloads/progress` leaves its statuses' queue items out, as it may (§6.3). Not a breakage. */
    private val progressWithoutItems: Boolean = false,
    /** Its health has problems (revision 11, §8): a low disk both its library sources share, and one it's retrying. Not a breakage. */
    private val problems: Boolean = false,
    /** It's reading its titles for the first time (revision 11, §8), and finds one of them once it has been asked for the list. Not a breakage. */
    private val reading: Boolean = false,
    /** It lost its titles and is reading them again (§6.1), so it has none to list. Not a breakage. */
    private val lost: Boolean = false,
    /** A folder of its own that it couldn't map into Couchdog's space, in its health and its refusals (revision 11, §5). Not a breakage. */
    private val unmapped: String? = null,
    /** Where its problems are put right (§8). */
    private val fixPage: String = "/fix",
    /** Where that page sends whoever opens it, when it does: its sign-in, on a site of its own. Not a breakage. */
    private val fixRedirect: String? = null,
) {
    private fun broken(b: Breakage) = b in breakages

    /** The sources whose titles have been listed once ([reading]). */
    private val listed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Its events are read by Couchdog: it sends none, and takes a pairing from any address (§5, §7). */
    private val read get() = events == "read"

    /** The codes its page gave visitors, each with when it was made (§5, revision 6). */
    private val visitorCodes = mutableMapOf<String, Instant>()

    /** A code of its own for a visitor to its page, as a visit makes one: what a test pairs with. */
    fun visit(): String = synchronized(lock) { newCode().also { visitorCodes[it] = Instant.now() } }

    private val instance = UUID.randomUUID().toString()
    private val random = SecureRandom()
    private val lock = Any()

    /** The code it shows now (§5). */
    @Volatile var code: String = newCode()
        private set
    private var codeMadeAt = Instant.now()
    private var wrongCodes = 0
    private val wrongCodeTimes = ArrayDeque<Instant>()

    /** Told each new code, as the connector's log would show it. */
    var onNewCode: (String) -> Unit = {}

    /** A used code's request and answer, for the same request again (an answer that was lost). */
    private class Used(val code: String, val instance: String, val at: Instant, val request: JsonObject, val answer: JsonObject)
    private var used: Used? = null

    /** Every token it has answered a pairing with: the kit's tests check none is ever shown. */
    val issued = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** How many pairings it keeps: the kit's tests check the kit leaves none. */
    val pairingCount: Int get() = synchronized(lock) { pairings.size }


    /** One source's stream in a pairing: its events (`seq` is the place in [log], from 1), and how far Couchdog took them. */
    private class Stream(val id: String, val sourceId: String) {
        val log = mutableListOf<JsonObject>()
        /** The last number written, kept when the log is pruned to nothing. */
        var last = 0L
        var taken = 0L
        var reaches = true
        var stopped = false
        var failedAt: Instant? = null
    }

    private class Pairing(
        val instance: String,
        val token: String,
        val sources: Map<String, String>,
        val streams: Map<String, Stream>,
        val couchdog: String,
        val certificate: String?,
        val eventsToken: String,
    )
    private val pairings = mutableListOf<Pairing>()
    private var streamCount = 0

    /** Titles `get` added from its catalogue, by source. */
    private val added = mutableMapOf<String, MutableList<JsonObject>>()

    /** Titles and seasons stopped (`shows/3`, `shows/3/1`), and titles deleted, by actions. */
    private val unwanted = mutableSetOf<String>()

    /** Titles following the seasons to come (`future`, revision 2), until a stop of the whole title. */
    private val following = mutableSetOf<String>()

    /** Queue items paused one by one, and whether the whole downloader is (§6.3). */
    private val pausedItems = mutableSetOf<Int>()
    private var allPaused = false
    private val deleted = mutableSetOf<String>()

    /** Whether any action changed anything: the kit's tests check that, without --may-act, none did. */
    val changed: Boolean get() = synchronized(lock) { unwanted.isNotEmpty() || deleted.isNotEmpty() || added.values.any { it.isNotEmpty() } }

    /** A source's titles as they are now, after the actions taken on them. */
    private inner class Source(
        val key: String,
        val kind: String,
        val name: String,
        val pieces: List<String>,
        /** Its folder: none for a stream source (§5). */
        val root: String?,
        private val base: List<JsonObject>,
        val gives: String = "library_file",
    ) {
        val stream get() = gives == "stream"

        val titles: List<JsonObject>
            get() = synchronized(lock) {
                (base + added[key].orEmpty()).filter { "$key/${it.id}" !in deleted || broken(Breakage.DELETE_KEEPS) }.map(::now)
            }

        /** Whether a call got the title (it wasn't one of its own): a film got is downloading until it's deleted. */
        fun wasGot(id: Int) = synchronized(lock) { added[key].orEmpty().any { it.id == id } }

        /** Whether the title was deleted: its downloads read `gone` from revision 9 (§6.2), and keep going when broken. */
        fun wasDeleted(id: Int) = synchronized(lock) { "$key/$id" in deleted }

        fun episodes(show: JsonObject) = if (stream) Data.streamEpisodes(show, broken(Breakage.EPISODE_WANTED), playable = showsPlayable && !broken(Breakage.EPISODES_NOT_PLAYABLE), credits = revision >= 3) else Data.episodes(show)

        private fun now(t: JsonObject): JsonObject {
            // A stream source's titles are never wanted (§6.7): get and stop don't reach them.
            if (stream) return t
            val seasons = t["seasons"]?.jsonArray?.map { s ->
                val n = s.jsonObject.getValue("number").jsonPrimitive.int
                JsonObject(s.jsonObject + ("wanted" to JsonPrimitive("$key/${t.id}/$n" !in unwanted)))
            }
            val wanted = "$key/${t.id}" !in unwanted
            val future = if ("follows_future" in pieces) mapOf("future" to JsonPrimitive("$key/${t.id}" in following)) else emptyMap()
            return JsonObject(t + ("wanted" to JsonPrimitive(wanted)) + (seasons?.let { mapOf("seasons" to JsonArray(it)) } ?: emptyMap()) + future)
        }
    }

    private val sources: Map<String, Source> = buildList {
        if (library) {
            add(Source(
                "shows", "show", "Shows", listOf("downloads", "follows_tvdb", "chooses_episodes", "searches_again", "renames", "follows_future", "fixes_stuck", "controls_downloads"), "/data/tv",
                Data.shows(broken(Breakage.WRONG_KIND)),
            ))
            add(Source("films", "movie", "Films", listOf("downloads", "deletes", "changes_quality", "finds_titles"), "/data/movies", Data.films()))
        }
        if (streams) {
            val filmPieces = listOf("reads_ahead") + if (broken(Breakage.STREAM_LIBRARY_PIECE)) listOf("downloads") else emptyList()
            val root = if (broken(Breakage.STREAM_ROOTS)) "/data/streams" else null
            add(Source("stream-films", "movie", "Streamed films", filmPieces, root, Data.streamFilms(broken(Breakage.STREAM_WANTED), credits = revision >= 3 && !broken(Breakage.CREDIT_ONLY_IN_PLAY)), "stream"))
            add(Source("stream-shows", "show", "Streamed shows", listOf("reads_ahead", "finds_titles"), root, Data.streamShows(broken(Breakage.SEASON_FILES_MISCOUNTED), showsPlayable), "stream"))
        }
    }.associateBy { it.key }

    /** Sent with every request for a stream's URL, and needed by them: the kit must send a stream's headers (§6.7). */
    private val mediaSecret = newToken()

    /** `http` or `https`, as it's served: its streams' URLs are on its own address. */
    @Volatile private var scheme = "http"

    class Started(val address: String, val check: String?, val certificate: X509Certificate?, private val stopping: () -> Unit) {
        fun stop() = stopping()
    }

    /** Where it's served, kept so a restart (§9) comes back at the same address with the same certificate. */
    private var host = "127.0.0.1"
    private var port = 0
    private var keys: KeyStore? = null
    /** The port of its pairing page's own server, with [pageOwnPort]. */
    @Volatile private var pagePort: Int? = null
    private val serving = Any()
    private var server: EmbeddedServer<*, *>? = null

    /** Serves it on [port] (0: any free one), over HTTPS with a certificate of its own when [https]. */
    fun start(port: Int = 0, https: Boolean = false, host: String = "127.0.0.1"): Started {
        keys = if (https) buildKeyStore { certificate("fake") { password = PASSWORD; domains = listOf("localhost") } } else null
        this.host = host
        this.port = port
        val bound = serve()
        this.port = bound
        val shownHost = if (host == "0.0.0.0") "localhost" else host
        val check = keys?.let { certificateCheck((it.getCertificate("fake") as X509Certificate).encoded) }
        scheme = if (https) "https" else "http"
        // Its pairing page on a port of its own, plain HTTP, at the same host.
        val pageServer = if (pageOwnPort) {
            embeddedServer(Netty, configure = { connector { this.port = 0; this.host = this@FakeSource.host } }) {
                routing { get("/") { showPage(call) }; get("/fix") { showFix(call) } }
            }.also { it.start(wait = false) }
        } else {
            null
        }
        pagePort = pageServer?.let { runBlocking { it.engine.resolvedConnectors().first().port } }
        return Started("${if (https) "https" else "http"}://$shownHost:$bound", check, keys?.getCertificate("fake") as X509Certificate?) {
            synchronized(serving) {
                closed = true
                server?.stop(0, 0)
                server = null
            }
            pageServer?.stop(0, 0)
        }
    }

    /** Starts its server at [host] and [port], and says the port it's bound to. */
    private fun serve(): Int = synchronized(serving) {
        val keys = keys
        val started = embeddedServer(Netty, configure = {
            if (keys == null) {
                connector { this.port = this@FakeSource.port; this.host = this@FakeSource.host }
            } else {
                sslConnector(keys, "fake", { PASSWORD.toCharArray() }, { PASSWORD.toCharArray() }) { this.port = this@FakeSource.port; this.host = this@FakeSource.host }
            }
        }) { routing { routes(); media() } }
        started.start(wait = false)
        server = started
        runBlocking { started.engine.resolvedConnectors().first().port }
    }

    /**
     * Restarts into [release] after [after], as a connector switching to its update does (§9): its server stops, and
     * after [restartTakes] serves again, the same instance with its pairings, now running [release]. Broken to, it
     * never comes back.
     */
    private fun restart(release: Release, after: Duration) {
        Thread({
            Thread.sleep(after.inWholeMilliseconds)
            synchronized(serving) {
                if (closed) return@Thread
                server?.stop(0, 0)
                server = null
            }
            synchronized(lock) {
                running = release
                downloadFrom = null
            }
            if (broken(Breakage.UPDATE_NEVER_BACK)) return@Thread
            Thread.sleep(restartTakes.inWholeMilliseconds)
            if (!closed) serve()
        }, "fake-source-restart").apply { isDaemon = true; start() }
    }

    private fun io.ktor.server.routing.Routing.routes() {
        get("/couchdog/source") {
            if (broken(Breakage.HANDSHAKE_NEEDS_TOKEN) && call.request.header("Authorization") == null) return@get call.error(401, "unauthorized")
            call.json(handshake())
        }
        post("/couchdog/pair") { pair(call) }
        // A code on request (§5, revision 8): only to a request of JSON, which no page on another site sends unasked.
        if (broken(Breakage.CORS_ON_CODE)) options("/couchdog/pair/code") {
            call.response.header("Access-Control-Allow-Origin", "*")
            call.response.header("Access-Control-Allow-Methods", "POST")
            call.response.header("Access-Control-Allow-Headers", "content-type")
            call.respond(HttpStatusCode.NoContent)
        }
        post("/couchdog/pair/code") {
            if (!eachVisitor) return@post call.error(404, "not_found")
            if (broken(Breakage.CORS_ON_CODE)) call.response.header("Access-Control-Allow-Origin", "*")
            val json = call.request.header("Content-Type")?.startsWith("application/json") == true
            if (!json && !broken(Breakage.CODE_FOR_ANY_BODY)) return@post call.error(400, "bad_request", "Ask with a body of JSON")
            // The body read as a real connector reads it: broken, whatever its type.
            val asked = runCatching { Json.parseToJsonElement(call.receiveText()) as? JsonObject }.getOrNull()
            val revision = (asked?.get("revision") as? JsonPrimitive)?.content?.toIntOrNull()
            if (revision == null || revision < 8) return@post call.error(400, "bad_request", "Ask with Couchdog's revision, 8 or later")
            val code = visit()
            call.json(buildJsonObject { put("code", code); put("until", Instant.now().plusSeconds(CODE_LIFE.inWholeSeconds).truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString()) })
        }
        // Its pairing page (§5), the code shown to whoever reaches it: in the kit's tests, only ever from this machine.
        get("/") { showPage(call) }
        // Where its problems' and folders' pages are (§8): a page that changes nothing by being opened.
        get("/fix") { showFix(call) }
        get("/couchdog/v1/update") {
            if (update == null || !paired(call) && !broken(Breakage.UPDATE_GET_NO_TOKEN)) return@get call.error(if (update == null) 404 else 401, if (update == null) "not_found" else "unauthorized")
            call.json(updateNow())
        }
        post("/couchdog/v1/update") { askedToUpdate(call) }
        // Couchdog's folders as they are now (§5, revision 11): its sources' among them.
        post("/couchdog/v1/folders") {
            if (says < 11 || broken(Breakage.NO_FOLDERS_CALL)) return@post call.error(404, "not_found")
            val token = call.bearer()
            val pairing = synchronized(lock) { pairings.firstOrNull { it.token == token } } ?: return@post call.error(401, "unauthorized")
            val text = call.receiveText()
            val wrong = runCatching { Schemas.problems(text, "calls.json#/\$defs/FoldersRequest") }.getOrElse { listOf("not JSON") }
            if (wrong.isNotEmpty()) return@post call.error(400, "bad_request", wrong.joinToString("; "))
            val roots = Json.parseToJsonElement(text).jsonObject.getValue("space").jsonObject.getValue("roots").jsonArray.map { it.jsonPrimitive.content }
            call.json(buildJsonObject {
                putJsonArray("sources") {
                    for (key in pairing.sources.values) add(buildJsonObject {
                        put("key", key)
                        putJsonArray("roots") {
                            sources.getValue(key).root?.takeIf { insideRoots(it, roots) || broken(Breakage.FOLDERS_CALL_IGNORED) }?.let { add(JsonPrimitive(it)) }
                        }
                    })
                }
            })
        }
        delete("/couchdog/pair") {
            val token = call.bearer()
            val removed = synchronized(lock) {
                val p = pairings.firstOrNull { it.token == token }
                if (p != null && !broken(Breakage.UNPAIR_KEEPS_TOKEN)) pairings.remove(p)
                p != null
            }
            when {
                !removed -> call.error(401, "unauthorized")
                broken(Breakage.UNPAIR_200) -> call.json(buildJsonObject { put("said", "Unpaired") })
                else -> call.respond(HttpStatusCode.NoContent)
            }
        }
        route("/couchdog/v1/sources/{sourceId}") {
            get("titles") { withSource(call) { s -> titles(call, s) } }
            get("titles/{id}") { withSource(call) { s -> title(call, s)?.let { call.json(it) } } }
            get("titles/{id}/episodes") {
                withSource(call) { s ->
                    val t = title(call, s) ?: return@withSource
                    val episodes = s.episodes(t).map { e ->
                        if (broken(Breakage.EPISODES_WRONG_TITLE)) JsonObject(e + ("title" to JsonPrimitive(t.id + 1))) else e
                    }
                    call.json(buildJsonObject { put("episodes", JsonArray(episodes)) })
                }
            }
            get("episodes/{id}/show") {
                withSource(call) { s ->
                    val id = call.parameters["id"]?.toIntOrNull()
                    val show = s.titles.firstOrNull { t -> s.episodes(t).any { it.id == id } }
                    if (lost) call.error(503, "not_ready", NOT_YET) else if (show == null) call.error(404, "not_found") else call.json(buildJsonObject { put("title", show.id) })
                }
            }
            get("titles/{id}/files") {
                piece(call, LIBRARY) { s ->
                    val t = title(call, s) ?: return@piece
                    val files = Data.files(t).toMutableList()
                    if (broken(Breakage.PATH_OUTSIDE_ROOTS)) files += buildJsonObject { put("id", 999); put("path", "/data/elsewhere/x.mkv"); put("sizeBytes", 1) }
                    if (broken(Breakage.DOT_PATH)) files += buildJsonObject { put("id", 998); put("path", "${s.root}/../elsewhere/x.mkv"); put("sizeBytes", 1) }
                    call.json(buildJsonObject { put("files", JsonArray(files)) })
                }
            }
            get("disk") {
                piece(call, LIBRARY) { s ->
                    // The films can't say: a 404, as the spec allows.
                    if (s.key == "films") call.error(404, "not_found", "Can't tell how much space is left")
                    else call.json(buildJsonObject { put("freeBytes", 500_000_000_000); put("totalBytes", 2_000_000_000_000) })
                }
            }
            get("imports") {
                withStream(call) { s, stream -> if (supports(s, LIBRARY)) imports(call, s, stream) else call.error(501, "unsupported", "${s.name} brings nothing into the library") }
            }
            get("upcoming") {
                withSource(call) { s ->
                    val from = time(call.parameters["from"]) ?: return@withSource call.error(400, "bad_request", "from isn't a time")
                    val to = time(call.parameters["to"]) ?: return@withSource call.error(400, "bad_request", "to isn't a time")
                    // A stream source expects nothing here: it lists what it adds as it adds it (§6.1).
                    val upcoming = (if (s.stream) emptyList() else Data.upcoming(s.titles)).filter { val at = Instant.parse(it.string("at")); !at.isBefore(from) && !at.isAfter(to) }
                    call.json(buildJsonObject { put("upcoming", JsonArray(upcoming)) })
                }
            }
            get("health") {
                withStream(call) { s, stream ->
                    if (broken(Breakage.SLOW_HEALTH)) delay(slow)
                    // Its events read, no delivery of its can fail (§8).
                    val reaches = if (read) !broken(Breakage.READ_UNREACHED) else synchronized(lock) { stream.reaches }
                    call.json(buildJsonObject {
                        val wrong = if (problems) problemsOf(s) else emptyList()
                        put("state", if (needsSetup) "needs_setup" else if (wrong.isEmpty() || broken(Breakage.PROBLEMS_FINE)) "fine" else "problems")
                        val said = wrong.map { it.string("said")!! }.distinct().drop(if (broken(Breakage.PROBLEM_NOT_SAID)) 1 else 0) +
                            listOfNotNull("Something else.".takeIf { broken(Breakage.SAID_NOT_A_PROBLEM) }, NEEDS_ACCOUNT.takeIf { needsSetup && wrong.isEmpty() })
                        if (said.isNotEmpty()) put("said", JsonArray(said.map(::JsonPrimitive)))
                        // Its problems, folders and first read are revision 11's (§8).
                        if (wrong.isNotEmpty() && (says >= 11 || broken(Breakage.PROBLEMS_REVISION_10))) put("problems", JsonArray(wrong))
                        if (!s.stream && (says >= 11 || broken(Breakage.FOLDERS_REVISION_10))) put("folders", foldersInUse(s))
                        if (says >= 11 && (reading || lost) && !broken(Breakage.LOST_NOT_SAID)) putJsonObject("reading") {
                            put("done", if (broken(Breakage.READING_PAST_TOTAL)) 5001 else 1200)
                            put("total", 5000)
                        }
                        put("reachesCouchdog", reaches || broken(Breakage.REACHES_ALWAYS))
                        putJsonObject("eventsSent") { put(stream.id, lastSeq(stream) + if (broken(Breakage.EVENTS_SENT_WRONG)) 1 else 0) }
                    })
                }
            }
            post("events/test") {
                action(call, null) { _, stream, _ ->
                    // Long enough that the same key sent twice at once finds the first still running.
                    delay(TEST_EVENT_TAKES_MS)
                    if (!broken(Breakage.NO_TEST_EVENT) && !broken(Breakage.READ_SKIPS_TESTS)) write(stream, buildJsonObject { put("at", Instant.now().toString()); put("type", "test") })
                    if (broken(Breakage.TEST_EVENT_NO_SAID)) Reply(204, null) else said("Test event sent")
                }
            }
            post("get") { action(call, if (broken(Breakage.STREAM_GET_ANSWERS)) null else LIBRARY) { s, _, body -> get(s, body) } }
            post("follow") { action(call, "follows_tvdb") { s, _, body -> get(s, body) } }
            post("stop") {
                action(call, LIBRARY) { s, _, body ->
                    val t = byIds(s, body) ?: return@action notFound()
                    val season = (body["season"] as? JsonPrimitive)?.content?.toIntOrNull()
                    if (!broken(Breakage.STOP_KEEPS_WANTED)) synchronized(lock) { unwanted += if (season == null) "${s.key}/${t.id}" else "${s.key}/${t.id}/$season" }
                    // The whole title: future ends too (§6.1).
                    if (season == null && !broken(Breakage.STOP_KEEPS_FUTURE)) synchronized(lock) { following -= "${s.key}/${t.id}" }
                    said("Stopped ${t.name}")
                }
            }
            post("titles/{id}/replace") { onTitle(call, "replaces_copies") { t -> said("Replacing ${t.name}") } }
            post("titles/{id}/search") { onTitle(call, "searches_again") { t -> said("Searching for ${t.name}") } }
            post("titles/{id}/rename") { onTitle(call, "renames") { t -> said("Nothing to rename in ${t.name}") } }
            post("titles/{id}/quality") {
                action(call, "changes_quality") { s, _, body ->
                    val t = titleIn(s, call) ?: return@action notFound()
                    if ((body["quality"] as? JsonPrimitive)?.content != "HD-1080p") return@action Reply(400, errorBody("bad_request", "No such quality"))
                    said("${t.name} kept in HD-1080p")
                }
            }
            delete("titles/{id}") {
                action(call, "deletes") { s, _, _ ->
                    val t = titleIn(s, call) ?: return@action notFound()
                    synchronized(lock) { deleted += "${s.key}/${t.id}" }
                    said("Deleted ${t.name}: in the recycle bin for 7 days")
                }
            }
            delete("titles/{id}/seasons/{n}") { onSeason(call, "deletes") { t, n -> said("Deleted season $n of ${t.name}") } }
            post("titles/{id}/delete-files") {
                action(call, "deletes") { s, _, body ->
                    val t = titleIn(s, call) ?: return@action notFound()
                    val have = Data.files(t).map { it.id }.toSet()
                    val asked = body["episodeFiles"]?.jsonArray?.map { it.jsonPrimitive.int }.orEmpty()
                    if (asked.isEmpty() || !have.containsAll(asked)) notFound() else said("Deleted ${asked.size} files")
                }
            }
            post("titles/{id}/seasons/{n}/choose") {
                onSeason(call, "chooses_episodes") { t, n ->
                    // Choosing a season (un)wants it; on a fake, that's all it does.
                    said("Season $n of ${t.name} chosen")
                }
            }
            post("episodes/choose") {
                action(call, "chooses_episodes") { s, _, body ->
                    val have = s.titles.flatMap { s.episodes(it) }.map { it.id }.toSet()
                    val asked = body["episodes"]?.jsonArray?.map { it.jsonPrimitive.int }.orEmpty()
                    if (asked.isEmpty() || !have.containsAll(asked)) notFound() else said("${asked.size} episodes chosen")
                }
            }
            post("queue/{item}/fix") {
                val item = call.parameters["item"]?.toIntOrNull()
                action(call, "fixes_stuck") { s, _, _ -> if (item == null || item !in queued(s)) notFound() else said("Item $item fixed") }
            }
            post("downloads/control") {
                action(call, "controls_downloads") { s, _, body ->
                    val pause = body["action"]?.jsonPrimitive?.content == "pause"
                    val item = body["item"]?.jsonPrimitive?.int
                    when {
                        item == null -> { synchronized(lock) { allPaused = pause }; said(if (pause) "Downloads paused" else "Downloads resumed") }
                        item !in queued(s) -> notFound()
                        else -> { synchronized(lock) { if (pause) pausedItems += item else pausedItems -= item }; said(if (pause) "Item $item paused" else "Item $item resumed") }
                    }
                }
            }
            get("titles/{id}/play") {
                piece(call, STREAMS) { s ->
                    title(call, s)?.let { t ->
                        val playable = t["playable"] ?: if (broken(Breakage.FILM_WITHOUT_PLAYABLE_PLAYS)) buildJsonObject { put("version", "${t.id}-a") } else null
                        play(call, t.id, playable, film = true)
                    }
                }
            }
            get("episodes/{id}/play") {
                piece(call, STREAMS) { s ->
                    val id = call.parameters["id"]?.toIntOrNull()
                    val episode = s.titles.flatMap { s.episodes(it) }.firstOrNull { it.id == id }
                    if (episode == null) call.error(404, "not_found", "No such episode") else play(call, episode.id, episode["playable"], film = false)
                }
            }
            get("events") {
                withStream(call) { _, stream ->
                    if (call.parameters["stream"] != stream.id) return@withStream call.error(409, "unknown_stream", "No stream ${call.parameters["stream"]} here")
                    val after = call.parameters["after"]?.toLongOrNull() ?: 0
                    // Keeping none, the earliest is the number its next event will have (§7).
                    val earliest = synchronized(lock) { stream.log.firstOrNull()?.getValue("seq")?.jsonPrimitive?.long ?: (stream.last + 1) }
                    if (after + 1 < earliest) {
                        // From revision 6, a gone names the first event it still keeps (§7).
                        val from = earliest.takeIf { revision >= 6 && !broken(Breakage.GONE_WITHOUT_FROM) }
                        return@withStream call.respondText(
                            buildJsonObject { put("error", "gone"); put("said", "Events before $earliest are no longer kept"); from?.let { put("from", it) } }.toString(),
                            contentType(), HttpStatusCode.Gone,
                        )
                    }
                    val (page, more) = synchronized(lock) {
                        val rest = stream.log.filter { it.getValue("seq").jsonPrimitive.long > after }
                        val page = if (broken(Breakage.EVENTS_PAGE_TOO_BIG)) rest else rest.take(EVENTS_PAGE)
                        page to (rest.size > page.size)
                    }
                    call.json(buildJsonObject {
                        // Its times read back with a fraction they weren't sent with: the same times (spec §1).
                        val reread = page.map { e -> JsonObject(e + ("at" to JsonPrimitive(e.getValue("at").jsonPrimitive.content.replace(Regex("(:[0-9]{2})Z$"), "$1.000Z")))) }
                        put("events", JsonArray(if (broken(Breakage.EVENTS_OUT_OF_ORDER)) reread.reversed() else reread))
                        if (more) put("next", page.last().getValue("seq").jsonPrimitive.long)
                    })
                }
            }
            post("downloads/status") { piece(call, "downloads") { s -> downloadStatus(call, s) } }
            post("downloads/progress") {
                piece(call, "downloads") { s ->
                    val body = Json.parseToJsonElement(call.receiveText()).jsonObject
                    if (broken(Breakage.PROGRESS_ECHOES_ITEMS)) return@piece call.json(body)
                    // The items it has now, whatever the request carried, or none at all (§6.3).
                    val moved = body["statuses"]?.jsonArray.orEmpty().map { st ->
                        val status = st.jsonObject
                        val t = s.titles.firstOrNull { it.id == status["ref"]?.jsonObject?.get("title")?.jsonPrimitive?.int }
                        val items = t?.takeUnless { progressWithoutItems }?.let { items(s, it) }
                        JsonObject(status - "items" + (items?.let { mapOf("items" to it) } ?: emptyMap()))
                    }
                    call.json(buildJsonObject { put("statuses", JsonArray(moved)) })
                }
            }
            post("downloads/describe") {
                piece(call, "downloads") { s ->
                    val ref = Json.parseToJsonElement(call.receiveText()).jsonObject["ref"]!!.jsonObject
                    val t = s.titles.firstOrNull { it.id == ref["title"]?.jsonPrimitive?.int } ?: return@piece call.error(404, "not_found")
                    call.json(JsonObject(ref + ("name" to JsonPrimitive(t.name))))
                }
            }
            get("titles/{id}/card") { piece(call, "downloads") { s -> title(call, s)?.let { call.json(buildJsonObject { put("name", it.name) }) } } }
            get("recycle-bin") { piece(call, "deletes") { _ -> call.json(buildJsonObject { put("keeps", true); put("days", 7) }) } }
            get("qualities") {
                piece(call, "changes_quality") { _ ->
                    call.json(buildJsonObject { putJsonArray("qualities") { add(buildJsonObject { put("id", 4); put("name", "HD-1080p") }) } })
                }
            }
            get("lookup") {
                val wanted = if (call.parameters["tvdb"] != null) "follows_tvdb" else "finds_titles"
                piece(call, wanted) { s ->
                    if (wanted == "finds_titles" && broken(Breakage.SLOW_LOOKUP)) delay(slow)
                    // When it came out (revision 10): a film's released, a show's firstAired.
                    val date = if ((s.kind == "movie") != broken(Breakage.LOOKUP_DATE_OF_THE_OTHER)) "released" else "firstAired"
                    val dated = says >= 10 || broken(Breakage.LOOKUP_DATES_REVISION_9)
                    val found = s.titles.filter { t ->
                        call.parameters["tvdb"]?.let { it == t.ids["tvdb"] } ?: t.name.contains(call.parameters["q"].orEmpty(), ignoreCase = true)
                    }.map { t -> buildJsonObject { put("ids", t.getValue("ids")); put("kind", s.kind); put("name", t.name); put("title", t.id)
                        t["description"]?.jsonObject?.get("year")?.takeIf { dated }?.let { put(date, "${it.jsonPrimitive.content}-03-19") }
                    } }
                    call.json(buildJsonObject { put("titles", JsonArray(found)) })
                }
            }
        }
    }

    /** What its streams' URLs serve (spec §6.7): a tiny file answering ranges, a playlist and a manifest. */
    private fun io.ktor.server.routing.Routing.media() {
        // A manifest moved, as on archive.org (there to another host): Couchdog follows it, here within the fake's own address.
        get("/fake-media/moved/{name}") {
            if (call.request.header(MEDIA_HEADER) != mediaSecret) return@get call.respondText("Not without the play's headers", ContentType.Text.Plain, HttpStatusCode.Forbidden)
            call.response.header("Location", "/fake-media/${call.parameters["name"]}")
            call.respond(HttpStatusCode.Found)
        }
        get("/fake-media/{name}") {
            if (call.request.header(MEDIA_HEADER) != mediaSecret) return@get call.respondText("Not without the play's headers", ContentType.Text.Plain, HttpStatusCode.Forbidden)
            val name = call.parameters["name"]!!
            when {
                name.endsWith(".m3u8") -> call.respondText(if (broken(Breakage.HLS_NOT_PLAYLIST)) "<html>Not here</html>" else Data.PLAYLIST, ContentType("application", "vnd.apple.mpegurl"))
                name.endsWith(".mpd") -> call.respondText(if (broken(Breakage.DASH_NOT_MANIFEST)) "<html>Not here</html>" else Data.MANIFEST, ContentType("application", "dash+xml"))
                name.endsWith(".mp4") || name.endsWith(".ts") -> {
                    val bytes = Data.MEDIA
                    val range = Regex("bytes=(\\d+)-(\\d*)").matchEntire(call.request.header("Range").orEmpty())
                    if (range == null || broken(Breakage.FILE_IGNORES_RANGE)) return@get call.respondBytes(bytes, ContentType.Video.MP4)
                    val from = range.groupValues[1].toInt()
                    val to = (range.groupValues[2].toIntOrNull() ?: (bytes.size - 1)).coerceAtMost(bytes.size - 1)
                    if (from > to) {
                        call.response.header("Content-Range", "bytes */${bytes.size}")
                        return@get call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                    }
                    call.response.header("Content-Range", "bytes $from-$to/${bytes.size}")
                    call.respondBytes(bytes.copyOfRange(from, to + 1), ContentType.Video.MP4, HttpStatusCode.PartialContent)
                }
                else -> call.respondText("No such stream", ContentType.Text.Plain, HttpStatusCode.NotFound)
            }
        }
    }

    /**
     * A film's or episode's `Play` (§6.7), `not_found` with nothing to play. A file's URL is relative to its own
     * address; a playlist's absolute, on the address the kit reached it at; a manifest's moved, followed there.
     */
    private suspend fun play(call: ApplicationCall, id: Int, playable: JsonElement?, film: Boolean) {
        val info = playable as? JsonObject ?: return call.error(404, "not_found", "Nothing to play of that now")
        val version = info.getValue("version").jsonPrimitive.content
        val form = Data.FORMS[id] ?: "file"
        // The address the kit reached it at (Host, or HTTP/2's :authority).
        val base = "$scheme://${call.request.host()}:${call.request.port()}"
        val name = "$id.${Data.EXTENSIONS.getValue(form)}"
        val differs = if (film) broken(Breakage.STREAM_VERSION_DIFFERS) else broken(Breakage.EPISODE_VERSION_DIFFERS)
        call.json(buildJsonObject {
            put("url", when {
                broken(Breakage.STREAM_URL_DEAD) -> "/fake-media/gone"
                // Another host for the same server (localhost, reached as 127.0.0.1), over plain http.
                broken(Breakage.NON_OWN_HTTP) -> "http://localhost:${call.request.port()}/fake-media/$name"
                form == "file" -> "/fake-media/$name"
                form == "dash" -> "/fake-media/moved/$name"
                else -> "$base/fake-media/$name"
            })
            put("form", form)
            put("version", if (differs) "$version-other" else version)
            putJsonObject("headers") {
                put(MEDIA_HEADER, mediaSecret)
                playHeaders.forEach { (k, v) -> put(k, v) }
                if (broken(Breakage.FORBIDDEN_HEADER)) put("Connection", "keep-alive")
            }
            when {
                broken(Breakage.SHORT_EXPIRY) -> put("expiresIn", 599)
                // A file without one: 6 hours, as the spec allows.
                form != "file" -> put("expiresIn", 7200)
            }
            (info["lengthMs"] as? JsonPrimitive)?.let { put("lengthMs", it) }
            if (form == "file") put("sizeBytes", Data.MEDIA.size)
            // Always in a play; in its listing too from revision 3, the same in both places.
            credit(id, if (film && broken(Breakage.CREDIT_DIFFERS)) " (another cut)" else "")
        })
    }

    /** Its pairing page, or what asks for its sign-in. */
    private suspend fun showPage(call: ApplicationCall): Unit = when {
        pageSignIn == "redirect" -> call.respondRedirect("/sign-in")
        pageSignIn == "401" -> call.respondText("Sign in to see the pairing code.", ContentType.Text.Plain, HttpStatusCode.Unauthorized)
        broken(Breakage.PAGE_FORBIDDEN) -> call.respondText("The pairing code is shown only on this machine.", ContentType.Text.Plain, HttpStatusCode.Forbidden)
        else -> call.respondText(page(), ContentType.Text.Html)
    }

    /** Its pairing page: the code grouped as people read it, each group its own element, and that it changes. */
    private fun page(): String {
        val code = if (eachVisitor) visit() else this.code
        val shown = when {
            broken(Breakage.PAGE_WITHOUT_CODE) -> "The pairing code is in this connector's log."
            broken(Breakage.PAGE_CODE_IN_SCRIPT) -> "Pairing code: <b id=code></b><script>document.getElementById('code').textContent = '$code'</script>"
            else -> "Pairing code: <b><span>${code.take(3)}</span>&nbsp;<span>${code.drop(3)}</span></b>"
        }
        return "<!doctype html><meta name=viewport content=\"width=device-width\"><title>Fake connector</title>" +
            "<p>$shown</p><p>Enter it in Couchdog with this connector's address. It changes every 10 minutes.</p>"
    }

    /** The revision its handshake says, which a breakage can put before what it does. */
    private val says = when {
        broken(Breakage.STREAM_REVISION_1) -> 1
        broken(Breakage.UPDATE_REVISION_3) -> 3
        broken(Breakage.PAIRING_REVISION_4) -> 4
        broken(Breakage.EVENTS_REVISION_5) -> 5
        broken(Breakage.ITEMS_REVISION_6) -> 6
        broken(Breakage.ON_REQUEST_REVISION_7) -> 7
        broken(Breakage.LOOKUP_DATES_REVISION_9) -> 9
        broken(Breakage.PROBLEMS_REVISION_10) || broken(Breakage.FOLDERS_REVISION_10) -> 10
        else -> revision
    }

    private fun handshake() = buildJsonObject {
        putJsonArray("protocol") { add(JsonPrimitive(1)) }
        if (!broken(Breakage.HANDSHAKE_NO_REVISION)) put("revision", says)
        put("instance", instance)
        put("name", "Fake connector")
        // A sender sends only what its revision defines (§1): update is revision 4's.
        if (update != null && (revision >= 4 || broken(Breakage.UPDATE_REVISION_3))) put("update", update)
        // Where its code is (revision 5): its page, at the address it was called at.
        if (says >= 5 && !broken(Breakage.HANDSHAKE_NO_PAIRING) || broken(Breakage.PAIRING_REVISION_4)) {
            putJsonObject("pairing") {
                put("page", if (broken(Breakage.PAGE_NOT_THERE)) "/pair" else "/")
                pagePort?.let { put("port", it); put("tls", false) }
                put("said", "Open Fake connector's page and enter the code it shows.")
                // An open connector gives a Couchdog that asks a code of its own (revision 8, §5).
                if (eachVisitor && (says >= 8 || broken(Breakage.ON_REQUEST_REVISION_7))) put("on_request", true)
            }
        }
        // How its events are delivered is revision 6's (§7).
        if (events != null && (says >= 6 || broken(Breakage.EVENTS_REVISION_5))) put("events", events)
        putJsonArray("sources") {
            sources.values.forEach { s ->
                add(buildJsonObject {
                    val speed = if (s.stream && !broken(Breakage.STREAM_SPEED_LATER)) "right_away" else "later"
                    put("key", s.key); put("kind", s.kind); put("name", s.name); put("speed", speed); put("gives", s.gives)
                    // A sender sends only what its revision defines (§1): follows_future is revision 2's.
                    put("pieces", JsonArray(s.pieces.filter { revision >= 2 || it != "follows_future" }.map(::JsonPrimitive)))
                    putJsonArray("setup") {}
                })
            }
        }
    }

    // Its own updates (§9): it runs 1.4.0 and has heard of 1.5.0 (unless it isn't [behind]). Asked to update, it gets
    // 1.5.0 over [updateTakes]; asked again once it has it, it answers 202 and restarts into it.

    private class Release(val version: String, val code: Int)

    @Volatile private var running = if (behind) OLDER else NEWER

    /** When it started getting its update, once asked. */
    private var downloadFrom: kotlin.time.TimeMark? = null

    /** Whether it was ever asked to update (`POST /couchdog/v1/update`): without --may-update, the kit never asks. */
    @Volatile var updateAsked = false
        private set

    /** Which version it runs now, as `Update.version` says. */
    val version: String get() = running.version

    private fun paired(call: ApplicationCall) = call.bearer().let { token -> synchronized(lock) { pairings.any { it.token == token } } }

    /** Its download, while it gets or holds an update it hasn't switched to. */
    private fun downloadNow(): JsonObject? = synchronized(lock) {
        val from = downloadFrom ?: return null
        if (running == NEWER) return null
        val part = (from.elapsedNow() / updateTakes).coerceIn(0.0, 1.0)
        // Broken to restart by itself, it never says it's ready: it goes as soon as it has it.
        if (part >= 1.0 && !broken(Breakage.UPDATE_RESTARTS_ON_409)) return buildJsonObject { put("state", "ready") }
        val done = (UPDATE_BYTES * part).toLong()
        buildJsonObject {
            put("state", "downloading")
            // Starting again halfway: done back to 0, then over the whole download again in the time that's left.
            put("done", if (downloadStartsAgain) (UPDATE_BYTES * (if (part < 0.5) part else 2 * part - 1)).toLong() else done)
            put("total", UPDATE_BYTES)
        }
    }

    private fun updateNow() = buildJsonObject {
        val running = running
        if (!broken(Breakage.UPDATE_INVALID)) put("version", running.version)
        put("code", running.code)
        if (!broken(Breakage.UPDATE_BEHIND_WITHOUT_LATEST)) {
            put("latest", NEWER.version)
            put("latestCode", NEWER.code)
        }
        put("behind", running != NEWER)
        downloadNow()?.let { put("download", it) }
    }

    /** `POST /couchdog/v1/update` (§9): `202` and a restart once it has its update, else `409`, getting it if behind. */
    private suspend fun askedToUpdate(call: ApplicationCall) {
        if (!paired(call)) return call.error(401, "unauthorized")
        if (update != "updates_itself") return call.error(501, "unsupported", "It can't be asked to update")
        updateAsked = true
        if (broken(Breakage.UPDATE_SLOW_POST)) delay(slow)
        if (broken(Breakage.UPDATE_POST_200)) return call.json(updateNow())
        val switching = synchronized(lock) {
            when {
                running == NEWER || broken(Breakage.UPDATE_409_BEHIND_NOTHING) -> false
                downloadFrom == null -> {
                    downloadFrom = kotlin.time.TimeSource.Monotonic.markNow()
                    if (broken(Breakage.UPDATE_RESTARTS_ON_409)) restart(NEWER, after = updateTakes)
                    false
                }
                else -> downloadNow()?.string("state") == "ready"
            }
        }
        if (switching && cannotReadReleases) {
            // It can't tell whether what it holds is still the newest: not switching, and it'll read the list again.
            val waiting = JsonObject(updateNow() + ("download" to buildJsonObject { put("state", "waiting"); put("retryAt", Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS).toString()) }))
            return call.respondText(waiting.toString(), contentType(), HttpStatusCode.Conflict)
        }
        call.respondText(updateNow().toString(), contentType(), if (switching) HttpStatusCode.Accepted else HttpStatusCode.Conflict)
        // Once its answer is out.
        if (switching) restart(NEWER, after = RESTART_AFTER)
    }

    // Pairing (§5).

    private suspend fun pair(call: ApplicationCall) {
        val text = call.receiveText()
        // The fake checks what it's sent, so the kit's own requests are proved valid too.
        val problems = runCatching { Schemas.problems(text, "pairing.json#/\$defs/Request") }.getOrElse { listOf("not JSON") }
        if (problems.isNotEmpty()) return call.error(400, "bad_request", problems.joinToString("; "))
        val request = Json.parseToJsonElement(text).jsonObject
        val asked = request.getValue("code").jsonPrimitive.content
        val from = request.getValue("couchdog").jsonObject.getValue("instance").jsonPrimitive.content
        // Events go back only to the host the pairing came from (§5, revision 5), without using the code.
        val named = java.net.URI(request.getValue("couchdog").jsonObject.getValue("address").jsonPrimitive.content)
        val events = named.host?.removeSurrounding("[", "]") ?: return call.error(400, "bad_request", "Couchdog's address names no host")
        // Its events read, it never calls Couchdog, and takes a pairing from any address (§5, revision 6).
        val checked = if (revision >= 5 && !read && !broken(Breakage.EVENTS_TO_ANY_HOST)) {
            checkedAddress(events, call.request.local.remoteAddress) ?: return call.error(
                400, "bad_request",
                "Couchdog's address names $events, and this pairing came from ${call.request.local.remoteAddress}: name the address it comes from, or allow it in this connector's settings",
            )
        } else {
            null
        }
        // Its events go to the address checked, never to the name looked up again (§5).
        val eventsAt = checked?.let {
            val host = if (it is java.net.Inet6Address) "[${it.hostAddress.substringBefore('%')}]" else it.hostAddress
            java.net.URI(named.scheme, null, host, named.port, named.path, null, null).toString()
        } ?: named.toString()
        val now = Instant.now()
        // An open connector takes no pairing from a Couchdog before revision 6 (§5).
        if (eachVisitor && (request["revision"]?.jsonPrimitive?.intOrNull ?: 0) < 6) {
            return call.error(400, "bad_request", "This connector needs a Couchdog that speaks revision 6 of the source protocol")
        }
        // With a path_mismatch, every folder Couchdog doesn't have (revision 11, §5).
        var missing: JsonObject? = null
        val refusal: Triple<Int, String, String?>? = synchronized(lock) {
            used?.let { u ->
                if (u.code == asked && u.instance == from && now.isBefore(u.at.plusSeconds(CODE_LIFE.inWholeSeconds)) && u.request == request &&
                    !broken(Breakage.LOST_ANSWER_REFUSED)
                ) {
                    return@synchronized Triple(200, "", Json.encodeToString(JsonObject.serializer(), u.answer))
                }
            }
            wrongCodeTimes.removeAll { it.isBefore(now.minusSeconds(3600)) }
            if (wrongCodeTimes.size >= MAX_WRONG_AN_HOUR) return@synchronized Triple(429, "too_many", "Too many wrong codes: try again in an hour")
            val usedAgain = broken(Breakage.CODE_REUSABLE) && used?.code == asked
            visitorCodes.entries.removeAll { it.value.isBefore(now.minusSeconds(CODE_LIFE.inWholeSeconds)) }
            val visitor = asked in visitorCodes
            if (asked != code && !usedAgain && !visitor && !broken(Breakage.WRONG_CODE_ACCEPTED) && !broken(Breakage.TOKEN_AT_CUT)) {
                if (broken(Breakage.FOLDERS_BEFORE_CODE)) missing = folders(sources.values.filter { it.root != null })
                wrongCodeTimes.addLast(now)
                if (++wrongCodes >= WRONG_CODES) renewCode()
                return@synchronized Triple(401, "wrong_code", "That isn't the code the connector shows")
            }
            if (!visitor && now.isAfter(codeMadeAt.plusSeconds(CODE_LIFE.inWholeSeconds))) {
                renewCode()
                return@synchronized Triple(410, "code_expired", "That code has expired: use the new one")
            }
            val asks = request.getValue("sources").jsonArray.map { it.jsonObject }
            val keys = asks.map { it.getValue("key").jsonPrimitive.content }
            val unknown = keys.filter { it !in sources }
            if (unknown.isNotEmpty() && !broken(Breakage.UNKNOWN_SOURCE_IGNORED)) {
                return@synchronized Triple(400, "unknown_source", "No source ${unknown.joinToString()} here")
            }
            val roots = request.getValue("space").jsonObject.getValue("roots").jsonArray.map { it.jsonPrimitive.content }
            val outside = keys.mapNotNull { sources[it] }.filter { s -> s.root != null && !insideRoots(s.root, roots) }
            if (outside.isNotEmpty() && !broken(Breakage.PATH_MISMATCH_IGNORED) && !broken(Breakage.TOKEN_AT_CUT)) {
                if (says >= 11) missing = folders(
                    when {
                        broken(Breakage.FIRST_FOLDER_ONLY) -> outside.take(1)
                        broken(Breakage.NAMES_FOLDERS_HAD) -> keys.mapNotNull { sources[it] }.filter { it.root != null }
                        else -> outside
                    },
                )
                val named = outside.map { it.root!! } + listOfNotNull(unmapped)
                return@synchronized Triple(409, "path_mismatch", if (broken(Breakage.FOLDERS_NOT_SAID)) "No." else "Couchdog doesn't have ${named.joinToString(" or ")}")
            }
            val adopting = asks.filter { it["adopt"]?.jsonPrimitive?.contentOrNull == "true" }
            if (adopting.isNotEmpty()) {
                // A fake keeps no ids of an earlier pairing to vouch for.
                return@synchronized Triple(409, "cannot_adopt", "This connector can't take over ${adopting.joinToString { it.getValue("sourceId").jsonPrimitive.content }}")
            }
            // Pairing again from the same Couchdog replaces the old pairing; open to anyone, it never ends another (§5).
            if (!eachVisitor) pairings.removeAll { it.instance == from }
            val token = if (broken(Breakage.SHORT_TOKEN)) "short-token-1234" else newToken()
            issued += token
            val ids = asks.filter { it.getValue("key").jsonPrimitive.content in sources }
                .associate { it.getValue("sourceId").jsonPrimitive.content to it.getValue("key").jsonPrimitive.content }
            val streams = ids.entries.associate { (sourceId, key) -> key to Stream("$key-${++streamCount}", sourceId) }
            val couchdog = request.getValue("couchdog").jsonObject
            pairings += Pairing(
                from, token, ids, streams, eventsAt.trimEnd('/'),
                couchdog["certificate"]?.jsonPrimitive?.content, request.getValue("eventsToken").jsonPrimitive.content,
            )
            // Something happens as soon as it's paired, as it would in a busy connector.
            // The shows have been busy, more than a page of events; the films have nothing until a test event.
            streams["shows"]?.let { stream ->
                Data.events(sources.getValue("shows").titles, 120, eventsAge, withEpisodes = !broken(Breakage.SHOW_IMPORT_NO_EPISODES)).forEach { write(stream, it) }
                repeat(if (broken(Breakage.PRUNES_YOUNG)) PRUNED_YOUNG else pruned) { stream.log.removeAt(0) }
            }
            // The stream sources' streams changed as they were paired: new films, new episodes to play.
            for ((key, events) in Data.streamEvents()) streams[key]?.let { stream -> events.forEach { write(stream, it) } }
            val answer = buildJsonObject {
                // Placed so the token straddles where the kit cuts a quoted body short (160 characters): 20 of its characters before.
                if (broken(Breakage.TOKEN_AT_CUT)) put("note", "x".repeat(120))
                put("token", token)
                put("pairedAt", now.toString())
                putJsonArray("sources") {
                    ids.values.forEach { key ->
                        add(buildJsonObject {
                            put("key", key); put("stream", streams.getValue(key).id)
                            // A stream source has no folders (§5); broken, nor does any other.
                            putJsonArray("roots") { sources.getValue(key).root?.takeUnless { broken(Breakage.EMPTY_ROOTS) }?.let { add(JsonPrimitive(it)) } }
                        })
                    }
                }
            }
            used = Used(asked, from, now, request, answer)
            if (visitor) visitorCodes.remove(asked) else if (!broken(Breakage.CODE_REUSABLE)) renewCode()
            Triple(200, "", Json.encodeToString(JsonObject.serializer(), answer))
        }
        if (refusal!!.first == 200) {
            call.respondText(refusal.third!!, contentType(), HttpStatusCode.OK)
        } else {
            if (refusal.first == 429) call.response.header("Retry-After", "3600")
            val folders = missing ?: return call.error(refusal.first, refusal.second, refusal.third)
            val body = JsonObject(errorBody(refusal.second, refusal.third) + ("folders" to folders))
            call.respondText(body.toString(), contentType(), HttpStatusCode.fromValue(refusal.first))
        }
    }

    // Its folders and problems (§5, §8, revision 11).

    /** [these] sources' folders, what Couchdog should skip, and where they're changed. */
    private fun folders(these: List<Source>, root: (Source) -> String = { it.root!! }, kind: (Source) -> String = { it.kind }) = buildJsonObject {
        val own = unmapped ?: "/downloads/films".takeIf { broken(Breakage.UNMAPPED_WITHOUT_CHANGE) }
        putJsonArray("titles") {
            these.forEach { s -> add(buildJsonObject { put("kind", kind(s)); put("path", root(s)) }) }
            own?.let { path -> these.firstOrNull()?.let { s -> add(buildJsonObject { put("kind", kind(s)); put("path", path); put("unmapped", true) }) } }
        }
        putJsonArray("skip") { add(JsonPrimitive(if (broken(Breakage.SKIP_HOLDS_TITLES)) "/data" else "/data/fake-downloads")) }
        if (!broken(Breakage.UNMAPPED_WITHOUT_CHANGE)) putJsonObject("change") { put("page", "/fix") }
    }

    private fun foldersInUse(s: Source) = folders(
        listOf(s),
        root = { if (broken(Breakage.FOLDERS_WITHOUT_ROOT)) "/data/other" else if (broken(Breakage.FOLDERS_ABOVE_ROOT)) "/data" else it.root!! },
        kind = { if (!broken(Breakage.FOLDERS_OTHER_KIND)) it.kind else if (it.kind == "show") "movie" else "show" },
    )

    /** What's wrong, the same in each of its sources: when it [needsSetup], the account it needs too. */
    private fun problemsOf(s: Source): List<JsonObject> = buildList {
        fun problem(id: String, said: String, page: String? = null, retrying: Boolean = false) = buildJsonObject {
            put("id", id)
            put("said", said)
            if (retrying) put("retrying", true)
            page?.let { putJsonObject("action") { put("label", "Put it right"); put("page", it) } }
        }
        if (needsSetup) add(problem("account", NEEDS_ACCOUNT, fixPage))
        val disk = when {
            broken(Breakage.PROBLEM_WITH_ADDRESS) -> "Almost out of space: see https://fake.example/space."
            broken(Breakage.SHARED_PROBLEM_DIFFERS) && s.kind == "movie" -> "The films' disk is almost full."
            else -> "Almost out of space: 52 GB left."
        }
        add(problem("disk-low", disk, if (broken(Breakage.PROBLEM_PAGE_GONE)) "/gone" else fixPage, retrying = broken(Breakage.SHARED_PROBLEM_RETRYING) && s.kind == "movie"))
        add(problem("index-away", "The index didn't answer. Trying again in 3 minutes.", retrying = true))
        if (broken(Breakage.PROBLEM_TWICE)) add(first())
    }

    /** The page its problems and folders name (§8): it changes nothing by being opened. */
    private suspend fun showFix(call: ApplicationCall) =
        if (fixRedirect != null) call.respondRedirect(fixRedirect) else call.respondText(FIX_PAGE, ContentType.Text.Html)

    private fun renewCode() {
        code = newCode()
        codeMadeAt = Instant.now()
        wrongCodes = 0
        onNewCode(code)
    }

    private fun newCode() = (random.nextInt(1_000_000)).toString().padStart(6, '0')

    private fun newToken() = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    // Actions (spec §6.4): a key first, then the piece, then the same key's earlier answer, then the action itself.

    private class Reply(val status: Int, val body: JsonObject?)

    /** What an earlier action with a key was: its call and body, and its answer once it had one. */
    private class Keyed(val call: String, val body: JsonObject, var answer: Reply?)

    private val keyed = mutableMapOf<String, Keyed>()

    private fun said(words: String) = Reply(200, buildJsonObject { put("said", words) })

    private fun errorBody(error: String, said: String? = null) = buildJsonObject { put("error", error); said?.let { put("said", it) } }

    private fun notFound() = if (broken(Breakage.ACTION_NOT_FOUND_SAID)) said("Done") else Reply(404, errorBody("not_found", "Nothing like that here"))

    private suspend fun action(call: RoutingCall, piece: String?, act: suspend (Source, Stream, JsonObject) -> Reply) {
        // Broken: the key looked at before whether the token reaches this source (§6.4's order).
        if (broken(Breakage.FORBIDDEN_AFTER_KEY) && call.request.header("Idempotency-Key") == null) return call.error(400, "bad_request", "No Idempotency-Key")
        actionOf(call, piece, act)
    }

    private suspend fun actionOf(call: RoutingCall, piece: String?, act: suspend (Source, Stream, JsonObject) -> Reply) = withStream(call) { s, stream ->
        val key = call.request.header("Idempotency-Key")
        if (key == null && !broken(Breakage.KEY_NOT_REQUIRED)) return@withStream call.error(400, "bad_request", "No Idempotency-Key")
        if (key != null && key.length > MAX_KEY && !broken(Breakage.LONG_KEY_ACCEPTED)) return@withStream call.error(400, "bad_request", "Idempotency-Key is too long")
        val unsupported = !supports(s, piece) && !broken(Breakage.UNLISTED_ACTIONS_ANSWER) && !broken(Breakage.UNLISTED_PIECE_ANSWERS)
        // §6.4's order: whether it has the call, before the key's earlier use. Broken: refused inside the key's handling.
        if (unsupported && !broken(Breakage.UNSUPPORTED_AFTER_KEY)) return@withStream call.error(501, "unsupported", "${s.name} can't do that")
        val text = call.receiveText()
        val body = if (text.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return@withStream call.error(400, "bad_request", "The body isn't a JSON object")
        // future: true is follows_future's, checked with the call (§6.1, §6.4's order).
        val wantsFuture = (body["future"] as? JsonPrimitive)?.content == "true"
        if (wantsFuture && "follows_future" !in s.pieces && !broken(Breakage.FUTURE_WITHOUT_PIECE)) {
            return@withStream call.error(501, "unsupported", "${s.name} can't follow seasons to come")
        }
        val what = "${call.request.local.method.value} ${call.request.local.uri.substringBefore('?')}"
        val id = "${stream.id} $key"
        if (key != null) {
            val earlier = synchronized(lock) {
                keyed[id].also { if (it == null && !broken(Breakage.CONCURRENT_TWICE)) keyed[id] = Keyed(what, body, null) }
            }
            if (earlier != null) {
                val same = earlier.call == what && earlier.body == body
                val answer = synchronized(lock) { earlier.answer }
                when {
                    !same && !broken(Breakage.CONFLICT_IGNORED) -> return@withStream call.error(409, "idempotency_conflict", "That key was used for something else")
                    answer == null -> return@withStream call.error(409, "in_progress", "Still at it")
                    !broken(Breakage.REPEAT_ACTS_AGAIN) -> return@withStream call.reply(answer)
                }
            }
        }
        val reply = if (unsupported) Reply(501, errorBody("unsupported", "${s.name} can't do that")) else act(s, stream, body)
        if (key != null) synchronized(lock) { (keyed[id] ?: Keyed(what, body, null).also { keyed[id] = it }).answer = reply }
        call.reply(reply)
    }

    private suspend fun ApplicationCall.reply(reply: Reply) {
        if (reply.body == null) respond(HttpStatusCode.fromValue(reply.status)) else respondText(reply.body.toString(), contentType(), HttpStatusCode.fromValue(reply.status))
    }

    private fun titleIn(s: Source, call: RoutingCall): JsonObject? = call.parameters["id"]?.toIntOrNull()?.let { id -> s.titles.firstOrNull { it.id == id } }

    private suspend fun onTitle(call: RoutingCall, piece: String, act: (JsonObject) -> Reply) =
        action(call, piece) { s, _, _ -> titleIn(s, call)?.let(act) ?: notFound() }

    private suspend fun onSeason(call: RoutingCall, piece: String, act: (JsonObject, Int) -> Reply) = action(call, piece) { s, _, _ ->
        val t = titleIn(s, call) ?: return@action notFound()
        val n = call.parameters["n"]?.toIntOrNull()
        val has = t["seasons"]?.jsonArray?.any { it.jsonObject.getValue("number").jsonPrimitive.int == n } == true
        if (n == null || !has) notFound() else act(t, n)
    }

    private fun byIds(s: Source, body: JsonObject): JsonObject? {
        val asked = (body["ids"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
        return s.titles.firstOrNull { t -> asked.any { (k, v) -> t.ids[k] == v } }
    }

    /** `get` (and `follow`): wants what's asked, and claims only what it didn't want before (spec §6.1). */
    private fun get(s: Source, body: JsonObject): Reply {
        val asked = body["seasons"]
        val all = (asked as? JsonPrimitive)?.content == "all"
        val listed = (asked as? JsonArray)?.map { it.jsonPrimitive.int }.orEmpty()
        // "all": every regular season it lists now; specials only when asked for by number (§6.1).
        // "all": every regular season with an episode aired now; never specials, never seasons to come (§6.1).
        fun seasonsOf(t: JsonObject) = if (!all) listed else t["seasons"]?.jsonArray?.map { it.jsonObject }
            ?.filter { (it.getValue("number").jsonPrimitive.int > 0 || broken(Breakage.ALL_TAKES_SPECIALS)) && ((it["aired"]?.jsonPrimitive?.int ?: 0) > 0 || broken(Breakage.ALL_TAKES_UNAIRED)) }
            ?.map { it.getValue("number").jsonPrimitive.int }.orEmpty()
        val episode = (body["episode"] as? JsonPrimitive)?.content?.toIntOrNull()
        // Not kept yet: found in its catalogue, and added, wanting only the seasons asked for.
        val kept = byIds(s, body)
        val t = kept ?: run {
            val asked = (body["ids"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val c = Data.catalogue(s.kind).firstOrNull { c -> asked.any { (k, v) -> c.ids[k] == v } } ?: return notFound()
            if (broken(Breakage.GET_WRONG_TITLE)) {
                return Reply(200, buildJsonObject {
                    put("title", s.titles.first().id); put("episodes", JsonArray(emptyList()))
                    putJsonObject("claim") { put("seasons", JsonArray(emptyList())); put("alreadyHere", true); put("alreadyWanted", true) }
                })
            }
            synchronized(lock) {
                added.getOrPut(s.key) { mutableListOf() } += c
                c["seasons"]?.jsonArray?.map { it.jsonObject.getValue("number").jsonPrimitive.int }?.filter { it !in seasonsOf(c) }
                    ?.forEach { unwanted += "${s.key}/${c.id}/$it" }
            }
            s.titles.first { it.id == c.id }
        }
        val isNew = kept == null
        val seasons = seasonsOf(t)
        if ((body["future"] as? JsonPrimitive)?.content == "true") synchronized(lock) { following += "${s.key}/${t.id}" }
        val (newly, before) = synchronized(lock) {
            val wantedBefore = !isNew && "${s.key}/${t.id}" !in unwanted && seasons.all { "${s.key}/${t.id}/$it" !in unwanted }
            val newly = when {
                broken(Breakage.GET_CLAIMS_AGAIN) || isNew -> seasons
                else -> seasons.filter { "${s.key}/${t.id}/$it" in unwanted || "${s.key}/${t.id}" in unwanted }
            }
            unwanted -= "${s.key}/${t.id}"
            seasons.forEach { unwanted -= "${s.key}/${t.id}/$it" }
            newly to (wantedBefore && !broken(Breakage.GET_CLAIMS_AGAIN))
        }
        val episodes = s.episodes(t).filter { e ->
            val season = e.getValue("season").jsonPrimitive.int
            season in seasons && (episode == null || e.getValue("number").jsonPrimitive.int == episode)
        }.map { it.id }
        return Reply(200, buildJsonObject {
            put("title", t.id)
            put("episodes", JsonArray(episodes.map(::JsonPrimitive)))
            putJsonObject("claim") {
                put("seasons", JsonArray(newly.map(::JsonPrimitive)))
                put("alreadyHere", before && t["hasFile"]?.jsonPrimitive?.content == "true")
                put("alreadyWanted", before)
            }
        })
    }

    private fun ApplicationCall.bearer() = request.header("Authorization")?.removePrefix("Bearer ")?.trim()

    /** The source a call names, if its token was paired for it (§5); else the call is refused. */
    private suspend fun withSource(call: RoutingCall, body: suspend (Source) -> Unit) = withStream(call) { s, _ -> body(s) }

    /** The source a call names, and its stream in the pairing, if its token was paired for it. */
    private suspend fun withStream(call: RoutingCall, body: suspend (Source, Stream) -> Unit) {
        val token = call.bearer()
        val sourceId = call.parameters["sourceId"]!!
        val pairing = synchronized(lock) {
            pairings.firstOrNull { it.token == token } ?: if (broken(Breakage.NO_AUTH)) pairings.firstOrNull() else null
        } ?: return call.error(401, "unauthorized")
        val key = pairing.sources[sourceId] ?: if (broken(Breakage.ANY_SOURCE)) pairing.sources.values.first() else null
        if (key == null) return call.error(403, "forbidden", "This token isn't for $sourceId")
        body(sources.getValue(key), pairing.streams.getValue(key))
    }

    // Events (spec §7): written to each stream's log, and sent to Couchdog until it has taken them.

    private fun lastSeq(stream: Stream) = stream.log.lastOrNull()?.getValue("seq")?.jsonPrimitive?.long ?: stream.last

    private fun write(stream: Stream, event: JsonObject) = synchronized(lock) {
        val seq = lastSeq(stream) + if (broken(Breakage.NUMBERING_SKIPS) && stream.log.size == 2) 2 else 1
        val written = if (broken(Breakage.MALFORMED_EVENT) && stream.log.size == 1) buildJsonObject { put("at", event.getValue("at")); put("type", "imported") } else event
        stream.log += JsonObject(mapOf("seq" to JsonPrimitive(seq)) + written)
        stream.last = seq
    }

    @Volatile private var closed = false



    private val sender = Thread({
        while (!closed) {
            val due = synchronized(lock) {
                val now = Instant.now()
                // Its events read, it sends none (§7).
                pairings.filter { !read || broken(Breakage.READ_SENDS) }.flatMap { p -> p.streams.values.map { p to it } }.filter { (_, s) ->
                    !s.stopped && lastSeq(s) > s.taken && s.failedAt?.let { now.isAfter(it.plusMillis(retryDelay().inWholeMilliseconds)) } != false
                }
            }
            due.forEach { (p, s) -> deliver(p, s) }
            Thread.sleep(SENDER_TICK_MS)
        }
    }, "fake-source-events").apply { isDaemon = true; start() }

    private fun retryDelay() = if (broken(Breakage.SLOW_RESEND)) slow else retry

    private val clients = java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>()

    private fun clientFor(certificate: String?): OkHttpClient = clients.getOrPut(certificate ?: "") {
        OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).apply {
            if (certificate != null) {
                val trust = PinnedTrust(certificate)
                sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
                hostnameVerifier { _, _ -> true }
            }
        }.build()
    }

    private fun deliver(p: Pairing, s: Stream) {
        val batch = synchronized(lock) {
            val rest = s.log.filter { it.getValue("seq").jsonPrimitive.long > s.taken }
            if (broken(Breakage.BATCH_TOO_BIG)) rest else rest.take(EVENTS_PAGE)
        }
        val body = buildJsonObject { put("stream", s.id); put("events", JsonArray(batch)) }.toString()
        val token = if (broken(Breakage.WRONG_EVENTS_TOKEN)) p.token else p.eventsToken
        val to = if (broken(Breakage.EVENTS_TO_OTHER_SOURCE)) p.sources.keys.firstOrNull { it != s.sourceId } ?: s.sourceId else s.sourceId
        val request = Request.Builder().url("${p.couchdog}/couchdog/v1/sources/$to/events")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        val answer = runCatching { clientFor(p.certificate).newCall(request).execute().use { it.code to it.body.string() } }.getOrNull()
        val last = batch.last().getValue("seq").jsonPrimitive.long
        synchronized(lock) {
            val json = answer?.second?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            when {
                answer?.first == 200 && json?.get("taken") != null -> {
                    s.taken = if (broken(Breakage.IGNORES_TAKEN)) last else json.getValue("taken").jsonPrimitive.long
                    s.reaches = true
                    s.failedAt = null
                }
                answer?.first == 409 && json?.get("error")?.jsonPrimitive?.contentOrNull == "unknown_stream" -> s.stopped = true
                else -> {
                    s.reaches = false
                    s.failedAt = Instant.now()
                    if (broken(Breakage.NO_RESEND)) s.taken = last
                }
            }
        }
    }

    /** A piece's call: answered [body] when the source lists [piece], else `unsupported` (§6.2). */
    private suspend fun piece(call: RoutingCall, piece: String, body: suspend (Source) -> Unit) = withSource(call) { s ->
        if (supports(s, piece) || broken(Breakage.UNLISTED_PIECE_ANSWERS)) body(s) else call.error(501, "unsupported", "${s.name} can't do that")
    }

    /**
     * Whether [s] answers a call of [piece]: null is every source's, [LIBRARY] only a source that brings files into the
     * library (a stream source's are `unsupported`, §6.1), [STREAMS] only a stream source's (§6.7), else a listed piece.
     */
    private fun supports(s: Source, piece: String?) = when (piece) {
        null -> true
        LIBRARY -> !s.stream
        STREAMS -> s.stream
        else -> piece in s.pieces
    }

    // Reads (§6.1).

    private suspend fun titles(call: ApplicationCall, s: Source) {
        val ids = call.parameters["ids"]
        if (ids != null) {
            val asked = runCatching { Json.parseToJsonElement(ids).jsonObject.mapValues { it.value.jsonPrimitive.content } }.getOrNull()
                ?: return call.error(400, "bad_request", "ids isn't a JSON object")
            if (broken(Breakage.UNKNOWN_CATALOGUE_REFUSED) && asked.keys.any { it !in setOf("tmdb", "tvdb", "imdb") }) {
                return call.error(400, "bad_request", "Unknown catalogue")
            }
            val by = if (broken(Breakage.IDS_BY_TMDB_ONLY)) asked.filterKeys { it == "tmdb" } else asked
            if (lost) return call.error(503, "not_ready", NOT_YET)
            val found = s.titles.filter { t -> by.any { (k, v) -> t.ids[k] == v } }
            return call.json(buildJsonObject { put("titles", JsonArray(found.map(::shown))) })
        }
        val after = call.parameters["after"]?.toIntOrNull() ?: 0
        val asked = call.parameters["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT
        if (asked > MAX_LIMIT && broken(Breakage.LIMIT_REFUSED)) return call.error(400, "bad_request", "limit is at most 1000")
        val limit = if (broken(Breakage.LIMIT_IGNORED)) Int.MAX_VALUE else asked.coerceIn(1, MAX_LIMIT)
        // Having lost them, it can't say what it has until it has read them all again (§6.1).
        if (lost) return call.error(503, "not_ready", NOT_YET)
        // Reading for the first time, it finds its second title after the first time it's asked.
        val found = if (reading && listed.add(s.key)) s.titles.filterIndexed { i, _ -> i != 1 } else s.titles
        val rest = found.filter { it.id > after }
        val page = rest.take(limit)
        val next = when {
            rest.size <= limit -> null
            broken(Breakage.PAGES_GO_BACK) -> after
            broken(Breakage.PAGES_SKIP) -> rest[limit].id
            else -> page.last().id
        }
        call.json(buildJsonObject {
            put("titles", JsonArray(page.map(::shown)))
            next?.let { put("next", it) }
        })
    }

    /** A title as it's sent: its ids' values as numbers, when broken so. */
    private fun shown(t: JsonObject): JsonObject = when {
        broken(Breakage.HUGE_IDS) && t.id == 21 -> JsonObject(t + ("id" to JsonPrimitive(3_000_000_000L)))
        broken(Breakage.FRACTION_IDS) -> JsonObject(t + ("id" to JsonPrimitive(t.id.toDouble())))
        else -> numericIds(t)
    }

    private fun numericIds(t: JsonObject): JsonObject = if (!broken(Breakage.NUMERIC_IDS)) t else
        JsonObject(t + ("ids" to JsonObject(t.ids.mapValues { (_, v) -> v.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(v) })))

    private suspend fun title(call: ApplicationCall, s: Source): JsonObject? {
        val id = call.parameters["id"]?.toIntOrNull()
        val t = s.titles.takeUnless { lost }?.firstOrNull { it.id == id }
        if (t == null) {
            if (broken(Breakage.NOT_FOUND_EMPTY)) call.json(JsonObject(emptyMap()))
            else if (lost && !broken(Breakage.LOST_NOT_FOUND)) call.error(503, "not_ready", NOT_YET)
            else call.error(404, "not_found", "No such title")
        }
        return t
    }

    /** Its stream's `imported` events as imports: one entry for each episode (or the title), at the event's own `at`. */
    private fun importsOf(stream: Stream): List<JsonObject> = synchronized(lock) { stream.log.toList() }
        .filter { it["type"]?.jsonPrimitive?.content == "imported" && it["title"] != null }
        .flatMap { e ->
            val at = e.getValue("at").jsonPrimitive.content
            // Written with a fraction the event wasn't: the same time, which is what counts (§6.1). Broken: a second off.
            val written = if (broken(Breakage.IMPORT_AT_DIFFERS)) Instant.parse(at).plusSeconds(1).toString() else at.replace(Regex("(:[0-9]{2})Z$"), "$1.000Z")
            val episodes = e["episodes"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            if (episodes.isEmpty()) {
                listOf(buildJsonObject { put("title", e.getValue("title")); put("at", written) })
            } else {
                episodes.map { ep -> buildJsonObject { put("title", e.getValue("title")); put("season", ep.getValue("season")); put("number", ep.getValue("number")); put("at", written) } }
            }
        }

    private suspend fun imports(call: ApplicationCall, s: Source, stream: Stream) {
        val raw = call.parameters["since"]
        val since = when {
            broken(Breakage.NO_FRACTIONS) && raw?.contains('.') == true -> null
            broken(Breakage.BAD_TIME_ACCEPTED) -> time(raw) ?: Instant.EPOCH
            else -> time(raw)
        } ?: return call.error(400, "bad_request", "since isn't a time")
        val until = call.parameters["until"]?.let { time(it) ?: return call.error(400, "bad_request", "until isn't a time") }
        val imports = (Data.imports(s.titles) + importsOf(stream)).filter {
            val at = Instant.parse(it.string("at"))
            (if (broken(Breakage.SINCE_EXCLUSIVE)) at.isAfter(since) else !at.isBefore(since)) && (until == null || at.isBefore(until))
        }.map { i ->
            when {
                broken(Breakage.OFFSET_TIME) -> JsonObject(i + ("at" to JsonPrimitive(i.string("at")!!.replace("Z", "+00:00"))))
                broken(Breakage.LOWERCASE_T) -> JsonObject(i + ("at" to JsonPrimitive(i.string("at")!!.replace("T", "t"))))
                else -> i
            }
        }
        call.json(buildJsonObject { put("imports", JsonArray(imports)) })
    }

    private suspend fun downloadStatus(call: ApplicationCall, s: Source) {
        if (broken(Breakage.DOWNLOADS_NEED_KEY) && call.request.header("Idempotency-Key") == null) {
            return call.error(400, "bad_request", "No Idempotency-Key")
        }
        val refs = Json.parseToJsonElement(call.receiveText()).jsonObject["refs"]?.jsonArray.orEmpty().map { it.jsonObject }
        val statuses = refs.mapNotNull { ref ->
            val id = ref["title"]?.jsonPrimitive?.int
            val t = s.titles.firstOrNull { it.id == id }
            // A deleted title's downloads read gone (revision 9, §6.2), unless it keeps downloading them.
            if (t == null) {
                if (says < 9 || id == null || !s.wasDeleted(id)) return@mapNotNull null
                val state = if (broken(Breakage.DELETE_KEEPS_DOWNLOAD)) "downloading" else "gone"
                return@mapNotNull buildJsonObject { put("ref", ref); put("name", "Deleted"); put("state", state) }
            }
            buildJsonObject {
                put("ref", ref)
                put("name", t.name)
                put("state", if (s.kind == "show" || s.wasGot(t.id)) "downloading" else if (broken(Breakage.READY_STATE)) "ready" else "on_disk")
                if (s.kind == "show") { put("sizeBytes", 2_000_000_000); put("leftBytes", 500_000_000); put("progress", 0.75) }
                put("ids", t.getValue("ids"))
                items(s, t)?.let { put("items", it) }
            }
        }
        call.json(buildJsonObject { put("statuses", JsonArray(statuses)) })
    }

    /** Its queue items for a title (revision 7, §6.3): two for each show downloading. */
    private fun items(s: Source, t: JsonObject): JsonArray? {
        if (s.kind != "show" || "fixes_stuck" !in s.pieces || says < 7 && !broken(Breakage.ITEMS_REVISION_6)) return null
        val first = QUEUE_ITEMS + t.id * 2
        val ids = listOf(first, if (broken(Breakage.ITEM_TWICE)) first else first + 1)
        return JsonArray(ids.mapIndexed { i, id ->
            buildJsonObject {
                put("id", id)
                put("name", "${t.name} part ${i + 1}")
                if (synchronized(lock) { allPaused || id in pausedItems }) put("paused", true)
            }
        })
    }

    /** Every queue item it lists. */
    private fun queued(s: Source): Set<Int> = s.titles.flatMap { t -> items(s, t)?.map { it.jsonObject.getValue("id").jsonPrimitive.int }.orEmpty() }.toSet()

    private fun contentType() = if (broken(Breakage.NOT_JSON_TYPE)) ContentType.Text.Plain else ContentType.Application.Json

    private suspend fun ApplicationCall.json(body: JsonElement) = respondText(body.toString(), contentType(), HttpStatusCode.OK)

    private suspend fun ApplicationCall.error(status: Int, error: String, said: String? = null) {
        val code = HttpStatusCode.fromValue(status)
        if (broken(Breakage.ERRORS_AS_TEXT)) return respondText(said ?: error, ContentType.Text.Plain, code)
        respondText(buildJsonObject { put("error", error); said?.let { put("said", it) } }.toString(), contentType(), code)
    }

    private companion object {
        const val FIX_PAGE = "<title>Fake connector</title>Nothing to change in a fake."
        const val NOT_YET = "It's reading its titles again"
        const val NEEDS_ACCOUNT = "Add your provider's account on the connector's page"
        const val PASSWORD = "fake-source"
        val CODE_LIFE = 10.minutes
        const val WRONG_CODES = 5
        const val MAX_WRONG_AN_HOUR = 20
        const val DEFAULT_LIMIT = 500
        const val MAX_LIMIT = 1000
        const val EVENTS_PAGE = 100
        const val QUEUE_ITEMS = 9000
        const val PRUNED_YOUNG = 50
        const val MAX_KEY = 64
        const val TEST_EVENT_TAKES_MS = 50L
        const val SENDER_TICK_MS = 20L
        const val LIBRARY = "(library)"
        const val STREAMS = "(streams)"
        const val MEDIA_HEADER = "X-Fake-Key"
        val OLDER = Release("1.4.0", 14)
        val NEWER = Release("1.5.0", 15)
        const val UPDATE_BYTES = 34_000_000L
        val RESTART_AFTER = 100.milliseconds

        fun time(raw: String?): Instant? = raw?.takeIf { it.endsWith("Z") }?.let { runCatching { Instant.parse(it) }.getOrNull() }
    }
}

private val JsonObject.id get() = getValue("id").jsonPrimitive.int
private val JsonObject.name get() = getValue("description").jsonObject.getValue("name").jsonPrimitive.content
private val JsonObject.ids get() = getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content }
private fun JsonObject.string(key: String) = get(key)?.jsonPrimitive?.contentOrNull

/** The fake's made-up library: five shows and three films, with ids that skip about, as real ones do. */
private object Data {
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    fun shows(withAFilm: Boolean): List<JsonObject> {
        val shows = listOf(
            show(3, "Harbour Lights", mapOf("tvdb" to "300001", "tmdb" to "90001", "imdb" to "tt9000001")),
            show(5, "The Long Field", mapOf("tvdb" to "300002", "imdb" to "tt9000002")), // no TMDB id: never required
            show(8, "Quiet Station", mapOf("tvdb" to "300003", "tmdb" to "90003")),
            show(13, "North of Nowhere", mapOf("tvdb" to "300004", "tmdb" to "90004")),
            show(21, "Small Hours", mapOf("tmdb" to "90005", "anidb" to "4471")), // a catalogue the kit doesn't know
        )
        return if (withAFilm) shows + film(34, "A Film Among Shows", 2001) else shows
    }

    fun films() = listOf(film(2, "Paper Moonrise", 1998), film(4, "The Ninth Bridge", 2011), film(6, "Glasshouse", 2024))

    /** What `get` can find that isn't kept yet: a film (tmdb 70040) and a show (tvdb 300055), with nothing on disk. */
    fun catalogue(kind: String): List<JsonObject> = if (kind == "movie") {
        listOf(JsonObject(film(40, "Borrowed Light", 2019) - "file" - "fileAddedAt" + ("hasFile" to JsonPrimitive(false))))
    } else {
        val show = show(55, "Low Tide", mapOf("tvdb" to "300055", "tmdb" to "90055"))
        // With specials (season 0) and an announced season 3 with nothing aired, both of which "all" leaves out.
        val specials = buildJsonObject { put("number", 0); put("wanted", false); put("files", 0); put("aired", 2); put("total", 2) }
        val announced = buildJsonObject { put("number", 3); put("wanted", false); put("files", 0); put("aired", 0); put("total", 8) }
        val seasons = JsonArray(listOf(specials) + show.getValue("seasons").jsonArray + announced)
        listOf(JsonObject(show + ("hasFile" to JsonPrimitive(false)) + ("files" to JsonPrimitive(0)) + ("seasons" to seasons)))
    }

    private fun show(id: Int, name: String, ids: Map<String, String>) = buildJsonObject {
        put("id", id); put("kind", "show"); put("ids", JsonObject(ids.mapValues { JsonPrimitive(it.value) }))
        put("path", "/data/tv/$name"); put("wanted", true); put("hasFile", true); put("files", 4); put("aired", 6); put("ended", false)
        putJsonArray("seasons") {
            add(buildJsonObject { put("number", 1); put("wanted", true); put("files", 3); put("aired", 3); put("total", 3) })
            add(buildJsonObject { put("number", 2); put("wanted", true); put("files", 1); put("aired", 3); put("total", 4); put("airsNext", true) })
        }
        put("addedAt", "2026-11-02T18:00:00Z")
        putJsonObject("description") { put("name", name); put("year", 2020) }
    }

    private fun film(id: Int, name: String, year: Int) = buildJsonObject {
        put("id", id); put("kind", "movie"); putJsonObject("ids") { put("tmdb", "${70000 + id}"); put("imdb", "tt80000$id") }
        put("path", "/data/movies/$name ($year)"); put("file", "/data/movies/$name ($year)/$name.mkv")
        put("fileAddedAt", "2026-11-03T18:00:00Z"); put("wanted", true); put("hasFile", true)
        putJsonObject("quality") { put("id", 4); put("name", "HD-1080p") }
        putJsonObject("description") { put("name", name); put("year", year) }
    }

    fun episodes(show: JsonObject): List<JsonObject> {
        if (show.getValue("kind").jsonPrimitive.content != "show") return emptyList()
        val id = show.id
        return listOf(1 to 1, 1 to 2, 1 to 3, 2 to 1, 2 to 2, 2 to 3).mapIndexed { i, (season, number) ->
            buildJsonObject {
                put("id", id * 100 + i + 1); put("title", id); put("season", season); put("number", number); put("wanted", true)
                if (i < 4) { put("file", "${show.string("path")}/Season $season/E$number.mkv"); put("fileId", id * 100 + i + 1) }
                putJsonObject("description") { put("name", "Episode $number") }
            }
        }
    }

    fun files(title: JsonObject): List<JsonObject> =
        if (title.getValue("kind").jsonPrimitive.content == "movie") {
            listOfNotNull(title.string("file")?.let { file -> buildJsonObject { put("id", title.id * 10); put("path", file); put("sizeBytes", 4_000_000_000) } })
        } else {
            episodes(title).filter { it["file"] != null }.map { e ->
                buildJsonObject {
                    put("id", e.getValue("fileId").jsonPrimitive.int); put("path", e.string("file")!!); put("sizeBytes", 1_000_000_000)
                    put("season", e.getValue("season").jsonPrimitive.int); put("numbers", buildJsonArray { add(e.getValue("number")) })
                }
            }
        }

    fun imports(titles: List<JsonObject>): List<JsonObject> = titles.take(2).mapIndexed { i, t ->
        buildJsonObject { put("title", t.id); put("name", t.name); put("ids", t.getValue("ids")); put("at", now.minus((i + 1) * 2L, ChronoUnit.DAYS).toString()) }
    } + buildJsonObject { put("title", titles.last().id); put("at", now.minus(30, ChronoUnit.DAYS).toString()) }

    /** [count] events of a source: a download changing, an import, and files gone. */
    fun events(titles: List<JsonObject>, count: Int, age: Duration = Duration.ZERO, withEpisodes: Boolean = true): List<JsonObject> {
        val start = now.minusSeconds(age.inWholeSeconds)
        return (0 until count).map { i ->
            val at = start.plusSeconds(i.toLong()).toString()
            val title = titles[i % titles.size]
            when (i % 3) {
                0 -> buildJsonObject { put("at", at); put("type", "changed"); put("title", title.id) }
                1 -> buildJsonObject {
                    put("at", at); put("type", "imported"); put("title", title.id)
                    // A show's import lists its episodes (§7).
                    if (withEpisodes) putJsonArray("episodes") { add(buildJsonObject { put("season", 1); put("number", 1); put("id", title.id * 100 + 1) }) }
                }
                else -> buildJsonObject { put("at", at); put("type", "files_gone"); putJsonArray("paths") { add(JsonPrimitive("${title.string("path")}/gone-$i.mkv")) } }
            }
        }
    }

    // Its stream sources (§6.7): films and shows to play, some not yet, each stream on the fake's own address.

    /** Each stream's form, by its film's or episode's id. */
    val FORMS = mapOf(7 to "file", 9 to "hls", 10 to "dash", 2201 to "hls", 2202 to "file")
    val EXTENSIONS = mapOf("file" to "mp4", "hls" to "m3u8", "dash" to "mpd")

    /** A file stream's bytes: 4 KB, so a range of the first 1024 is a part of it. */
    val MEDIA = ByteArray(4096) { (it % 251).toByte() }
    val PLAYLIST = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nsegment0.ts\n#EXT-X-ENDLIST\n"
    val MANIFEST = """<?xml version="1.0" encoding="UTF-8"?>
        |<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">
        |  <Period><AdaptationSet mimeType="video/mp4"><Representation id="1" bandwidth="1000"><BaseURL>10.mp4</BaseURL></Representation></AdaptationSet></Period>
        |</MPD>
        |""".trimMargin()

    /** Films to play now (a file, a playlist, a manifest) and one not yet; [wanted], broken, one is wanted. */
    /** [credits]: its listings give a playable's credit and licence (revision 3). */
    fun streamFilms(wanted: Boolean, credits: Boolean) = listOf(
        streamFilm(7, "Open Water", 2016, "7-a", credits),
        streamFilm(9, "Night Ferry", 2019, "9-c", credits).let { if (wanted) JsonObject(it + ("wanted" to JsonPrimitive(true))) else it },
        streamFilm(10, "Paper Lanterns", 2021, "10-a", credits),
        streamFilm(11, "Coming Up", 2027, null, credits),
    )

    private fun streamFilm(id: Int, name: String, year: Int, version: String?, credits: Boolean) = buildJsonObject {
        put("id", id); put("kind", "movie"); putJsonObject("ids") { put("tmdb", "${71000 + id}") }
        put("wanted", false); put("hasFile", version != null); put("addedAt", "2026-12-01T18:00:00Z")
        putJsonObject("description") { put("name", name); put("year", year) }
        version?.let { putJsonObject("playable") { put("version", it); put("lengthMs", 4000); if (credits) credit(id) } }
    }

    /** A show with nothing to play yet, and one with two episodes to play and a third not yet. */
    fun streamShows(miscounted: Boolean, playable: Boolean) =
        listOf(streamShow(20, "Signal Hill", 0), streamShow(22, "The Lamplighters", if (!playable) 0 else if (miscounted) 3 else 2))

    private fun streamShow(id: Int, name: String, playable: Int) = buildJsonObject {
        put("id", id); put("kind", "show"); putJsonObject("ids") { put("tvdb", "${310000 + id}") }
        put("wanted", false); put("hasFile", playable > 0); put("files", playable); put("aired", 3); put("ended", false)
        putJsonArray("seasons") { add(buildJsonObject { put("number", 1); put("wanted", false); put("files", playable); put("aired", 3); put("total", 3) }) }
        put("addedAt", "2026-12-01T18:00:00Z")
        putJsonObject("description") { put("name", name); put("year", 2025) }
    }

    fun streamEpisodes(show: JsonObject, wanted: Boolean, playable: Boolean, credits: Boolean): List<JsonObject> = (1..3).map { number ->
        val id = show.id * 100 + number
        buildJsonObject {
            put("id", id); put("title", show.id); put("season", 1); put("number", number); put("wanted", wanted && number == 3)
            putJsonObject("description") { put("name", "Episode $number") }
            if (playable && id in FORMS) putJsonObject("playable") { put("version", "$id-a"); put("lengthMs", 4000); if (credits) credit(id) }
        }
    }

    /** What changed in each stream source as it was paired (§7). */
    fun streamEvents(): Map<String, List<JsonObject>> = mapOf(
        "stream-films" to listOf(buildJsonObject { put("at", now.toString()); put("type", "playable_changed"); put("title", 7) }),
        "stream-shows" to listOf(
            buildJsonObject { put("at", now.toString()); put("type", "playable_changed"); put("title", 22); putJsonArray("episodes") { add(JsonPrimitive(2201)) } },
            buildJsonObject { put("at", now.plusSeconds(1).toString()); put("type", "playable_changed"); put("title", 22); putJsonArray("episodes") { add(JsonPrimitive(2202)) } },
        ),
    )

    fun upcoming(titles: List<JsonObject>): List<JsonObject> = listOf(
        buildJsonObject { put("title", titles.first().id); put("season", 2); put("number", 4); put("at", now.plus(2, ChronoUnit.DAYS).toString()) },
        buildJsonObject { put("title", titles.first().id); put("at", now.plus(90, ChronoUnit.DAYS).toString()) },
    )
}

/** A stream's credit and licence (§6.7), the same in its listing and its play unless [extra] makes them differ. */
private fun kotlinx.serialization.json.JsonObjectBuilder.credit(id: Int, extra: String = "") {
    put("credit", "Example film $id, Example Pictures. CC BY 3.0.$extra")
    put("licence", "https://creativecommons.org/licenses/by/3.0/")
}
