package io.github.iw.durableatlas.simulator

import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.GlobalDataConverter
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SimulatorTest {
    private fun simulator(
        vararg types: Class<*>,
        converter: DataConverter = GlobalDataConverter.get(),
        factories: Map<Class<*>, () -> Any> = emptyMap(),
    ) = Simulator(
        SimulatorConfig(
            implementations = types.flatMap { WorkflowImplementation.of(it, factories[it]) },
            dataConverter = converter,
        ),
    )

    private fun scenario(type: String, input: String, vararg actions: String): Scenario = Scenario.parse(
        Payloads.json.readTree(
            """{"schemaVersion": 1, "workflow": {"type": "$type", "taskQueue": "shop", "id": "$type-1"},
                "input": [$input], "actions": [${actions.joinToString(",")}]}""",
        ),
    )

    private val shop = simulator(ShopImpl::class.java, PackerImpl::class.java)
    private val lamp = """{"name": "lamp", "cents": 1999}"""
    private val start = Instant.parse("2026-01-01T00:00:00Z")

    private fun RunResult.result(): String = Payloads.json(close!!.workflowExecutionCompletedEventAttributes.result).first().toString()

    @Test
    fun `stops at the first question and reports it`() {
        val result = shop.run(scenario("Shop", lamp))

        assertEquals(RunResult.Status.WAITING, result.status)
        val question = result.questions.single() as Question.Activity
        assertEquals("Check", question.type)
        assertTrue(question.local)
        assertEquals(1, question.attempt)
        assertEquals("\"lamp\"", question.args.single().toString())
        assertEquals(start, result.now)
    }

    @Test
    fun `runs to the end, learning the task queues of activities and children`() {
        val result = shop.run(
            scenario(
                "Shop", lamp,
                """{"answer": "Check", "result": null}""",
                """{"signal": "approve"}""",
                """{"answer": "Charge", "result": "ref-1"}""",
                """{"child": "Packer", "run": true}""",
                """{"answer": "Box", "result": "box-7", "in": "pack-lamp"}""",
            ),
        )

        assertEquals(RunResult.Status.ENDED, result.status, result.toJson().toString())
        assertEquals("""{"item":"lamp","reference":"ref-1","packedBy":"box-7"}""", result.result())
        assertTrue(result.restarts >= 1)
        assertTrue(result.setup.taskQueues.containsAll(listOf("payments", "packing")))
        assertEquals(listOf("Shop-1", "pack-lamp"), result.histories.map { it.first.workflowId })
    }

    @Test
    fun `time stands still until an action moves it`() {
        val waiting = shop.run(scenario("Shop", lamp, """{"answer": "Check", "result": null}"""))
        val question = waiting.questions.single() as Question.Waiting
        assertEquals(start, waiting.now)
        assertEquals(start.plusSeconds(3600), question.deadlines.single().at)

        val timedOut = shop.run(scenario("Shop", lamp, """{"answer": "Check", "result": null}""", """{"advance": "PT1H"}"""))
        assertEquals(RunResult.Status.ENDED, timedOut.status)
        assertEquals(start.plusSeconds(3600), timedOut.now)
        assertContains(timedOut.toJson().toString(), "NotApproved")
    }

    @Test
    fun `skips the backoff of a retried activity`() {
        val result = shop.run(
            scenario(
                "Shop", lamp,
                """{"answer": "Check", "result": null}""",
                """{"signal": "approve"}""",
                """{"answer": "Charge", "failure": {"type": "Declined", "message": "try again"}}""",
            ),
        )

        val question = result.questions.single() as Question.Activity
        assertEquals("Charge", question.type)
        assertEquals(2, question.attempt)
        assertEquals(start.plusSeconds(1), result.now)
    }

    @Test
    fun `leaves the retries of a local activity to the SDK, which waits for them in real time`() {
        val result = shop.run(
            scenario(
                "Shop", lamp,
                """{"answer": "Check", "failure": {"type": "Busy", "message": "busy"}}""",
                """{"answer": "Check", "result": null}""",
            ),
        )

        assertEquals(RunResult.Status.WAITING, result.status)
        assertTrue(result.questions.single() is Question.Waiting)
        assertTrue(result.timings.getValue("run") >= 200, "the SDK waits 200 ms before the second attempt: ${result.timings}")
    }

    @Test
    fun `says when the SDK gives a local activity one attempt only`() {
        assertTrue(SimulationRun.makesOneAttempt(local = true, Duration.ZERO, maximumAttempts = 0))
        assertFalse(SimulationRun.makesOneAttempt(local = true, Duration.ZERO, maximumAttempts = 3))
        assertFalse(SimulationRun.makesOneAttempt(local = true, Duration.ofMinutes(1), maximumAttempts = 0))
        assertFalse(SimulationRun.makesOneAttempt(local = false, Duration.ZERO, maximumAttempts = 0))
    }

    @Test
    fun `runs a scenario the same way every time`() {
        val paid = scenario(
            "Shop", lamp,
            """{"answer": "Check", "result": null}""",
            """{"advance": "PT10M"}""",
            """{"signal": "approve"}""",
            """{"answer": "Charge", "result": "ref-1"}""",
            """{"child": "Packer", "run": true}""",
            """{"answer": "Box", "result": "box-7"}""",
        )
        val (first, second) = List(2) { shop.run(paid).histories.first().second }

        assertEquals(HistorySignature.of(first), HistorySignature.of(second))
        assertEquals(first.events.map { it.eventType to it.eventTime }, second.events.map { it.eventType to it.eventTime })
    }

    @Test
    fun `answers cancelled only once the workflow asked for it`() {
        val impatient = simulator(ImpatientImpl::class.java)
        val early = impatient.run(scenario("Impatient", "", """{"answer": "Charge", "cancelled": true}"""))
        assertEquals(RunResult.Status.MISMATCH, early.status, early.toJson().toString())

        val asked = impatient.run(scenario("Impatient", "", """{"advance": "PT1M"}"""))
        assertTrue((asked.questions.single() as Question.Activity).cancelRequested)

        val result = impatient.run(scenario("Impatient", "", """{"advance": "PT1M"}""", """{"answer": "Charge", "cancelled": true}"""))
        assertEquals(RunResult.Status.ENDED, result.status)
        assertEquals("\"gave up: CanceledFailure\"", result.result())
    }

    @Test
    fun `makes a workflow with a factory, and reports one it cannot make`() {
        val greeting = scenario("Greeter", "\"Ada\"")
        val withFactory = simulator(GreeterImpl::class.java, factories = mapOf(GreeterImpl::class.java to Greeters::english))
        assertEquals("\"Hello, Ada\"", withFactory.run(greeting).result())

        val without = simulator(GreeterImpl::class.java).run(greeting)
        assertEquals(RunResult.Status.STUCK, without.status)
        assertContains(without.stuck!!, "could not be made")

        val failing = simulator(UnmakeableImpl::class.java).run(scenario("Unmakeable", ""))
        assertEquals(RunResult.Status.STUCK, failing.status)
        assertContains(failing.stuck!!, "no configuration found")
    }

    @Test
    fun `decodes with the data converter of the user's workers`() {
        val parcel = scenario("Scales", """{"label": "books", "grams": 250}""")

        val withDefault = simulator(ScalesImpl::class.java).run(parcel)
        assertEquals(RunResult.Status.STUCK, withDefault.status)
        assertContains(withDefault.stuck!!, "Parcel")

        val withTheirs = simulator(ScalesImpl::class.java, converter = Converters.parcels).run(parcel)
        assertEquals("250", withTheirs.result())
    }

    @Test
    fun `finds a data converter by name`() {
        val found = staticCall("io.github.iw.durableatlas.simulator.Converters.parcels", javaClass.classLoader)()
        assertSame(Converters.parcels, found)
    }

    private fun RunResult.sideEffects(): List<String> = histories.flatMap { (_, history) ->
        history.events.filter { it.hasMarkerRecordedEventAttributes() && it.markerRecordedEventAttributes.markerName == "SideEffect" }
            .map { Payloads.json(it.markerRecordedEventAttributes.detailsMap.getValue("data")).single().asText() }
    }

    @Test
    fun `reports what a side effect drew, which a later run records again, numbered on through continue-as-new`() {
        val raffle = simulator(RaffleImpl::class.java)
        val next = """{"signal": "next"}"""

        val first = raffle.run(scenario("Raffle", "1"))
        assertEquals(RunResult.Status.WAITING, first.status)
        val one = first.drawn.single()
        assertEquals(Action.SideEffect(1, one.value, RunSelector(workflowId = "Raffle-1")), one)
        val ticketOne = one.value!!.asText()
        assertEquals(listOf(ticketOne), first.sideEffects())
        assertEquals(one.toJson(), first.toJson().get("drawn").single())
        assertNotEquals(one.value, raffle.run(scenario("Raffle", "1")).drawn.single().value, "a run that keeps nothing draws again")

        val second = raffle.run(scenario("Raffle", "1", one.toJson().toString(), next))
        assertEquals(RunResult.Status.WAITING, second.status)
        val two = second.drawn.single()
        assertEquals(2, two.occurrence, "the second run's side effect follows the first run's")
        val ticketTwo = two.value!!.asText()
        assertEquals(listOf(ticketOne, ticketTwo), second.sideEffects())

        val ended = raffle.run(scenario("Raffle", "1", one.toJson().toString(), next, two.toJson().toString(), next))
        assertEquals(RunResult.Status.ENDED, ended.status)
        assertTrue(ended.drawn.isEmpty())
        assertEquals(listOf(ticketOne, ticketTwo), ended.sideEffects())
        assertEquals(two.value.toString(), ended.result())
        assertNull(ended.toJson().get("drawn"))
    }

    @Test
    fun `the SDK's own randomness draws the same in every run of a scenario, and anew in each run of a workflow id`() {
        val lottery = simulator(LotteryImpl::class.java)
        val results = List(2) {
            val ended = lottery.run(scenario("Lottery", "\"\""))
            assertEquals(RunResult.Status.ENDED, ended.status, ended.toJson().toString())
            ended.result()
        }
        assertEquals(results[0], results[1])
        val (first, second) = Payloads.json.readTree(results[0]).asText().split(" | ")
        assertNotEquals(first, second)
    }

    @Test
    fun `reads back the scenarios it writes`() {
        val written = scenario(
            "Shop", lamp,
            """{"answer": "Check", "result": null, "attempt": 1}""",
            """{"answer": "Charge", "failure": {"type": "Declined", "message": "no", "nonRetryable": true}, "repeat": true}""",
            """{"answer": "Charge", "timeout": true, "in": "Shop-1", "occurrence": 2}""",
            """{"signal": "approve", "args": [1]}""",
            """{"update": "rename", "args": ["x"]}""",
            """{"query": "status"}""",
            """{"cancel": true}""",
            """{"advance": "PT5M"}""",
            """{"advance": "next"}""",
            """{"suggestContinueAsNew": true}""",
            """{"child": "Packer", "occurrence": 1, "result": "box"}""",
            """{"child": "Packer", "id": "pack-lamp", "run": true}""",
            """{"version": "fraud-check-v2", "value": 1}""",
            """{"sideEffect": 1, "value": "INV-1"}""",
        )

        assertEquals(written, Scenario.parse(written.toJson()))
        assertNotNull(written.actions.filterIsInstance<Action.Decision>().singleOrNull { it is Action.SideEffect })
    }
}
