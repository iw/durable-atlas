package io.github.iw.durableatlas.simulator

import io.temporal.api.enums.v1.EventType
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.api.workflow.v1.PendingActivityInfo
import java.time.Duration
import java.time.Instant

/** What the history of one run says is under way. */
class RunState(val ref: RunRef, val events: List<HistoryEvent>) {
    val closeEvent: HistoryEvent? = events.lastOrNull()?.takeIf { it.eventType in CLOSE_EVENTS }
    val closed get() = closeEvent != null
    val continuedAsNewRunId: String? = closeEvent
        ?.takeIf { it.eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CONTINUED_AS_NEW }
        ?.workflowExecutionContinuedAsNewEventAttributes?.newExecutionRunId

    /** The last workflow task event: scheduled or started means the worker still has something to do. */
    private val lastTaskEvent = events.lastOrNull { it.eventType in TASK_EVENTS }
    val taskScheduled get() = lastTaskEvent?.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_SCHEDULED
    val taskStarted get() = lastTaskEvent?.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_STARTED

    /** A workflow task that failed and has not been followed by one that completed. */
    val taskFailure: HistoryEvent? = events.lastOrNull { it.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED }
        ?.takeIf { failed -> events.none { it.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED && it.eventId > failed.eventId } }

    data class ScheduledActivity(val event: HistoryEvent) {
        val attributes = event.activityTaskScheduledEventAttributes!!
        val type: String = attributes.activityType.name
        val activityId: String = attributes.activityId
    }

    val pendingActivities: List<ScheduledActivity>
    val pendingTimers: List<Deadline>
    val childrenStarting: List<HistoryEvent>
    val runningChildren: List<HistoryEvent>
    val signalsInFlight: List<HistoryEvent>
    val cancelsInFlight: List<HistoryEvent>
    val nexusPending: List<HistoryEvent>
    val nexusScheduledAt = mutableMapOf<Long, Instant>()

    init {
        val closedActivities = mutableSetOf<Long>()
        val closedTimers = mutableSetOf<String>()
        val startedChildren = mutableSetOf<Long>()
        val closedChildren = mutableSetOf<Long>()
        val finishedSignals = mutableSetOf<Long>()
        val finishedCancels = mutableSetOf<Long>()
        val finishedNexus = mutableSetOf<Long>()
        for (event in events) {
            when (event.eventType) {
                EventType.EVENT_TYPE_ACTIVITY_TASK_COMPLETED -> closedActivities += event.activityTaskCompletedEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_ACTIVITY_TASK_FAILED -> closedActivities += event.activityTaskFailedEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_ACTIVITY_TASK_TIMED_OUT -> closedActivities += event.activityTaskTimedOutEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_ACTIVITY_TASK_CANCELED -> closedActivities += event.activityTaskCanceledEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_TIMER_FIRED -> closedTimers += event.timerFiredEventAttributes.timerId
                EventType.EVENT_TYPE_TIMER_CANCELED -> closedTimers += event.timerCanceledEventAttributes.timerId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED -> startedChildren += event.childWorkflowExecutionStartedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_FAILED -> startedChildren += event.startChildWorkflowExecutionFailedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_COMPLETED -> closedChildren += event.childWorkflowExecutionCompletedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_FAILED -> closedChildren += event.childWorkflowExecutionFailedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_CANCELED -> closedChildren += event.childWorkflowExecutionCanceledEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_TIMED_OUT -> closedChildren += event.childWorkflowExecutionTimedOutEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_TERMINATED -> closedChildren += event.childWorkflowExecutionTerminatedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_EXTERNAL_WORKFLOW_EXECUTION_SIGNALED -> finishedSignals += event.externalWorkflowExecutionSignaledEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_SIGNAL_EXTERNAL_WORKFLOW_EXECUTION_FAILED -> finishedSignals += event.signalExternalWorkflowExecutionFailedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_EXTERNAL_WORKFLOW_EXECUTION_CANCEL_REQUESTED -> finishedCancels += event.externalWorkflowExecutionCancelRequestedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_REQUEST_CANCEL_EXTERNAL_WORKFLOW_EXECUTION_FAILED -> finishedCancels += event.requestCancelExternalWorkflowExecutionFailedEventAttributes.initiatedEventId
                EventType.EVENT_TYPE_NEXUS_OPERATION_COMPLETED -> finishedNexus += event.nexusOperationCompletedEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_NEXUS_OPERATION_FAILED -> finishedNexus += event.nexusOperationFailedEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_NEXUS_OPERATION_CANCELED -> finishedNexus += event.nexusOperationCanceledEventAttributes.scheduledEventId
                EventType.EVENT_TYPE_NEXUS_OPERATION_TIMED_OUT -> finishedNexus += event.nexusOperationTimedOutEventAttributes.scheduledEventId
                else -> Unit
            }
        }
        pendingActivities = events
            .filter { it.eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED && it.eventId !in closedActivities }
            .map(::ScheduledActivity)
        pendingTimers = events
            .filter { it.eventType == EventType.EVENT_TYPE_TIMER_STARTED && it.timerStartedEventAttributes.timerId !in closedTimers }
            .map {
                val attributes = it.timerStartedEventAttributes
                Deadline(time(it) + duration(attributes.startToFireTimeout), "timer ${attributes.timerId} (${duration(attributes.startToFireTimeout)})", ref)
            }
        childrenStarting = events.filter { it.eventType == EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED && it.eventId !in startedChildren }
        runningChildren = events.filter {
            it.eventType == EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED &&
                it.childWorkflowExecutionStartedEventAttributes.initiatedEventId !in closedChildren
        }
        signalsInFlight = events.filter { it.eventType == EventType.EVENT_TYPE_SIGNAL_EXTERNAL_WORKFLOW_EXECUTION_INITIATED && it.eventId !in finishedSignals }
        cancelsInFlight = events.filter { it.eventType == EventType.EVENT_TYPE_REQUEST_CANCEL_EXTERNAL_WORKFLOW_EXECUTION_INITIATED && it.eventId !in finishedCancels }
        nexusPending = events.filter { it.eventType == EventType.EVENT_TYPE_NEXUS_OPERATION_SCHEDULED && it.eventId !in finishedNexus }
        nexusPending.forEach { nexusScheduledAt[it.eventId] = time(it) }
    }

    /** Whether this run's history has the close of the child run [runId]. */
    fun knowsChildClosed(runId: String): Boolean = events.any { event ->
        when (event.eventType) {
            EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_COMPLETED -> event.childWorkflowExecutionCompletedEventAttributes.workflowExecution.runId == runId
            EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_FAILED -> event.childWorkflowExecutionFailedEventAttributes.workflowExecution.runId == runId
            EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_CANCELED -> event.childWorkflowExecutionCanceledEventAttributes.workflowExecution.runId == runId
            EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_TIMED_OUT -> event.childWorkflowExecutionTimedOutEventAttributes.workflowExecution.runId == runId
            EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_TERMINATED -> event.childWorkflowExecutionTerminatedEventAttributes.workflowExecution.runId == runId
            else -> false
        }
    }

    /** The children this run started, with their run ids, in the order it started them. */
    val startedChildren: List<HistoryEvent> = events.filter { it.eventType == EventType.EVENT_TYPE_CHILD_WORKFLOW_EXECUTION_STARTED }

    /** The how-manyth child of its type the child started by [initiatedEventId] is, from 1. */
    fun childOccurrence(initiatedEventId: Long): Int {
        val initiated = events.first { it.eventId == initiatedEventId }
        val type = initiated.startChildWorkflowExecutionInitiatedEventAttributes.workflowType.name
        return events.count {
            it.eventType == EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED &&
                it.eventId <= initiatedEventId &&
                it.startChildWorkflowExecutionInitiatedEventAttributes.workflowType.name == type
        }
    }

    /** The how-manyth call of its type the activity [activityId] is in this run, from 1. */
    fun activityOccurrence(activityId: String): Int? {
        val scheduled = events.firstOrNull {
            it.eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED && it.activityTaskScheduledEventAttributes.activityId == activityId
        } ?: return null
        val type = scheduled.activityTaskScheduledEventAttributes.activityType.name
        return events.count {
            it.eventType == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED &&
                it.eventId <= scheduled.eventId &&
                it.activityTaskScheduledEventAttributes.activityType.name == type
        }
    }

    companion object {
        val CLOSE_EVENTS = setOf(
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED,
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_FAILED,
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CANCELED,
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TERMINATED,
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_TIMED_OUT,
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_CONTINUED_AS_NEW,
        )
        private val TASK_EVENTS = setOf(
            EventType.EVENT_TYPE_WORKFLOW_TASK_SCHEDULED,
            EventType.EVENT_TYPE_WORKFLOW_TASK_STARTED,
            EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED,
            EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED,
            EventType.EVENT_TYPE_WORKFLOW_TASK_TIMED_OUT,
        )

        fun time(event: HistoryEvent): Instant = Instant.ofEpochSecond(event.eventTime.seconds, event.eventTime.nanos.toLong())

        fun duration(value: com.google.protobuf.Duration): Duration = Duration.ofSeconds(value.seconds, value.nanos.toLong())

        fun time(value: com.google.protobuf.Timestamp): Instant = Instant.ofEpochSecond(value.seconds, value.nanos.toLong())
    }
}

/** The service's view of a pending activity: whether a worker has it, and when it is tried next. */
fun PendingActivityInfo.nextAttemptAt(): Instant? = if (hasNextAttemptScheduleTime()) RunState.time(nextAttemptScheduleTime) else null
