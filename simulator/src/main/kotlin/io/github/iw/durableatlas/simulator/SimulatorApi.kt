package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * What the simulator's pages ask of it, without HTTP: the session's setup, runs of scenarios, the
 * results kept, the diagrams and the saved scenarios. [SimulatorServer] maps requests onto it.
 *
 * Runs happen one at a time: the in-memory service of each run is the simulator's, and a second
 * page (or a second click) waits for the first run to end.
 */
class SimulatorApi(
    private val simulator: Simulator,
    private val diagrams: Diagrams = Diagrams.NONE,
    private val scenarios: Path? = null,
    private val store: ResultStore = ResultStore(),
    /** At level 2: how the activities are registered, the routes of their requests, what was refused at boot. */
    private val level2Info: ObjectNode? = null,
) {
    class Refused(val status: Int, message: String) : RuntimeException(message)

    private val mapper = Skeletons.mapperOf(simulator.config.dataConverter)
    private val skeletons = Skeletons(mapper.first)
    private val catalog = Catalog(simulator.config.implementations, skeletons)
    private val lock = ReentrantLock()

    /** The task queue each workflow type was last started on in this session. */
    private val started = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun session(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        val saved = savedScenarios()
        val seen = saved.mapNotNull { (_, s) -> s.getOrNull()?.let { it.workflowType to it.taskQueue } }.toMap() + simulator.childQueues + started
        // At level 2 a workflow the application runs itself starts on a queue its worker polls.
        val theirs = simulator.config.level2?.host?.workflowQueues().orEmpty()
        val queues = seen + theirs.mapValues { (type, polled) -> seen[type]?.takeIf { it in polled } ?: polled.first() }
        node.set<JsonNode>("workflows", catalog.toJson(queues, diagrams.types))
        node.putArray("scenarios").also { list ->
            for ((name, parsed) in saved) {
                val entry = list.addObject().put("name", name)
                parsed.onSuccess { s ->
                    entry.put("workflowType", s.workflowType).put("workflowId", s.workflowId).put("taskQueue", s.taskQueue).put("actions", s.actions.size)
                }.onFailure { entry.put("error", it.message ?: it.toString()) }
            }
        }
        node.putArray("diagrams").also { list -> diagrams.list().forEach { (type, _) -> list.add(type) } }
        node.putObject("defaults")
            .put("startTime", Scenario.DEFAULT_START.toString())
            .put("children", "run")
            .put("externals", "stand-in")
        node.put("skeletons", if (mapper.second) "the data converter's ObjectMapper" else "the SDK's default ObjectMapper")
        node.set<JsonNode>("setup", setupJson(simulator.setup))
        // Level 1: every activity is answered as a whole. Level 2: their real code runs, and their requests are asked.
        node.put("mode", if (simulator.config.level2 != null) 2 else 1)
        if (simulator.config.level2 != null) node.set<JsonNode>("level2", level2Info ?: JsonNodeFactory.instance.objectNode())
    }

    /** A saved scenario as its file has it. */
    fun scenario(name: String): JsonNode? =
        savedScenarios().firstOrNull { it.first == name }?.let { (n, _) -> Payloads.json.readTree(Files.readAllBytes(scenarioFile(n)!!)) }

    /** Runs [body], a scenario, keeps the result and returns it; without [histories] the runs leave theirs out. */
    fun run(body: JsonNode, histories: Boolean = true): ObjectNode {
        val scenario = try {
            Scenario.parse(body)
        } catch (e: RuntimeException) {
            throw Refused(400, "not a scenario: ${e.message}")
        }
        if (!lock.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) throw Refused(503, "another run has not ended within $LOCK_WAIT_SECONDS s")
        val json = try {
            val started = System.nanoTime()
            val result = simulator.run(scenario)
            ResultJson.of(scenario, result, skeletons, catalog).put("totalMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        } finally {
            lock.unlock()
        }
        this.started[scenario.workflowType] = scenario.taskQueue
        store.put(json, scenario)
        return if (histories) json else withoutHistories(json)
    }

    fun results(): ArrayNode = store.list()

    fun result(id: String, histories: Boolean = true): ObjectNode? =
        store.get(id)?.let { Payloads.json.readTree(it.json) as ObjectNode }?.let { if (histories) it else withoutHistories(it) }

    fun resultScenario(id: String): ObjectNode? = store.get(id)?.scenario

    /** One history of a kept result, by its run's key, as the SDK exports it. */
    fun history(id: String, key: String): JsonNode? =
        result(id)?.path("runs")?.firstOrNull { it.path("key").asText() == key }?.get("history")

    fun diagramList(): ArrayNode = JsonNodeFactory.instance.arrayNode().also { list ->
        diagrams.list().forEach { (type, path) -> list.addObject().put("type", type).put("file", path.name) }
    }

    fun diagram(type: String): ByteArray? = diagrams.svg(type)

    private fun withoutHistories(json: ObjectNode): ObjectNode = json.deepCopy().also { copy ->
        copy.path("runs").forEach { (it as ObjectNode).remove("history") }
    }

    private fun savedScenarios(): List<Pair<String, Result<Scenario>>> {
        val dir = scenarios ?: return emptyList()
        val files = Files.list(dir).use { paths -> paths.filter { it.isRegularFile() && it.name.endsWith(".json") }.sorted().toList() }
        return files.map { file -> nameOf(file) to runCatching { Scenario.read(file) } }
    }

    private fun scenarioFile(name: String): Path? =
        scenarios?.let { dir -> listOf("$name.scenario.json", "$name.json").map(dir::resolve).firstOrNull { it.isRegularFile() } }

    private fun nameOf(file: Path) = file.name.removeSuffix(".json").removeSuffix(".scenario")

    companion object {
        private const val LOCK_WAIT_SECONDS = 120L

        fun setupJson(setup: Setup): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
            node.putArray("taskQueues").also { list -> setup.taskQueues.sorted().forEach(list::add) }
            node.putObject("nexusServices").also { services ->
                setup.nexusServices.toSortedMap().forEach { (service, operations) -> services.putArray(service).also { list -> operations.sorted().forEach(list::add) } }
            }
            node.putArray("nexusEndpoints").also { list -> setup.nexusEndpoints.sorted().forEach(list::add) }
        }
    }
}
