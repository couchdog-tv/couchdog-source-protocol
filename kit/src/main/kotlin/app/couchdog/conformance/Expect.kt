package app.couchdog.conformance

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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
    "path_mismatch" to 409, "unknown_stream" to 409,
    "gone" to 410, "code_expired" to 410,
    "too_many" to 429,
    "unsupported" to 501,
    "not_ready" to 503,
)

private const val MAX_SHOWN = 160

private fun Answer.said(): String {
    val body = json as? JsonObject
    val error = body?.get("error")?.jsonPrimitive?.contentOrNull
    val said = body?.get("said")?.jsonPrimitive?.contentOrNull
    return listOfNotNull(error, said?.let { "\"$it\"" }).joinToString(" ").ifEmpty { text.take(MAX_SHOWN) }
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
    if (!answer.ok) fail("$answer (${answer.said()}), expected an answer")
    isJson(answer)
    val json = answer.json ?: fail("$answer with a body that isn't JSON: ${answer.text.take(MAX_SHOWN)}")
    val problems = Schemas.problems(answer.text, target)
    if (problems.isNotEmpty()) fail("${answer.method} ${answer.path}: not a valid $target: ${problems.joinToString("; ")}")
    return json
}

fun Checking.validObject(answer: Answer, target: String): JsonObject = valid(answer, target).jsonObject

/**
 * [answer] refuses with [error] and its status (§6.6), its body a valid `Error`. [alsoFine] names other errors
 * the spec allows here.
 */
fun Checking.refused(answer: Answer, error: String, vararg alsoFine: String) {
    val allowed = listOf(error) + alsoFine
    val statuses = allowed.map { ERROR_STATUS.getValue(it) }.toSet()
    if (answer.status !in statuses) {
        fail("$answer (${answer.said()}), expected ${allowed.joinToString(" or ") { "${ERROR_STATUS[it]} $it" }}")
    }
    isJson(answer)
    if (answer.json == null) fail("$answer with a body that isn't JSON (an Error is expected): ${answer.text.take(MAX_SHOWN)}")
    val problems = Schemas.problems(answer.text, "types.json#/\$defs/Error")
    if (problems.isNotEmpty()) fail("$answer: not a valid Error: ${problems.joinToString("; ")}")
    val named = answer.json!!.jsonObject["error"]!!.jsonPrimitive.content
    expect(named in allowed) { "$answer naming $named, expected ${allowed.joinToString(" or ")}" }
}

// Reading what's already been checked against its schema.
fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray)?.map { it.jsonObject }.orEmpty()
fun JsonObject.strings(key: String): List<String> = (get(key) as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
fun JsonObject.ints(key: String): List<Int> = (get(key) as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty()
fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
fun JsonObject.stringMap(key: String): Map<String, String> = obj(key)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()

/** [path] is [root] or inside it, by whole segments (§5: `/data/tv/Anime` is in `/data/tv`, `/data/tv2` isn't). */
fun inside(path: String, root: String): Boolean {
    val r = root.trimEnd('/')
    return r.isEmpty() || path == r || path.startsWith("$r/")
}
