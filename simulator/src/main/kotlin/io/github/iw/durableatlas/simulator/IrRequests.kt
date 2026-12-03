package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * The downstream requests that the analysis found in each activity (a Durable Atlas inventory.json),
 * matched with the requests the activity's real code sends, so that a question can say which
 * request of the diagram it is and offer a form for the body the code reads.
 *
 * A request through a key matches an analysed request whose target starts with that key; through
 * the proxy, one whose host is the request's. The method and the path add to the score; three
 * points (key or host, method, path) make an exact match, fewer a weak one. A client library's call
 * matches by its operation where that is a segment of the path.
 */
class IrRequests(private val inventory: JsonNode, private val modelOf: (String) -> JsonNode? = { null }) {
    private val requests: Map<String, List<JsonNode>> = inventory.path("activityInterfaces").flatMap { iface ->
        iface.path("activities").map { it.path("name").asText() to it.path("requests").toList() }
    }.toMap()
    private val types: JsonNode = inventory.path("types")

    fun requestsOf(activityType: String): List<JsonNode> = requests[activityType].orEmpty()

    /** The request of [activityType] that [request] is, how sure the match is, and the model of what the code reads. */
    fun match(activityType: String, request: ReceivedRequest): ObjectNode {
        val candidates = requestsOf(activityType).withIndex().toList()
        val scored = candidates.map { (index, ir) -> Triple(index, ir, score(ir, request)) }
            .filter { it.third.first > 0 }
            .sortedByDescending { it.third.first }
        val node = JsonNodeFactory.instance.objectNode()
        val best = scored.firstOrNull()
        if (best == null) {
            node.put("match", "none")
            node.put(
                "why",
                if (candidates.isEmpty()) "the analysis found no request in $activityType"
                else "no request of $activityType has this key or host, method and path",
            )
            return node
        }
        val (index, ir, score) = best
        node.put("match", if (score.first >= 3) "exact" else "weak")
        node.put("why", score.second)
        node.put("index", index)
        if (scored.size > 1 && scored[1].third.first == score.first) node.put("ambiguous", true)
        describe(node, ir)
        return node
    }

    private fun describe(node: ObjectNode, ir: JsonNode) {
        for (field in listOf("kind", "service", "method", "target", "operation", "response", "status")) {
            ir.get(field)?.let { node.set<JsonNode>(field, it) }
        }
        val receives = ir.path("receives").path("type").asText("")
        if (receives.isNotEmpty()) {
            node.put("receives", receives)
            (modelOf(receives) ?: fromTypes(receives))?.let { node.set<JsonNode>("model", it) }
        }
    }

    /** (score, why): 1 for the key or host, 1 for the method, 1 for the path. A key or host is required. */
    private fun score(ir: JsonNode, request: ReceivedRequest): Pair<Int, String> {
        if (ir.path("kind").asText() != "http") {
            // A client library whose transport the simulation catches: its operation shows in the path.
            val operation = ir.path("operation").asText("")
            return if (operation.isNotEmpty() && !operation.contains("{") && operation in request.path.split('/')) {
                2 to "a call of ${ir.path("client").asText("a client")} whose operation $operation is a segment of the path"
            } else 0 to ""
        }
        val target = ir.path("target").asText()
        val keys = ir.path("keys").map { it.asText() }
        val why = mutableListOf<String>()
        var score = 0
        val key = request.route.key
        val templatePath = if (key != null) {
            if (!target.startsWith("{$key}")) return 0 to ""
            score++
            why += "key $key"
            target.removePrefix("{$key}")
        } else {
            val liveHost = runCatching { URI(request.url).host }.getOrNull() ?: return 0 to ""
            val hosts = (listOf(target) + ir.path("hosts").map { it.path("value").asText() }).mapNotNull(::hostOf)
            if (liveHost !in hosts) return 0 to ""
            score++
            why += "host $liveHost"
            if (keys.isNotEmpty() && target.startsWith("{${keys[0]}}")) target.removePrefix("{${keys[0]}}")
            else "/" + target.substringAfter("://").substringAfter('/', "")
        }
        val method = ir.path("method").asText("")
        if (method.isEmpty() || method.startsWith("{") || method.equals(request.method, ignoreCase = true)) {
            score++
            why += "method"
        } else {
            return 0 to ""
        }
        val pathTemplate = templatePath.substringBefore('?')
        val regex = templateRegex(pathTemplate)
        // A configured value with a path of its own puts that path before the code's: the end must match.
        if (pathTemplate.isEmpty() || regex.matches(request.path) || Regex(".*" + regex.pattern).matches(request.path)) {
            score++
            why += "path $pathTemplate"
        }
        return score to why.joinToString(", ")
    }

    private fun hostOf(value: String): String? {
        val expanded = io.github.iw.durableatlas.simulator.agent.Routes.expand(value)
        // A path template is no URI: a placeholder stands where each {name} does.
        return runCatching { URI(expanded.replace(Regex("\\{[^}]*}"), "x")).host }.getOrNull()
    }

    private fun templateRegex(template: String): Regex =
        Regex(Regex("\\{[^}]*}").split(template).joinToString("[^/]+") { Regex.escape(it) })

    /** A form's description of a type, from the analysis's own table of types, where the class itself is not at hand. */
    private fun fromTypes(type: String): ObjectNode? {
        if (!types.has(type)) return null
        val node = described(type, mutableSetOf())
        node.set<JsonNode>("example", example(node))
        return node
    }

    private fun described(type: String, seen: MutableSet<String>): ObjectNode {
        val node = JsonNodeFactory.instance.objectNode().put("type", type)
        val bare = type.removeSuffix("?")
        val generic = Regex("^(kotlin\\.collections\\.|java\\.util\\.)(List|Set|Collection|MutableList|ArrayList)<(.+)>$").matchEntire(bare)
        return when {
            generic != null -> node.put("kind", "array").also { it.set<JsonNode>("items", described(generic.groupValues[3], seen)) }
            bare in STRINGS -> node.put("kind", "string")
            bare in INTEGERS -> node.put("kind", "integer")
            bare in NUMBERS -> node.put("kind", "number")
            bare in BOOLEANS -> node.put("kind", "boolean")
            bare in seen -> node.put("kind", "object").put("recursive", true)
            types.path(bare).path("kind").asText() == "object" -> {
                node.put("kind", "object")
                seen += bare
                val list = node.putArray("properties")
                types.path(bare).path("properties").forEach { p ->
                    val entry = JsonNodeFactory.instance.objectNode().put("name", p.path("name").asText())
                    entry.setAll<JsonNode>(described(p.path("type").asText(), seen))
                    if (p.path("type").asText().endsWith("?")) entry.put("nullable", true)
                    list.add(entry)
                }
                seen -= bare
                node
            }
            else -> node.put("kind", "any")
        }
    }

    private fun example(node: JsonNode): JsonNode = when (node.path("kind").asText()) {
        "boolean" -> JsonNodeFactory.instance.booleanNode(false)
        "integer", "number" -> JsonNodeFactory.instance.numberNode(0)
        "string" -> JsonNodeFactory.instance.textNode("")
        "array" -> JsonNodeFactory.instance.arrayNode()
        "object" -> JsonNodeFactory.instance.objectNode().also { o ->
            node.path("properties").forEach { p -> o.set<JsonNode>(p.path("name").asText(), example(p)) }
        }
        else -> JsonNodeFactory.instance.nullNode()
    }

    companion object {
        private val STRINGS = setOf("kotlin.String", "java.lang.String", "String", "java.util.UUID", "java.time.Instant", "java.time.LocalDate", "java.time.OffsetDateTime")
        private val INTEGERS = setOf("kotlin.Int", "kotlin.Long", "kotlin.Short", "kotlin.Byte", "java.lang.Integer", "java.lang.Long", "int", "long", "java.math.BigInteger")
        private val NUMBERS = setOf("kotlin.Double", "kotlin.Float", "java.lang.Double", "java.lang.Float", "double", "float", "java.math.BigDecimal")
        private val BOOLEANS = setOf("kotlin.Boolean", "java.lang.Boolean", "boolean")

        /** The analysis in [path]: a `durable-atlas run` output, an ir directory, or an inventory.json. */
        fun read(path: Path, modelOf: (String) -> JsonNode? = { null }): IrRequests? {
            val file = io.github.iw.durableatlas.simulator.agent.Routes.inventory(path) ?: return null
            return IrRequests(Payloads.json.readTree(Files.readAllBytes(file)), modelOf)
        }
    }
}
