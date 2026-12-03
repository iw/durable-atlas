package io.github.iw.durableatlas.simulator

import io.github.iw.durableatlas.simulator.agent.Shared
import io.temporal.common.converter.GlobalDataConverter
import io.temporal.failure.ApplicationFailure
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Activities with real code, for level 2: they send their requests to the address they are given,
// which is a route of the simulation.

class HttpPayments(private val url: String) : Payments {
    private val http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()

    override fun charge(cents: Long): String {
        val response = http.send(
            HttpRequest.newBuilder(URI.create("$url/v1/charges")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"cents":$cents}""")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        if (response.statusCode() >= 500) throw ApplicationFailure.newFailure("payments answered ${response.statusCode()}", "PaymentsUnavailable")
        return Payloads.json.readTree(response.body()).get("reference").asText()
    }
}

class HttpBoxes(private val url: String) : Boxes {
    private val http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()

    override fun box(item: String): String {
        if (item == "anvil") {
            // As a JDBC driver does when the simulation refuses its connection.
            Shared.deny("connect", "ledger-db.example.com:5432")
            throw IllegalStateException("could not reach the ledger")
        }
        val response = http.send(HttpRequest.newBuilder(URI.create("$url/v1/boxes/$item")).GET().build(), HttpResponse.BodyHandlers.ofString())
        return response.body()
    }
}

class Level2Test {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val url = "http://127.0.0.1:${socket.localPort}"
    private val route = CallRoute(CallRoute.Kind.KEY, "services.url", socket, "http://services.example.com", url)
    private val level2 = Level2(ObjectActivities(listOf(HttpPayments(url), HttpBoxes(url))), listOf(route))
    private val simulator = Simulator(
        SimulatorConfig(
            implementations = listOf(ShopImpl::class.java, PackerImpl::class.java).flatMap { WorkflowImplementation.of(it) },
            dataConverter = GlobalDataConverter.get(),
            level2 = level2,
        ),
    )

    @AfterTest
    fun close() = socket.close()

    private fun run(item: String, vararg actions: String) = simulator.run(
        Scenario.parse(
            Payloads.json.readTree(
                """{"schemaVersion": 1, "workflow": {"type": "Shop", "taskQueue": "shop", "id": "Shop-1"},
                    "input": [{"name": "$item", "cents": 1999}], "actions": [${actions.joinToString(",")}]}""",
            ),
        ),
    )

    // Check has no code here: it is asked as a whole, as at level 1.
    private val checked = arrayOf("""{"answer": "Check", "result": null}""", """{"signal": "approve"}""")

    @Test
    fun `asks each request of real code as a call, and answers it with a response`() {
        val waiting = run("lamp", *checked)
        val call = waiting.questions.single() as Question.Call
        assertEquals("Shop-1/Charge#1@1/1", call.key)
        assertEquals("POST", call.request.method)
        assertEquals("http://services.example.com/v1/charges", call.request.url)
        assertEquals("""{"cents":1999}""", call.request.toJson().get("body").toString())
        assertEquals("services.url", call.request.key)

        val ended = run(
            "lamp", *checked,
            """{"respond": "Charge", "call": 1, "status": 201, "body": {"reference": "ref-1"}}""",
            """{"child": "Packer", "run": true}""",
            """{"respond": "pack-lamp/Box#1@1/1", "body": "box-7"}""",
        )
        assertEquals(RunResult.Status.ENDED, ended.status, ended.toJson().toString())
        assertEquals(
            """{"item":"lamp","reference":"ref-1","packedBy":"box-7"}""",
            Payloads.json(ended.close!!.workflowExecutionCompletedEventAttributes.result).first().toString(),
        )
    }

    @Test
    fun `a failed attempt retries with real code, and the next question says how the last one failed`() {
        val retried = run("lamp", *checked, """{"respond": "Charge", "attempt": 1, "status": 503}""")
        val call = retried.questions.single() as Question.Call
        assertEquals(2, call.attempt)
        assertEquals("PaymentsUnavailable: payments answered 503", call.lastFailure)
        assertEquals("PaymentsUnavailable: payments answered 503", call.toJson().get("activity").get("lastFailure").asText())
    }

    @Test
    fun `an activity with code can still be answered as a whole`() {
        val result = run("lamp", *checked, """{"answer": "Charge", "result": "ref-9"}""", """{"child": "Packer", "run": true}""")
        val call = result.questions.single() as Question.Call
        assertEquals("Box", call.type)
        assertEquals("pack-lamp", call.run.workflowId)
    }

    @Test
    fun `code refused on its way out is asked as a whole, with where it tried to go`() {
        val asked = run(
            "anvil", *checked,
            """{"respond": "Charge", "body": {"reference": "ref-1"}}""",
            """{"child": "Packer", "run": true}""",
        )
        val question = asked.questions.single() as Question.Activity
        assertEquals("Box", question.type)
        assertEquals(listOf("connect ledger-db.example.com:5432"), question.reached)
        assertContains(question.failure.orEmpty(), "could not reach the ledger")
        assertEquals("Box tried to reach ledger-db.example.com:5432; answer this activity as a whole", question.toJson().get("message").asText())

        val ended = run(
            "anvil", *checked,
            """{"respond": "Charge", "body": {"reference": "ref-1"}}""",
            """{"child": "Packer", "run": true}""",
            """{"answer": "Box", "result": "crate-1", "in": "pack-anvil"}""",
        )
        assertEquals(RunResult.Status.ENDED, ended.status, ended.toJson().toString())
    }

    @Test
    fun `a request outside any run is refused and recorded`() {
        val before = Shared.DENIALS.size
        val response = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
            .send(HttpRequest.newBuilder(URI.create("$url/v1/late")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(502, response.statusCode())
        assertTrue(Shared.DENIALS.drop(before).any { it.startsWith("outside a run\t") })
    }

    @Test
    fun `a workflow the application runs itself is started on a queue its worker polls`() {
        val host = object : ActivityHost by ObjectActivities(listOf(HttpPayments(url), HttpBoxes(url))) {
            override fun workflowQueues() = mapOf("Shop" to listOf("shop"))
        }
        val config = SimulatorConfig(
            implementations = listOf(ShopImpl::class.java, PackerImpl::class.java).flatMap { WorkflowImplementation.of(it) },
            dataConverter = GlobalDataConverter.get(),
            level2 = Level2(host, emptyList()),
        )
        fun startOn(queue: String) = Simulator(config).run(
            Scenario.parse(
                Payloads.json.readTree(
                    """{"schemaVersion": 1, "workflow": {"type": "Shop", "taskQueue": "$queue", "id": "Shop-1"},
                        "input": [{"name": "lamp", "cents": 1999}], "actions": []}""",
                ),
            ),
        )

        val elsewhere = startOn("simulator")
        assertEquals(RunResult.Status.STUCK, elsewhere.status)
        assertContains(elsewhere.stuck!!, "polls task queue shop, not simulator")
        assertTrue(elsewhere.histories.isEmpty())
        assertEquals(RunResult.Status.WAITING, startOn("shop").status)
    }

    @Test
    fun `respond actions read back in both forms`() {
        val keyed = Action.parse(Payloads.json.readTree("""{"respond": "order-1/Charge#2@3/4", "status": 404}""")) as Action.Respond
        assertEquals("Charge", keyed.type)
        assertEquals(listOf(4, 2, 3), listOf(keyed.call, keyed.occurrence, keyed.attempt))
        assertEquals("order-1", keyed.run.toString())
        val structured = Payloads.json.readTree(
            """{"respond":"Charge","call":4,"in":"order-1","occurrence":2,"attempt":3,"status":404}""",
        )
        assertEquals(structured, keyed.toJson())

        val fault = Action.parse(Payloads.json.readTree("""{"respond": "Charge", "fault": "reset"}""")) as Action.Respond
        assertEquals(Action.Respond.Fault.RESET, fault.fault)
        assertNull(fault.toJson().get("status"))
    }
}
