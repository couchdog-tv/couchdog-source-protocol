package app.couchdog.conformance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The kit's schema checks agree with `scripts/check.py`: every example in `examples/` is valid as the schema its
 * `$schema` names, and every one in `examples/invalid/` is refused, formats included.
 */
class SchemasTest {
    private val examples = File(javaClass.getResource("/examples")!!.toURI())

    private fun check(file: File): List<String> {
        val example = Json.parseToJsonElement(file.readText()).jsonObject
        val target = example.getValue(SCHEMA).jsonPrimitive.content
        return Schemas.problems(JsonObject(example - SCHEMA).toString(), target)
    }

    @Test
    fun `every example is valid`() {
        val files = examples.listFiles { f -> f.isFile && f.name.endsWith(".json") }!!.sorted()
        assertTrue(files.size >= 10)
        for (f in files) check(f).takeIf { it.isNotEmpty() }?.let { fail("${f.name}: $it") }
    }

    @Test
    fun `every invalid example is refused`() {
        val files = examples.resolve("invalid").listFiles()!!.sorted()
        assertTrue(files.size >= 10)
        for (f in files) if (check(f).isEmpty()) fail("invalid/${f.name} was accepted")
    }

    @Test
    fun `the certificate check is base32 of the SHA-256, upper case`() {
        // SHA-256 of nothing is e3b0c442…: its first 40 bits, 0xe3b0c44298, are 4OYMIQUY in base32.
        kotlin.test.assertEquals("4OYMIQUY", certificateCheck(ByteArray(0)))
    }

    private companion object {
        const val SCHEMA = "\$schema"
    }
}
