package io.github.iw.durableatlas.simulator

import io.temporal.api.enums.v1.EventType
import io.temporal.api.history.v1.HistoryEvent
import io.temporal.common.WorkflowExecutionHistory

/**
 * What happened in a history, ignoring everything that varies between runs: ids, timestamps,
 * workflow task events and the order of concurrent events. The demo's tests compare histories by
 * the same rule (`HistoryFiles.signature`).
 */
object HistorySignature {
    fun of(history: WorkflowExecutionHistory): List<String> =
        history.events
            .filterNot { it.eventType in WORKFLOW_TASK_EVENTS }
            .map(::describe)
            .sorted()

    /** The lines only [expected] has (`-`) and only [actual] has (`+`). */
    fun difference(expected: List<String>, actual: List<String>): List<String> {
        val missing = expected.toMutableList()
        val extra = mutableListOf<String>()
        actual.forEach { if (!missing.remove(it)) extra += it }
        return missing.map { "- $it" } + extra.map { "+ $it" }
    }

    private fun describe(event: HistoryEvent): String {
        val detail = when (event.eventType) {
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED ->
                event.workflowExecutionStartedEventAttributes.workflowType.name
            EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED ->
                event.activityTaskScheduledEventAttributes.activityType.name
            EventType.EVENT_TYPE_MARKER_RECORDED ->
                event.markerRecordedEventAttributes.markerName
            EventType.EVENT_TYPE_TIMER_STARTED ->
                event.timerStartedEventAttributes.startToFireTimeout.seconds.toString() + "s"
            EventType.EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED ->
                event.startChildWorkflowExecutionInitiatedEventAttributes.workflowType.name
            EventType.EVENT_TYPE_SIGNAL_EXTERNAL_WORKFLOW_EXECUTION_INITIATED ->
                event.signalExternalWorkflowExecutionInitiatedEventAttributes.signalName
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED ->
                event.workflowExecutionSignaledEventAttributes.signalName
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_UPDATE_ACCEPTED ->
                event.workflowExecutionUpdateAcceptedEventAttributes.acceptedRequest.input.name
            EventType.EVENT_TYPE_NEXUS_OPERATION_SCHEDULED ->
                event.nexusOperationScheduledEventAttributes.let { "${it.service}/${it.operation}" }
            EventType.EVENT_TYPE_WORKFLOW_EXECUTION_FAILED ->
                event.workflowExecutionFailedEventAttributes.failure.applicationFailureInfo.type
            else -> ""
        }
        val type = event.eventType.name.removePrefix("EVENT_TYPE_")
        return if (detail.isEmpty()) type else "$type $detail"
    }

    private val WORKFLOW_TASK_EVENTS = setOf(
        EventType.EVENT_TYPE_WORKFLOW_TASK_SCHEDULED,
        EventType.EVENT_TYPE_WORKFLOW_TASK_STARTED,
        EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED,
        EventType.EVENT_TYPE_WORKFLOW_TASK_FAILED,
        EventType.EVENT_TYPE_WORKFLOW_TASK_TIMED_OUT,
    )
}
