package app.couchdog.conformance

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.CopyOnWriteArraySet

enum class Outcome { PASS, FAIL, SKIP }

/** One check's result: [id] is stable (tests and CI name it), [spec] the section it checks, [what] in plain words. */
@Serializable
data class Result(val id: String, val spec: String, val what: String, val outcome: Outcome, val problems: List<String> = emptyList())

/** A check found a problem it can't go on past: what's said so far, and this. */
class CheckFailed(message: String) : Exception(message)

/** A check that doesn't apply, or can't be made here, and why. */
class Skipped(message: String) : Exception(message)

/** The kit can't go on (no handshake, no pairing): what's been checked so far stands. */
open class Stop(message: String) : Exception(message)

/** Inside one check: [expect] notes a problem and goes on; [fail] notes one and ends the check. */
class Checking(
    /** Takes every token out of what a check quotes, before it's cut short ([Report.scrub]). */
    val scrub: (String) -> String = { it },
) {
    val problems = mutableListOf<String>()

    fun expect(ok: Boolean, problem: () -> String) {
        if (!ok) problems += problem()
    }

    fun fail(problem: String): Nothing = throw CheckFailed(problem)

    fun skip(why: String): Nothing = throw Skipped(why)

    /** Runs [part] of a check: a problem it fails with is noted, and the check goes on to its next part. */
    fun each(part: () -> Unit) {
        try {
            part()
        } catch (e: CheckFailed) {
            problems += e.message.orEmpty()
        } catch (e: Unanswered) {
            problems += e.message.orEmpty()
        }
    }
}


/**
 * What a run found, printed as it goes ([out]) and kept for the summary and `--json`. Nothing it prints or keeps
 * holds a token: each one the kit learns is a [secret], and any JSON field named like a token is blanked, whatever is
 * quoted.
 */
class Report(private val out: (String) -> Unit = ::println) {
    val results = mutableListOf<Result>()
    val failed get() = results.count { it.outcome == Outcome.FAIL }
    private val secrets = CopyOnWriteArraySet<String>()

    /** Why the kit couldn't judge the connector (too old for it, or a mistake of the kit's own): the run exits 2. */
    var cannotRun: String? = null

    /** The sources whose titles couldn't be checked, their list `not_ready` (§6.1): said beside the summary, so a run without them never reads as a pass. */
    val titlesNotChecked = mutableListOf<String>()

    fun secret(token: String) {
        if (token.isNotEmpty()) secrets += token
    }

    fun scrub(text: String): String =
        secrets.fold(TOKEN_FIELD.replace(text) { "\"${it.groupValues[1]}\":\"(not shown)\"" }) { t, secret -> t.replace(secret, "(a token, not shown)") }

    fun section(name: String) = out(scrub("\n$name"))

    fun note(line: String) = out(scrub("  $line"))

    /** Runs [body] as the check [id]: it passes unless it noted a problem, failed or threw. */
    fun <T> check(id: String, spec: String, what: String, body: Checking.() -> T): T? {
        val checking = Checking(::scrub)
        var value: T? = null
        val outcome = try {
            value = checking.body()
            if (checking.problems.isEmpty()) Outcome.PASS else Outcome.FAIL
        } catch (e: CheckFailed) {
            checking.problems += e.message.orEmpty()
            Outcome.FAIL
        } catch (e: Skipped) {
            checking.problems += e.message.orEmpty()
            Outcome.SKIP
        } catch (e: Unanswered) {
            checking.problems += e.message.orEmpty()
            Outcome.FAIL
        } catch (e: Stop) {
            throw e
        } catch (e: Exception) {
            // Whatever the connector answered, the run goes on: a check that can't read it fails, saying why.
            checking.problems += "the kit couldn't go on with what it was answered: $e"
            Outcome.FAIL
        }
        add(Result(id, spec, what, outcome, checking.problems.map(::scrub)))
        return if (outcome == Outcome.PASS) value else null
    }

    private fun add(result: Result) {
        results += result
        val mark = when (result.outcome) {
            Outcome.PASS -> "pass"
            Outcome.FAIL -> "FAIL"
            Outcome.SKIP -> "skip"
        }
        out(scrub("  $mark  ${result.what}  [${result.id}, ${result.spec}]"))
        result.problems.take(SHOWN).forEach { out("        - $it") }
        if (result.problems.size > SHOWN) out("        - and ${result.problems.size - SHOWN} more")
    }

    fun summary(): String {
        val passed = results.count { it.outcome == Outcome.PASS }
        val skipped = results.count { it.outcome == Outcome.SKIP }
        val unchecked = if (titlesNotChecked.isEmpty()) "" else ". NOT CHECKED, as their list is not_ready: the titles of ${titlesNotChecked.joinToString()}"
        return "$passed passed, $failed failed, $skipped skipped$unchecked"
    }

    fun json(): String = JSON.encodeToString(results.toList())

    private companion object {
        /** A JSON field whose name says it holds a token, and its value, closed or cut off at the end of the text. */
        val TOKEN_FIELD = Regex("\"([A-Za-z_]*[Tt]oken)\"\\s*:\\s*\"[^\"]*(\"|$)")
        const val SHOWN = 8
        val JSON = Json { prettyPrint = true }
    }
}
