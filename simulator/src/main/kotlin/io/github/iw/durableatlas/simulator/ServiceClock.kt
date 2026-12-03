package io.github.iw.durableatlas.simulator

import io.temporal.testing.TestWorkflowEnvironment
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.locks.Lock

/**
 * The clock of the in-memory service, held still.
 *
 * The service's own clock runs with the wall clock whenever anything holds back time skipping,
 * which in a simulation is always (a workflow task, an activity that waits for its answer). So a
 * one-second timer would fire after a second of real time, and a long run would let it fire in one
 * run and not in another. The service has no public way to stop that, nor to move time while an
 * activity waits; this reaches into its timer (`SelfAdvancingTimerImpl`), swaps the wall clock for
 * one that stands still, and moves time with the timer's own `skipTo`.
 */
class ServiceClock private constructor(
    private val timer: Any,
    private val skipTo: Method,
    private val currentTime: () -> Long,
) {
    fun now(): Instant = Instant.ofEpochMilli(currentTime())

    /**
     * What the service has set itself to do later, as (when, what) — `what` being the service's own
     * description, such as "Activity Retry". Its description of a pending activity says nothing of a
     * retry it waits for, so this is the only way to see one coming.
     */
    fun scheduled(): List<Pair<Instant, String>> {
        val lock = field(timer.javaClass, "lock").get(timer) as Lock
        lock.lock()
        try {
            val tasks = field(timer.javaClass, "tasks").get(timer) as Collection<*>
            return tasks.filterNotNull().map { task ->
                Instant.ofEpochMilli(field(task.javaClass, "executionTime").getLong(task)) to field(task.javaClass, "taskInfo").get(task).toString()
            }
        } finally {
            lock.unlock()
        }
    }

    /** Moves time forward to [instant]; whatever the service has due by then fires. */
    fun skipTo(instant: Instant) {
        skipTo.invoke(timer, instant)
    }

    private class Frozen(private val millis: Long) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun millis(): Long = millis

        override fun instant(): Instant = Instant.ofEpochMilli(millis)
    }

    companion object {
        /** Holds the clock of [env] still at [start]. Fails if the service is not the one this was written against. */
        fun freeze(env: TestWorkflowEnvironment, start: Instant): ServiceClock {
            val service = field(env.javaClass, "service").get(env)
            val timer = field(service.javaClass, "selfAdvancingTimer").get(service)
            val lock = field(timer.javaClass, "lock").get(timer) as Lock
            val frozen = Frozen(System.currentTimeMillis())
            lock.lock()
            try {
                field(timer.javaClass, "systemClock").set(timer, frozen)
                val lastAdvanced = field(timer.javaClass, "systemTimeMsLastAdvancedWhileLocked")
                if (lastAdvanced.getLong(timer) >= 0) lastAdvanced.setLong(timer, frozen.millis())
                field(timer.javaClass, "currentTimeMs").setLong(timer, start.toEpochMilli())
            } finally {
                lock.unlock()
            }
            val skipTo = timer.javaClass.getDeclaredMethod("skipTo", Instant::class.java).apply { isAccessible = true }
            return ServiceClock(timer, skipTo) { env.currentTimeMillis() }
        }

        private fun field(type: Class<*>, name: String): Field {
            var current: Class<*>? = type
            while (current != null) {
                current.declaredFields.firstOrNull { it.name == name }?.let {
                    it.isAccessible = true
                    return it
                }
                current = current.superclass
            }
            throw NoSuchFieldException("${type.name}.$name")
        }
    }
}
