package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * A run's result as the simulator's pages read it: [RunResult.toJson], and beside it each run's
 * key, parent and history, where each action was applied ([RunResult.progress]), what was learnt,
 * and for each question the skeleton of the answer it takes.
 */
object ResultJson {
    fun of(scenario: Scenario, result: RunResult, skeletons: Skeletons, catalog: Catalog): ObjectNode {
        val node = result.toJson()
        val keyOf = result.histories.mapIndexed { i, (ref, _) -> ref.runId to result.keys[i] }.toMap()
        val parentKey = { ref: RunRef -> ref.parentRunId?.let(keyOf::get) }

        node.put("actions", scenario.actions.size)
        node.put("startTime", scenario.startTime.toString())
        node.set<JsonNode>("runs", JsonNodeFactory.instance.arrayNode().also { runs ->
            result.histories.forEachIndexed { i, (ref, history) ->
                val run = ref.toJson().put("key", result.keys[i])
                parentKey(ref)?.let { run.put("parentKey", it) }
                run.put("events", history.events.size).put("last", history.lastEvent.eventType.name.removePrefix("EVENT_TYPE_"))
                run.set<JsonNode>("history", Payloads.json.readTree(history.toJson(false)))
                runs.add(run)
            }
        })
        node.set<JsonNode>("questions", JsonNodeFactory.instance.arrayNode().also { list ->
            for (question in result.questions) {
                val q = question.toJson()
                (q.get("run") as ObjectNode).let { run ->
                    keyOf[question.run.runId]?.let { run.put("key", it) }
                    parentKey(question.run)?.let { run.put("parentKey", it) }
                }
                returns(question, result, catalog)?.let { type ->
                    // A call's activity can still be answered as a whole: the form of its result goes with the activity.
                    (if (question is Question.Call) q.get("activity") as ObjectNode else q).set<JsonNode>("returns", skeletons.of(type))
                }
                list.add(q)
            }
        })
        node.set<JsonNode>("progress", JsonNodeFactory.instance.arrayNode().also { list ->
            for (mark in result.progress) {
                val entry = list.addObject()
                mark.forEach { (run, events) -> keyOf[run.second]?.let { entry.put(it, events) } }
            }
        })
        node.set<JsonNode>("setup", SimulatorApi.setupJson(result.setup))
        return node
    }

    /** The Java type the answer to [question] is read into, where it is known. */
    private fun returns(question: Question, result: RunResult, catalog: Catalog): java.lang.reflect.Type? = when (question) {
        is Question.Activity -> result.resultTypes[SimulationRun.activityKey(question.type)]
        is Question.Call -> result.resultTypes[SimulationRun.activityKey(question.type)]
        is Question.Nexus -> result.resultTypes[SimulationRun.nexusKey(question.service, question.operation)]
        is Question.Child -> result.resultTypes[SimulationRun.childKey(question.run.workflowType)]
            ?: catalog.entry(question.run.workflowType)?.method?.genericReturnType
        is Question.Waiting -> null
    }
}
