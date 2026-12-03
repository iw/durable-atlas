package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.temporal.api.enums.v1.EventType
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.common.WorkflowExecutionHistory
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.GlobalDataConverter
import java.time.Instant

/** What the simulation is given besides a scenario: the user's workflow code and how its workers convert data. */
data class SimulatorConfig(
    val implementations: List<WorkflowImplementation>,
    val dataConverter: DataConverter = GlobalDataConverter.get(),
    /**
     * Times a local activity out by failing it with the timeout the SDK would have recorded, instead of
     * waiting the whole start-to-close timeout in real time.
     */
    val emulateLocalTimeouts: Boolean = true,
    /** Task queues to serve from the start, beside the scenario's own and those the runs learn of. */
    val taskQueues: Set<String> = emptySet(),
    /**
     * Closes each run's environment on another thread once its result is taken. The SDK's workers look
     * every 250 ms whether they have stopped, so a close takes a quarter to three quarters of a second
     * that nobody needs to wait for.
     */
    val closeInBackground: Boolean = true,
    /** Level 2: activities run their real code, and their requests are questions. Null: every activity is answered as a whole. */
    val level2: Level2? = null,
)

/** What one run of a scenario came to. */
class RunResult(
    val status: Status,
    /** How many of the scenario's actions were applied (decisions count where they stand). */
    val actionsUsed: Int,
    val questions: List<Question>,
    val now: Instant,
    val close: HistoryEvent?,
    val mismatch: String?,
    val stuck: String?,
    val histories: List<Pair<RunRef, WorkflowExecutionHistory>>,
    val log: List<ObjectNode>,
    val timings: Map<String, Long>,
    val setup: Setup,
    /** The Java type the workflows read each answer into, by `activity:<type>`, `child:<type>` and `nexus:<service>.<operation>`. */
    val resultTypes: Map<String, java.lang.reflect.Type> = emptyMap(),
    /** The task queue each type of child was started on. */
    val childQueues: Map<String, String> = emptyMap(),
    /**
     * For each action applied, in the scenario's order: how many events every run's history held at
     * the moment it was applied, by (workflow id, run id). What a history gained between two marks
     * is what the workflow did after the first of the two actions.
     */
    val progress: List<Map<Pair<String, String>, Int>> = emptyList(),
    /**
     * The side effects whose own function ran, as the decisions that have a later run record the same
     * values: a scenario that adds them plays the same way again, however the function draws.
     */
    val drawn: List<Action.SideEffect> = emptyList(),
    var restarts: Int = 0,
) {
    /**
     * A name for each run in [histories], in their order: `<workflow id>.<n>`, n counting the runs of
     * that workflow id from 1. The history files are named after it.
     */
    val keys: List<String> by lazy {
        val seen = mutableMapOf<String, Int>()
        histories.map { (ref, _) -> "${ref.workflowId}.${seen.merge(ref.workflowId, 1, Int::plus)}" }
    }

    enum class Status {
        /** Every action was applied and the workflow waits for the next one: [questions] say for what. */
        WAITING,

        /** The workflow ended, and every action was applied. */
        ENDED,

        /** The workflow ended before every action was applied. */
        ENDED_EARLY,

        /** An action does not fit what the workflow waits for: the code or an earlier answer changed. */
        MISMATCH,

        /** A workflow task fails, so the workflow cannot go on whatever the user does. */
        STUCK,
    }

    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        node.put("status", status.name.lowercase().replace('_', '-'))
        node.put("actionsUsed", actionsUsed)
        node.put("now", now.toString())
        mismatch?.let { node.put("mismatch", it) }
        stuck?.let { node.put("stuck", it) }
        close?.let { node.set<JsonNode>("end", end(it)) }
        if (questions.isNotEmpty()) node.putArray("questions").also { list -> questions.forEach { list.add(it.toJson()) } }
        node.putArray("runs").also { list ->
            histories.forEach { (ref, history) ->
                list.add(ref.toJson().put("events", history.events.size).put("last", history.lastEvent.eventType.name.removePrefix("EVENT_TYPE_")))
            }
        }
        if (log.isNotEmpty()) node.putArray("log").addAll(log)
        if (drawn.isNotEmpty()) node.putArray("drawn").also { list -> drawn.forEach { list.add(it.toJson()) } }
        node.putObject("timings").also { t -> timings.forEach { (k, v) -> t.put("${k}Ms", v) } }
        if (restarts > 0) node.put("restarts", restarts)
    }

    /** The application's failure type, or the SDK's name for the kind of failure. */
    private fun failureType(failure: io.temporal.api.failure.v1.Failure): String =
        failure.applicationFailureInfo.type.ifEmpty {
            when (failure.failureInfoCase) {
                io.temporal.api.failure.v1.Failure.FailureInfoCase.ACTIVITY_FAILURE_INFO -> "ActivityFailure"
                io.temporal.api.failure.v1.Failure.FailureInfoCase.CHILD_WORKFLOW_EXECUTION_FAILURE_INFO -> "ChildWorkflowFailure"
                io.temporal.api.failure.v1.Failure.FailureInfoCase.NEXUS_OPERATION_EXECUTION_FAILURE_INFO -> "NexusOperationFailure"
                io.temporal.api.failure.v1.Failure.FailureInfoCase.TIMEOUT_FAILURE_INFO -> "TimeoutFailure"
                io.temporal.api.failure.v1.Failure.FailureInfoCase.CANCELED_FAILURE_INFO -> "CanceledFailure"
                io.temporal.api.failure.v1.Failure.FailureInfoCase.TERMINATED_FAILURE_INFO -> "TerminatedFailure"
                else -> "Failure"
            }
        }

    private fun end(event: HistoryEvent): ObjectNode {
        val node = JsonNodeFactory.instance.objectNode().put("event", event.eventType.name.removePrefix("EVENT_TYPE_"))
        when (event.eventType) {
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED ->
                node.set<JsonNode>("result", Payloads.json(event.workflowExecutionCompletedEventAttributes.result).firstOrNull())
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_FAILED -> event.workflowExecutionFailedEventAttributes.failure.let {
                node.put("message", it.message).put("type", it.applicationFailureInfo.type)
                val causes = node.putArray("causes")
                generateSequence(it) { f -> if (f.hasCause()) f.cause else null }.forEach { f ->
                    causes.addObject().put("type", failureType(f)).put("message", f.message)
                }
            }
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED -> Unit
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED -> node.put("message", event.workflowExecutionTerminatedEventAttributes.reason)
            else -> Unit
        }
        return node
    }
}

/**
 * The simulator's one function: a scenario in, histories and the next question (or the end) out.
 * Every call runs the scenario from scratch on a new in-memory service, so nothing waits for a
 * person inside a run, undo is dropping the last action, and the headless command and a UI are two
 * drivers of the same call.
 */
class Simulator(val config: SimulatorConfig) {
    /** What earlier runs learnt that the code does not say: task queues, Nexus services and endpoints. */
    var setup = Setup(config.taskQueues)
        private set

    /** What every run so far found the answers are read into, and where children run; see [RunResult]. */
    val resultTypes: MutableMap<String, java.lang.reflect.Type> = java.util.concurrent.ConcurrentHashMap()
    val childQueues: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

    fun run(scenario: Scenario): RunResult {
        var restarts = 0
        while (true) {
            try {
                return SimulationRun(config, scenario, setup).execute().also {
                    it.restarts = restarts
                    resultTypes += it.resultTypes
                    childQueues += it.childQueues
                }
            } catch (e: RestartNeeded) {
                check(restarts++ < MAX_RESTARTS) { "the simulation keeps learning of new task queues or services: ${e.setup}" }
                setup = setup.plus(e.setup)
            }
        }
    }

    private companion object {
        const val MAX_RESTARTS = 5
    }
}
