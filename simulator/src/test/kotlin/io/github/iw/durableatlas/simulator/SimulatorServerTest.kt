package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import io.temporal.common.converter.GlobalDataConverter
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulatorServerTest {
    private val diagrams: Path = Files.createTempDirectory("diagrams").also { dir ->
        dir.resolve("abc").createDirectories().resolve("Shop.svg").writeText(
            """<svg xmlns="http://www.w3.org/2000/svg"><metadata><atlas:diagram xmlns:atlas="urn:durable-atlas:svg-diagram:1" workflowType="Shop">""" +
                """<atlas:layout>{}</atlas:layout></atlas:diagram></metadata></svg>""",
        )
    }
    private val simulator = Simulator(
        SimulatorConfig(
            implementations = listOf(ShopImpl::class.java, PackerImpl::class.java).flatMap { WorkflowImplementation.of(it, null) },
            dataConverter = GlobalDataConverter.get(),
        ),
    )
    private val server = SimulatorServer(SimulatorApi(simulator, Diagrams.scan(diagrams)), port = 0, token = "key-123").start()
    private val host = "127.0.0.1:${server.port}"

    @AfterTest
    fun stop() {
        server.close()
        diagrams.toFile().deleteRecursively()
    }

    private class Reply(val status: Int, val headers: Map<String, List<String>>, val body: String) {
        fun header(name: String) = headers[name.lowercase()]?.first()

        fun json(): JsonNode = Payloads.json.readTree(body)
    }

    /** One request over a plain socket, so that every header is the test's to choose, `Host` included. */
    private fun request(method: String, path: String, headers: Map<String, String> = emptyMap(), body: String? = null): Reply {
        Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
            val bytes = body?.toByteArray() ?: ByteArray(0)
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                (mapOf("Host" to host, "Connection" to "close") + headers).forEach { (k, v) -> append("$k: $v\r\n") }
                if (body != null) append("Content-Length: ${bytes.size}\r\n")
                append("\r\n")
            }
            socket.getOutputStream().apply { write(head.toByteArray()); write(bytes); flush() }
            val text = socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
            val (top, rest) = text.split("\r\n\r\n", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val lines = top.split("\r\n")
            val parsed = lines.drop(1).map { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                .groupBy({ it.first }, { it.second })
            return Reply(lines[0].split(' ')[1].toInt(), parsed, rest)
        }
    }

    private val bearer = mapOf("Authorization" to "Bearer key-123")

    private val scenario = """{"schemaVersion": 1, "workflow": {"type": "Shop", "taskQueue": "shop", "id": "Shop-1"},
        "input": [{"name": "lamp", "cents": 1999}], "actions": [{"answer": "Check", "result": null}, {"signal": "approve"}]}"""

    @Test
    fun `exchanges the key in the printed address for a strict cookie`() {
        assertEquals("http://$host/?token=key-123", server.url)
        val exchanged = request("GET", "/?token=key-123")
        assertEquals(303, exchanged.status)
        assertEquals("/", exchanged.header("Location"))
        val cookie = assertNotNull(exchanged.header("Set-Cookie"))
        assertEquals("atlas-${server.port}=key-123; Path=/; HttpOnly; SameSite=Strict", cookie)

        val page = request("GET", "/", mapOf("Cookie" to cookie.substringBefore(';')))
        assertEquals(200, page.status)
        assertContains(page.body, "<title>Durable Atlas · Step through</title>")
        assertEquals(200, request("GET", "/api/session", mapOf("Cookie" to "other=1; ${cookie.substringBefore(';')}")).status)
    }

    @Test
    fun `refuses everything without the key`() {
        assertEquals(401, request("GET", "/").status)
        assertEquals(401, request("GET", "/replay.html").status)
        assertEquals(401, request("GET", "/api/session").status)
        assertEquals(401, request("POST", "/api/run", mapOf("Content-Type" to "application/json"), scenario).status)
        assertEquals(403, request("GET", "/?token=key-124").status)
        assertNull(request("GET", "/?token=key-124").header("Set-Cookie"))
        assertEquals(401, request("GET", "/api/session", mapOf("Cookie" to "atlas-${server.port}=key-124")).status)
        assertEquals(401, request("GET", "/api/session", mapOf("Authorization" to "Bearer key-124")).status)
        // A cookie set for another port of this host is not this server's.
        assertEquals(401, request("GET", "/api/session", mapOf("Cookie" to "atlas-1=key-123")).status)
    }

    @Test
    fun `answers only to its own host, as a page that rebinds its name cannot`() {
        assertEquals(200, request("GET", "/api/session", bearer + ("Host" to "localhost:${server.port}")).status)
        assertEquals(403, request("GET", "/api/session", bearer + ("Host" to "example.com:${server.port}")).status)
        assertEquals(403, request("GET", "/api/session", bearer + ("Host" to "127.0.0.1")).status)
        assertEquals(403, request("GET", "/?token=key-123", mapOf("Host" to "example.com")).status)
    }

    @Test
    fun `refuses requests that come from other sites`() {
        assertEquals(403, request("GET", "/api/session", bearer + ("Origin" to "http://example.com")).status)
        assertEquals(403, request("POST", "/api/run", bearer + mapOf("Origin" to "null", "Content-Type" to "application/json"), scenario).status)
        assertEquals(403, request("GET", "/api/session", bearer + ("Sec-Fetch-Site" to "cross-site")).status)
        assertEquals(200, request("GET", "/api/session", bearer + ("Origin" to "http://$host")).status)
        assertEquals(200, request("GET", "/api/session", bearer + ("Sec-Fetch-Site" to "same-origin")).status)
    }

    @Test
    fun `takes JSON only`() {
        assertEquals(415, request("POST", "/api/run", bearer + ("Content-Type" to "text/plain"), scenario).status)
        assertEquals(400, request("POST", "/api/run", bearer + ("Content-Type" to "application/json"), "{").status)
        val notScenario = request("POST", "/api/run", bearer + ("Content-Type" to "application/json"), """{"workflow": 1}""")
        assertEquals(400, notScenario.status)
        assertContains(notScenario.json().path("error").asText(), "not a scenario")
        assertEquals(404, request("GET", "/api/nothing", bearer).status)
        assertEquals(405, request("POST", "/core.js", bearer + ("Content-Type" to "application/json"), "{}").status)
    }

    @Test
    fun `runs a scenario, keeps its result and hands out its histories`() {
        val result = request("POST", "/api/run", bearer + ("Content-Type" to "application/json"), scenario).json()
        assertEquals("waiting", result.path("status").asText())
        val question = result.path("questions")[0]
        assertEquals("Charge", question.path("type").asText())
        assertEquals("string", question.path("returns").path("kind").asText())
        assertEquals("Shop-1.1", question.path("run").path("key").asText())
        val id = result.path("id").asText()

        val kept = request("GET", "/api/results", bearer).json()
        assertEquals(id, kept[0].path("id").asText())
        assertTrue(kept[0].path("runs")[0].path("history").isMissingNode)

        val history = request("GET", "/api/results/$id/histories/Shop-1.1.json", bearer)
        assertEquals(200, history.status)
        assertEquals("EVENT_TYPE_WORKFLOW_EXECUTION_STARTED", history.json().path("events")[0].path("eventType").asText())
        assertEquals(2, request("GET", "/api/results/$id/scenario", bearer).json().path("actions").size())
        assertTrue(request("GET", "/api/results/$id?histories=false", bearer).json().path("runs")[0].path("history").isMissingNode)
        assertEquals(404, request("GET", "/api/results/r999", bearer).status)
        assertEquals(404, request("GET", "/api/results/$id/histories/Other-1.1.json", bearer).status)
    }

    @Test
    fun `serves its pages and the diagrams, with headers that keep them to themselves`() {
        val script = request("GET", "/core.js", bearer)
        assertEquals(200, script.status)
        assertEquals("text/javascript; charset=utf-8", script.header("Content-Type"))
        assertEquals(200, request("GET", "/replay.html", bearer).status)
        assertEquals(200, request("GET", "/stepper.js", bearer).status)
        assertEquals(404, request("GET", "/simulate.init.gradle", bearer).status)
        assertEquals(404, request("GET", "/../Main.kt", bearer).status)

        val page = request("GET", "/index.html", bearer)
        assertContains(assertNotNull(page.header("Content-Security-Policy")), "frame-ancestors 'none'")
        assertEquals("DENY", page.header("X-Frame-Options"))
        assertEquals("no-store", page.header("Cache-Control"))
        assertEquals("nosniff", page.header("X-Content-Type-Options"))

        assertEquals("Shop", request("GET", "/api/diagrams", bearer).json()[0].path("type").asText())
        val svg = request("GET", "/api/diagrams/Shop.svg", bearer)
        assertEquals("image/svg+xml", svg.header("Content-Type"))
        assertContains(svg.body, "workflowType=\"Shop\"")
        assertEquals(404, request("GET", "/api/diagrams/Packer.svg", bearer).status)
    }

    @Test
    fun `serves the pages from a directory while they are worked on`() {
        val web = Files.createTempDirectory("web")
        try {
            web.resolve("core.js").writeText("// being worked on\n")
            SimulatorServer(SimulatorApi(simulator), port = 0, webDirectory = web, token = "k").start().use { other ->
                Socket(InetAddress.getLoopbackAddress(), other.port).use { socket ->
                    socket.getOutputStream().write("GET /core.js HTTP/1.1\r\nHost: 127.0.0.1:${other.port}\r\nAuthorization: Bearer k\r\nConnection: close\r\n\r\n".toByteArray())
                    assertTrue(socket.getInputStream().readAllBytes().toString(Charsets.UTF_8).endsWith("// being worked on\n"))
                }
            }
        } finally {
            web.toFile().deleteRecursively()
        }
    }
}
