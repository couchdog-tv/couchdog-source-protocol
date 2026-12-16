package app.couchdog.conformance

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchema
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import java.util.concurrent.ConcurrentHashMap

/**
 * The protocol's JSON Schemas (`schemas/`, copied into the kit when it's built), checking formats as
 * `scripts/check.py` does: what the spec's own examples are checked with is what a connector's answers are.
 */
object Schemas {
    private const val BASE = "https://github.com/couchdog-tv/couchdog-source-protocol/schemas/v1/"
    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012) { builder ->
        builder.schemaMappers { it.mapPrefix(BASE, "classpath:schemas/") }
    }
    private val config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()
    private val loaded = ConcurrentHashMap<String, JsonSchema>()

    /** Whether [text] is JSON, read strictly. */
    fun isJson(text: String): Boolean = try {
        !mapper.readTree(text).isMissingNode
    } catch (e: JsonProcessingException) {
        false
    }

    /**
     * What's wrong with [json] as [target] (`calls.json#/$defs/TitlePage`, `handshake.json`), each as
     * "where: what"; empty when it's valid.
     */
    fun problems(json: String, target: String): List<String> {
        val schema = loaded.getOrPut(target) { factory.getSchema(SchemaLocation.of(BASE + target), config) }
        val node = try {
            mapper.readTree(json)
        } catch (e: JsonProcessingException) {
            return listOf("not JSON: ${e.originalMessage}")
        }
        return schema.validate(node).map { "${it.instanceLocation}: ${it.message}" }.sorted()
    }
}
