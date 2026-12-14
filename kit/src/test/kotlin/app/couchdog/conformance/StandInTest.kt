package app.couchdog.conformance

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The stand-in Couchdog answers batches as §7 says Couchdog does, and blames the connector only for its own. */
class StandInTest {
    private val eventsToken = "e".repeat(40)
    private val standIn = StandIn(eventsToken).apply {
        connectorToken = "c".repeat(40)
        expect(mapOf("kit-shows" to "shows-1"))
        log("shows-1").moveTo(StandIn.Stage.TAKING)
    }
    private val started = standIn.start(0, "127.0.0.1", https = false)
    private val wire = Wire(started.address, null)

    @AfterTest
    fun stop() = started.stop()

    private fun send(token: String?, sourceId: String = "kit-shows", vararg events: JsonObject, stream: String = "shows-1") =
        wire.call("POST", "/couchdog/v1/sources/$sourceId/events", 5.seconds, token = token, body = buildJsonObject {
            put("stream", stream)
            put("events", buildJsonArray { events.forEach { add(it) } })
        })

    private fun event(seq: Int, type: String = "changed") = buildJsonObject { put("seq", seq); put("at", "2026-12-13T20:00:00Z"); put("type", type) }

    @Test
    fun `a token it never gave out is refused, and not blamed on the connector`() {
        assertEquals(401, send("x".repeat(40), events = arrayOf(event(1))).status)
        assertEquals(1, standIn.noise)
        assertTrue(standIn.strays.isEmpty())
    }

    @Test
    fun `Couchdog's token for the connector, sent as the events token, is the connector's mistake`() {
        assertEquals(401, send("c".repeat(40), events = arrayOf(event(1))).status)
        assertEquals(1, standIn.strays.size)
    }

    @Test
    fun `an event it can't read is taken and skipped, and the batch goes on`() {
        val unreadable = buildJsonObject { put("seq", 2); put("at", "2026-12-13T20:00:00Z"); put("type", "imported") }
        val answer = send(eventsToken, events = arrayOf(event(1), unreadable, event(3)))
        assertEquals(200, answer.status)
        assertEquals(JsonPrimitive(3), (answer.json as JsonObject)["taken"])
        assertEquals(listOf(1L, 3L), standIn.log("shows-1").events.keys.toList())
        assertEquals(1, standIn.log("shows-1").problems.size)
    }

    @Test
    fun `the right token for a source it wasn't paired for is forbidden`() {
        assertEquals(403, send(eventsToken, sourceId = "kit-films", events = arrayOf(event(1))).status)
    }

    @Test
    fun `after the kit unpairs, its events token is unknown_stream, so the connector stops`() {
        standIn.revoke()
        val answer = send(eventsToken, events = arrayOf(event(1)))
        assertEquals(409, answer.status)
        assertEquals("unknown_stream", (answer.json as JsonObject)["error"]?.let { (it as JsonPrimitive).content })
    }
}

class StandInClockTest {
    @Test
    fun `a source that sent no pairedAt is read from an hour before this machine's time at pairing`() {
        val standIn = StandIn("e".repeat(40))
        val before = java.time.Instant.now()
        standIn.expect(mapOf("kit-shows" to "shows-1"))
        val gap = java.time.Duration.between(standIn.pairedAt, before)
        assertTrue(gap >= java.time.Duration.ofMinutes(59) && gap <= java.time.Duration.ofMinutes(61), "$gap")
    }

    @Test
    fun `a source's own pairedAt is kept as it said it`() {
        val standIn = StandIn("e".repeat(40))
        val said = java.time.Instant.parse("2026-12-13T20:00:00Z")
        standIn.expect(mapOf("kit-shows" to "shows-1"), said)
        assertEquals(said, standIn.pairedAt)
    }
}
