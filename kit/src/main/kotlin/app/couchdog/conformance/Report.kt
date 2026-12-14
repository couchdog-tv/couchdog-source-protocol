package app.couchdog.conformance

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class Outcome { PASS, FAIL, SKIP }

/** One check's result: [id] is stable (tests and CI name it), [spec] the section it checks, [what] in plain words. */
@Serializable
data class Result(val id: String, val spec: String, val what: String, val outcome: Outcome, val problems: List<String> = emptyList())

/** A check found a problem it can't go on past: what's said so far, and this. */
class CheckFailed(message: String) : Exception(message)

/** A check that doesn't apply, or can't be made here, and why. */
class Skipped(message: String) : Exception(message)

/** The kit can't go on (no handshake, no pairing): what's been checked so far stands. */
class Stop(message: String) : Exception(message)

/** Inside one check: [expect] notes a problem and goes on; [fail] notes one and ends the check. */
class Checking {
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

/** What a run found, printed as it goes ([out]) and kept for the summary and `--json`. */
class Report(private val out: (String) -> Unit = ::println) {
    val results = mutableListOf<Result>()
    val failed get() = results.count { it.outcome == Outcome.FAIL }

    fun section(name: String) = out("\n$name")

    fun note(line: String) = out("  $line")

    /** Runs [body] as the check [id]: it passes unless it noted a problem, failed or threw. */
    fun <T> check(id: String, spec: String, what: String, body: Checking.() -> T): T? {
        val checking = Checking()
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
        }
        add(Result(id, spec, what, outcome, checking.problems.toList()))
        return if (outcome == Outcome.PASS) value else null
    }

    private fun add(result: Result) {
        results += result
        val mark = when (result.outcome) {
            Outcome.PASS -> "pass"
            Outcome.FAIL -> "FAIL"
            Outcome.SKIP -> "skip"
        }
        out("  $mark  ${result.what}  [${result.id}, ${result.spec}]")
        result.problems.take(SHOWN).forEach { out("        - $it") }
        if (result.problems.size > SHOWN) out("        - and ${result.problems.size - SHOWN} more")
    }

    fun summary(): String {
        val passed = results.count { it.outcome == Outcome.PASS }
        val skipped = results.count { it.outcome == Outcome.SKIP }
        return "$passed passed, $failed failed, $skipped skipped"
    }

    fun json(): String = JSON.encodeToString(results.toList())

    private companion object {
        const val SHOWN = 8
        val JSON = Json { prettyPrint = true }
    }
}
