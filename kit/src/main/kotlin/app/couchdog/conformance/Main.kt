package app.couchdog.conformance

import app.couchdog.conformance.fake.Breakage
import app.couchdog.conformance.fake.FakeSource
import java.io.File
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val USAGE = """Couchdog source protocol conformance kit, version 1, revision ${Kit.REVISION}

Checks a connector against the spec as Couchdog meets it: it pairs with the connector, reads every source,
takes its events with a stand-in Couchdog, and unpairs.

  couchdog-conformance --address URL --code CODE [options]

    --address URL           the connector's address (http://host:port or https://host:port)
    --code CODE             the 6-digit pairing code the connector shows now (the run uses it up)
    --check CHECK           over HTTPS, the certificate check the connector shows beside its code
    --roots /a,/b           Couchdog's root folders (default /, which holds every path)
    --space KIND            library (default) or media_server
    --couchdog-address URL  where the connector reaches the kit's stand-in Couchdog, which takes its events
                            (default: this machine's address on the way to the connector)
    --listen PORT           the port the stand-in Couchdog listens on (default: --couchdog-address's, or any)
    --couchdog-https        the stand-in Couchdog is reached over HTTPS, with a certificate the connector pins
    --may-act               act on the titles --act-on names, and nothing else: get, the same get again, search,
                            a rename preview, the quality it has, a season chosen as it is, then stop (each said)
    --act-on S:C:ID,...     the titles to act on, ones the source doesn't keep or want yet: a source's key, a
                            catalogue and its id (films:tmdb:603)
    --may-delete            with --may-act, also delete those titles at the end
    --may-update            ask a connector that updates itself to update: it gets its update, and once it's
                            ready, switches to it and restarts; the kit waits for it to come back
    --update-wait TIME      with --may-update, how long to keep asking while it gets its update (default 15m)
    --events-wait TIME      how long to wait for the connector's first events (5m, 90s; default 0: events
                            are checked when something happens in the connector during the run)
    --sample N              titles of each source read one by one (default 5)
    --json FILE             also write the results as JSON
    --ci                    never ask anything (over HTTPS, --check is then needed)

  Exits 0 when every check passed, 1 when one failed, 2 when the kit couldn't run.

  couchdog-conformance fake-source [--port 8789, or 8790 with --https] [--https] [--streams] [--read] [--problems] [--reading] [--lost]
      [--break NAME,...]

    A fake connector that passes, or with --break fails in one way (to see what a failure looks like).
    --streams adds two sources that give a stream (revision 2), as a stream breakage does.
    --read has its events read, not sent, and its page give each visitor a code (revision 6), as a read breakage does.
    --problems has things wrong in its health, with pages to put them right (revision 11); --reading, a first read under way;
    --lost, its titles lost and being read again, so its list isn't ready.
    The breakages:
    ${"$"}BREAKAGES
"""

fun main(args: Array<String>) {
    if (args.firstOrNull() == "fake-source") return fakeSource(args.drop(1))
    val flags = parse(args.toList(), switches = setOf("ci", "help", "couchdog-https", "may-act", "may-delete", "may-update"), values = setOf("address", "code", "check", "roots", "space", "couchdog-address", "sample", "json", "listen", "events-wait", "act-on", "update-wait"))
    val sample = flags?.get("sample")?.let { it.toIntOrNull()?.takeIf { n -> n >= 1 } ?: -1 } ?: 5
    val actOn = flags?.get("act-on")?.split(',')?.map(ActOn::parse).orEmpty()
    val listen = flags?.get("listen")?.let { it.toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: -1 } ?: 0
    val eventsWait = flags?.get("events-wait")?.let { Duration.parseOrNull(it) ?: it.toLongOrNull()?.seconds }?.takeIf { !it.isNegative() }
    val updateWait = flags?.get("update-wait")?.let { Duration.parseOrNull(it) ?: it.toLongOrNull()?.seconds }?.takeIf { it.isPositive() }
    if (flags == null || "help" in flags || flags["address"] == null || flags["code"] == null || sample < 1 || listen < 0 ||
        actOn.any { it == null } || (actOn.isNotEmpty() && "may-act" !in flags) || ("may-delete" in flags && "may-act" !in flags) ||
        (flags["events-wait"] != null && eventsWait == null) ||
        (flags["update-wait"] != null && (updateWait == null || "may-update" !in flags)) ||
        flags["space"]?.let { it !in setOf("library", "media_server") } == true
    ) {
        System.err.println(usage())
        exitProcess(2)
    }
    val ci = "ci" in flags
    val console = System.console()
    val options = Options(
        address = flags.getValue("address"),
        code = flags.getValue("code"),
        check = flags["check"],
        confirm = if (ci || console == null) {
            null
        } else {
            { check ->
                print("  Does the connector show the check $check beside its code? [y/N] ")
                console.readLine()?.trim()?.lowercase() in setOf("y", "yes")
            }
        },
        space = flags["space"] ?: "library",
        roots = flags["roots"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOf("/"),
        couchdogAddress = flags["couchdog-address"],
        listen = listen,
        mayAct = "may-act" in flags,
        actOn = actOn.filterNotNull(),
        mayDelete = "may-delete" in flags,
        mayUpdate = "may-update" in flags,
        updateWait = updateWait ?: 15.minutes,
        couchdogHttps = "couchdog-https" in flags,
        eventsWait = eventsWait ?: Duration.ZERO,
        sample = sample,
    )
    // "§" as "spec ", so it reads the same in any console's code page.
    val report = Report { println(it.replace("§", "spec ")) }
    println("Couchdog conformance kit (major 1, revision ${Kit.REVISION}) against ${options.address}")
    try {
        Kit(options, report).run()
    } catch (e: Exception) {
        // A mistake of the kit's own: what it found so far still stands, and the run says it couldn't finish.
        report.cannotRun = "the kit failed: $e"
        System.err.println(report.scrub("The kit failed: ${e.stackTraceToString()}"))
    }
    println("\n${report.summary()}${report.cannotRun?.let { ". The kit couldn't judge the connector: ${report.scrub(it)}" } ?: ""}")
    flags["json"]?.let { File(it).writeText(report.json()) }
    exitProcess(
        when {
            report.cannotRun != null -> 2
            report.failed > 0 -> 1
            else -> 0
        },
    )
}

private fun fakeSource(args: List<String>) {
    val flags = parse(args, switches = setOf("https", "streams", "read", "problems", "reading", "lost"), values = setOf("port", "break")) ?: run {
        System.err.println(usage())
        exitProcess(2)
    }
    val breakages = flags["break"]?.split(',')?.map { name ->
        Breakage.entries.firstOrNull { it.flag == name.trim() } ?: run {
            System.err.println("No breakage $name. They are: ${Breakage.entries.joinToString { it.flag }}")
            exitProcess(2)
        }
    }.orEmpty().toSet()
    val read = "read" in flags || breakages.any { it.reads }
    val fake = FakeSource(breakages, streams = "streams" in flags || breakages.any { it.streams }, events = if (read) "read" else null, eachVisitor = read,
        problems = "problems" in flags || breakages.any { it.problems }, reading = "reading" in flags, lost = "lost" in flags || breakages.any { it.reading })
    val started = fake.start(port = flags["port"]?.toIntOrNull() ?: if ("https" in flags) 8790 else 8789, https = "https" in flags, host = "0.0.0.0")
    println("Fake connector at ${started.address}${if (breakages.isEmpty()) "" else ", broken: ${breakages.joinToString { it.flag }}"}")
    started.check?.let { println("Certificate check: $it") }
    if (read) {
        println("Pairing code: open ${started.address}/ for one of your own")
    } else {
        println("Pairing code: ${fake.code} (a new one is printed whenever it changes)")
        fake.onNewCode = { println("Pairing code: $it") }
    }
    Thread.currentThread().join()
}

/** `--name value` and `--switch` arguments; null when they don't parse, or name an option there isn't. */
private fun parse(args: List<String>, switches: Set<String>, values: Set<String>): Map<String, String>? {
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val name = args[i].removePrefix("--").takeIf { args[i].startsWith("--") } ?: return null
        if (name in switches) {
            out[name] = ""
            i += 1
        } else {
            if (name !in values) return null
            out[name] = args.getOrNull(i + 1) ?: return null
            i += 2
        }
    }
    return out
}

private fun usage() = USAGE.replace("\$BREAKAGES", Breakage.entries.joinToString("\n    ") { "${it.flag}: ${it.what}" })
