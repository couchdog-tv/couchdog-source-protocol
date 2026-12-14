package app.couchdog.conformance

import app.couchdog.conformance.fake.Breakage
import app.couchdog.conformance.fake.FakeSource
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The kit passes a connector that keeps to the spec, and fails one broken in each way it checks. */
class KitTest {
    private val quick = Timeouts(health = 700.milliseconds, read = 5.seconds)

    private fun run(fake: FakeSource, https: Boolean = false, check: (String?) -> String? = { it }): Report {
        val started = fake.start(https = https)
        val lines = mutableListOf<String>()
        try {
            val report = Report { lines += it }
            Kit(Options(started.address, fake.code, check = check(started.check), timeouts = quick), report).run()
            return report
        } finally {
            started.stop()
            println(lines.joinToString("\n"))
        }
    }

    private fun Report.outcome(id: String) = results.filter { it.id == id || it.id.endsWith(".$id") }.map { it.outcome }

    @Test
    fun `a connector that keeps to the spec passes every check`() {
        val report = run(FakeSource())
        val failed = report.results.filter { it.outcome == Outcome.FAIL }
        assertTrue(failed.isEmpty(), "failed: ${failed.joinToString { "${it.id} ${it.problems}" }}")
        // Everything ran: both sources' reads, the pieces each lists and doesn't, tokens and unpairing.
        for (id in listOf("handshake.answers", "pairing.pairs", "pairing.answer-lost", "pairing.code-used-once", "shows.titles.pages",
            "shows.episodes.show", "films.disk", "shows.downloads.status", "films.qualities", "films.lookup", "shows.lookup-tvdb",
            "shows.unsupported", "films.unsupported", "shows.paths", "auth.other-source", "pairing.unpair")) {
            assertEquals(listOf(Outcome.PASS), report.outcome(id), id)
        }
    }

    @Test
    fun `over HTTPS, it pairs once the certificate's check is the one shown`() {
        val report = run(FakeSource(), https = true)
        assertEquals(listOf(Outcome.PASS), report.outcome("transport.certificate"))
        assertEquals(0, report.failed, report.results.filter { it.outcome == Outcome.FAIL }.toString())
    }

    @Test
    fun `over HTTPS, another check stops it before anything is sent`() {
        val report = run(FakeSource(), https = true) { "AAAAAAAA" }
        assertEquals(listOf(Outcome.FAIL), report.outcome("transport.certificate"))
        assertEquals(1, report.results.size)
    }

    @ParameterizedTest
    @EnumSource(Breakage::class)
    fun `a broken connector fails the check for what's broken`(breakage: Breakage) {
        val report = run(FakeSource(setOf(breakage), slow = 1500.milliseconds))
        val outcomes = report.outcome(breakage.fails)
        assertTrue(Outcome.FAIL in outcomes, "${breakage.flag} should fail ${breakage.fails}, got $outcomes")
    }
}
