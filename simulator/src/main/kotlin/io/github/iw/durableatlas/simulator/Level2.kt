package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.temporal.client.WorkflowClientOptions
import io.temporal.testing.TestWorkflowEnvironment
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * Where the user's activities come from when their real code runs: an application's container, or
 * plain objects. The simulation calls it once for each run, on that run's new service.
 */
interface ActivityHost {
    /** The activity types that have code here; every other one is answered as a whole. */
    val activityTypes: Set<String>

    /** What converts the application's values, where the host says so. */
    val clientOptions: WorkflowClientOptions? get() = null

    /** Gives the application's state back the shape it had after boot, before a run; says what it did, for the log. */
    fun reset(): String? = null

    /** Runs an attempt's real code, on the thread of the activity, as the application expects its code to be run. */
    fun <T> around(code: () -> T): T = code()

    /**
     * Registers the activities on [env], on workers for [queues] (and on the workers the application
     * configures itself, where it does). Returns the task queues whose workers it made with the
     * application's own workflows: the simulation registers the workflow code it knows on the others.
     */
    fun register(env: TestWorkflowEnvironment, queues: Set<String>): Set<String>

    /**
     * The task queues the application's own workers run each workflow type on. A run of one of these
     * types has to start on one of its queues: on any other, the application's worker never sees it.
     */
    fun workflowQueues(): Map<String, List<String>> = emptyMap()
}

/** An [ActivityHost] of activity objects made by the caller: the same objects for every run. */
class ObjectActivities(private val activities: List<Any>) : ActivityHost {
    override val activityTypes: Set<String> = activities.flatMap { activity -> activityTypesOf(activity.javaClass) }.toSet()

    override fun register(env: TestWorkflowEnvironment, queues: Set<String>): Set<String> {
        for (queue in queues) env.newWorker(queue).registerActivitiesImplementations(*activities.toTypedArray())
        return emptySet()
    }

    companion object {
        /** The activity types an implementation class serves, as the SDK names them. */
        fun activityTypesOf(type: Class<*>): List<String> =
            io.temporal.common.metadata.POJOActivityImplMetadata.newInstance(type).activityMethods.map { it.activityTypeName }
    }
}

/**
 * Level 2: the user's activities run their real code, and each request they send is a question,
 * answered with a response. Every route the requests arrive on is served for the whole session; the
 * run under way takes what arrives.
 */
class Level2(
    val host: ActivityHost,
    val routes: List<CallRoute>,
    val ir: IrRequests? = null,
    /** What the agent recorded, where there is one. */
    val agent: AgentLink = AgentLink.of(),
) {
    private val current = AtomicReference<SimulationRun?>()
    private val server = CallServer { request, exchange ->
        val run = current.get()
        if (run == null) {
            agent.deny("outside a run", request.url)
            exchange.respond(502, listOf("Content-Type" to "text/plain"), "no simulation run is under way".toByteArray())
        } else {
            run.callArrived(request, exchange)
        }
    }

    init {
        routes.forEach(server::serve)
        agent.listen { current.get()?.denied() }
    }

    internal fun begin(run: SimulationRun) = current.set(run)

    internal fun end(run: SimulationRun) {
        current.compareAndSet(run, null)
    }

    /** The routes as the session shows them. */
    fun routesJson(): JsonNode = JsonNodeFactory.instance.arrayNode().also { list ->
        routes.forEach { route ->
            list.addObject().put("route", route.kind.name.lowercase()).also { node ->
                route.key?.let { node.put("key", it) }
                node.put("port", route.socket.localPort)
                route.original?.let { node.put("original", it) }
                route.redirect?.let { node.put("redirect", it) }
            }
        }
    }
}

/**
 * The agent's shared state ([io.github.iw.durableatlas.simulator.agent.Shared]), reached through the
 * system class loader: an application's test mode loads the simulator again in a class loader of its
 * own, and only the system's copy holds what the agent recorded. Only JDK types cross.
 */
class AgentLink private constructor(private val shared: Class<*>?) {
    @Suppress("UNCHECKED_CAST")
    val sockets: Map<String, ServerSocket> = shared?.getField("SOCKETS")?.get(null) as? Map<String, ServerSocket> ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    val redirects: Map<String, String> = shared?.getField("REDIRECTS")?.get(null) as? Map<String, String> ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private val denials: MutableList<String> = shared?.getField("DENIALS")?.get(null) as? MutableList<String> ?: java.util.concurrent.CopyOnWriteArrayList()

    /** Whether the agent ran in this JVM. */
    val present: Boolean get() = sockets.isNotEmpty()

    val denialCount: Int get() = denials.size

    /** The denials from [from] on, in order. */
    fun denials(from: Int = 0): List<Denial> = denials.drop(from).map(Denial::parse)

    fun deny(kind: String, target: String) {
        if (shared != null) shared.getMethod("deny", String::class.java, String::class.java).invoke(null, kind, target)
        else denials += "$kind\t$target\t${Thread.currentThread().name}\t"
    }

    fun listen(listener: Runnable) {
        shared?.getField("listener")?.set(null, listener)
    }

    /** A refused attempt to reach something outside the simulation. */
    data class Denial(val kind: String, val target: String, val thread: String, val component: String) {
        /** How a question says it: `connect ledger-db.example.com:5432`. */
        val text get() = "$kind $target"

        fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
            .put("kind", kind).put("target", target).put("thread", thread).put("component", component)

        companion object {
            fun parse(entry: String): Denial = entry.split('\t').let { Denial(it[0], it.getOrElse(1) { "" }, it.getOrElse(2) { "" }, it.getOrElse(3) { "" }) }
        }
    }

    companion object {
        private const val SHARED = "io.github.iw.durableatlas.simulator.agent.Shared"

        fun of(): AgentLink = AgentLink(runCatching { Class.forName(SHARED, true, ClassLoader.getSystemClassLoader()) }.getOrNull())

        /** Routes for the agent's listeners, with the value each key had before it was redirected. */
        fun routes(agent: AgentLink, original: (String) -> String?): List<CallRoute> =
            agent.sockets.entries.sortedBy { it.key }.map { (key, socket) ->
                if (key == PROXY) CallRoute(CallRoute.Kind.PROXY, null, socket, null, null)
                else CallRoute(CallRoute.Kind.KEY, key, socket, original(key), agent.redirects[key])
            }

        private const val PROXY = "@proxy"
    }
}
