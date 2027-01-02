package tr.pulsar.v3.harness

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * CLI: run | live | gate | audit | list.
 * Exit kodları (HARNESS-JVM §1.2): 0 PASS · 1 hard FAIL · 2 kullanım ·
 * 3 ortam/sözleşme · 4 tüm senaryolar SKIP.
 */
fun main(args: Array<String>) {
    val code = try {
        runCli(args)
    } catch (e: UsageException) {
        System.err.println("kullanım hatası: ${e.message}")
        2
    } catch (e: FixtureAbsent) {
        System.err.println("ortam hatası: ${e.message}")
        3
    } catch (e: EnvironmentException) {
        System.err.println("ortam hatası: ${e.message}")
        3
    } catch (e: Exception) {
        System.err.println("harness hatası: ${e.message}")
        3
    }
    kotlin.system.exitProcess(code)
}

private fun runCli(args: Array<String>): Int {
    val command = args.firstOrNull() ?: throw UsageException("komut gerekli: run|live|gate|audit|list")
    val parsed = parseArgs(args.drop(1))
    return when (command) {
        "run" -> cmdRun(parsed)
        "live" -> cmdLive(parsed)
        "gate" -> cmdGate(parsed)
        "audit" -> AuditCli.run(parsed)
        "list" -> cmdList(parsed)
        else -> throw UsageException("bilinmeyen komut: $command")
    }
}

/**
 * `live --source <key> --dataset <sources.json> --out <dir> [--level ...] [--scenarios ...]`
 * Gerçek HTTP ile koşar; çıktı `<out>/<sanitize(key)>/{evidence.json,report.md}`.
 */
private fun cmdLive(parsed: Args): Int {
    val sourceKey = parsed.value("source") ?: throw UsageException("--source <source_key> gerekli")
    val dataset = Paths.get(parsed.value("dataset") ?: Paths.get("v3", "data", "sources.json").toString())
    val outRoot = Paths.get(parsed.value("out") ?: Paths.get(".work", "v3", "livetest").toString())
    val level = parsed.value("level") ?: "normal"
    if (level != "smoke" && level != "normal" && level != "strict") {
        throw UsageException("geçersiz --level: $level")
    }
    val selected = parsed.value("scenarios")
    val ids = if (selected != null) scenarioSelection(selected, level) else LiveRunner.LIVE_SCENARIOS
    val profilePath = parsed.value("profile")?.let { Paths.get(it) }
    val run = LiveRunner.execute(
        datasetPath = dataset,
        sourceKey = sourceKey,
        outRoot = outRoot,
        level = level,
        scenarioIds = ids,
        profilePath = profilePath,
        engineOverride = parsed.value("engine"),
    )
    printRun(run, LiveRunner.outputDir(outRoot, sourceKey), parsed.flag("json-only"))
    return exitCodeFor(run.gate)
}

private fun cmdRun(parsed: Args): Int {
    val replay = parsed.value("replay")
    if (replay == null) {
        System.err.println("canlı koşu bu iskelette yok; --replay <fixture-dizini> zorunlu")
        return 3
    }
    val level = parsed.value("level") ?: "normal"
    if (level != "smoke" && level != "normal" && level != "strict") {
        throw UsageException("geçersiz --level: $level")
    }
    val sourceKey = parsed.value("source") ?: "paradoxscans|tr|manga"
    val engineId = parsed.value("engine") ?: "initmanga"
    val ids = scenarioSelection(parsed.value("scenarios"), level)
    val outDir = Paths.get(parsed.value("out") ?: defaultOutDir(sourceKey))
    val profilePath = parsed.value("profile")?.let { Paths.get(it) }
        ?: Paths.get("v3", "data", "harness", "profiles", sourceKey.substringBefore("|") + ".json")

    val run = FixtureReplay.execute(
        corpusRoot = Paths.get(replay),
        outDir = outDir,
        level = level,
        scenarioIds = ids,
        engineId = engineId,
        sourceKey = sourceKey,
        profilePath = profilePath,
        runIdOverride = parsed.value("run-id"),
    )
    printRun(run, outDir, parsed.flag("json-only"))
    return exitCodeFor(run.gate)
}

private fun cmdGate(parsed: Args): Int {
    val evidence = parsed.value("evidence") ?: throw UsageException("--evidence <evidence.json> gerekli")
    val path = Paths.get(evidence)
    if (!Files.exists(path)) {
        System.err.println("kanıt bulunamadı: $evidence")
        return 3
    }
    val root = jsonMap(MiniJson.parse(Files.readString(path, Charsets.UTF_8)))
    val offline = jsonBool(jsonMap(root["env"])["offline"]) ?: false
    val gate = Gate.fromEvidence(root, offline)
    if (parsed.flag("json-only")) {
        println(Json.write(linkedMapOf("gate" to gate.gate, "reasons" to gate.reasons)))
    } else {
        println("gate=${gate.gate}")
        for (reason in gate.reasons) println("  $reason")
    }
    return exitCodeFor(gate.gate)
}

private fun cmdList(parsed: Args): Int {
    println("engine=${parsed.value("engine") ?: "hepsi"}")
    for (id in ScenarioIds.ALL) {
        val tier = if (id in ScenarioIds.SMOKE) "smoke" else "normal"
        println("$id\t$tier\t${ScenarioIds.timeoutMs(id)}ms")
    }
    return 0
}

private fun printRun(run: RunEvidence, outDir: Path, jsonOnly: Boolean) {
    val summary = run.summary()
    if (jsonOnly) {
        println(
            Json.write(
                linkedMapOf(
                    "gate" to run.gate,
                    "pass" to summary["pass"],
                    "fail" to summary["fail"],
                    "skip" to summary["skip"],
                    "blocked" to summary["blocked"],
                    "error" to summary["error"],
                    "run_sha" to run.runSha,
                ),
            ),
        )
        return
    }
    println(
        "gate=${run.gate} pass=${summary["pass"]} fail=${summary["fail"]} " +
            "skip=${summary["skip"]} blocked=${summary["blocked"]} error=${summary["error"]}",
    )
    for (scenario in run.scenarios) {
        val skip = scenario.skipReason?.let { " ($it)" } ?: ""
        val err = scenario.error?.let { " [${it.kind}] ${it.message}" } ?: ""
        println("  ${scenario.id}: ${scenario.status}$skip$err ${scenario.durationMs}ms")
    }
    println("kanıt: ${outDir.resolve("evidence.json")}")
}

private fun scenarioSelection(raw: String?, level: String): List<String> {
    if (raw != null) {
        val ids = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (ids.isEmpty()) throw UsageException("--scenarios boş")
        val unknown = ids.filter { it !in ScenarioIds.ALL }
        if (unknown.isNotEmpty()) throw UsageException("bilinmeyen senaryo: ${unknown.joinToString(",")}")
        return ids
    }
    return if (level == "smoke") ScenarioIds.SMOKE else ScenarioIds.ALL
}

private fun defaultOutDir(sourceKey: String): String {
    val formatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    val runId = formatter.format(Instant.now()) + "-" + sourceKey.substringBefore("|")
    return ".work/v3/harness/$runId"
}

private fun exitCodeFor(gate: String): Int = when (gate) {
    "PASS" -> 0
    "FAIL" -> 1
    "SKIP" -> 4
    else -> 3
}

private fun parseArgs(argv: List<String>): Args {
    val values = linkedMapOf<String, String>()
    val flags = mutableSetOf<String>()
    var i = 0
    while (i < argv.size) {
        val arg = argv[i]
        if (!arg.startsWith("--")) throw UsageException("beklenmeyen argüman: $arg")
        val eq = arg.indexOf('=')
        if (eq > 2) {
            values[arg.substring(2, eq)] = arg.substring(eq + 1)
        } else {
            val name = arg.substring(2)
            val next = argv.getOrNull(i + 1)
            if (next != null && !next.startsWith("--")) {
                values[name] = next
                i++
            } else {
                flags.add(name)
            }
        }
        i++
    }
    return Args(values, flags)
}

internal class Args(
    private val values: Map<String, String>,
    private val flags: Set<String>,
) {
    fun value(name: String): String? = values[name]
    fun flag(name: String): Boolean = flags.contains(name)
}

internal class UsageException(message: String) : Exception(message)
