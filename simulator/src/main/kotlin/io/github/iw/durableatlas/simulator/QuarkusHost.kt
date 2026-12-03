package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.temporal.activity.ActivityInterface
import io.temporal.client.WorkflowClientOptions
import io.temporal.common.converter.DataConverter
import io.temporal.common.metadata.POJOActivityInterfaceMetadata
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.Worker
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The activities of a Quarkus application booted in its test mode, from its container (ArC), with
 * their dependencies, configuration and interceptors as the application has them.
 *
 * With the Quarkiverse Temporal extension, the extension's own registrations are replayed on each
 * run's service (its test support, with `quarkus.temporal.enable-mock`): its workers, task queues,
 * workflow classes and activity beans. Without it, every activity bean is registered on every task
 * queue the run serves.
 *
 * Quarkus is reached by reflection only, through its public interfaces, so the simulator depends on
 * no version of it.
 */
class QuarkusHost(
    private val loader: ClassLoader,
    /** Whether each run starts from the beans as boot left them (see [reset]); without, state carries over from run to run. */
    private val resetBeans: Boolean = true,
) : ActivityHost {
    private val container: Any = type("io.quarkus.arc.Arc").getMethod("container").invoke(null)
    private val containerType = type("io.quarkus.arc.ArcContainer")
    private val beanType = type("jakarta.enterprise.inject.spi.Bean")
    private val beanAttributes = type("jakarta.enterprise.inject.spi.BeanAttributes")

    /** Whether the Quarkiverse extension recorded worker registrations, with its test support at hand. */
    val extension: Boolean = runCatching {
        type("io.quarkiverse.temporal.test.MockTestEnvironmentHolder")
        (type("io.quarkiverse.temporal.WorkerRegistrationRegistry").getMethod("size").invoke(null) as Int) > 0
    }.getOrDefault(false)

    /** Every bean of the container. */
    private val beans: List<Any> = run {
        // ArC answers getBeans(Object) with nothing useful; its container keeps the list in a field.
        val field = generateSequence<Class<*>>(container.javaClass) { it.superclass }.mapNotNull { c ->
            c.declaredFields.firstOrNull { it.name == "beans" && List::class.java.isAssignableFrom(it.type) }
        }.first()
        field.isAccessible = true
        (field.get(container) as List<*>).filterNotNull()
    }

    private val activityBeans: List<Any> = beans.filter { activityInterfaces(it).isNotEmpty() }
        .sortedBy { beanClass(it).name }

    override val activityTypes: Set<String> = activityBeans.flatMap(::activityInterfaces).distinct().flatMap { iface ->
        POJOActivityInterfaceMetadata.newInstance(iface).methodsMetadata.map { it.activityTypeName }
    }.toSortedSet()

    override val clientOptions: WorkflowClientOptions? =
        if (!extension) {
            select(DataConverter::class.java)?.let { WorkflowClientOptions.newBuilder().setDataConverter(it).build() }
        } else {
            type("io.quarkiverse.temporal.WorkflowClientOptionsSupport")
                .getMethod("buildFromCurrentCdi", String::class.java, java.util.Optional::class.java)
                .invoke(null, "default", java.util.Optional.empty<Any>()) as WorkflowClientOptions
        }

    /** The mapper the application reads JSON with, which the forms of a response body follow. */
    val objectMapper: ObjectMapper? = select(ObjectMapper::class.java)

    /** How the activities are registered, for the session. */
    val registration: String
        get() = if (extension) "the Quarkiverse Temporal extension's worker registrations, replayed on each run's service"
        else "the activity beans of the container, on every task queue"

    override fun register(env: TestWorkflowEnvironment, queues: Set<String>): Set<String> = inApplication {
        if (extension) {
            type("io.quarkiverse.temporal.test.MockTestEnvironmentHolder").getMethod("set", TestWorkflowEnvironment::class.java).invoke(null, env)
            invoke(type("io.quarkiverse.temporal.WorkerRegistrationRegistry").getMethod("replayAll"), null)
            return@inApplication workers(env).keys
        }
        val activities = activityBeans.map { bean -> instance(bean) }.toTypedArray()
        for (queue in queues) env.newWorker(queue).registerActivitiesImplementations(*activities)
        emptySet()
    }

    /** Learnt once, from a registration on a service that is never started. */
    private val queuesOfWorkflows: Map<String, List<String>> by lazy {
        if (!extension) return@lazy emptyMap()
        val options = WorkflowClientOptions.newBuilder(clientOptions ?: WorkflowClientOptions.getDefaultInstance())
            // A fixed identity: the default (pid@host) would put the machine's name in the application's log.
            .setIdentity("simulator").build()
        val env = TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder().setWorkflowClientOptions(options).build())
        try {
            register(env, emptySet())
            workers(env).flatMap { (queue, worker) -> workflowTypes(worker).map { it to queue } }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.sorted() }.toSortedMap()
        } catch (e: Exception) {
            emptyMap()
        } finally {
            env.close()
        }
    }

    override fun workflowQueues(): Map<String, List<String>> = queuesOfWorkflows

    override fun <T> around(code: () -> T): T = inApplication(code)

    /**
     * Runs [block] with the application's class loader as the thread's context class loader: ArC's
     * generated beans look their injection points up through it, and the test JVM's own class path
     * holds second copies of the same classes.
     */
    private fun <T> inApplication(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = loader
        try {
            return block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    /**
     * Throws away the contextual instances of the application's own application-scoped and singleton
     * beans (not those of Quarkus, its extensions or the libraries it is built on), and empties the
     * caches of Quarkus's cache: the next call makes each bean anew, as after boot.
     */
    override fun reset(): String = inApplication {
        if (!resetBeans) return@inApplication "the beans keep their state from the run before (durable-atlas.reset=false)"
        val injectableContext = type("io.quarkus.arc.InjectableContext")
        val contextState = type("io.quarkus.arc.InjectableContext\$ContextState")
        val destroy = injectableContext.getMethod("destroy", type("jakarta.enterprise.context.spi.Contextual"))
        val destroyed = sortedSetOf<String>()
        for (scope in listOf("jakarta.enterprise.context.ApplicationScoped", "jakarta.inject.Singleton")) {
            val context = containerType.getMethod("getActiveContext", Class::class.java).invoke(container, type(scope)) ?: continue
            val state = injectableContext.getMethod("getState").invoke(context)
            val instances = contextState.getMethod("getContextualInstances").invoke(state) as Map<*, *>
            for (bean in instances.keys.filterNotNull()) {
                if (!ownBean(bean)) continue
                invoke(destroy, context, bean)
                destroyed += beanClass(bean).simpleName
            }
        }
        val made = if (destroyed.isEmpty()) "no bean of the application to make anew" else "made anew: ${destroyed.joinToString()}"
        made + caches().let { if (it > 0) "; $it caches emptied" else "" }
    }

    /** Empties every cache of `quarkus-cache`, where the application has it. */
    private fun caches(): Int {
        val managerType = runCatching { type("io.quarkus.cache.CacheManager") }.getOrNull() ?: return 0
        val manager = select(managerType) ?: return 0
        val names = managerType.getMethod("getCacheNames").invoke(manager) as Collection<*>
        val cacheType = type("io.quarkus.cache.Cache")
        val uni = type("io.smallrye.mutiny.Uni")
        val await = type("io.smallrye.mutiny.groups.UniAwait")
        for (name in names) {
            val cache = (managerType.getMethod("getCache", String::class.java).invoke(manager, name) as java.util.Optional<*>).orElse(null) ?: continue
            val invalidated = cacheType.getMethod("invalidateAll").invoke(cache)
            await.getMethod("indefinitely").invoke(uni.getMethod("await").invoke(invalidated))
        }
        return names.size
    }

    /**
     * The value [key] has in the application's own configuration, before the simulation pointed it at
     * its listener: the sources other than the system properties, for the active profiles first.
     */
    fun original(key: String): String? {
        val configType = type("org.eclipse.microprofile.config.Config")
        val sourceType = type("org.eclipse.microprofile.config.spi.ConfigSource")
        val config = type("org.eclipse.microprofile.config.ConfigProvider").getMethod("getConfig").invoke(null)
        val profiles = runCatching { config.javaClass.getMethod("getProfiles").invoke(config) as List<*> }.getOrNull()?.map { it.toString() }
            ?: listOf("test")
        val sources = (configType.getMethod("getConfigSources").invoke(config) as Iterable<*>).filterNotNull()
            .filterNot { (sourceType.getMethod("getName").invoke(it) as String).contains("SysProp", ignoreCase = true) }
            .sortedByDescending { sourceType.getMethod("getOrdinal").invoke(it) as Int }
        val value = { name: String -> sources.firstNotNullOfOrNull { sourceType.getMethod("getValue", String::class.java).invoke(it, name) as String? } }
        val raw = profiles.firstNotNullOfOrNull { value("%$it.$key") } ?: value(key) ?: return null
        return io.github.iw.durableatlas.simulator.agent.Routes.expand(raw)
    }

    /** The workers the extension made on [env], by task queue. */
    @Suppress("UNCHECKED_CAST")
    private fun workers(env: TestWorkflowEnvironment): Map<String, Worker> = runCatching {
        val factory = env.workerFactory
        val field = factory.javaClass.getDeclaredField("workers").also { it.isAccessible = true }
        synchronized(factory) { (field.get(factory) as Map<String, Worker>).toMap() }
    }.getOrDefault(emptyMap())

    /** The workflow types [worker] runs; the SDK keeps them in its workflow worker's implementation factory. */
    @Suppress("UNCHECKED_CAST")
    private fun workflowTypes(worker: Worker): Set<String> = runCatching {
        fun Any.field(name: String): Any = javaClass.getDeclaredField(name).also { it.isAccessible = true }.get(this)
        (worker.field("workflowWorker").field("factory").field("workflowDefinitions") as Map<String, *>).keys
    }.getOrDefault(emptySet())

    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().also { node ->
        node.put("registration", registration)
        node.putArray("activityTypes").also { list -> activityTypes.forEach(list::add) }
        node.putArray("activityBeans").also { list -> activityBeans.forEach { list.add("${beanClass(it).name} (${scopeOf(it)})") } }
        node.putObject("workflows").also { types ->
            workflowQueues().forEach { (type, queues) -> types.putArray(type).also { list -> queues.forEach(list::add) } }
        }
    }

    private fun activityInterfaces(bean: Any): List<Class<*>> =
        (beanAttributes.getMethod("getTypes").invoke(bean) as Set<*>).filterIsInstance<Class<*>>()
            .filter { it.isInterface && it.isAnnotationPresent(ActivityInterface::class.java) }

    private fun beanClass(bean: Any): Class<*> = beanType.getMethod("getBeanClass").invoke(bean) as Class<*>

    private fun scopeOf(bean: Any): String = (beanAttributes.getMethod("getScope").invoke(bean) as Class<*>).simpleName

    /** A bean of the application, not of the platform it runs on. */
    private fun ownBean(bean: Any): Boolean {
        val name = beanClass(bean).name
        return PLATFORM.none { name.startsWith(it) }
    }

    /** The contextual reference of [bean], as an injection point gets it (a client proxy for a normal scope). */
    private fun instance(bean: Any): Any {
        val handle = containerType.getMethod("instance", type("io.quarkus.arc.InjectableBean")).invoke(container, bean)
        return type("io.quarkus.arc.InstanceHandle").getMethod("get").invoke(handle)
    }

    private fun <T> select(wanted: Class<T>): T? {
        val instance = containerType.getMethod("select", Class::class.java, Array<Annotation>::class.java).invoke(container, wanted, emptyArray<Annotation>())
        val instanceType = type("jakarta.enterprise.inject.Instance")
        if (!(instanceType.getMethod("isResolvable").invoke(instance) as Boolean)) return null
        return wanted.cast(instanceType.getMethod("get").invoke(instance))
    }

    private fun type(name: String): Class<*> = Class.forName(name, true, loader)

    private fun invoke(method: Method, target: Any?, vararg args: Any?): Any? = try {
        method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    private companion object {
        /** Packages whose beans are the platform's, kept across runs. */
        val PLATFORM = listOf(
            "io.quarkus.", "io.quarkiverse.", "io.smallrye.", "io.vertx.", "io.netty.", "io.agroal.", "org.jboss.", "org.eclipse.microprofile.",
            "jakarta.", "javax.", "java.", "kotlin.", "io.temporal.", "com.fasterxml.", "org.hibernate.", "io.opentelemetry.", "io.micrometer.",
            "io.github.iw.durableatlas.",
        )
    }
}

/**
 * A session of the simulator inside a Quarkus application's test mode: the init script's generated
 * test calls [serve] once the application is up, and the session lasts until the build is stopped.
 *
 * System properties: `durable-atlas.port` (default 7277; 0 takes any free port), `durable-atlas.ir`
 * (a `durable-atlas run` output: the requests of each activity, and the diagrams), `durable-atlas.diagrams`,
 * `durable-atlas.scenarios`, `durable-atlas.web`, `durable-atlas.reset` (false: the beans keep their
 * state from one run to the next).
 */
object QuarkusSession {
    @JvmStatic
    fun serve() {
        // The loader of the application in its test mode: the test runs with it as its context class
        // loader. The simulator itself comes from its parent, which holds the libraries but not the
        // application's own classes. The threads the session starts (its server's, the runs' workers')
        // take it as their context class loader.
        val loader = applicationLoader()
        Thread.currentThread().contextClassLoader = loader
        quietConsole()
        val agent = AgentLink.of()
        val boot = agent.denials()
        val host = QuarkusHost(loader, resetBeans = setting("reset") != "false")
        val implementations = WorkflowDiscovery.scan(loader).map { Class.forName(it, false, loader) }.flatMap { WorkflowImplementation.of(it) }
        val converter = host.clientOptions?.dataConverter ?: io.temporal.common.converter.GlobalDataConverter.get()
        val skeletons = Skeletons(host.objectMapper ?: Skeletons.mapperOf(converter).first)
        val irPath = setting("ir")?.let { Paths.get(it) }
        val ir = irPath?.let { path ->
            IrRequests.read(path) { type -> runCatching { skeletons.of(Class.forName(type, false, loader)) }.getOrNull() }
        }
        val level2 = Level2(host, AgentLink.routes(agent, host::original), ir, agent)
        val info = JsonNodeFactory.instance.objectNode().also { node ->
            node.setAll<JsonNode>(host.toJson())
            node.putArray("boot").also { list -> boot.forEach { list.add(it.toJson()) } }
            node.set<JsonNode>("routes", level2.routesJson())
            node.put("guard", System.getProperty("durable-atlas.guard.installed") == "true")
            node.put("java", Runtime.version().feature())
            irPath?.let { io.github.iw.durableatlas.simulator.agent.Routes.inventory(it) }?.let { file ->
                node.put("ir", file.parent.fileName.toString() + "/" + file.fileName)
            } ?: node.put("ir", if (irPath == null) "none: start with -Pdurable-atlas.ir=<a durable-atlas run output>" else "no inventory.json under the directory given")
        }
        val config = SimulatorConfig(implementations = implementations, dataConverter = converter, level2 = level2)
        serveSession(
            config,
            port = setting("port")?.toInt() ?: SimulatorServer.DEFAULT_PORT,
            diagrams = (setting("diagrams") ?: irPath?.toString())?.let { Paths.get(it) },
            scenarios = setting("scenarios")?.let { Paths.get(it) },
            web = setting("web")?.let { Paths.get(it) },
            level2Info = info,
        )
    }

    private fun setting(name: String): String? = System.getProperty("durable-atlas.$name")?.takeIf { it.isNotBlank() }

    /** The test's context class loader where it sees the simulator as this class does; else this class's own. */
    private fun applicationLoader(): ClassLoader {
        val own = QuarkusSession::class.java
        val context = Thread.currentThread().contextClassLoader ?: return own.classLoader
        return if (runCatching { Class.forName(own.name, false, context) }.getOrNull() === own) context else own.classLoader
    }

    /**
     * The test JVM that Gradle starts has handlers of its own on the root logger, which bring the
     * application's log records to the build's console. Only Quarkus's handlers stay: the application
     * keeps its log (a file, as the init script configures it), and the console the line with the address.
     */
    private fun quietConsole() {
        val root = java.util.logging.Logger.getLogger("")
        root.handlers.filterNot { it.javaClass.name.startsWith("io.quarkus.") || it.javaClass.name.startsWith("org.jboss.") }.forEach(root::removeHandler)
    }
}

/** Serves the pages for [config] until the process is stopped, after printing the one line with the address to open. */
fun serveSession(config: SimulatorConfig, port: Int, diagrams: Path?, scenarios: Path?, web: Path?, level2Info: ObjectNode? = null) {
    val api = SimulatorApi(
        Simulator(config),
        diagrams = diagrams?.let { Diagrams.scan(it) } ?: Diagrams.NONE,
        scenarios = scenarios?.also { dir -> require(Files.isDirectory(dir)) { "$dir is not a directory" } },
        level2Info = level2Info,
    )
    val server = SimulatorServer(api, port, web).start()
    Runtime.getRuntime().addShutdownHook(Thread(server::close))
    println("Durable Atlas simulator: open ${server.url}")
    System.out.flush()
    server.awaitStop()
}
