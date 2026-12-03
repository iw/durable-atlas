package io.github.iw.durableatlas.simulator

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CallServerTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val arrived = LinkedBlockingQueue<Pair<ReceivedRequest, Exchange>>()
    private val server = CallServer { request, exchange -> arrived.put(request to exchange) }

    private fun route(key: String?, original: String? = null): CallRoute {
        val socket = ServerSocket(0, 50, loopback)
        val route = if (key == null) CallRoute(CallRoute.Kind.PROXY, null, socket, null, null)
        else CallRoute(CallRoute.Kind.KEY, key, socket, original, "http://127.0.0.1:${socket.localPort}")
        server.serve(route)
        return route
    }

    private fun send(route: CallRoute, raw: String): Socket =
        Socket(loopback, route.socket.localPort).also { it.getOutputStream().write(raw.toByteArray()) }

    private fun next(): Pair<ReceivedRequest, Exchange> = assertNotNull(arrived.poll(5, TimeUnit.SECONDS), "no request arrived")

    private fun Socket.answer(): String {
        soTimeout = 5000
        val out = ByteArrayOutputStream()
        try {
            getInputStream().copyTo(out)
        } catch (e: SocketException) {
            // reset by the server
        }
        return out.toString(Charsets.UTF_8)
    }

    @Test
    fun `reads a request on a key's route as the code sent it to the original service`() {
        val route = route("payments.url", original = "https://payments.example.com/api")
        val client = send(route, "POST /api/v1/charges?x=1 HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: 13\r\n\r\n{\"cents\":120}")
        val (request, exchange) = next()

        assertEquals("POST", request.method)
        assertEquals("/api/v1/charges", request.path)
        assertEquals("https://payments.example.com/api/v1/charges?x=1", request.url)
        val call = request.toCall().toJson()
        assertEquals("""{"cents":120}""", call.get("body").toString())
        assertEquals("payments.url", call.get("key").asText())
        assertEquals("key", call.get("route").asText())

        exchange.respond(201, listOf("Content-Type" to "application/json"), """{"reference":"ref-1"}""".toByteArray())
        val answer = client.answer()
        assertTrue(answer.startsWith("HTTP/1.1 201 Created\r\n"), answer)
        assertContains(answer, "Content-Length: 21")
        assertTrue(answer.endsWith("""{"reference":"ref-1"}"""), answer)
    }

    @Test
    fun `reads a chunked body`() {
        val route = route("k")
        send(route, "PUT /p HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n")
        val (request, exchange) = next()
        assertEquals("hello world", String(request.body))
        exchange.abort()
    }

    @Test
    fun `takes the absolute form through the proxy, and https as CONNECT`() {
        val route = route(null)
        send(route, "GET http://tracking.example.com/v1/parcels/7 HTTP/1.1\r\nHost: tracking.example.com\r\n\r\n")
        val (plain, first) = next()
        assertEquals("http://tracking.example.com/v1/parcels/7", plain.url)
        assertEquals("/v1/parcels/7", plain.path)
        first.respond(204, emptyList(), ByteArray(0))

        send(route, "CONNECT tracking.example.com:443 HTTP/1.1\r\nHost: tracking.example.com:443\r\n\r\n")
        val (tunnel, second) = next()
        assertEquals("CONNECT", tunnel.method)
        assertEquals("https://tracking.example.com:443", tunnel.url)
        second.abort()
    }

    @Test
    fun `a reset closes the connection without a response`() {
        val route = route("k")
        val client = send(route, "GET /p HTTP/1.1\r\n\r\n")
        val (_, exchange) = next()
        exchange.reset()
        assertEquals("", client.answer())
    }
}
