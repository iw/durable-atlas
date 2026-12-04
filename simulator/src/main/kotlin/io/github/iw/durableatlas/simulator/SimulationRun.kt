package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.temporal.activity.ActivityInfo
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.api.enums.v1.EventType
import io.temporal.api.enums.v1.PendingActivityState
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.api.workflowservice.v1.DescribeWorkflowExecutionRequest
import io.temporal.api.workflowservice.v1.GetWorkflowExecutionHistoryRequest
import io.temporal.api.workflowservice.v1.PollWorkflowTaskQueueResponse
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.client.WorkflowUpdateException
import io.temporal.client.WorkflowUpdateStage
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.RawValue
import io.temporal.failure.ApplicationFailure
import io.temporal.serviceclient.WorkflowServiceStubsOptions
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.WorkerFactoryOptions
import io.temporal.worker.WorkflowImplementationOptions
import io.temporal.workflow.DynamicWorkflow
import io.temporal.workflow.Functions
import io.temporal.workflow.WorkflowInfo
import java.lang.reflect.Method
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** What a run needs that the code does not say: the task queues to serve, the Nexus services and endpoints. */
data class Setup(
    val taskQueues: Set<String>,
    val nexusServices: Map<String, Set<String>> = emptyMap(),
    val nexusEndpoints: Set<String> = emptySet(),
) {
    fun plus(other: Setup) = Setup(
        taskQueues + other.taskQueues,
        (nexusServices.keys + other.nexusServices.keys).associateWith { nexusServices[it].orEmpty() + other.nexusServices[it].orEmpty() },
        nexusEndpoints + other.nexusEndpoints,
    )

    fun covers(other: Setup) = plus(other) == this
}

/** Thrown inside a run when it learnt of a task queue, service or endpoint it does not serve: the run starts again with it. */
class RestartNeeded(val setup: Setup) : RuntimeException("the simulation needs ${setup}")

/**
 * One run of a scenario from scratch, on a new in-memory service: starts the workflow, applies the
 * actions in order, each when the workflow has settled, and stops at the first question that no
 * action answers. Everything it learnt is in [RunResult]; the service is gone when [execute] returns.
 */
class SimulationRun(
    private val config: SimulatorConfig,
    private val scenario: Scenario,
    private val setup: Setup,
) {
    val emulateLocalTimeouts get() = config.emulateLocalTimeouts
    private val dataConverter: DataConverter get() = config.dataConverter

    private lateinit var env: TestWorkflowEnvironment
    private lateinit var client: WorkflowClient
    private var clock: ServiceClock? = null

    /** Runs by (workflow id, run id), in the order the simulation met them. */
    private val runs = ConcurrentHashMap<Pair<String, String>, RunRef>()
    private val runOrder = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()

    private val held = ConcurrentHashMap<String, Held>()
    private val autoReplies = ConcurrentHashMap<String, Repeat>()
    private val children = ConcurrentHashMap<String, Pair<String, Int>>()
    private val childCounters = ConcurrentHashMap<Pair<String, String>, Int>()
    private val awaits = ConcurrentHashMap<String, MutableList<String>>()
    private val nexusCalls = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<Pair<RunRef, Int>>>()
    private val nexusCounters = ConcurrentHashMap<String, Int>()
    private val localCounters = HashMap<String, Int>()
    private val externals = ConcurrentHashMap.newKeySet<String>()

    /** How many side effects each run has met so far, by (workflow id, run id). */
    private val sideEffectsMet = ConcurrentHashMap<Pair<String, String>, Int>()

    /** The side effects whose own function ran, with what it drew. */
    private val drawn = mutableListOf<Action.SideEffect>()

    /** The run ids of each workflow id, in the order its runs started. */
    private val runsOfId = ConcurrentHashMap<String, MutableList<String>>()
    private val learnt = AtomicReference(Setup(emptySet()))
    private val construction = AtomicReference<String?>(null)
    private val failure = AtomicReference<String?>(null)
    private val suggestContinueAsNew = AtomicBoolean(false)
    private val ended = CountDownLatch(1)
    private val pokes = AtomicLong()
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val poked = lock.newCondition()
    private val log = mutableListOf<ObjectNode>()
    private val timings = linkedMapOf<String, Long>()

    /** The Java type each activity, child and Nexus operation is read into, by [activityKey], [childKey] and [nexusKey]. */
    private val resultTypes = ConcurrentHashMap<String, java.lang.reflect.Type>()

    /** The task queue each type of child was started on. */
    private val childQueues = ConcurrentHashMap<String, String>()

    // ---- level 2: the user's activities run their real code -------------------------------------------

    @Volatile private var stopped = false

    /** The attempt whose code runs now; requests that arrive are its own. */
    @Volatile private var inGate: Attempt? = null
    private val gateLock = Any()
    private val arrivals = AtomicLong()

    /** The `answer` actions that attempts reached first, by index: those attempts are answered as a whole. */
    private val reserved = ConcurrentHashMap<Int, String>()

    /** How the last attempt of each activity that ran real code failed, by run and activity id. */
    private val lastFailures = ConcurrentHashMap<String, String>()

    /** How many of the agent's denials this run has seen. */
    private var denialMark = 0

    /** The attempt whose code the current thread runs, so that the stand-in can tell it was reached from real code. */
    private val realCode = ThreadLocal<Attempt?>()

    /** The length of every run's history at the moment each action of the scenario was applied. */
    private val marks = mutableListOf<Map<Pair<String, String>, Int>>()

    /**
     * The action applied last, from 1, for the log: what the workflow does after an action is a
     * consequence of it. Null until the first.
     */
    @Volatile private var currentAction: Int? = null

    class Held(val id: String, val info: ActivityInfo?, val args: List<JsonNode>, val run: RunRef) {
        @Volatile var question: Question? = null
        @Volatile var taskToken: ByteArray? = null
        @Volatile var local: CompletableFuture<Reply>? = null
        var nexus: CompletableFuture<Reply>? = null
        var timingOut = false

        /** An attempt whose real code runs (level 2), from the moment it reaches the gate. */
        @Volatile var attempt: Attempt? = null

        /** The attempt waits to be let into the gate. */
        @Volatile var queued = false

        /** The request of the [Question.Call] it asks, waiting for its response. */
        @Volatile var exchange: Exchange? = null

        /**
         * Whether it waits for the user (or for its turn in the gate): nothing happens to it until an
         * action does something. An attempt that was refused something waits once its code has ended.
         */
        val waits: Boolean get() = queued || (question != null && attempt?.let { it.converted && it.running } != true)
    }

    /** An attempt of an activity whose real code runs, one at a time (the gate), so that every request belongs to it. */
    class Attempt(val held: Held, val context: io.temporal.activity.ActivityExecutionContext, val asked: Question.Activity, val arrival: Long) {
        val admitted = CountDownLatch(1)

        /** The requests it sent so far. */
        val calls = java.util.concurrent.atomic.AtomicInteger()

        /** Its code is running. */
        @Volatile var running = false

        /** It was refused something, so it is asked as a whole instead. */
        @Volatile var converted = false
        val reached = java.util.concurrent.CopyOnWriteArrayList<String>()
    }

    /** Thrown into an activity whose run is over while it waited. */
    class SimulationStopped : Error("the simulation run is over")

    // ---- the run ------------------------------------------------------------------------------------

    fun execute(): RunResult {
        val started = System.nanoTime()
        try {
            createEnvironment()
            timings["environment"] = elapsed(started)
            val begun = System.nanoTime()
            val result = drive()
            timings["run"] = elapsed(begun)
            return result
        } finally {
            val closing = System.nanoTime()
            stopActivities()
            if (config.closeInBackground) CLOSING.execute(::teardown) else teardown()
            timings["teardown"] = elapsed(closing)
        }
    }

    private fun createEnvironment() {
        val level2 = config.level2
        level2?.host?.reset()?.let { note("reset", it) }
        level2?.begin(this)
        denialMark = level2?.agent?.denialCount ?: 0
        val clientOptions = level2?.host?.clientOptions?.let { WorkflowClientOptions.newBuilder(it) }
            ?: WorkflowClientOptions.newBuilder().setDataConverter(dataConverter)
        env = TestWorkflowEnvironment.newInstance(
            TestEnvironmentOptions.newBuilder()
                .setInitialTime(scenario.startTime)
                .setWorkflowClientOptions(
                    // A fixed identity: the default (pid@host) would put the machine's name in every history.
                    clientOptions.setIdentity("simulator").build(),
                )
                .setWorkflowServiceStubsOptions(
                    WorkflowServiceStubsOptions.newBuilder().setGrpcClientInterceptors(listOf(WorkerCalls())).build(),
                )
                .setWorkerFactoryOptions(WorkerFactoryOptions.newBuilder().setWorkerInterceptors(Observer(this)).build())
                .build(),
        )
        client = env.workflowClient
        clock = try {
            ServiceClock.freeze(env, scenario.startTime)
        } catch (e: ReflectiveOperationException) {
            note("clock", "the service's clock could not be held still, so it runs with the wall clock: $e")
            null
        }
        val options = WorkflowImplementationOptions.getDefaultInstance()
        val queues = setup.taskQueues + scenario.taskQueue + STAND_IN_QUEUE
        // The application's own workers first: they make the workers of the queues they know.
        val theirs = level2?.host?.register(env, queues - STAND_IN_QUEUE).orEmpty()
        for (queue in queues) {
            val worker = env.workerFactory.tryGetWorker(queue) ?: env.newWorker(queue)
            if (queue in theirs) {
                worker.registerWorkflowImplementationFactory(DynamicWorkflow::class.java, Functions.Func { StandInWorkflow(this) }, options)
                worker.registerActivitiesImplementations(StandInActivity(this))
                continue
            }
            for (implementation in config.implementations) {
                @Suppress("UNCHECKED_CAST")
                worker.registerWorkflowImplementationFactory(
                    implementation.workflowInterface as Class<Any>,
                    Functions.Func { WorkflowMaker(this, implementation).make() },
                    options,
                )
            }
            worker.registerWorkflowImplementationFactory(DynamicWorkflow::class.java, Functions.Func { StandInWorkflow(this) }, options)
            worker.registerActivitiesImplementations(StandInActivity(this))
        }
        if (setup.nexusServices.isNotEmpty()) {
            env.newWorker(NEXUS_QUEUE).registerNexusServiceImplementation(
                *NexusStandIns.handlers(setup.nexusServices, ::nexusCalled).toTypedArray(),
            )
        }
        env.start()
        setup.nexusEndpoints.forEach { env.createNexusEndpoint(it, NEXUS_QUEUE) }
    }

    private fun drive(): RunResult {
        var settled = begin()
        var index = 0
        while (true) {
            restartIfNeeded()
            settled.stuck?.let { return result(RunResult.Status.STUCK, settled, index, stuck = it) }
            while (index < scenario.actions.size && scenario.actions[index] is Action.Decision) {
                mark(settled)
                index++
            }
            if (settled.mainEnded) {
                // A closed workflow still answers queries; nothing else reaches it.
                while (index < scenario.actions.size && scenario.actions[index].let { it is Action.Query || it is Action.Decision }) {
                    mark(settled)
                    currentAction = index + 1
                    (scenario.actions[index] as? Action.Query)?.let { query(it, settled) }
                    index++
                }
                val status = if (index < scenario.actions.size) RunResult.Status.ENDED_EARLY else RunResult.Status.ENDED
                return result(status, settled, index)
            }
            if (index == scenario.actions.size) return result(RunResult.Status.WAITING, settled, index)
            mark(settled)
            currentAction = index + 1
            val problem = deliver(scenario.actions[index], settled)
            if (problem != null) {
                marks.removeAt(marks.lastIndex)
                return result(RunResult.Status.MISMATCH, settled, index, mismatch = problem)
            }
            index++
            settled = settle()
        }
    }

    /** Notes how far every history had come when the next action of the scenario was applied. */
    private fun mark(settled: Settled) {
        marks += settled.states.associate { (it.ref.workflowId to it.ref.runId) to it.events.size }
    }

    /** Starts the workflow and waits until it settles. */
    private fun begin(): Settled {
        val polled = config.level2?.host?.workflowQueues()?.get(scenario.workflowType).orEmpty()
        if (polled.isNotEmpty() && scenario.taskQueue !in polled) {
            val stuck = "${scenario.workflowType} is run by the application's own worker, which polls task queue " +
                "${polled.joinToString(" or ")}, not ${scenario.taskQueue}: start it there"
            return Settled(scenario.startTime, emptyList(), emptyList(), emptyList(), stuck, false, null, emptyMap())
        }
        val stub = client.newUntypedWorkflowStub(
            scenario.workflowType,
            WorkflowOptions.newBuilder().setWorkflowId(scenario.workflowId).setTaskQueue(scenario.taskQueue).build(),
        )
        val execution = stub.start(*scenario.input.map(Payloads::raw).toTypedArray())
        track(RunRef(execution.workflowId, execution.runId, scenario.workflowType, RunRef.Role.MAIN))
        return settle()
    }

    /**
     * Keeps the service between actions instead of running from scratch: [Live.apply] delivers one
     * action and waits until the workflow settles again. The scenario's own actions are not applied.
     */
    inner class Live : AutoCloseable {
        var settled: Settled
            private set

        init {
            createEnvironment()
            settled = begin()
        }

        fun apply(action: Action): String? {
            val problem = deliver(action, settled)
            settled = settle()
            return problem
        }

        /** What the simulation has come to so far, with the histories, after [used] actions. */
        fun snapshot(used: Int): RunResult = when {
            settled.stuck != null -> result(RunResult.Status.STUCK, settled, used, stuck = settled.stuck)
            settled.mainEnded -> result(RunResult.Status.ENDED, settled, used)
            else -> result(RunResult.Status.WAITING, settled, used)
        }

        override fun close() {
            stopActivities()
            teardown()
        }
    }

    private fun restartIfNeeded() {
        val more = learnt.get()
        if (!setup.covers(more)) throw RestartNeeded(more)
    }

    private fun teardown() {
        ended.countDown()
        held.values.forEach { h ->
            h.local?.completeExceptionally(IllegalStateException("the simulation is over"))
            h.nexus?.completeExceptionally(IllegalStateException("the simulation is over"))
        }
        if (::env.isInitialized) env.close()
    }

    /**
     * Stops what runs of the user's code before the result is handed over: requests waiting for a
     * response are dropped, attempts waiting for the gate are let go (they stop), and the attempt in the
     * gate has a moment to leave it, so that nothing of this run reaches the next one.
     */
    private fun stopActivities() {
        val level2 = config.level2 ?: return
        stopped = true
        held.values.forEach { h ->
            h.exchange?.abort()
            h.attempt?.admitted?.countDown()
        }
        val until = System.nanoTime() + STOP_WAIT.toNanos()
        while (inGate != null && System.nanoTime() < until) {
            lock.lock()
            try {
                poked.await(5, TimeUnit.MILLISECONDS)
            } finally {
                lock.unlock()
            }
        }
        level2.end(this)
    }

    // ---- settling -----------------------------------------------------------------------------------

    /** The state of the simulation once nothing more happens without an action. */
    class Settled(
        val now: Instant,
        val states: List<RunState>,
        val questions: List<Question>,
        val deadlines: List<Deadline>,
        val stuck: String?,
        val mainEnded: Boolean,
        val mainClose: HistoryEvent?,
        val heldFor: Map<Question, Held>,
    )

    private fun settle(): Settled {
        val deadline = System.nanoTime() + SETTLE_LIMIT.toNanos()
        while (true) {
            restartIfNeeded()
            val seen = pokes.get()
            val inspection = inspect()
            if (inspection.stuck != null) return inspection.settled()
            if (inspection.outstanding.isEmpty() && stable(inspection.states)) {
                // An attempt waiting for the gate goes in before time moves: its code runs at this moment.
                if (admit(inspection.states)) continue
                val auto = inspection.autoDeadline
                if (auto == null) return inspection.settled()
                skipTo(auto)
                continue
            }
            if (System.nanoTime() > deadline) {
                val stuck = "the workflow did not settle within $SETTLE_LIMIT; still under way: ${inspection.outstanding.joinToString()}"
                return Inspection(inspection.now, inspection.states, inspection.outstanding, inspection.deadlines, null, stuck, inspection.cancelRequested).settled()
            }
            lock.lock()
            try {
                if (pokes.get() == seen) poked.await(2, TimeUnit.MILLISECONDS)
            } finally {
                lock.unlock()
            }
        }
    }

    /**
     * The runs are read one after the other, so a run read early may have moved on by the time the last
     * is read. A state counts only if every history still ends where it was read.
     */
    private fun stable(states: List<RunState>): Boolean =
        states.size == runOrder.size && states.all { state -> history(state.ref.workflowId, state.ref.runId).size == state.events.size }

    private inner class Inspection(
        val now: Instant,
        val states: List<RunState>,
        val outstanding: List<String>,
        val deadlines: List<Deadline>,
        val autoDeadline: Instant?,
        val stuck: String?,
        val cancelRequested: Set<String> = emptySet(),
    ) {
        fun settled(): Settled {
            val asked = questions(states, cancelRequested)
            val main = states.lastOrNull { it.ref.role == RunRef.Role.MAIN }
            val mainEnded = main != null && main.closed && main.continuedAsNewRunId == null
            val waiting = if (asked.isEmpty() && !mainEnded && stuck == null && main != null) {
                val waits = awaits.values.flatMap { list -> synchronized(list) { list.toList() } }.sorted()
                listOf(Question.Waiting(main.ref, now, deadlines.sortedBy { it.at }, waits))
            } else emptyList()
            return Settled(now, states, asked.keys.toList() + waiting, deadlines.sortedBy { it.at }, stuck, mainEnded, main?.closeEvent, asked)
        }
    }

    private fun inspect(): Inspection {
        val now = clock?.now() ?: Instant.ofEpochMilli(env.currentTimeMillis())
        val states = mutableListOf<RunState>()
        val outstanding = mutableListOf<String>()
        val deadlines = mutableListOf<Deadline>()
        var auto: Instant? = null
        var taskFailed: String? = null
        val cancelRequested = mutableSetOf<String>()
        val retries = clock?.scheduled().orEmpty().filter { (at, what) -> what == "Activity Retry" && at > now }.map { it.first }.sorted()
        var i = 0
        while (i < runOrder.size) {
            val key = runOrder[i++]
            val ref = runs.getValue(key)
            val state = RunState(ref, history(ref.workflowId, ref.runId))
            states += state
            discover(state)
            if (state.closed) continue
            val name = "${ref.workflowType} ${ref.workflowId}"
            state.taskFailure?.let { failed ->
                val failure = failed.workflowTaskFailedEventAttributes
                taskFailed = taskFailed ?: "a workflow task of $name failed (${failure.cause.name.removePrefix("WORKFLOW_TASK_FAILED_CAUSE_")}): ${causes(failure.failure)}"
            }
            val localHeld = held.values.any { it.info?.isLocal == true && it.run.runId == ref.runId && it.waits }
            if (state.taskScheduled || (state.taskStarted && !localHeld)) outstanding += "workflow task of $name"
            if (state.pendingActivities.isNotEmpty()) {
                val pending = describe(ref).associateBy { it.activityId }
                for (activity in state.pendingActivities) {
                    val info = pending[activity.activityId]
                    if (info?.state == PendingActivityState.PENDING_ACTIVITY_STATE_CANCEL_REQUESTED) cancelRequested += "${ref.runId}/${activity.activityId}"
                    val heldOne = held.values.firstOrNull {
                        it.info != null && !it.info.isLocal && it.run.runId == ref.runId && it.info.activityId == activity.activityId &&
                            it.info.attempt == (info?.attempt ?: it.info.attempt) && it.waits
                    }
                    val next = info?.nextAttemptAt()
                    when {
                        heldOne != null -> {
                            val attributes = activity.attributes
                            val started = info?.let { if (it.hasLastStartedTime()) RunState.time(it.lastStartedTime) else null }
                            val timeout = if (attributes.hasStartToCloseTimeout() && started != null) started + RunState.duration(attributes.startToCloseTimeout) else null
                            when {
                                timeout == null -> Unit
                                timeout <= now -> outstanding += "start-to-close timeout of ${activity.type} of $name, due"
                                else -> {
                                    deadlines += Deadline(timeout, "start-to-close timeout of ${activity.type} attempt ${heldOne.info!!.attempt}", ref)
                                    if (heldOne.timingOut) auto = minOf(auto ?: timeout, timeout)
                                }
                            }
                        }
                        info != null && info.state == PendingActivityState.PENDING_ACTIVITY_STATE_SCHEDULED && next != null && next > now -> {
                            deadlines += Deadline(next, "retry of ${activity.type} attempt ${info.attempt}", ref)
                            auto = minOf(auto ?: next, next)
                        }
                        // The in-memory service describes an activity waiting for its retry as started, with
                        // no time for the next attempt; its retry shows only among the service's timers.
                        info != null && info.attempt > 1 && retries.isNotEmpty() -> {
                            val at = retries.first()
                            deadlines += Deadline(at, "retry of ${activity.type} attempt ${info.attempt}", ref)
                            auto = minOf(auto ?: at, at)
                        }
                        else -> outstanding += "activity ${activity.type} of $name" +
                            (info?.let { " (${it.state.name.removePrefix("PENDING_ACTIVITY_STATE_").lowercase()}, attempt ${it.attempt}, next attempt ${next ?: "-"}" +
                                (if (it.hasLastFailure()) ", last failure: ${it.lastFailure.message.take(300)}" else "") + ")" } ?: "")
                    }
                }
            }
            for (timer in state.pendingTimers) {
                if (timer.at <= now) outstanding += "${timer.what} of $name, due" else deadlines += timer
            }
            if (state.childrenStarting.isNotEmpty()) outstanding += "start of a child of $name"
            if (state.signalsInFlight.isNotEmpty()) outstanding += "signal from $name"
            if (state.cancelsInFlight.isNotEmpty()) outstanding += "cancellation request from $name"
            for (operation in state.nexusPending) {
                val heldOne = held.values.any { it.nexus != null && it.run.runId == ref.runId && it.question != null }
                if (!heldOne) outstanding += "Nexus operation of $name"
            }
        }
        // The service tells a parent that its child closed after the child's own history says so.
        val byRun = states.associateBy { it.ref.runId }
        for (child in states) {
            if (child.ref.role != RunRef.Role.CHILD || !child.closed || child.continuedAsNewRunId != null) continue
            val parent = byRun[child.ref.parentRunId] ?: continue
            if (!parent.closed && !parent.knowsChildClosed(child.ref.runId)) outstanding += "close of ${child.ref.workflowId} reaching its parent"
        }
        // The worker records a workflow it cannot make, or a stand-in that fails, before the task that fails
        // with it reaches the history; read after the histories, the record is there whenever that task is.
        val stuck = construction.get()?.let { "the workflow could not be made: $it" }
            ?: failure.get()?.let { "the simulator failed: $it" }
            ?: taskFailed
        return Inspection(now, states, outstanding, deadlines, auto, stuck, cancelRequested)
    }

    /** The messages of a failure and its causes, outermost first. */
    private fun causes(failure: io.temporal.api.failure.v1.Failure): String =
        generateSequence(failure) { if (it.hasCause()) it.cause else null }.map { it.message }.filter { it.isNotBlank() }.joinToString(" <- ").take(1000)

    /** Starts following the children and the next runs a run's history names. */
    private fun discover(state: RunState) {
        for (event in state.startedChildren) {
            val attributes = event.childWorkflowExecutionStartedEventAttributes
            val execution = attributes.workflowExecution
            if (runs.containsKey(execution.workflowId to execution.runId)) continue
            track(
                RunRef(
                    execution.workflowId, execution.runId, attributes.workflowType.name, RunRef.Role.CHILD,
                    occurrence = state.childOccurrence(attributes.initiatedEventId),
                    parentWorkflowId = state.ref.workflowId,
                    parentRunId = state.ref.runId,
                ),
            )
        }
        state.continuedAsNewRunId?.let { next ->
            if (!runs.containsKey(state.ref.workflowId to next)) track(state.ref.copy(runId = next))
        }
    }

    private fun track(ref: RunRef) {
        val key = ref.workflowId to ref.runId
        if (runs.putIfAbsent(key, ref) == null) runOrder += key
    }

    private fun runOf(workflowId: String, runId: String, type: String): RunRef =
        runs[workflowId to runId] ?: run {
            val role = when {
                workflowId == scenario.workflowId -> RunRef.Role.MAIN
                children.containsKey(workflowId) -> RunRef.Role.CHILD
                else -> RunRef.Role.STAND_IN
            }
            val child = children[workflowId]
            RunRef(workflowId, runId, type, role, occurrence = child?.second)
        }

    /** The open questions, in a fixed order: by run, then by what they ask. */
    private fun questions(states: List<RunState>, cancelRequested: Set<String>): Map<Question, Held> {
        val byRun = states.associateBy { it.ref.runId }
        return held.values
            .filter { it.question != null && it.waits }
            .map { h ->
                // A child's code can ask before its parent's history names it: the run as it is followed
                // now knows its parent.
                val run = runs[h.run.workflowId to h.run.runId] ?: h.run
                val question = when (val asked = h.question!!) {
                    is Question.Activity -> if (asked.local) asked.copy(run = run) else {
                        asked.copy(
                            run = run,
                            occurrence = byRun[h.run.runId]?.activityOccurrence(asked.activityId) ?: asked.occurrence,
                            cancelRequested = "${h.run.runId}/${asked.activityId}" in cancelRequested,
                        )
                    }
                    is Question.Call -> if (asked.local) asked.copy(run = run) else {
                        asked.copy(run = run, occurrence = byRun[h.run.runId]?.activityOccurrence(asked.activityId) ?: asked.occurrence)
                    }
                    is Question.Child -> asked.copy(run = run)
                    is Question.Nexus -> asked.copy(run = run)
                    is Question.Waiting -> asked
                }
                question to h
            }
            .sortedWith(compareBy({ order(it.first.run) }, { it.first.toJson().toString() }))
            .toMap(LinkedHashMap())
    }

    private fun order(run: RunRef): Int = runOrder.indexOf(run.workflowId to run.runId).let { if (it < 0) Int.MAX_VALUE else it }

    // ---- what the stand-ins and the observer report -------------------------------------------------

    fun activityCalled(info: ActivityInfo, args: List<JsonNode>): Held {
        val runId = info.runIdOfWorkflow()
        val run = runOf(info.workflowId!!, runId, info.workflowType!!)
        val id = "${info.workflowId}/$runId/${info.activityId}/${info.attempt}"
        // A local activity leaves nothing in the history until it is over, so its calls are counted as they
        // come; a retried one keeps its activity id. Other activities are counted from the history.
        val occurrence = if (info.isLocal) {
            synchronized(localCounters) {
                val prefix = "$runId/${info.activityType}/"
                localCounters.getOrPut(prefix + info.activityId) { localCounters.keys.count { it.startsWith(prefix) } + 1 }
            }
        } else 0
        val h = Held(id, info, args, run)
        h.question = Question.Activity(
            run = run,
            type = info.activityType,
            local = info.isLocal,
            activityId = info.activityId,
            occurrence = occurrence,
            attempt = info.attempt,
            args = args,
            taskQueue = info.activityTaskQueue,
            startToClose = info.startToCloseTimeout.takeUnless { it.isZero },
            scheduleToClose = info.scheduleToCloseTimeout.takeUnless { it.isZero },
            retry = retryJson(info),
            startedAt = if (info.isLocal) null else Instant.ofEpochMilli(info.startedTimestamp),
        )
        return h
    }

    private fun retryJson(info: ActivityInfo): JsonNode? {
        // ActivityInfo.getRetryOptions came with SDK 1.31; before it, the question goes without.
        val retry = try {
            info.retryOptions
        } catch (_: NoSuchMethodError) {
            null
        } ?: return null
        if (makesOneAttempt(info.isLocal, info.scheduleToCloseTimeout, retry.maximumAttempts)) {
            // The policy the SDK reports is its default, which it does not apply here: say what happens instead.
            return JsonNodeFactory.instance.objectNode()
                .put("retries", false)
                .put("reason", "a local activity with neither a schedule-to-close timeout nor a maximum of attempts gets one attempt")
        }
        return JsonNodeFactory.instance.objectNode().also { node ->
            retry.initialInterval?.let { node.put("initialInterval", it.toString()) }
            node.put("backoffCoefficient", retry.backoffCoefficient)
            retry.maximumInterval?.let { node.put("maximumInterval", it.toString()) }
            node.put("maximumAttempts", retry.maximumAttempts)
            retry.doNotRetry?.takeIf { it.isNotEmpty() }?.let { types -> node.putArray("doNotRetry").also { a -> types.forEach(a::add) } }
        }
    }

    /** A reply given once for every remaining attempt of an activity, up to [lastAttempt]. */
    private class Repeat(val reply: Reply, val lastAttempt: Int)

    private fun repeatKey(q: Question.Activity) = "${q.run.workflowId}/${q.run.runId}/${q.activityId}"

    /**
     * The reply for this attempt, if an earlier answer was given for every remaining attempt. A retry
     * policy without an end would retry such an answer for ever, so after [REPEAT_LIMIT] attempts the
     * question is asked again.
     */
    fun autoReply(question: Question?): Reply? {
        val q = question as? Question.Activity ?: return null
        val repeat = autoReplies[repeatKey(q)] ?: return null
        if (q.attempt <= repeat.lastAttempt) return repeat.reply
        if (autoReplies.remove(repeatKey(q)) != null) {
            note("repeat", "${q.type} was given the same answer for $REPEAT_LIMIT attempts and its retry policy goes on; it is asked again")
        }
        return null
    }

    fun hold(h: Held, timingOut: Boolean) {
        h.taskToken = h.info!!.taskToken
        h.timingOut = timingOut
        held[h.id] = h
        poke()
    }

    fun holdLocal(h: Held): Reply {
        val future = CompletableFuture<Reply>()
        h.local = future
        held[h.id] = h
        poke()
        return future.get()
    }

    fun waitForEnd() {
        ended.await()
    }

    fun taskQueueUsed(queue: String) {
        if (queue !in setup.taskQueues && queue != scenario.taskQueue) learnt.updateAndGet { it.plus(Setup(setOf(queue))) }
    }

    fun childStarting(parent: WorkflowInfo, workflowId: String, workflowType: String, taskQueue: String) {
        val occurrence = childCounters.merge(parent.runId to workflowType, 1, Int::plus)!!
        children.putIfAbsent(workflowId, workflowType to occurrence)
        childQueues[workflowType] = taskQueue
        taskQueueUsed(taskQueue)
    }

    /** The Java type the workflow reads the result of an activity, a child or a Nexus operation into. */
    fun resultType(key: String, type: java.lang.reflect.Type) {
        resultTypes[key] = type
    }

    fun nexusCalled(caller: WorkflowInfo, endpoint: String, service: String, operation: String) {
        learnt.updateAndGet { it.plus(Setup(emptySet(), mapOf(service to setOf(operation)), setOf(endpoint))) }
        val run = runOf(caller.workflowId, caller.runId, caller.workflowType)
        val occurrence = nexusCounters.merge("${caller.runId}/$service/$operation", 1, Int::plus)!!
        nexusCalls.computeIfAbsent("$service/$operation") { java.util.concurrent.ConcurrentLinkedQueue() }.add(run to occurrence)
        endpoints[service] = endpoint
    }

    private val endpoints = ConcurrentHashMap<String, String>()

    /** A Nexus operation reaching its stand-in handler: held until the run answers it. */
    private fun nexusCalled(service: String, operation: String, input: RawValue): RawValue {
        val (run, occurrence) = nexusCalls["$service/$operation"]?.poll() ?: (runs.values.first() to 0)
        val h = Held("nexus/${run.runId}/$service/$operation/$occurrence", null, emptyList(), run)
        h.question = Question.Nexus(run, endpoints[service] ?: "", service, operation, occurrence, Payloads.json(input.payload))
        val future = CompletableFuture<Reply>()
        h.nexus = future
        held[h.id] = h
        poke()
        return when (val reply = future.get()) {
            is Reply.Value -> Payloads.raw(reply.value)
            is Reply.Failure -> throw io.nexusrpc.OperationException.failed(reply.toException())
            else -> throw io.nexusrpc.OperationException.canceled("cancelled in the simulation")
        }
    }

    fun externalSignalled(workflowId: String) {
        if (scenario.externals == Scenario.ExternalDefault.MISSING || runs.keys.any { it.first == workflowId }) return
        if (!externals.add(workflowId)) return
        // The signal is sent when the workflow task completes, after this returns: by then the target
        // exists. The client refuses to be called from a workflow thread, so another thread starts it.
        val started = CompletableFuture.supplyAsync {
            try {
                client.newUntypedWorkflowStub(
                    EXTERNAL_TYPE,
                    WorkflowOptions.newBuilder().setWorkflowId(workflowId).setTaskQueue(STAND_IN_QUEUE).build(),
                ).start()
            } catch (_: WorkflowExecutionAlreadyStarted) {
                null
            }
        }.get(10, TimeUnit.SECONDS) ?: return
        track(RunRef(started.workflowId, started.runId, EXTERNAL_TYPE, RunRef.Role.STAND_IN))
        note("external", "started a stand-in for the workflow $workflowId, which the workflow signals")
    }

    fun versionFor(info: WorkflowInfo, changeId: String): Int? = scenario.actions
        .filterIsInstance<Action.Version>()
        .firstOrNull { it.changeId == changeId && (it.run == null || it.run.matches(runOf(info.workflowId, info.runId, info.workflowType))) }
        ?.version

    fun sideEffectFor(info: WorkflowInfo, occurrence: Int): Action.SideEffect? = scenario.actions
        .filterIsInstance<Action.SideEffect>()
        .firstOrNull { it.occurrence == occurrence && (it.run == null || it.run.matches(runOf(info.workflowId, info.runId, info.workflowType))) }

    /**
     * Which side effect of its workflow id the [nth] one of [info]'s run is, counting on through
     * continue-as-new: every other run of the workflow id met so far ran before this one.
     */
    fun sideEffectNumber(info: WorkflowInfo, nth: Int): Int {
        sideEffectsMet.merge(info.workflowId to info.runId, nth, ::maxOf)
        return nth + sideEffectsMet.entries.filter { (run, _) -> run.first == info.workflowId && run.second != info.runId }.sumOf { it.value }
    }

    /**
     * A run id for [info]'s run that is the same at every step, unlike the test server's: made from the
     * workflow id and which run of it this is. The SDK's own randomness is seeded from it.
     */
    fun steadyRunId(info: WorkflowInfo): String {
        val ids = runsOfId.computeIfAbsent(info.workflowId) { mutableListOf() }
        val nth = synchronized(ids) { ids.indexOf(info.runId).takeIf { it >= 0 } ?: ids.size.also { ids += info.runId } } + 1
        return java.util.UUID.nameUUIDFromBytes("${info.workflowId}/$nth".toByteArray()).toString()
    }

    /** Keeps what a side effect's own function drew, where JSON can carry it back into a later run. */
    fun sideEffectDrawn(info: WorkflowInfo, number: Int, value: Any?) {
        val payload = dataConverter.toPayload(value).orElse(null) ?: return
        if (payload.metadataMap["encoding"]?.toStringUtf8() !in setOf("json/plain", "binary/null")) return
        synchronized(drawn) { drawn += Action.SideEffect(number, Payloads.json(payload), RunSelector(workflowId = info.workflowId)) }
    }

    fun <T> awaiting(info: WorkflowInfo, what: String, body: () -> T): T {
        val list = awaits.computeIfAbsent(info.runId) { java.util.Collections.synchronizedList(mutableListOf()) }
        val entry = "${info.workflowType} ${info.workflowId}: $what"
        list += entry
        try {
            return body()
        } finally {
            list -= entry
        }
    }

    fun childDecision(info: WorkflowInfo): ChildDecision {
        val (type, occurrence) = children[info.workflowId] ?: (info.workflowType to null)
        val decision = scenario.actions.filterIsInstance<Action.Child>().firstOrNull {
            it.type == type && (it.workflowId == null || it.workflowId == info.workflowId) &&
                (it.occurrence == null || it.occurrence == occurrence)
        }
        return when {
            decision == null -> if (scenario.children == Scenario.ChildDefault.RUN) ChildDecision.Run else ChildDecision.Ask
            decision.reply == null -> ChildDecision.Run
            else -> ChildDecision.Answer(decision.reply)
        }
    }

    fun childAsks(info: WorkflowInfo, args: Array<out Any?>) {
        val run = runOf(info.workflowId, info.runId, info.workflowType)
        val json = args.map { if (it is JsonNode) it else Payloads.json(dataConverter.toPayload(it).get()) }
        val h = Held("child/${info.workflowId}/${info.runId}", null, json, run)
        h.question = Question.Child(run, json)
        held[h.id] = h
        poke()
    }

    /** A stand-in failed of itself, not with an answer: the run cannot go on as the scenario says. */
    fun standInFailed(cause: Throwable) {
        failure.compareAndSet(null, cause.toString())
        poke()
    }

    fun constructionFailed(type: Class<*>, cause: Throwable) {
        construction.compareAndSet(null, "${type.name}: $cause")
        poke()
    }

    fun decode(value: JsonNode?, method: Method): Any? = decode(value, method.returnType, method.genericReturnType)

    fun <T> decode(value: JsonNode?, type: Class<T>, genericType: java.lang.reflect.Type): T =
        dataConverter.fromPayload(Payloads.payload(value), type, genericType)

    // ---- level 2: attempts of real code, their requests, and what they were refused ------------------

    /**
     * Every attempt of an activity, whatever implements it. In level 2 an attempt of an activity with
     * code runs that code, through the gate, unless an answer as a whole waits for it: an `answer`
     * action further on that fits it and that no other attempt took, or an answer given for every
     * later attempt. Then it is asked as a whole, as in level 1.
     */
    fun attempt(
        context: io.temporal.activity.ActivityExecutionContext,
        arguments: Array<out Any?>,
        body: () -> io.temporal.common.interceptors.ActivityInboundCallsInterceptor.ActivityOutput,
    ): io.temporal.common.interceptors.ActivityInboundCallsInterceptor.ActivityOutput {
        val level2 = config.level2 ?: return body()
        val info = context.info
        if (info.activityType !in level2.host.activityTypes) return body()
        if (stopped) throw SimulationStopped()
        val h = activityCalled(info, Payloads.json(arguments, dataConverter))
        val first = h.question as Question.Activity
        val asked = (if (info.isLocal) first else first.copy(occurrence = occurrenceOf(info, h.run)))
            .copy(lastFailure = lastFailures[failureKey(h.run, info.activityId)])
        h.question = asked
        val auto = autoReply(asked)
        if (auto != null || reserve(asked, h.id)) return output(StandInActivity.answering(this) { StandInActivity.answer(this, context, h, auto) })
        h.question = null
        return gate(Attempt(h, context, asked, arrivals.incrementAndGet()), body)
    }

    private fun output(value: Any?) = io.temporal.common.interceptors.ActivityInboundCallsInterceptor.ActivityOutput(value)

    /** Whether the current thread runs an attempt's real code; the stand-in is then reached only for a type without code. */
    fun inRealCode(): Boolean = realCode.get() != null

    /** The how-manyth call of its type in its run the attempt of a (not local) activity is, from the history. */
    private fun occurrenceOf(info: ActivityInfo, run: RunRef): Int =
        RunState(run, history(run.workflowId, run.runId)).activityOccurrence(info.activityId) ?: 1

    /** Takes the first `answer` action not yet applied that fits [question], if no attempt took it before. */
    private fun reserve(question: Question.Activity, attemptId: String): Boolean {
        val from = currentAction ?: 0
        for (i in from until scenario.actions.size) {
            val action = scenario.actions[i] as? Action.Answer ?: continue
            if (!fits(action, question)) continue
            if (reserved.putIfAbsent(i, attemptId) == null) return true
        }
        return false
    }

    private fun fits(action: Action.Answer, question: Question.Activity): Boolean =
        action.name == question.type && (action.run == null || action.run.matches(runs[question.run.workflowId to question.run.runId] ?: question.run)) &&
            (action.occurrence == null || action.occurrence == question.occurrence) &&
            (action.attempt == null || action.attempt == question.attempt)

    /**
     * Runs the attempt's code once the run lets it into the gate. Its requests become questions as they
     * arrive. If it is refused something on the way, it becomes a question about the whole activity:
     * whatever its code then does, the activity waits for an answer as a whole.
     */
    private fun gate(
        a: Attempt,
        body: () -> io.temporal.common.interceptors.ActivityInboundCallsInterceptor.ActivityOutput,
    ): io.temporal.common.interceptors.ActivityInboundCallsInterceptor.ActivityOutput {
        val h = a.held
        h.attempt = a
        h.queued = true
        held[h.id] = h
        poke()
        a.admitted.await()
        if (stopped) {
            held.remove(h.id)
            throw SimulationStopped()
        }
        val outcome = try {
            a.running = true
            realCode.set(a)
            Result.success(config.level2!!.host.around(body))
        } catch (e: NoCode) {
            // Reached the stand-in: the type has no code here after all.
            leave(a)
            h.attempt = null
            h.question = a.asked
            return output(StandInActivity.answering(this) { StandInActivity.answer(this, a.context, h, autoReply(a.asked)) })
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            realCode.remove()
            a.running = false
        }
        if (stopped) {
            leave(a)
            held.remove(h.id)
            outcome.exceptionOrNull()?.let { throw it }
            throw SimulationStopped()
        }
        if (!a.converted) {
            outcome.exceptionOrNull()?.let { failure -> lastFailures[failureKey(h.run, a.context.info.activityId)] = describe(failure) }
            leave(a)
            held.remove(h.id)
            poke()
            return outcome.getOrThrow()
        }
        // Refused something: the code's own end does not count. The activity waits for an answer as a whole.
        outcome.exceptionOrNull()?.let { failure -> h.question = (h.question as? Question.Activity)?.copy(failure = describe(failure)) }
        leave(a)
        if (a.context.info.isLocal) {
            poke()
            return output(StandInActivity.answering(this) { StandInActivity.reply(this, a.context.info, h.local!!.get()) })
        }
        a.context.doNotCompleteOnReturn()
        poke()
        return output(null)
    }

    private fun failureKey(run: RunRef, activityId: String) = "${run.runId}/$activityId"

    private fun leave(a: Attempt) {
        synchronized(gateLock) { if (inGate === a) inGate = null }
    }

    /**
     * Lets the next attempt into the gate when nobody is in it: the first in a fixed order (by run,
     * then by where its activity was scheduled), so that a run from scratch meets the same attempts in
     * the same order however their threads raced.
     */
    private fun admit(states: List<RunState>): Boolean {
        if (config.level2 == null) return false
        synchronized(gateLock) {
            if (inGate != null) return false
            val waiting = held.values.filter { it.queued }
            if (waiting.isEmpty()) return false
            val scheduled = states.associate { state ->
                state.ref.runId to state.pendingActivities.associate { it.activityId to it.event.eventId }
            }
            val next = waiting.minWith(
                compareBy<Held>({ order(it.run) }, { if (it.info!!.isLocal) Long.MAX_VALUE else scheduled[it.run.runId]?.get(it.info.activityId) ?: Long.MAX_VALUE })
                    .thenBy { it.attempt!!.arrival },
            )
            val a = next.attempt!!
            inGate = a
            next.queued = false
            a.admitted.countDown()
        }
        poke()
        return true
    }

    /** A request that arrived on one of the routes while this run is under way. */
    fun callArrived(request: ReceivedRequest, exchange: Exchange) {
        val level2 = config.level2 ?: return exchange.abort()
        if (stopped) return exchange.abort()
        if (request.method == "CONNECT") {
            // HTTPS through the proxy: the simulation does not end TLS. Refusing it makes the attempt a question as a whole.
            level2.agent.deny("https", request.target)
            return exchange.respond(403, listOf("Content-Type" to "text/plain"), "the simulation does not intercept HTTPS".toByteArray())
        }
        val a = inGate
        if (a == null || a.converted) {
            level2.agent.deny("outside an activity", request.url)
            return exchange.respond(502, listOf("Content-Type" to "text/plain"), "no activity of the simulation is running".toByteArray())
        }
        val h = a.held
        val info = a.context.info
        val question = Question.Call(
            run = h.run,
            type = info.activityType,
            local = info.isLocal,
            activityId = info.activityId,
            occurrence = a.asked.occurrence,
            attempt = info.attempt,
            call = a.calls.incrementAndGet(),
            request = request.toCall(),
            ir = level2.ir?.match(info.activityType, request),
            lastFailure = a.asked.lastFailure,
        )
        h.exchange = exchange
        h.question = question
        poke()
    }

    /**
     * The agent recorded a denial. One during an attempt makes the attempt a question as a whole; any
     * other is noted in the run's log.
     */
    fun denied() {
        val level2 = config.level2 ?: return
        val a = inGate
        val fresh = synchronized(gateLock) {
            level2.agent.denials(denialMark).also { denialMark += it.size }
        }
        if (fresh.isEmpty()) return
        if (a == null) {
            fresh.forEach { note("denied", "${it.text} (by ${it.component.ifEmpty { "unknown code" }} on thread ${it.thread}), outside any activity") }
            return
        }
        a.reached += fresh.map { it.text }.filter { it !in a.reached }
        if (a.converted) {
            a.held.question = (a.held.question as? Question.Activity)?.copy(reached = a.reached.toList())
            return
        }
        a.converted = true
        val h = a.held
        h.exchange?.abort()
        h.exchange = null
        if (a.context.info.isLocal) h.local = CompletableFuture() else h.taskToken = a.context.info.taskToken
        h.question = a.asked.copy(reached = a.reached.toList())
        poke()
    }

    private fun describe(failure: Throwable): String =
        generateSequence(failure) { it.cause.takeIf { c -> c !== it } }.take(6)
            .joinToString(" <- ") { (it as? ApplicationFailure)?.let { f -> "${f.type}: ${f.originalMessage}" } ?: "${it.javaClass.name}: ${it.message}" }
            .take(1000)

    private fun respond(action: Action.Respond, settled: Settled): String? {
        val question = settled.questions.filterIsInstance<Question.Call>().firstOrNull(action::fits)
            ?: return "no open call fits ${action.toJson()}"
        val h = settled.heldFor.getValue(question)
        val exchange = h.exchange ?: return "the call ${question.key} cannot be answered any more"
        // Before the response: the code may send its next request at once.
        h.exchange = null
        h.question = null
        when (action.fault) {
            Action.Respond.Fault.TIMEOUT -> exchange.abort()
            Action.Respond.Fault.RESET -> exchange.reset()
            null -> {
                val body = action.body
                val (bytes, type) = when {
                    body == null || body.isNull -> ByteArray(0) to null
                    body.isTextual -> body.asText().toByteArray() to "text/plain; charset=utf-8"
                    else -> Payloads.json.writeValueAsBytes(body) to "application/json"
                }
                val headers = action.headers.toMutableList()
                if (type != null && headers.none { it.first.equals("Content-Type", ignoreCase = true) }) headers += "Content-Type" to type
                exchange.respond(action.status, headers, bytes)
            }
        }
        return null
    }

    // ---- delivering actions -------------------------------------------------------------------------

    /** Applies [action]; returns why it does not fit, or null. */
    private fun deliver(action: Action, settled: Settled): String? = when (action) {
        is Action.Answer -> answer(action, settled)
        is Action.Respond -> respond(action, settled)
        is Action.Signal -> {
            stubOf(action.run, settled).signal(action.name, *action.args.map(Payloads::raw).toTypedArray())
            null
        }
        is Action.Update -> update(action, settled)
        is Action.Query -> query(action, settled)
        is Action.Cancel -> {
            stubOf(action.run, settled).cancel()
            null
        }
        is Action.Advance -> advance(action.by, settled)
        is Action.SuggestContinueAsNew -> {
            suggestContinueAsNew.set(action.on)
            null
        }
        is Action.Decision -> null
    }

    private fun answer(action: Action.Answer, settled: Settled): String? {
        val candidates = settled.questions.filter { question ->
            val name = when (question) {
                is Question.Activity -> question.type
                is Question.Nexus -> question.name
                else -> null
            }
            val occurrence = (question as? Question.Activity)?.occurrence ?: (question as? Question.Nexus)?.occurrence
            name == action.name &&
                (action.run == null || action.run.matches(question.run)) &&
                (action.occurrence == null || action.occurrence == occurrence) &&
                (action.attempt == null || action.attempt == (question as? Question.Activity)?.attempt)
        }
        val question = candidates.firstOrNull() ?: return "no open question fits ${action.toJson()}"
        if (action.reply == Reply.Cancelled && (question !is Question.Activity || !question.cancelRequested)) {
            return "only an activity that its workflow asked to cancel can be answered cancelled: ${question.toJson()}"
        }
        val h = settled.heldFor.getValue(question)
        if (action.repeat && question is Question.Activity) autoReplies[repeatKey(question)] = Repeat(action.reply, question.attempt + REPEAT_LIMIT - 1)
        val reply = action.reply
        when {
            h.local != null -> {
                held.remove(h.id)
                h.local!!.complete(reply)
            }
            h.nexus != null -> {
                held.remove(h.id)
                h.nexus!!.complete(reply)
            }
            h.taskToken != null -> {
                val completion = client.newActivityCompletionClient()
                when (reply) {
                    is Reply.Value -> {
                        held.remove(h.id)
                        completion.complete(h.taskToken!!, Payloads.raw(reply.value))
                    }
                    is Reply.Failure -> {
                        held.remove(h.id)
                        completion.completeExceptionally(h.taskToken!!, reply.toException())
                    }
                    Reply.Cancelled -> {
                        held.remove(h.id)
                        completion.reportCancellation(h.taskToken!!, null)
                    }
                    Reply.Timeout -> {
                        val timeout = settled.deadlines.firstOrNull {
                            it.run.runId == h.run.runId && it.what.startsWith("start-to-close timeout of ${(question as Question.Activity).type} attempt ${question.attempt}")
                        } ?: return "the activity has no start-to-close timeout to run out"
                        held.remove(h.id)
                        skipTo(timeout.at)
                    }
                }
            }
            else -> return "${question.toJson()} cannot be answered this way"
        }
        return null
    }

    private fun update(action: Action.Update, settled: Settled): String? {
        val run = target(action.run, settled)
        val stub = client.newUntypedWorkflowStub(run.workflowId)
        val entry = entry("update", action.name)
        try {
            val handle = stub.startUpdate(action.name, WorkflowUpdateStage.ACCEPTED, RawValue::class.java, *action.args.map(Payloads::raw).toTypedArray())
            // A validator that rejects the update leaves no event, and the handle fails as a handler would:
            // only the history tells the two apart.
            val accepted = history(run.workflowId, run.runId).any { event ->
                event.eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED &&
                    event.workflowExecutionUpdateAcceptedEventAttributes.acceptedRequest.meta.updateId == handle.id
            }
            entry.put("accepted", accepted)
            handle.resultAsync.whenComplete { result, failure ->
                synchronized(log) {
                    if (failure != null) entry.put(if (accepted) "failure" else "rejection", (failure.cause as? ApplicationFailure)?.originalMessage ?: failure.cause?.message ?: failure.message)
                    else entry.set<JsonNode>("result", Payloads.json(result.payload))
                }
            }
        } catch (e: WorkflowUpdateException) {
            entry.put("accepted", false)
            entry.put("rejection", (e.cause as? ApplicationFailure)?.originalMessage ?: e.cause?.message ?: e.message)
        }
        synchronized(log) { log += entry }
        return null
    }

    private fun query(action: Action.Query, settled: Settled): String? {
        if (held.values.any { it.local != null }) return "a query cannot run while a local activity waits for its answer"
        val result = stubOf(action.run, settled).query(action.name, RawValue::class.java, *action.args.map(Payloads::raw).toTypedArray())
        val entry = entry("query", action.name)
        entry.set<JsonNode>("result", Payloads.json(result.payload))
        synchronized(log) { log += entry }
        return null
    }

    private fun stubOf(selector: RunSelector?, settled: Settled): WorkflowStub = client.newUntypedWorkflowStub(target(selector, settled).workflowId)

    /** The run an action goes to: the latest run the selector names, or of the main workflow. */
    private fun target(selector: RunSelector?, settled: Settled): RunRef =
        settled.states.map { it.ref }.lastOrNull { if (selector == null) it.role == RunRef.Role.MAIN else selector.matches(it) }
            ?: settled.states.first().ref

    /**
     * Lets time pass, one deadline at a time so that what is due fires in its order. A duration stops
     * early where the workflow asks something new: the clock waits for the user's answer.
     */
    private fun advance(by: Duration?, settled: Settled): String? {
        val clock = clock ?: return "time cannot be moved: the service's clock is not held"
        if (by == null) {
            val next = settled.deadlines.minByOrNull { it.at } ?: return "nothing waits for time"
            note("advance", "to ${next.at}: ${next.what}")
            clock.skipTo(next.at)
            return null
        }
        val target = settled.now + by
        val asked = settled.questions.filter { it !is Question.Waiting }.toSet()
        var current = settled
        while (true) {
            val next = current.deadlines.minByOrNull { it.at }
            if (next == null || next.at > target) {
                clock.skipTo(target)
                note("advance", "to $target")
                return null
            }
            clock.skipTo(next.at)
            current = settle()
            val fresh = current.questions.filter { it !is Question.Waiting && it !in asked }
            if (fresh.isNotEmpty() || current.mainEnded || current.stuck != null) {
                note("advance", "to ${next.at} of $target: the workflow asks something")
                return null
            }
        }
    }

    private fun skipTo(instant: Instant) {
        val clock = checkNotNull(clock) { "time cannot be moved: the service's clock is not held" }
        clock.skipTo(instant)
    }

    // ---- reading the service ------------------------------------------------------------------------

    private fun history(workflowId: String, runId: String): List<HistoryEvent> =
        env.workflowServiceStubs.blockingStub().getWorkflowExecutionHistory(
            GetWorkflowExecutionHistoryRequest.newBuilder()
                .setNamespace(env.namespace)
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(workflowId).setRunId(runId))
                .build(),
        ).history.eventsList

    private fun describe(ref: RunRef) =
        env.workflowServiceStubs.blockingStub().describeWorkflowExecution(
            DescribeWorkflowExecutionRequest.newBuilder()
                .setNamespace(env.namespace)
                .setExecution(WorkflowExecution.newBuilder().setWorkflowId(ref.workflowId).setRunId(ref.runId))
                .build(),
        ).pendingActivitiesList

    private fun result(status: RunResult.Status, settled: Settled, used: Int, mismatch: String? = null, stuck: String? = null): RunResult {
        val histories = runOrder.map { key ->
            val ref = runs.getValue(key)
            ref to client.fetchHistory(ref.workflowId, ref.runId)
        }
        return RunResult(
            status = status,
            actionsUsed = used,
            questions = if (status == RunResult.Status.WAITING || status == RunResult.Status.MISMATCH) settled.questions else emptyList(),
            now = settled.now,
            close = settled.mainClose,
            mismatch = mismatch,
            stuck = stuck,
            histories = histories,
            log = synchronized(log) { log.toList() },
            timings = timings,
            setup = setup,
            resultTypes = resultTypes.toMap(),
            childQueues = childQueues.toMap(),
            progress = marks.toList(),
            drawn = synchronized(drawn) { drawn.toList() },
        )
    }

    private fun entry(kind: String, name: String): ObjectNode =
        JsonNodeFactory.instance.objectNode().put(kind, name).also { node -> currentAction?.let { node.put("action", it) } }

    private fun note(kind: String, text: String) {
        synchronized(log) { log += entry(kind, text) }
    }

    private fun poke() {
        pokes.incrementAndGet()
        lock.lock()
        try {
            poked.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Wakes the settling loop whenever a worker hears from the service, and tells the workflow that the
     * service suggests to continue as new once the scenario says so.
     */
    private inner class WorkerCalls : ClientInterceptor {
        override fun <ReqT, RespT> interceptCall(method: MethodDescriptor<ReqT, RespT>, callOptions: CallOptions, next: Channel): ClientCall<ReqT, RespT> {
            val workerCall = method.bareMethodName?.let { it.startsWith("Poll") || it.startsWith("Respond") } == true
            if (!workerCall) return next.newCall(method, callOptions)
            return object : SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
                override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                    super.start(
                        object : SimpleForwardingClientCallListener<RespT>(responseListener) {
                            override fun onMessage(message: RespT) {
                                @Suppress("UNCHECKED_CAST")
                                val seen = if (message is PollWorkflowTaskQueueResponse && suggestContinueAsNew.get()) suggest(message) as RespT else message
                                super.onMessage(seen)
                            }

                            override fun onClose(status: Status, trailers: Metadata) {
                                super.onClose(status, trailers)
                                poke()
                            }
                        },
                        headers,
                    )
                }
            }
        }

        private fun suggest(task: PollWorkflowTaskQueueResponse): PollWorkflowTaskQueueResponse {
            val history = task.history.toBuilder()
            history.eventsBuilderList
                .filter { it.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_STARTED }
                .forEach { it.workflowTaskStartedEventAttributesBuilder.suggestContinueAsNew = true }
            return task.toBuilder().setHistory(history).build()
        }
    }

    companion object {
        /**
         * Closes environments on daemon threads, so that it never keeps a process alive. An environment
         * with local activities takes about a second to close (the SDK waits for its timers), much longer
         * than a run, and its threads live until then: at most [CLOSING_AT_ONCE] close at once, and a run
         * that finds them all busy closes its own before it returns.
         */
        private val CLOSING = java.util.concurrent.ThreadPoolExecutor(
            0, CLOSING_AT_ONCE, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
            { task -> Thread(task, "simulator-close").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy(),
        )
        private const val CLOSING_AT_ONCE = 8

        const val STAND_IN_QUEUE = "durable-atlas-stand-ins"

        /** How long a run that is over waits for the attempt in the gate to leave it. */
        val STOP_WAIT: Duration = Duration.ofSeconds(5)
        const val NEXUS_QUEUE = "durable-atlas-nexus"
        const val EXTERNAL_TYPE = "ExternalStandIn"
        val SETTLE_LIMIT: Duration = Duration.ofSeconds(20)

        /** How many attempts one answer given for every remaining attempt covers at most. */
        const val REPEAT_LIMIT = 100

        fun activityKey(type: String) = "activity:$type"

        fun childKey(type: String) = "child:$type"

        fun nexusKey(service: String, operation: String) = "nexus:$service.$operation"

        private fun elapsed(since: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)

        /**
         * Whether the SDK gives an activity a single attempt whatever its retry policy says. It retries a
         * local activity only when the activity has a schedule-to-close timeout or a maximum of attempts
         * (`LocalActivityWorker.isRetryPolicyNotSet` in SDK 1.41): without either, its first failure or
         * timeout is final.
         */
        internal fun makesOneAttempt(local: Boolean, scheduleToClose: Duration, maximumAttempts: Int): Boolean =
            local && scheduleToClose.isZero && maximumAttempts <= 0
    }
}
