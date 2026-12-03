package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The results of a session's runs, by id, so that a page can come back to one (the replay fetches
 * its histories). Results are kept as their JSON, oldest dropped first, within a number of results
 * and of bytes, so that a long session does not grow without end.
 */
class ResultStore(private val maxResults: Int = 256, private val maxBytes: Long = 64L * 1024 * 1024) {
    class Kept(val id: String, val json: ByteArray, val summary: ObjectNode, val scenario: ObjectNode)

    private val kept = LinkedHashMap<String, Kept>()
    private var bytes = 0L
    private var next = 1

    @Synchronized
    fun put(result: ObjectNode, scenario: Scenario): String {
        val id = "r${next++}"
        result.put("id", id)
        val json = Payloads.json.writeValueAsBytes(result)
        kept[id] = Kept(id, json, summary(id, result, scenario), scenario.toJson())
        bytes += json.size
        while (kept.size > 1 && (kept.size > maxResults || bytes > maxBytes)) {
            val oldest = kept.keys.first()
            bytes -= kept.remove(oldest)!!.json.size
        }
        return id
    }

    @Synchronized
    fun get(id: String): Kept? = kept[id]

    /**
     * The results kept, newest first. A result is `superseded` where a later one ran the same start
     * with the same actions and more, as every step through a scenario does: the last of such a line
     * is the one worth replaying.
     */
    @Synchronized
    fun list(): ArrayNode {
        val all = kept.values.toList()
        return JsonNodeFactory.instance.arrayNode().also { list ->
            all.withIndex().reversed().forEach { (i, k) ->
                val summary = k.summary.deepCopy()
                if (all.drop(i + 1).any { later -> extends(later.scenario, k.scenario) }) summary.put("superseded", true)
                list.add(summary)
            }
        }
    }

    private fun extends(later: ObjectNode, earlier: ObjectNode): Boolean {
        val a = later.deepCopy().also { it.remove("actions") }
        val b = earlier.deepCopy().also { it.remove("actions") }
        if (a != b) return false
        val longer = later.path("actions")
        val shorter = earlier.path("actions")
        return shorter.size() <= longer.size() && (0 until shorter.size()).all { shorter[it] == longer[it] }
    }

    private fun summary(id: String, result: ObjectNode, scenario: Scenario): ObjectNode =
        JsonNodeFactory.instance.objectNode().also { node ->
            node.put("id", id)
            node.put("workflowType", scenario.workflowType)
            node.put("workflowId", scenario.workflowId)
            node.put("status", result.path("status").asText())
            node.put("actions", scenario.actions.size)
            node.put("actionsUsed", result.path("actionsUsed").asInt())
            node.put("now", result.path("now").asText())
            node.putArray("runs").also { runs ->
                result.path("runs").forEach { run ->
                    val copy = run.deepCopy<JsonNode>() as ObjectNode
                    copy.remove("history")
                    runs.add(copy)
                }
            }
        }
}
