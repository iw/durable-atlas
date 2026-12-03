package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.temporal.common.WorkflowExecutionHistory
import io.temporal.common.converter.DataConverter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.system.exitProcess

/**
 * The simulator's command: serves the pages that step through a workflow, or runs scenario files
 * headless against the workflow code on the classpath and writes the histories and what each run
 * came to.
 *
 *     simulate [serve] [--port 7277] [--diagrams <dir>] [--scenarios <dir>] [--web <dir>]
 *     simulate run     --scenario <file>... --out <dir> [--expect <history>...]
 *     simulate compare <expected history or directory> <actual history or directory>
 *     simulate bench   --scenario <file> --points 0,10,50 [--repeat 3] [--live [--think-ms 6000] [--out <dir>]]
 *
 * `serve` listens on 127.0.0.1 and prints the address to open, with the session's key; `--port 0`
 * takes any free port. With no command it serves, and each option it is not given is read from the
 * system property `durable-atlas.<option>` (how the init script passes them). `--diagrams` is a directory of Durable Atlas diagrams (searched a few levels
 * down), `--scenarios` one of saved scenarios to start from, `--web` a directory to read the pages
 * from instead of the simulator's own copy. `compare` holds histories to each other by
 * [HistorySignature], directories file by file.
 *
 * Common options: `--workflows <class,...>` names the workflow implementations (else every class
 * in a classpath directory that implements a workflow interface), `--factory <Impl>=<Class>.<method>`
 * a static or object function that makes one, `--data-converter <Class>[.<field or method>]` the
 * data converter of the user's workers, `--queues <q,...>` more task queues to serve; the flags
 * `--real-local-timeouts` and `--close-in-foreground` (see [SimulatorConfig]).
 */
fun main(args: Array<String>) {
    val options = Options(args.drop(1))
    when (args.firstOrNull()) {
        null -> serve(config(options), options)
        "serve" -> serve(config(options), options)
        "run" -> exitProcess(runScenarios(config(options), options))
        "compare" -> exitProcess(compare(options.positional))
        "bench" -> bench(config(options), options)
        else -> {
            System.err.println("usage: simulate serve|run|compare|bench ... (see Main.kt)")
            exitProcess(2)
        }
    }
}

private fun serve(config: SimulatorConfig, options: Options) {
    val setting = { name: String -> options.one(name) ?: System.getProperty("durable-atlas.$name")?.takeIf { it.isNotBlank() } }
    serveSession(
        config,
        port = setting("port")?.toInt() ?: SimulatorServer.DEFAULT_PORT,
        diagrams = (setting("diagrams") ?: setting("ir"))?.let { Paths.get(it) },
        scenarios = setting("scenarios")?.let { Paths.get(it) },
        web = setting("web")?.let { Paths.get(it) },
    )
}

/** Compares histories by [HistorySignature]: two files, or the files of the same name in two directories. */
private fun compare(paths: List<String>): Int {
    require(paths.size == 2) { "compare <expected> <actual>" }
    val (expected, actual) = paths.map { Paths.get(it) }
    val pairs = if (Files.isDirectory(expected)) {
        Files.list(expected).use { files -> files.filter { it.toString().endsWith(".json") }.sorted().toList() }.map { it to actual.resolve(it.fileName) }
    } else listOf(expected to actual)
    var differ = 0
    for ((e, a) in pairs) {
        val name = e.fileName.toString()
        if (!Files.isRegularFile(a)) {
            println("$name: missing")
            differ++
            continue
        }
        val read = { p: Path -> HistorySignature.of(WorkflowExecutionHistory.fromJson(Files.readString(p))) }
        val difference = HistorySignature.difference(read(e), read(a))
        if (difference.isEmpty()) println("$name: same") else println("$name: differs: $difference").also { differ++ }
    }
    if (Files.isDirectory(actual) && Files.isDirectory(expected)) {
        Files.list(actual).use { files -> files.filter { it.toString().endsWith(".json") && !Files.exists(expected.resolve(it.fileName)) }.sorted().toList() }
            .forEach { println("${it.fileName}: not expected"); differ++ }
    }
    return if (differ == 0) 0 else 1
}

private class Options(args: List<String>) {
    private val values = mutableMapOf<String, MutableList<String>>()
    val flags = mutableSetOf<String>()
    val positional = mutableListOf<String>()

    init {
        var i = 0
        while (i < args.size) {
            if (!args[i].startsWith("--")) {
                positional += args[i++]
                continue
            }
            val name = args[i].removePrefix("--")
            if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                values.getOrPut(name) { mutableListOf() } += args[i + 1]
                i += 2
            } else {
                flags += name
                i++
            }
        }
    }

    fun all(name: String): List<String> = values[name].orEmpty().flatMap { it.split(',') }.filter { it.isNotBlank() }

    fun one(name: String): String? = values[name]?.lastOrNull()
}

private fun config(options: Options): SimulatorConfig {
    val loader = Thread.currentThread().contextClassLoader
    val factories = options.all("factory").associate { spec ->
        val (impl, function) = spec.split('=', limit = 2)
        impl to staticCall(function, loader)
    }
    val classes = options.all("workflows").ifEmpty { WorkflowDiscovery.scan(loader) }.map { Class.forName(it, false, loader) }
    val implementations = classes.flatMap { type -> WorkflowImplementation.of(type, factories[type.name]?.let { f -> { f() } }) }
    val converter = options.one("data-converter")?.let { staticCall(it, loader)() as DataConverter }
    return SimulatorConfig(
        implementations = implementations,
        dataConverter = converter ?: io.temporal.common.converter.GlobalDataConverter.get(),
        emulateLocalTimeouts = "real-local-timeouts" !in options.flags,
        taskQueues = options.all("queues").toSet(),
        closeInBackground = "close-in-foreground" !in options.flags,
    )
}

/** `Class` (a no-argument constructor or a Kotlin object), `Class.FIELD` or `Class.method` (static, or of an object). */
internal fun staticCall(spec: String, loader: ClassLoader): () -> Any {
    runCatching { Class.forName(spec, true, loader) }.getOrNull()?.let { type ->
        return {
            runCatching { type.getField("INSTANCE").get(null) }.getOrNull() ?: type.getDeclaredConstructor().newInstance()
        }
    }
    val dot = spec.lastIndexOf('.')
    val type = Class.forName(spec.substring(0, dot), true, loader)
    val member = spec.substring(dot + 1)
    type.fields.firstOrNull { it.name == member }?.let { field -> return { field.get(null) } }
    val method = type.methods.first { it.name == member && it.parameterCount == 0 }
    val receiver = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) null else type.getField("INSTANCE").get(null)
    return { method.invoke(receiver) }
}

private fun runScenarios(config: SimulatorConfig, options: Options): Int {
    val out = Paths.get(options.one("out") ?: "simulation")
    val simulator = Simulator(config)
    val expected = options.all("expect")
    var failures = 0
    options.all("scenario").forEachIndexed { index, file ->
        val scenario = Scenario.read(Paths.get(file))
        val name = File(file).name.removeSuffix(".json").removeSuffix(".scenario")
        val started = System.nanoTime()
        val result = simulator.run(scenario)
        val millis = (System.nanoTime() - started) / 1_000_000
        val dir = out.resolve(name)
        writeResult(dir, result)
        val summary = result.toJson().put("totalMs", millis)
        expected.getOrNull(index)?.let { reference ->
            val main = result.histories.first { it.first.role == RunRef.Role.MAIN }.second
            val difference = HistorySignature.difference(
                HistorySignature.of(WorkflowExecutionHistory.fromJson(Files.readString(Paths.get(reference)))),
                HistorySignature.of(main),
            )
            summary.put("expected", reference)
            summary.putArray("difference").also { list -> difference.forEach(list::add) }
            if (difference.isNotEmpty()) failures++
        }
        Files.writeString(dir.resolve("outcome.json"), Payloads.json.writerWithDefaultPrettyPrinter().writeValueAsString(summary) + "\n")
        println("$name: ${result.status.name.lowercase()} after ${result.actionsUsed} of ${scenario.actions.size} actions, ${millis} ms" +
            (summary.get("difference")?.let { if (it.isEmpty) ", same history as expected" else ", history differs: $it" } ?: ""))
    }
    return if (failures == 0) 0 else 1
}

/** Writes each run's history as `<workflow id>.<n>.json`, n counting the runs of that workflow id from 1 ([RunResult.keys]). */
fun writeResult(dir: Path, result: RunResult) {
    Files.createDirectories(dir.resolve("histories"))
    result.histories.forEachIndexed { i, (_, history) ->
        Files.writeString(dir.resolve("histories").resolve("${result.keys[i]}.json"), historyJson(history))
    }
}

/** A history as the SDK exports it, with `\n` line endings and a final newline. */
fun historyJson(history: WorkflowExecutionHistory): String = history.toJson(true).replace("\r\n", "\n").trimEnd() + "\n"

/**
 * Times the re-run engine against the number of actions already in the scenario: for each point n,
 * the scenario cut to its first n actions is run [repeat] times. With `--live`, one environment is
 * kept and the actions are applied one at a time, timing each.
 */
private fun bench(config: SimulatorConfig, options: Options) {
    val scenario = Scenario.read(Paths.get(options.one("scenario")!!))
    val repeat = options.one("repeat")?.toInt() ?: 3
    val report = JsonNodeFactory.instance.objectNode()
    report.put("scenario", options.one("scenario"))
    report.put("java", System.getProperty("java.version"))
    report.put("actions", scenario.actions.size)
    if ("live" in options.flags) {
        // A live service cannot start again when it meets a task queue or a Nexus service it does not
        // serve, so one run from scratch learns them first. The decisions stay: they are looked up, not applied.
        val learnt = Simulator(config).also { it.run(scenario) }.setup
        val simulator = SimulationRun(config, scenario.withActions(scenario.actions.filterIsInstance<Action.Decision>()), learnt)
        val steps = report.putArray("live")
        val started = System.nanoTime()
        simulator.Live().use { live ->
            report.put("openMs", (System.nanoTime() - started) / 1_000_000)
            val think = options.one("think-ms")?.toLong() ?: 0
            var used = 0
            for ((i, action) in scenario.actions.withIndex()) {
                if (action is Action.Decision) continue
                // Time the user takes before each action: the live service's clock stands still, the SDK's does not.
                if (think > 0) Thread.sleep(think)
                val t = System.nanoTime()
                val problem = live.apply(action)
                val micros = (System.nanoTime() - t) / 1_000
                steps.add(JsonNodeFactory.instance.objectNode().put("action", i + 1).put("us", micros).also { if (problem != null) it.put("problem", problem) })
                if (problem != null) break
                used = i + 1
            }
            val snapshot = live.snapshot(used)
            report.set<JsonNode>("outcome", snapshot.toJson())
            options.one("out")?.let { writeResult(Paths.get(it), snapshot) }
        }
    } else {
        val simulator = Simulator(config)
        val points = options.all("points").map(String::toInt)
        val list = report.putArray("rerun")
        simulator.run(scenario.withActions(scenario.actions.take(1)))
        for (n in points) {
            val times = (1..repeat).map {
                val t = System.nanoTime()
                val result = simulator.run(scenario.withActions(scenario.actions.take(n)))
                check(result.status == RunResult.Status.WAITING || result.status == RunResult.Status.ENDED) { "at $n actions: ${result.toJson()}" }
                Triple((System.nanoTime() - t) / 1_000_000, result.timings, result.histories.sumOf { h -> h.second.events.size })
            }
            val sorted = times.sortedBy { it.first }
            val median = sorted[sorted.size / 2]
            list.add(
                JsonNodeFactory.instance.objectNode()
                    .put("actions", n)
                    .put("medianMs", median.first)
                    .put("minMs", sorted.first().first)
                    .put("maxMs", sorted.last().first)
                    .put("environmentMs", median.second["environment"] ?: -1)
                    .put("runMs", median.second["run"] ?: -1)
                    .put("teardownMs", median.second["teardown"] ?: -1)
                    .put("events", median.third),
            )
        }
    }
    System.gc()
    val runtime = Runtime.getRuntime()
    report.put("heapUsedAfterGcMb", (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024))
    report.put("heapCommittedMb", runtime.totalMemory() / (1024 * 1024))
    println(Payloads.json.writerWithDefaultPrettyPrinter().writeValueAsString(report))
}
