package app.couchdog.conformance

import app.couchdog.conformance.fake.Breakage
import app.couchdog.conformance.fake.FakeSource
import java.io.File
import kotlin.system.exitProcess

private val USAGE = """Couchdog source protocol conformance kit, version 1, revision ${Kit.REVISION}

Checks a connector against the spec as Couchdog meets it: it pairs with the connector, reads every source,
and unpairs.

  couchdog-conformance --address URL --code CODE [options]

    --address URL           the connector's address (http://host:port or https://host:port)
    --code CODE             the 6-digit pairing code the connector shows now (the run uses it up)
    --check CHECK           over HTTPS, the certificate check the connector shows beside its code
    --roots /a,/b           Couchdog's root folders (default /, which holds every path)
    --space KIND            library (default) or media_server
    --couchdog-address URL  where the connector is told to send events (default: an address that answers nothing)
    --sample N              titles of each source read one by one (default 5)
    --json FILE             also write the results as JSON
    --ci                    never ask anything (over HTTPS, --check is then needed)

  Exits 0 when every check passed, 1 when one failed, 2 when the kit couldn't run.

  couchdog-conformance fake-source [--port 8790] [--https] [--break NAME,...]

    A fake connector that passes, or with --break fails in one way (to see what a failure looks like):
    ${"$"}BREAKAGES
"""

fun main(args: Array<String>) {
    if (args.firstOrNull() == "fake-source") return fakeSource(args.drop(1))
    val flags = parse(args.toList(), switches = setOf("ci", "help"))
    if (flags == null || "help" in flags || flags["address"] == null || flags["code"] == null) {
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
        couchdogAddress = flags["couchdog-address"] ?: Options("", "").couchdogAddress,
        sample = flags["sample"]?.toIntOrNull() ?: 5,
    )
    // "§" as "spec ", so it reads the same in any console's code page.
    val report = Report { println(it.replace("§", "spec ")) }
    println("Couchdog conformance kit (major 1, revision ${Kit.REVISION}) against ${options.address}")
    Kit(options, report).run()
    println("\n${report.summary()}")
    flags["json"]?.let { File(it).writeText(report.json()) }
    exitProcess(if (report.failed > 0) 1 else 0)
}

private fun fakeSource(args: List<String>) {
    val flags = parse(args, switches = setOf("https")) ?: run {
        System.err.println(usage())
        exitProcess(2)
    }
    val breakages = flags["break"]?.split(',')?.map { name ->
        Breakage.entries.firstOrNull { it.flag == name.trim() } ?: run {
            System.err.println("No breakage $name. They are: ${Breakage.entries.joinToString { it.flag }}")
            exitProcess(2)
        }
    }.orEmpty().toSet()
    val fake = FakeSource(breakages)
    val started = fake.start(port = flags["port"]?.toIntOrNull() ?: 8790, https = "https" in flags, host = "0.0.0.0")
    println("Fake connector at ${started.address}${if (breakages.isEmpty()) "" else ", broken: ${breakages.joinToString { it.flag }}"}")
    started.check?.let { println("Certificate check: $it") }
    println("Pairing code: ${fake.code} (a new one is printed whenever it changes)")
    fake.onNewCode = { println("Pairing code: $it") }
    Thread.currentThread().join()
}

/** `--name value` and `--switch` arguments; null when they don't parse. */
private fun parse(args: List<String>, switches: Set<String>): Map<String, String>? {
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val name = args[i].removePrefix("--").takeIf { args[i].startsWith("--") } ?: return null
        if (name in switches) {
            out[name] = ""
            i += 1
        } else {
            out[name] = args.getOrNull(i + 1) ?: return null
            i += 2
        }
    }
    return out
}

private fun usage() = USAGE.replace("\$BREAKAGES", Breakage.entries.joinToString("\n    ") { "${it.flag}: ${it.what}" })
