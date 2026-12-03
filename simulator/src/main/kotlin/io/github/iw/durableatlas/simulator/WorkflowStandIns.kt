package io.github.iw.durableatlas.simulator

import io.temporal.common.converter.EncodedValues
import io.temporal.workflow.DynamicSignalHandler
import io.temporal.workflow.DynamicWorkflow
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** A workflow implementation of the user's code: the interface it is registered under, and how it is made. */
class WorkflowImplementation(val implementation: Class<*>, val workflowInterface: Class<*>, private val factory: (() -> Any)?) {
    val workflowType: String = workflowType(workflowInterface)

    fun newInstance(): Any = factory?.invoke() ?: implementation.getDeclaredConstructor().newInstance()

    companion object {
        /** The workflow interfaces [implementation] implements, each with what makes the workflow. */
        fun of(implementation: Class<*>, factory: (() -> Any)? = null): List<WorkflowImplementation> =
            interfaces(implementation)
                .filter { iface -> iface.isAnnotationPresent(WorkflowInterface::class.java) && iface.methods.any { it.isAnnotationPresent(WorkflowMethod::class.java) } }
                .map { WorkflowImplementation(implementation, it, factory) }

        private fun interfaces(type: Class<*>): Set<Class<*>> {
            val all = linkedSetOf<Class<*>>()
            var current: Class<*>? = type
            while (current != null) {
                current.interfaces.forEach { collect(it, all) }
                current = current.superclass
            }
            return all
        }

        private fun collect(type: Class<*>, into: MutableSet<Class<*>>) {
            if (into.add(type)) type.interfaces.forEach { collect(it, into) }
        }

        fun workflowType(workflowInterface: Class<*>): String {
            val method = workflowInterface.methods.first { it.isAnnotationPresent(WorkflowMethod::class.java) }
            return method.getAnnotation(WorkflowMethod::class.java).name.ifEmpty { workflowInterface.simpleName }
        }
    }
}

/**
 * Makes the workflow object of each new run of a registered type. The main workflow and every child
 * that runs as code get the user's class. A child answered as a whole, or one nobody has decided
 * about yet, gets an object whose code never runs: the [Observer] answers or asks for it, and the
 * user's class is not made.
 */
class WorkflowMaker(private val run: SimulationRun, private val implementation: WorkflowImplementation) {
    fun make(): Any {
        val info = Workflow.getInfo()
        if (info.parentWorkflowId.isPresent && run.childDecision(info) != ChildDecision.Run) {
            return proxy { _, _ -> throw IllegalStateException("the simulation answers this child itself") }
        }
        return try {
            implementation.newInstance()
        } catch (e: Throwable) {
            val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
            run.constructionFailed(implementation.implementation, cause)
            throw Error("The simulation cannot make ${implementation.implementation.name}: $cause", cause)
        }
    }

    /** An object of the workflow interface whose workflow method does [body] and whose handlers do nothing. */
    private fun proxy(body: (Method, Array<out Any?>) -> Any?): Any {
        val iface = implementation.workflowInterface
        val handler = InvocationHandler { proxy, method, args ->
            when {
                method.isAnnotationPresent(WorkflowMethod::class.java) -> body(method, args ?: emptyArray())
                method.name == "toString" && method.parameterCount == 0 -> "stand-in ${iface.simpleName}"
                method.name == "hashCode" && method.parameterCount == 0 -> System.identityHashCode(proxy)
                method.name == "equals" && method.parameterCount == 1 -> proxy === args?.get(0)
                else -> null
            }
        }
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), handler)
    }
}

/**
 * Runs every workflow type that the simulation has no code for: a child answered as a whole (the
 * [Observer] answers it before this runs), a child to run whose code is not here, which asks to be
 * answered, and the target of a signal that exists nowhere else. It accepts every signal and never
 * ends by itself.
 */
class StandInWorkflow(private val run: SimulationRun) : DynamicWorkflow {
    override fun execute(args: EncodedValues): Any? {
        Workflow.registerListener(DynamicSignalHandler { _, _ -> })
        val info = Workflow.getInfo()
        if (info.parentWorkflowId.isPresent) run.childAsks(info, Payloads.json(args).toTypedArray())
        Workflow.await { false }
        return null
    }
}

sealed interface ChildDecision {
    data object Run : ChildDecision

    data object Ask : ChildDecision

    data class Answer(val reply: Reply) : ChildDecision
}
