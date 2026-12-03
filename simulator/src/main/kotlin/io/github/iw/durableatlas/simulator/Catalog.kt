package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import io.temporal.workflow.UpdateMethod
import io.temporal.workflow.UpdateValidatorMethod
import io.temporal.workflow.WorkflowMethod
import java.lang.reflect.Method

/**
 * What the workflow interfaces of the user's code say about each workflow type, read by
 * reflection: the workflow method's parameters and result, and the signals, updates (with whether
 * a validator guards them) and queries it can be sent. Handlers that a workflow registers at run
 * time are not on its interface and are not listed.
 */
class Catalog(implementations: List<WorkflowImplementation>, private val skeletons: Skeletons) {
    class Handler(val name: String, val method: Method, val validator: Boolean = false)

    class Entry(val implementation: WorkflowImplementation, val method: Method, val signals: List<Handler>, val updates: List<Handler>, val queries: List<Handler>) {
        val type get() = implementation.workflowType
    }

    val entries: List<Entry> = implementations.distinctBy { it.workflowType }.sortedBy { it.workflowType }.map { entry(it) }

    fun entry(type: String): Entry? = entries.firstOrNull { it.type == type }

    private fun entry(implementation: WorkflowImplementation): Entry {
        val methods = implementation.workflowInterface.methods.sortedBy { it.name }
        val validated = methods.mapNotNull { it.getAnnotation(UpdateValidatorMethod::class.java)?.updateName }.toSet()
        fun <A : Annotation> handlers(annotation: Class<A>, name: (A) -> String, validator: (String) -> Boolean = { false }) =
            methods.mapNotNull { method -> method.getAnnotation(annotation)?.let { name(it).ifEmpty { method.name } }?.let { Handler(it, method, validator(it)) } }
                .sortedBy { it.name }
        return Entry(
            implementation = implementation,
            method = methods.first { it.isAnnotationPresent(WorkflowMethod::class.java) },
            signals = handlers(SignalMethod::class.java, { it.name }),
            updates = handlers(UpdateMethod::class.java, { it.name }) { it in validated },
            queries = handlers(QueryMethod::class.java, { it.name }),
        )
    }

    /** The JSON of every workflow type, with [taskQueues] where they are known. */
    fun toJson(taskQueues: Map<String, String>, diagrams: Set<String>): ArrayNode = JsonNodeFactory.instance.arrayNode().also { list ->
        for (entry in entries) {
            val node = list.addObject()
                .put("type", entry.type)
                .put("interface", entry.implementation.workflowInterface.name)
                .put("implementation", entry.implementation.implementation.name)
            taskQueues[entry.type]?.let { node.put("taskQueue", it) }
            node.put("method", entry.method.name)
            node.set<JsonNode>("input", parameters(entry.method))
            node.set<JsonNode>("returns", skeletons.of(entry.method.genericReturnType))
            node.set<JsonNode>("signals", handlers(entry.signals, results = false))
            node.set<JsonNode>("updates", handlers(entry.updates, results = true))
            node.set<JsonNode>("queries", handlers(entry.queries, results = true))
            node.put("diagram", entry.type in diagrams)
        }
    }

    private fun handlers(handlers: List<Handler>, results: Boolean): ArrayNode = JsonNodeFactory.instance.arrayNode().also { list ->
        for (handler in handlers) {
            val node = list.addObject().put("name", handler.name).put("method", handler.method.name)
            node.set<JsonNode>("args", parameters(handler.method))
            if (results) node.set<JsonNode>("returns", skeletons.of(handler.method.genericReturnType))
            if (handler.validator) node.put("validator", true)
        }
    }

    /** The parameters of [method]: their names where the class file keeps them, and the JSON each is read from. */
    private fun parameters(method: Method): ArrayNode = JsonNodeFactory.instance.arrayNode().also { list ->
        method.parameters.forEachIndexed { i, parameter ->
            val node: ObjectNode = list.addObject()
            if (parameter.isNamePresent) node.put("name", parameter.name)
            node.setAll<JsonNode>(skeletons.of(method.genericParameterTypes[i]))
        }
    }
}
