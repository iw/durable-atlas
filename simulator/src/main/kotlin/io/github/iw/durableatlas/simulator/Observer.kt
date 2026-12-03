package io.github.iw.durableatlas.simulator

import io.temporal.activity.ActivityExecutionContext
import io.temporal.common.interceptors.ActivityInboundCallsInterceptor
import io.temporal.common.interceptors.ActivityInboundCallsInterceptorBase
import io.temporal.common.interceptors.WorkerInterceptorBase
import io.temporal.common.interceptors.WorkflowInboundCallsInterceptor
import io.temporal.common.interceptors.WorkflowInboundCallsInterceptorBase
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptor
import io.temporal.common.interceptors.WorkflowOutboundCallsInterceptorBase
import io.temporal.workflow.Functions
import io.temporal.workflow.TimerOptions
import io.temporal.workflow.Workflow
import java.lang.reflect.Type
import java.time.Duration
import java.util.function.Supplier

/**
 * Watches what the workflows ask of the SDK, from inside them: what they wait for, which children,
 * activities and Nexus operations they start, where, and into which type they read the result, which
 * version a change takes and what a side effect records where the scenario says so. It also makes
 * the target of a signal exist before the signal is sent, where the scenario wants a stand-in.
 *
 * It decides how a child runs, whoever registered the child's code: its code, an answer as a whole,
 * or a question. And it puts every activity attempt through [SimulationRun.attempt], which in level 2
 * runs the activity's real code one attempt at a time.
 *
 * It also gives the SDK's own randomness a seed that is the same at every step (see [steadyRandomness]).
 */
class Observer(private val run: SimulationRun) : WorkerInterceptorBase() {
    override fun interceptWorkflow(next: WorkflowInboundCallsInterceptor): WorkflowInboundCallsInterceptor =
        object : WorkflowInboundCallsInterceptorBase(next) {
            override fun init(outboundCalls: WorkflowOutboundCallsInterceptor) {
                steadyRandomness()
                super.init(Outbound(outboundCalls))
            }

            override fun execute(input: WorkflowInboundCallsInterceptor.WorkflowInput): WorkflowInboundCallsInterceptor.WorkflowOutput {
                steadyRandomness()
                val info = Workflow.getInfo()
                if (info.parentWorkflowId.isPresent) {
                    when (val decision = run.childDecision(info)) {
                        is ChildDecision.Answer -> return WorkflowInboundCallsInterceptor.WorkflowOutput(
                            when (val reply = decision.reply) {
                                is Reply.Value -> Payloads.raw(reply.value)
                                is Reply.Failure -> throw reply.toException()
                                else -> throw IllegalArgumentException("a child workflow is answered with a result or a failure")
                            },
                        )
                        ChildDecision.Ask -> {
                            run.childAsks(info, input.arguments)
                            Workflow.await { false }
                        }
                        ChildDecision.Run -> Unit
                    }
                }
                return super.execute(input)
            }
        }

    override fun interceptActivity(next: ActivityInboundCallsInterceptor): ActivityInboundCallsInterceptor =
        object : ActivityInboundCallsInterceptorBase(next) {
            private lateinit var context: ActivityExecutionContext

            override fun init(context: ActivityExecutionContext) {
                this.context = context
                super.init(context)
            }

            override fun execute(input: ActivityInboundCallsInterceptor.ActivityInput): ActivityInboundCallsInterceptor.ActivityOutput =
                run.attempt(context, input.arguments) { super.execute(input) }
        }

    /**
     * Makes `Workflow.randomUUID()` and `Workflow.newRandom()`, which no interceptor sees, draw the same
     * at every step. The SDK seeds them from the run's original run id, which the test server makes up
     * afresh on every run; this puts in its place one made from the workflow id and which run of it
     * this is ([SimulationRun.steadyRunId]). Only a reset changes the seed again, and a simulation never
     * resets. Where the SDK keeps the seed elsewhere, nothing changes: the randomness draws anew.
     */
    private fun steadyRandomness() {
        runCatching {
            fun Any.field(name: String): Any? = generateSequence<Class<*>>(javaClass) { it.superclass }
                .firstNotNullOf { type -> runCatching { type.getDeclaredField(name) }.getOrNull() }
                .also { it.isAccessible = true }.get(this)
            val root = Class.forName("io.temporal.internal.sync.WorkflowInternal")
                .getDeclaredMethod("getRootWorkflowContext").also { it.isAccessible = true }.invoke(null)
            val machines = root.field("replayContext")!!.field("workflowStateMachines")!!
            machines.javaClass.getDeclaredField("currentRunId").also { it.isAccessible = true }
                .set(machines, run.steadyRunId(Workflow.getInfo()))
        }
    }

    private inner class Outbound(next: WorkflowOutboundCallsInterceptor) : WorkflowOutboundCallsInterceptorBase(next) {
        private fun info() = Workflow.getInfo()

        /** Side effects met so far by this instance of the workflow; a replay starts a new instance. */
        private var sideEffects = 0

        override fun <R> executeActivity(input: WorkflowOutboundCallsInterceptor.ActivityInput<R>): WorkflowOutboundCallsInterceptor.ActivityOutput<R> {
            input.options.taskQueue?.let { run.taskQueueUsed(it) }
            run.resultType(SimulationRun.activityKey(input.activityName), input.resultType)
            return super.executeActivity(input)
        }

        override fun <R> executeLocalActivity(input: WorkflowOutboundCallsInterceptor.LocalActivityInput<R>): WorkflowOutboundCallsInterceptor.LocalActivityOutput<R> {
            run.resultType(SimulationRun.activityKey(input.activityName), input.resultType)
            return super.executeLocalActivity(input)
        }

        override fun <R> executeChildWorkflow(input: WorkflowOutboundCallsInterceptor.ChildWorkflowInput<R>): WorkflowOutboundCallsInterceptor.ChildWorkflowOutput<R> {
            run.childStarting(info(), input.workflowId, input.workflowType, input.options.taskQueue ?: info().taskQueue)
            run.resultType(SimulationRun.childKey(input.workflowType), input.resultType)
            return super.executeChildWorkflow(input)
        }

        override fun <R> executeNexusOperation(input: WorkflowOutboundCallsInterceptor.ExecuteNexusOperationInput<R>): WorkflowOutboundCallsInterceptor.ExecuteNexusOperationOutput<R> {
            run.nexusCalled(info(), input.endpoint, input.service, input.operation)
            run.resultType(SimulationRun.nexusKey(input.service, input.operation), input.resultType)
            return super.executeNexusOperation(input)
        }

        override fun signalExternalWorkflow(input: WorkflowOutboundCallsInterceptor.SignalExternalInput): WorkflowOutboundCallsInterceptor.SignalExternalOutput {
            run.externalSignalled(input.execution.workflowId)
            return super.signalExternalWorkflow(input)
        }

        override fun getVersion(changeId: String, minSupported: Int, maxSupported: Int): Int {
            val chosen = run.versionFor(info(), changeId)
            val max = if (chosen != null && chosen in minSupported..maxSupported) chosen else maxSupported
            return super.getVersion(changeId, minSupported, max)
        }

        override fun <R> sideEffect(resultClass: Class<R>, resultType: Type, func: Functions.Func<R>): R {
            val number = run.sideEffectNumber(info(), ++sideEffects)
            val chosen = run.sideEffectFor(info(), number)
            return super.sideEffect(resultClass, resultType) {
                if (chosen != null) run.decode(chosen.value, resultClass, resultType)
                else func.apply().also { run.sideEffectDrawn(info(), number, it) }
            }
        }

        override fun await(timeout: Duration, reason: String?, unblockCondition: Supplier<Boolean>): Boolean =
            run.awaiting(info(), "await ${reason ?: ""} up to $timeout".replace("  ", " ")) {
                super.await(timeout, reason, unblockCondition)
            }

        override fun await(timeout: Duration, options: TimerOptions?, reason: String?, unblockCondition: Supplier<Boolean>): Boolean =
            run.awaiting(info(), "await ${reason ?: ""} up to $timeout".replace("  ", " ")) {
                super.await(timeout, options, reason, unblockCondition)
            }

        override fun await(reason: String?, unblockCondition: Supplier<Boolean>) {
            run.awaiting(info(), "await ${reason ?: ""}".trim()) { super.await(reason, unblockCondition) }
        }
    }
}
