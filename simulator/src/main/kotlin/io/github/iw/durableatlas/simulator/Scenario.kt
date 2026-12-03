package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * What the user did, in order: the workflow's input, then answers and other actions. A run applies
 * [actions] in order, each as soon as the workflow waits for it, and stops at the first question
 * that none of them answers.
 *
 * Decisions ([Action.Decision]) are the exception: they are looked up by their key wherever they
 * stand, at the moment the workflow needs them, because they settle something that happens at a
 * fixed point of the code (which child runs as code, which version a change takes).
 */
data class Scenario(
    val workflowType: String,
    val taskQueue: String,
    val workflowId: String,
    val input: List<JsonNode>,
    val startTime: Instant = DEFAULT_START,
    val children: ChildDefault = ChildDefault.ASK,
    val externals: ExternalDefault = ExternalDefault.STAND_IN,
    val actions: List<Action> = emptyList(),
) {
    enum class ChildDefault { ASK, RUN }

    enum class ExternalDefault { STAND_IN, MISSING }

    fun withActions(actions: List<Action>) = copy(actions = actions)

    fun toJson(): ObjectNode {
        val node = JsonNodeFactory.instance.objectNode()
        node.put("schemaVersion", 1)
        node.putObject("workflow")
            .put("type", workflowType)
            .put("taskQueue", taskQueue)
            .put("id", workflowId)
        node.put("startTime", startTime.toString())
        node.set<ArrayNode>("input", JsonNodeFactory.instance.arrayNode().addAll(input))
        if (children != ChildDefault.ASK) node.putObject("defaults").put("children", children.name.lowercase())
        if (externals != ExternalDefault.STAND_IN) {
            (node.get("defaults") as? ObjectNode ?: node.putObject("defaults")).put("externals", "missing")
        }
        val list = node.putArray("actions")
        actions.forEach { list.add(it.toJson()) }
        return node
    }

    companion object {
        val DEFAULT_START: Instant = Instant.parse("2026-01-01T00:00:00Z")

        fun read(path: Path): Scenario = parse(Payloads.json.readTree(Files.readAllBytes(path)))

        fun parse(node: JsonNode): Scenario {
            val workflow = node.required("workflow")
            val defaults = node.path("defaults")
            return Scenario(
                workflowType = workflow.required("type").asText(),
                taskQueue = workflow.required("taskQueue").asText(),
                workflowId = workflow.required("id").asText(),
                input = node.path("input").toList(),
                startTime = node.path("startTime").textValue()?.let(Instant::parse) ?: DEFAULT_START,
                children = if (defaults.path("children").asText() == "run") ChildDefault.RUN else ChildDefault.ASK,
                externals = if (defaults.path("externals").asText() == "missing") ExternalDefault.MISSING else ExternalDefault.STAND_IN,
                actions = node.path("actions").mapIndexed { index, action ->
                    try {
                        Action.parse(action)
                    } catch (e: IllegalArgumentException) {
                        throw IllegalArgumentException("action ${index + 1}: ${e.message}", e)
                    }
                },
            )
        }
    }
}

/** Which run of the simulation a question or an action belongs to. */
data class RunSelector(val workflowId: String? = null, val childType: String? = null, val childOccurrence: Int? = null) {
    fun matches(run: RunRef): Boolean = when {
        workflowId != null -> run.workflowId == workflowId
        childType != null -> run.workflowType == childType && (childOccurrence == null || run.occurrence == childOccurrence)
        else -> true
    }

    override fun toString(): String = workflowId ?: listOfNotNull(childType, childOccurrence?.let { "#$it" }).joinToString("")

    companion object {
        /** `order-1001` names a workflow id; `ShipmentWorkflow#2` the second child of that type. */
        fun parse(text: String?): RunSelector? {
            if (text.isNullOrEmpty()) return null
            val hash = text.lastIndexOf('#')
            val occurrence = if (hash > 0) text.substring(hash + 1).toIntOrNull() else null
            return if (occurrence != null) RunSelector(childType = text.substring(0, hash), childOccurrence = occurrence)
            else RunSelector(workflowId = text)
        }
    }
}

/** What an activity, a Nexus operation or a child answered as a whole gives back. */
sealed interface Reply {
    data class Value(val value: JsonNode?) : Reply

    data class Failure(
        val type: String,
        val message: String,
        val nonRetryable: Boolean = false,
        val details: List<JsonNode> = emptyList(),
    ) : Reply

    /** The attempt runs out of time; only activities can. */
    data object Timeout : Reply

    /** The attempt reports that it was cancelled. */
    data object Cancelled : Reply

    fun write(node: ObjectNode) {
        when (this) {
            is Value -> node.set<JsonNode>("result", value)
            is Failure -> node.putObject("failure").also { failure ->
                failure.put("type", type).put("message", message)
                if (nonRetryable) failure.put("nonRetryable", true)
                if (details.isNotEmpty()) failure.putArray("details").addAll(details)
            }
            Timeout -> node.put("timeout", true)
            Cancelled -> node.put("cancelled", true)
        }
    }

    companion object {
        fun parse(node: JsonNode): Reply = when {
            node.has("failure") -> node.get("failure").let {
                Failure(
                    type = it.path("type").asText("Error"),
                    message = it.path("message").asText(""),
                    nonRetryable = it.path("nonRetryable").asBoolean(false),
                    details = it.path("details").toList(),
                )
            }
            node.path("timeout").asBoolean(false) -> Timeout
            node.path("cancelled").asBoolean(false) -> Cancelled
            else -> Value(node.get("result"))
        }
    }
}

sealed interface Action {
    fun toJson(): ObjectNode

    /** Answers an attempt of an activity (local or not) or a Nexus operation as a whole: its code, if any, does not run. */
    data class Answer(
        val name: String,
        val reply: Reply,
        val run: RunSelector? = null,
        val occurrence: Int? = null,
        val attempt: Int? = null,
        /** The same reply for this attempt and every later attempt of the same call. */
        val repeat: Boolean = false,
    ) : Action {
        override fun toJson(): ObjectNode = obj().put("answer", name).also { node ->
            run?.let { node.put("in", it.toString()) }
            occurrence?.let { node.put("occurrence", it) }
            attempt?.let { node.put("attempt", it) }
            reply.write(node)
            if (repeat) node.put("repeat", true)
        }
    }

    /**
     * Answers a request that an activity's real code sent ([Question.Call]): with a response, or with a
     * fault. Like [Answer], it names the activity by its type, the run, the occurrence and the attempt
     * where they are needed, and the request by its number in the attempt ([call], from 1).
     */
    data class Respond(
        val type: String,
        val call: Int? = null,
        val run: RunSelector? = null,
        val occurrence: Int? = null,
        val attempt: Int? = null,
        val status: Int = 200,
        val headers: List<Pair<String, String>> = emptyList(),
        /** A JSON value is sent as JSON; a string as it is. */
        val body: JsonNode? = null,
        val fault: Fault? = null,
    ) : Action {
        enum class Fault {
            /** No response: the connection is closed once the request is read. */
            TIMEOUT,

            /** The connection is reset. */
            RESET,
        }

        fun fits(question: Question.Call): Boolean =
            question.type == type && (call == null || call == question.call) && (run == null || run.matches(question.run)) &&
                (occurrence == null || occurrence == question.occurrence) && (attempt == null || attempt == question.attempt)

        override fun toJson(): ObjectNode = obj().put("respond", type).also { node ->
            call?.let { node.put("call", it) }
            run?.let { node.put("in", it.toString()) }
            occurrence?.let { node.put("occurrence", it) }
            attempt?.let { node.put("attempt", it) }
            if (fault != null) {
                node.put("fault", fault.name.lowercase())
            } else {
                node.put("status", status)
                if (headers.isNotEmpty()) node.putObject("headers").also { h -> headers.forEach { (k, v) -> h.put(k, v) } }
                body?.let { node.set<JsonNode>("body", it) }
            }
        }

        companion object {
            /** `<workflow id>/<activity type>#<occurrence>@<attempt>/<call>`, the key a call question shows. */
            private val KEY = Regex("^(.+)/([^/#@]+)#(\\d+)@(\\d+)/(\\d+)$")

            fun parse(node: JsonNode, run: RunSelector?): Respond {
                val name = node.get("respond").asText()
                val key = KEY.matchEntire(name)
                val fault = node.get("fault")?.asText()?.let { f ->
                    Fault.entries.firstOrNull { it.name.equals(f, ignoreCase = true) } ?: throw IllegalArgumentException("unknown fault $f: timeout or reset")
                }
                val headers = Payloads.entries(node.path("headers")).flatMap { (k, v) -> if (v.isArray) v.map { k to it.asText() } else listOf(k to v.asText()) }
                return Respond(
                    type = key?.groupValues?.get(2) ?: name,
                    call = key?.groupValues?.get(5)?.toInt() ?: node.get("call")?.asInt(),
                    run = key?.let { RunSelector(workflowId = it.groupValues[1]) } ?: run,
                    occurrence = key?.groupValues?.get(3)?.toInt() ?: node.get("occurrence")?.asInt(),
                    attempt = key?.groupValues?.get(4)?.toInt() ?: node.get("attempt")?.asInt(),
                    status = node.path("status").asInt(200),
                    headers = headers,
                    body = node.get("body")?.takeUnless { it.isNull },
                    fault = fault,
                )
            }
        }
    }

    data class Signal(val name: String, val args: List<JsonNode> = emptyList(), val run: RunSelector? = null) : Action {
        override fun toJson(): ObjectNode = obj().put("signal", name).also { node ->
            if (args.isNotEmpty()) node.putArray("args").addAll(args)
            run?.let { node.put("in", it.toString()) }
        }
    }

    data class Update(val name: String, val args: List<JsonNode> = emptyList(), val run: RunSelector? = null) : Action {
        override fun toJson(): ObjectNode = obj().put("update", name).also { node ->
            if (args.isNotEmpty()) node.putArray("args").addAll(args)
            run?.let { node.put("in", it.toString()) }
        }
    }

    data class Query(val name: String, val args: List<JsonNode> = emptyList(), val run: RunSelector? = null) : Action {
        override fun toJson(): ObjectNode = obj().put("query", name).also { node ->
            if (args.isNotEmpty()) node.putArray("args").addAll(args)
            run?.let { node.put("in", it.toString()) }
        }
    }

    data class Cancel(val run: RunSelector? = null) : Action {
        override fun toJson(): ObjectNode = obj().put("cancel", true).also { node -> run?.let { node.put("in", it.toString()) } }
    }

    /** Lets time pass: up to the next deadline the workflow has, or by a duration. */
    data class Advance(val by: Duration?) : Action {
        override fun toJson(): ObjectNode = obj().put("advance", by?.toString() ?: "next")
    }

    /** From now on, every workflow task tells the workflow that the service suggests to continue as new. */
    data class SuggestContinueAsNew(val on: Boolean = true) : Action {
        override fun toJson(): ObjectNode = obj().put("suggestContinueAsNew", on)
    }

    /** Settles something the workflow asks at a fixed point of its code. */
    sealed interface Decision : Action

    /** Runs a child workflow's code ([reply] null), or answers it as a whole. */
    data class Child(
        val type: String,
        val workflowId: String? = null,
        val occurrence: Int? = null,
        val reply: Reply? = null,
    ) : Decision {
        override fun toJson(): ObjectNode = obj().put("child", type).also { node ->
            workflowId?.let { node.put("id", it) }
            occurrence?.let { node.put("occurrence", it) }
            if (reply == null) node.put("run", true) else reply.write(node)
        }
    }

    /** The version a `getVersion` call records in a new execution, in place of the latest. */
    data class Version(val changeId: String, val version: Int, val run: RunSelector? = null) : Decision {
        override fun toJson(): ObjectNode = obj().put("version", changeId).put("value", version).also { node ->
            run?.let { node.put("in", it.toString()) }
        }
    }

    /**
     * The value the [occurrence]-th `sideEffect` of a workflow id records, in place of what its function
     * draws. The count goes on through continue-as-new: the first side effect of a second run follows
     * the last of the first.
     */
    data class SideEffect(val occurrence: Int, val value: JsonNode?, val run: RunSelector? = null) : Decision {
        override fun toJson(): ObjectNode = obj().put("sideEffect", occurrence).also { node ->
            node.set<JsonNode>("value", value ?: JsonNodeFactory.instance.nullNode())
            run?.let { node.put("in", it.toString()) }
        }
    }

    companion object {
        private fun obj() = JsonNodeFactory.instance.objectNode()

        fun parse(node: JsonNode): Action {
            val run = RunSelector.parse(node.path("in").textValue())
            val args = node.path("args").toList()
            return when {
                node.has("answer") -> Answer(
                    name = node.get("answer").asText(),
                    reply = Reply.parse(node),
                    run = run,
                    occurrence = node.get("occurrence")?.asInt(),
                    attempt = node.get("attempt")?.asInt(),
                    repeat = node.path("repeat").asBoolean(false),
                )
                node.has("respond") -> Respond.parse(node, run)
                node.has("signal") -> Signal(node.get("signal").asText(), args, run)
                node.has("update") -> Update(node.get("update").asText(), args, run)
                node.has("query") -> Query(node.get("query").asText(), args, run)
                node.has("cancel") -> Cancel(run)
                node.has("advance") -> Advance(node.get("advance").asText().let { if (it == "next") null else Duration.parse(it) })
                node.has("suggestContinueAsNew") -> SuggestContinueAsNew(node.get("suggestContinueAsNew").asBoolean())
                node.has("child") -> Child(
                    type = node.get("child").asText(),
                    workflowId = node.get("id")?.asText(),
                    occurrence = node.get("occurrence")?.asInt(),
                    reply = if (node.path("run").asBoolean(false)) null else Reply.parse(node),
                )
                node.has("version") -> Version(node.get("version").asText(), node.required("value").asInt(), run)
                node.has("sideEffect") -> SideEffect(node.get("sideEffect").asInt(), node.get("value"), run)
                else -> throw IllegalArgumentException("unknown action $node")
            }
        }
    }
}
