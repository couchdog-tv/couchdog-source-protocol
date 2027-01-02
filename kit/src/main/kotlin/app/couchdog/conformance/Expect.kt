package app.couchdog.conformance

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Each `error` and its status (§6.6). */
val ERROR_STATUS = mapOf(
    "bad_request" to 400, "unknown_source" to 400,
    "unauthorized" to 401, "wrong_code" to 401,
    "forbidden" to 403,
    "not_found" to 404,
    "cannot" to 409, "idempotency_conflict" to 409, "in_progress" to 409, "cannot_adopt" to 409,
    "path_mismatch" to 409, "unknown_stream" to 409, "play_limit" to 409,
    "gone" to 410, "code_expired" to 410,
    "too_many" to 429,
    "not_in_region" to 451,
    "unsupported" to 501,
    "not_ready" to 503,
)

private const val MAX_SHOWN = 160

/** Some of [text], to quote: its tokens taken out first, so cutting it short never leaves part of one. */
private fun Checking.quote(text: String) = scrub(text).take(MAX_SHOWN)

private fun Checking.said(answer: Answer): String {
    val body = answer.json as? JsonObject
    val error = (body?.get("error") as? JsonPrimitive)?.contentOrNull
    val said = (body?.get("said") as? JsonPrimitive)?.contentOrNull
    return quote(listOfNotNull(error, said?.let { "\"$it\"" }).joinToString(" ").ifEmpty { answer.text })
}

/** JSON is sent as `application/json` (§1). */
private fun Checking.isJson(answer: Answer) {
    expect(answer.contentType?.substringBefore(';')?.trim()?.lowercase() == "application/json") {
        "$answer with Content-Type ${answer.contentType ?: "(none)"}, not application/json (§1)"
    }
}

/**
 * [answer] is a success whose body is valid as [target] (a schema in `schemas/`): its JSON, else the check fails here
 * (a refusal, a body that isn't JSON or isn't the protocol).
 */
fun Checking.valid(answer: Answer, target: String): JsonElement {
    if (!answer.ok) fail("$answer (${said(answer)}), expected an answer")
    isJson(answer)
    val json = answer.json ?: fail("$answer with a body that isn't JSON: ${quote(answer.text)}")
    val problems = Schemas.problems(answer.text, target)
    if (problems.isNotEmpty()) fail("${answer.method} ${answer.path}: not a valid $target: ${problems.joinToString("; ")}")
    return json
}

fun Checking.validObject(answer: Answer, target: String): JsonObject = valid(answer, target).jsonObject

/**
 * [answer] has one of [statuses], a refusal among them (`409` answers an `Update` too, §9), and its body is a valid
 * [target] object.
 */
fun Checking.validObject(answer: Answer, target: String, statuses: Set<Int>): JsonObject {
    if (answer.status !in statuses) fail("$answer (${said(answer)}), expected ${statuses.joinToString(" or ")}")
    isJson(answer)
    val json = answer.json as? JsonObject ?: fail("$answer with a body that isn't a JSON object: ${quote(answer.text)}")
    val problems = Schemas.problems(answer.text, target)
    if (problems.isNotEmpty()) fail("${answer.method} ${answer.path}: not a valid $target: ${problems.joinToString("; ")}")
    return json
}

/**
 * [answer] refuses with [error] and its status (§6.6), its body a valid `Error`. [alsoFine] names other errors
 * the spec allows here.
 */
fun Checking.refused(answer: Answer, error: String, vararg alsoFine: String) {
    val allowed = listOf(error) + alsoFine
    val statuses = allowed.map { ERROR_STATUS.getValue(it) }.toSet()
    if (answer.status !in statuses) {
        fail("$answer (${said(answer)}), expected ${allowed.joinToString(" or ") { "${ERROR_STATUS[it]} $it" }}")
    }
    isJson(answer)
    if (answer.json == null) fail("$answer with a body that isn't JSON (an Error is expected): ${quote(answer.text)}")
    val problems = Schemas.problems(answer.text, "types.json#/\$defs/Error")
    if (problems.isNotEmpty()) fail("$answer: not a valid Error: ${problems.joinToString("; ")}")
    val named = answer.json!!.jsonObject["error"]!!.jsonPrimitive.content
    expect(named in allowed) { "$answer naming $named, expected ${allowed.joinToString(" or ")}" }
}

// Reading what's already been checked against its schema. An integer the schemas take but Couchdog can't read as one
// (`12.0`, or past 32 bits) fails the check, naming it, rather than the kit.
fun JsonObject.int(key: String): Int? = long(key)?.let {
    if (it !in Int.MIN_VALUE..Int.MAX_VALUE) throw CheckFailed("$key is $it, past 2147483647 (§4)")
    it.toInt()
}

fun JsonObject.long(key: String): Long? {
    val value = get(key) as? JsonPrimitive ?: return null
    if (value is JsonNull) return null
    return value.longOrNull ?: throw CheckFailed("$key is ${value.content}, not an integer written as one (§1)")
}

fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray)?.map { it.jsonObject }.orEmpty()
fun JsonObject.strings(key: String): List<String> = (get(key) as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
fun JsonObject.ints(key: String): List<Int> = (get(key) as? JsonArray)?.map { e ->
    (e as? JsonPrimitive)?.longOrNull?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt() ?: throw CheckFailed("$key holds $e, not a 32-bit integer (§1)")
}.orEmpty()
fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toBooleanStrictOrNull()
fun JsonObject.stringMap(key: String): Map<String, String> = obj(key)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()

/*
 * Paths as Couchdog compares them (its `insideRoots`, `isPathIn` and `hasDotSegment`; §5): by whole segments
 * (`/data/tv/Anime` is in `/data/tv`, `/data/tv2` isn't), a Windows path by either slash with its letters' case not
 * counting, and never through `.` or `..`. A root of `/` holds every absolute POSIX path, and nothing else.
 */

/** [path] is inside one of [roots], and neither steps through `.` or `..`. */
fun insideRoots(path: String, roots: List<String>): Boolean =
    !hasDotSegment(path) && roots.any { !hasDotSegment(it) && isPathIn(path, it) }

fun hasDotSegment(path: String): Boolean = path.split('/', BACKSLASH).any { it == "." || it == ".." }

/** Whether [path] is [folder] itself or inside it. */
fun isPathIn(path: String, folder: String): Boolean {
    val windows = isWindowsPath(folder) || isWindowsPath(path)
    val p = if (windows) path.replace(BACKSLASH, '/') else path
    val f = (if (windows) folder.replace(BACKSLASH, '/') else folder).trimEnd('/')
    return p.equals(f, ignoreCase = windows) || p.startsWith("$f/", ignoreCase = windows)
}

/** Whether [a] and [b] are one folder, as Couchdog compares them. */
fun samePath(a: String, b: String): Boolean = isPathIn(a, b) && isPathIn(b, a)

/** A drive's path (`D:\Media`, `D:/Media`) or a share's (`\\nas\media`). */
fun isWindowsPath(path: String): Boolean =
    (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == BACKSLASH || path[2] == '/')) ||
        path.startsWith("$BACKSLASH$BACKSLASH")

private const val BACKSLASH = '\u005c'
