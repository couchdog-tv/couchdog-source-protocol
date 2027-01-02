package app.couchdog.conformance

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Couchdog's only folder, as the kit says it to see what a connector does with folders Couchdog doesn't have. */
internal val NOWHERE = listOf("/couchdog-kit-nowhere")

/**
 * Couchdog's folders changing after pairing (§5, revision 11): `POST /couchdog/v1/folders`, which a connector whose
 * health has `folders` takes. Told Couchdog has none of its folders, then of the kit's own again: only this pairing
 * changes, and it ends as it was.
 */
internal class FoldersCall(
    private val wire: Wire,
    private val token: String,
    private val paired: List<Paired>,
    private val options: Options,
    private val report: Report,
    private val revision: Int,
) {
    private val timeouts = options.timeouts

    fun run() {
        report.section("Couchdog's folders changing (§5)")
        report.check("folders.call", "§5", "POST /couchdog/v1/folders: told Couchdog's folders, each source answers those of its own among them") {
            if (revision < HEALTH_REVISION) skip("it's written to revision $revision, before this call (revision $HEALTH_REVISION)")
            val says = paired.filter { !it.givesStream }.any { s ->
                val health = wire.call("GET", "/couchdog/v1/sources/${s.sourceId}/health", timeouts.health, token = token)
                (health.json as? JsonObject)?.obj("folders") != null
            }
            if (!says) skip("its health has no folders, so Couchdog never makes this call")
            each { refused(tell(options.roots, null), "unauthorized") }
            try {
                each {
                    val none = rootsAfter(NOWHERE)
                    expect(none.values.all { it.isEmpty() }) { "told Couchdog's only folder is $NOWHERE, it answered $none: a folder Couchdog doesn't have is left out" }
                }
            } finally {
                each {
                    val again = rootsAfter(options.roots)
                    val before = paired.associate { it.key to it.roots.toSet() }
                    expect(again == before) { "told the folders it paired with again, it answered $again, and it paired with $before" }
                }
            }
        }
    }

    private fun tell(roots: List<String>, token: String?) = wire.call(
        "POST", "/couchdog/v1/folders", timeouts.read, token = token,
        body = buildJsonObject {
            putJsonObject("space") {
                put("kind", options.space)
                put("roots", JsonArray(roots.map(::JsonPrimitive)))
            }
        },
    )

    private fun Checking.rootsAfter(roots: List<String>): Map<String, Set<String>> {
        val sources = validObject(tell(roots, token), "calls.json#/\$defs/FoldersAnswer").objects("sources")
        expect(sources.map { it.string("key")!! }.sorted() == paired.map { it.key }.sorted()) { "it answered for ${sources.map { it.string("key") }}, paired as ${paired.map { it.key }}" }
        return sources.associate { it.string("key")!! to it.strings("roots").toSet() }
    }
}
