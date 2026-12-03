package io.github.iw.durableatlas.simulator

import io.temporal.activity.Activity
import io.temporal.activity.ActivityExecutionContext
import io.temporal.activity.ActivityInfo
import io.temporal.activity.DynamicActivity
import io.temporal.api.enums.v1.TimeoutType
import io.temporal.client.ActivityCanceledException
import io.temporal.common.converter.EncodedValues
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TemporalFailure
import io.temporal.failure.TimeoutFailure

/**
 * Takes the place of every activity implementation the simulation has no code for, on every task
 * queue, for activities and local activities alike; in level 2 it also answers the attempts that are
 * answered as a whole. Each call becomes a question; the run decides when it is answered.
 *
 * A regular activity is completed later through its task token, so no thread waits for the user. A
 * local activity has no task token: it runs inside a workflow task, and its thread waits here until
 * the run hands it its reply.
 */
class StandInActivity(private val run: SimulationRun) : DynamicActivity {
    override fun execute(args: EncodedValues): Any? = answering(run) {
        // Reached from an attempt's real code: the activity has no code here, which the gate hears of.
        if (run.inRealCode()) throw NoCode()
        val context = Activity.getExecutionContext()
        val held = run.activityCalled(context.info, Payloads.json(args))
        answer(run, context, held, run.autoReply(held.question))
    }

    companion object {
        /** Runs [body], an answer: what is not an answer but a fault of the simulator stops the run. */
        fun answering(run: SimulationRun, body: () -> Any?): Any? =
            try {
                body()
            } catch (e: TemporalFailure) {
                throw e
            } catch (e: ActivityCanceledException) {
                throw e
            } catch (e: NoCode) {
                throw e
            } catch (e: SimulationRun.SimulationStopped) {
                throw e
            } catch (e: Throwable) {
                // Not an answer but a fault, such as an SDK too old for a call made here. Retrying it would
                // only fail again, as fast as the skipped backoff allows.
                run.standInFailed(e)
                throw e
            }

        /** Holds the attempt for its answer, or answers it at once with [auto]. */
        fun answer(run: SimulationRun, context: ActivityExecutionContext, held: SimulationRun.Held, auto: Reply?): Any? {
            val info = context.info
            if (!info.isLocal && (auto == null || auto == Reply.Timeout)) {
                context.doNotCompleteOnReturn()
                run.hold(held, timingOut = auto == Reply.Timeout)
                return null
            }
            return reply(run, info, auto ?: run.holdLocal(held))
        }

        /** What an attempt returns or throws for [reply]. */
        fun reply(run: SimulationRun, info: ActivityInfo, reply: Reply): Any? = when (reply) {
            is Reply.Value -> Payloads.raw(reply.value)
            is Reply.Failure -> throw reply.toException()
            Reply.Cancelled -> throw ActivityCanceledException(info)
            Reply.Timeout -> if (run.emulateLocalTimeouts) {
                throw TimeoutFailure("simulated start-to-close timeout", null, TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE)
            } else {
                // Only the SDK can time out a local activity: wait until it gives up on this attempt.
                run.waitForEnd()
                null
            }
        }
    }
}

/** Thrown by the stand-in when an attempt meant to run real code reaches it: the activity has no code here. */
class NoCode : RuntimeException("the activity has no code in this simulation") {
    override fun fillInStackTrace(): Throwable = this
}

fun Reply.Failure.toException(): ApplicationFailure {
    val values = details.map(Payloads::raw).toTypedArray<Any?>()
    return if (nonRetryable) ApplicationFailure.newNonRetryableFailure(message, type, *values)
    else ApplicationFailure.newFailure(message, type, *values)
}

/**
 * The run id of the activity's workflow. `ActivityInfo.getWorkflowRunId` is newer than SDK 1.34;
 * the older `getRunId`, deprecated since, is in every version.
 */
@Suppress("DEPRECATION")
fun ActivityInfo.runIdOfWorkflow(): String = runId!!
