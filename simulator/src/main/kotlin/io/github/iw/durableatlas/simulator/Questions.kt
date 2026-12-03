package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.Instant

/** One run of one workflow in the simulation. */
data class RunRef(
    val workflowId: String,
    val runId: String,
    val workflowType: String,
    val role: Role,
    /** For a child: the how-manyth child of its type that its parent started, from 1. */
    val occurrence: Int? = null,
    val parentWorkflowId: String? = null,
    val parentRunId: String? = null,
) {
    enum class Role { MAIN, CHILD, STAND_IN }

    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put("workflowId", workflowId)
        .put("runId", runId)
        .put("type", workflowType)
        .put("role", role.name.lowercase().replace('_', '-'))
        .also { node ->
            occurrence?.let { node.put("occurrence", it) }
            parentWorkflowId?.let { node.put("parent", it) }
        }
}

/** Something the workflow cannot go on without, which only the user can say. */
sealed interface Question {
    val run: RunRef

    fun toJson(): ObjectNode

    /** An attempt of an activity, local or not, that waits for its result. */
    data class Activity(
        override val run: RunRef,
        val type: String,
        val local: Boolean,
        val activityId: String,
        val occurrence: Int,
        val attempt: Int,
        val args: List<JsonNode>,
        val taskQueue: String,
        val startToClose: Duration?,
        val scheduleToClose: Duration?,
        val retry: JsonNode?,
        val startedAt: Instant?,
        /** The workflow has asked for the activity to be cancelled; only now can it be answered "cancelled". */
        val cancelRequested: Boolean = false,
        /**
         * Where the activity's real code tried to go and was refused (`connect ledger-db.example.com:5432`):
         * it is asked as a whole instead. Empty for an activity answered as a whole from the start.
         */
        val reached: List<String> = emptyList(),
        /** How the real code ended after it was refused, where it did. */
        val failure: String? = null,
        /** How the attempt before this one, which ran the real code, failed. */
        val lastFailure: String? = null,
    ) : Question {
        override fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
            node.put("kind", if (local) "localActivity" else "activity")
            node.put("type", type)
            node.put("occurrence", occurrence)
            node.put("attempt", attempt)
            node.put("activityId", activityId)
            node.putArray("args").addAll(args)
            node.put("taskQueue", taskQueue)
            startToClose?.let { node.put("startToClose", it.toString()) }
            scheduleToClose?.let { node.put("scheduleToClose", it.toString()) }
            retry?.let { node.set<JsonNode>("retry", it) }
            startedAt?.let { node.put("startedAt", it.toString()) }
            if (cancelRequested) node.put("cancelRequested", true)
            lastFailure?.let { node.put("lastFailure", it) }
            if (reached.isNotEmpty()) {
                node.putArray("reached").also { list -> reached.forEach(list::add) }
                node.put("message", "$type tried to reach ${reached.joinToString(transform = ::place)}; answer this activity as a whole")
                failure?.let { node.put("failure", it) }
            }
            node.set<JsonNode>("run", run.toJson())
        }
    }

    /**
     * A request that an activity's real code sent, caught on its way out, waiting for its response.
     * [call] counts the requests of the attempt from 1.
     */
    data class Call(
        override val run: RunRef,
        val type: String,
        val local: Boolean,
        val activityId: String,
        val occurrence: Int,
        val attempt: Int,
        val call: Int,
        val request: CallRequest,
        /** The request of the analysis this one is, with the model of the body the code reads; null without an analysis. */
        val ir: JsonNode?,
        /** How the attempt before this one failed, where its real code ran. */
        val lastFailure: String? = null,
    ) : Question {
        /** `<workflow id>/<activity type>#<occurrence>@<attempt>/<call>`: a name for people, not for answers. */
        val key get() = "${run.workflowId}/$type#$occurrence@$attempt/$call"

        override fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
            node.put("kind", "call")
            node.put("key", key)
            node.put("call", call)
            node.putObject("activity")
                .put("type", type)
                .put("occurrence", occurrence)
                .put("attempt", attempt)
                .put("local", local)
                .put("activityId", activityId)
                .also { activity -> lastFailure?.let { activity.put("lastFailure", it) } }
            node.set<JsonNode>("request", request.toJson())
            ir?.let { node.set<JsonNode>("ir", it) }
            node.set<JsonNode>("run", run.toJson())
        }
    }

    /** A Nexus operation, answered as a whole. */
    data class Nexus(
        override val run: RunRef,
        val endpoint: String,
        val service: String,
        val operation: String,
        val occurrence: Int,
        val input: JsonNode,
    ) : Question {
        val name get() = "$service.$operation"

        override fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
            .put("kind", "nexus")
            .put("endpoint", endpoint)
            .put("service", service)
            .put("operation", operation)
            .put("occurrence", occurrence)
            .also { node ->
                node.set<JsonNode>("input", input)
                node.set<JsonNode>("run", run.toJson())
            }
    }

    /** A child workflow about to start: run its code, or answer it as a whole. */
    data class Child(override val run: RunRef, val args: List<JsonNode>) : Question {
        override fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
            .put("kind", "child")
            .put("type", run.workflowType)
            .put("workflowId", run.workflowId)
            .also { node ->
                run.occurrence?.let { node.put("occurrence", it) }
                node.putArray("args").addAll(args)
                node.set<JsonNode>("run", run.toJson())
            }
    }

    /**
     * Nothing will happen until time passes or something arrives from outside: the workflow waits
     * for timers, retries or conditions only.
     */
    data class Waiting(override val run: RunRef, val now: Instant, val deadlines: List<Deadline>, val waits: List<String>) : Question {
        override fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
            node.put("kind", "waiting")
            node.put("now", now.toString())
            val list = node.putArray("deadlines")
            deadlines.forEach { list.add(it.toJson()) }
            node.putArray("awaits").also { waits.forEach(it::add) }
            node.set<JsonNode>("run", run.toJson())
        }
    }
}

/** A moment at which the service will do something by itself once time reaches it. */
data class Deadline(val at: Instant, val what: String, val run: RunRef) {
    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put("at", at.toString())
        .put("what", what)
        .put("workflowId", run.workflowId)
}

/**
 * A request as the simulator received it. [url] is what the code addressed: the original value of
 * the configuration key it came through ([route] `key`), or the absolute URL it sent through the proxy
 * ([route] `proxy`).
 */
data class CallRequest(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val route: String,
    val key: String?,
) {
    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        node.put("method", method)
        node.put("url", url)
        val shown = node.putObject("headers")
        headers.filterNot { it.first.lowercase() in HIDDEN }.groupBy({ it.first }, { it.second }).forEach { (name, values) ->
            if (values.size == 1) shown.put(name, values.single()) else shown.putArray(name).also { list -> values.forEach(list::add) }
        }
        if (body.isNotEmpty()) {
            val text = body.toString(Charsets.UTF_8)
            val parsed = runCatching { Payloads.json.readTree(text) }.getOrNull()
            if (parsed != null && (parsed.isObject || parsed.isArray)) node.set<JsonNode>("body", parsed) else node.put("body", text)
        }
        node.put("route", route)
        key?.let { node.put("key", it) }
    }

    override fun equals(other: Any?): Boolean =
        other is CallRequest && method == other.method && url == other.url && headers == other.headers &&
            body.contentEquals(other.body) && route == other.route && key == other.key

    override fun hashCode(): Int = listOf(method, url, headers, body.contentHashCode(), route, key).hashCode()

    private companion object {
        /** The headers of the connection, not of the request. */
        val HIDDEN = setOf("host", "content-length", "connection", "upgrade", "http2-settings", "transfer-encoding", "proxy-connection")
    }
}

/** `ledger-db.example.com:5432` for `connect ledger-db.example.com:5432`; `ledger-db.example.com (resolve)` for a name it looked up. */
private fun place(denial: String): String {
    val kind = denial.substringBefore(' ')
    val target = denial.substringAfter(' ', "")
    return if (kind == "connect" || target.isEmpty()) target.ifEmpty { denial } else "$target ($kind)"
}
