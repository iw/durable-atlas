package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Serves the simulator's pages and [SimulatorApi] on the loopback interface, to the one browser
 * that holds the session's key. The simulator runs the user's code, so the server refuses
 * everything that does not plainly come from its own pages:
 *
 * - it listens on 127.0.0.1 only;
 * - a request must name the server as its `Host` (127.0.0.1 or localhost, and the port), which a
 *   page that rebinds its own name to this address cannot;
 * - the key, a random token in the address the server prints, is exchanged for a cookie that the
 *   browser sends only from the server's own pages (`SameSite=Strict`); every other request needs
 *   that cookie (or the key as a bearer token, for scripts);
 * - a request that says it comes from another origin or site is refused, and a POST must carry JSON,
 *   which a cross-origin page cannot send without asking first;
 * - pages may not be framed, and may load nothing from elsewhere.
 */
class SimulatorServer(
    private val api: SimulatorApi,
    port: Int = DEFAULT_PORT,
    /** Where the pages are read from on each request, while they are being worked on; else the simulator's own copy. */
    private val webDirectory: Path? = null,
    private val token: String = newToken(),
) : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress(LOOPBACK, port), 0)
    private val pool: ExecutorService = Executors.newFixedThreadPool(THREADS) { task -> Thread(task, "simulator-http").apply { isDaemon = true } }
    private val stopped = CountDownLatch(1)

    val port: Int get() = server.address.port

    /** The address to open: it carries the session's key. */
    val url: String get() = "http://127.0.0.1:$port/?token=$token"

    private val cookie get() = "atlas-$port"
    private val hosts get() = setOf("127.0.0.1:$port", "localhost:$port")
    private val origins get() = hosts.map { "http://$it" }.toSet()

    fun start(): SimulatorServer {
        server.createContext("/") { exchange ->
            try {
                handle(exchange)
            } catch (e: Exception) {
                LOG.log(Level.SEVERE, "${exchange.requestMethod} ${exchange.requestURI.path} failed", e)
                runCatching { send(exchange, 500, error(e.message ?: e.toString())) }
            } finally {
                exchange.close()
            }
        }
        server.executor = pool
        server.start()
        return this
    }

    /** Blocks until the server is stopped, by [close] or by a request to stop. */
    fun awaitStop() = stopped.await()

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
        stopped.countDown()
    }

    private fun handle(exchange: HttpExchange) {
        val headers = exchange.requestHeaders
        if (headers.getFirst("Host") !in hosts) return send(exchange, 403, error("this server answers only to 127.0.0.1:$port"))
        val origin = headers.getFirst("Origin")
        val site = headers.getFirst("Sec-Fetch-Site")
        if ((origin != null && origin !in origins) || site == "cross-site" || site == "same-site") {
            return send(exchange, 403, error("requests from other sites are refused"))
        }
        val path = exchange.requestURI.rawPath
        val query = query(exchange.requestURI.rawQuery)
        if (path == "/" && query.containsKey("token")) return exchangeToken(exchange, query.getValue("token"))
        if (!authorised(exchange)) {
            return if (path.startsWith("/api/")) send(exchange, 401, error("no session: open the address the simulator printed"))
            else send(exchange, 401, Response(NO_SESSION_PAGE.toByteArray(), HTML))
        }
        if (path.startsWith("/api/")) return send(exchange, route(exchange, path.removePrefix("/api/"), query))
        if (exchange.requestMethod != "GET") return send(exchange, 405, error("only GET"))
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        val page = page(name) ?: return send(exchange, 404, error("no such page: $path"))
        send(exchange, 200, page)
    }

    private fun exchangeToken(exchange: HttpExchange, offered: String) {
        if (!same(offered, token)) return send(exchange, 403, Response(WRONG_KEY_PAGE.toByteArray(), HTML))
        exchange.responseHeaders.add("Set-Cookie", "$cookie=$token; Path=/; HttpOnly; SameSite=Strict")
        // Leaves the key out of the address bar and the history.
        exchange.responseHeaders.add("Location", "/")
        send(exchange, 303, Response(ByteArray(0), HTML))
    }

    private fun authorised(exchange: HttpExchange): Boolean {
        val bearer = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
        if (bearer != null && same(bearer, token)) return true
        return exchange.requestHeaders["Cookie"].orEmpty()
            .flatMap { it.split(';') }
            .map { it.trim() }
            .any { it.startsWith("$cookie=") && same(it.substringAfter('='), token) }
    }

    private fun route(exchange: HttpExchange, route: String, query: Map<String, String>): Response {
        val method = exchange.requestMethod
        val parts = route.split('/').map { URLDecoder.decode(it, Charsets.UTF_8) }
        val histories = query["histories"] != "false"
        try {
            return when {
                method == "GET" && route == "session" -> json(api.session())
                method == "GET" && parts.size == 2 && parts[0] == "scenarios" -> api.scenario(parts[1])?.let(::json) ?: notFound()
                method == "POST" && route == "run" -> json(api.run(body(exchange), histories))
                method == "GET" && route == "results" -> json(api.results())
                method == "GET" && parts.size == 2 && parts[0] == "results" -> api.result(parts[1], histories)?.let(::json) ?: notFound()
                method == "GET" && parts.size == 3 && parts[0] == "results" && parts[2] == "scenario" ->
                    api.resultScenario(parts[1])?.let(::json) ?: notFound()
                method == "GET" && parts.size == 4 && parts[0] == "results" && parts[2] == "histories" && parts[3].endsWith(".json") ->
                    api.history(parts[1], parts[3].removeSuffix(".json"))?.let { Response(Payloads.json.writerWithDefaultPrettyPrinter().writeValueAsBytes(it), JSON) } ?: notFound()
                method == "GET" && route == "diagrams" -> json(api.diagramList())
                method == "GET" && parts.size == 2 && parts[0] == "diagrams" && parts[1].endsWith(".svg") ->
                    api.diagram(parts[1].removeSuffix(".svg"))?.let { Response(it, SVG) } ?: notFound()
                method == "POST" && route == "stop" -> {
                    Thread({ Thread.sleep(100); close() }, "simulator-stop").start()
                    json(JsonNodeFactory.instance.objectNode().put("stopping", true))
                }
                else -> Response(error("no such call: $method /api/$route").body, JSON, 404)
            }
        } catch (e: SimulatorApi.Refused) {
            return Response(error(e.message ?: "refused").body, JSON, e.status)
        }
    }

    private fun body(exchange: HttpExchange): JsonNode {
        val type = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
        if (!type.startsWith("application/json")) throw SimulatorApi.Refused(415, "send JSON, as application/json")
        val bytes = exchange.requestBody.readNBytes(MAX_BODY + 1)
        if (bytes.size > MAX_BODY) throw SimulatorApi.Refused(413, "the request is larger than $MAX_BODY bytes")
        return try {
            Payloads.json.readTree(bytes)
        } catch (e: IOException) {
            throw SimulatorApi.Refused(400, "not JSON: ${e.message}")
        }
    }

    private fun page(name: String): Response? {
        val type = PAGES[name] ?: return null
        val bytes = webDirectory?.resolve(name)?.takeIf(Files::isRegularFile)?.let(Files::readAllBytes)
            ?: SimulatorServer::class.java.getResourceAsStream("web/$name")?.use { it.readBytes() }
            ?: return null
        return Response(bytes, type)
    }

    class Response(val body: ByteArray, val type: String, val status: Int = 200)

    private fun json(node: JsonNode) = Response(Payloads.json.writeValueAsBytes(node), JSON)

    private fun notFound() = Response(error("not found").body, JSON, 404)

    private fun error(message: String) = Response(Payloads.json.writeValueAsBytes(JsonNodeFactory.instance.objectNode().put("error", message)), JSON)

    private fun send(exchange: HttpExchange, response: Response) = send(exchange, response.status, response)

    private fun send(exchange: HttpExchange, status: Int, response: Response) {
        val headers = exchange.responseHeaders
        headers.set("Content-Type", response.type)
        headers.set("Cache-Control", "no-store")
        headers.set("X-Content-Type-Options", "nosniff")
        headers.set("Referrer-Policy", "no-referrer")
        headers.set("X-Frame-Options", "DENY")
        headers.set("Content-Security-Policy", CSP)
        headers.set("Cross-Origin-Resource-Policy", "same-origin")
        val empty = response.body.isEmpty() || exchange.requestMethod == "HEAD"
        exchange.sendResponseHeaders(status, if (empty) -1 else response.body.size.toLong())
        if (!empty) exchange.responseBody.use { it.write(response.body) }
    }

    private fun query(raw: String?): Map<String, String> = raw.orEmpty().split('&').filter { it.isNotEmpty() }.associate { pair ->
        URLDecoder.decode(pair.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
    }

    companion object {
        const val DEFAULT_PORT = 7277
        private val LOG: Logger = Logger.getLogger(SimulatorServer::class.java.name)
        private const val THREADS = 4
        private const val MAX_BODY = 8 * 1024 * 1024
        private val LOOPBACK: InetAddress = InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1))

        private const val JSON = "application/json; charset=utf-8"
        private const val HTML = "text/html; charset=utf-8"
        private const val SVG = "image/svg+xml"
        private val PAGES = mapOf(
            "index.html" to HTML,
            "replay.html" to HTML,
            "core.js" to "text/javascript; charset=utf-8",
            "core.css" to "text/css; charset=utf-8",
            "stepper.js" to "text/javascript; charset=utf-8",
            "replay.js" to "text/javascript; charset=utf-8",
        )
        private const val CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
            "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

        private const val NO_SESSION_PAGE = "<!DOCTYPE html><meta charset=utf-8><title>Durable Atlas</title>" +
            "<p>This page needs the session's key. Open the address the simulator printed when it started: it ends in <code>?token=…</code>.</p>\n"
        private const val WRONG_KEY_PAGE = "<!DOCTYPE html><meta charset=utf-8><title>Durable Atlas</title>" +
            "<p>That is not this session's key. Open the address the simulator printed when it started.</p>\n"

        fun newToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(SecureRandom()::nextBytes))

        private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
