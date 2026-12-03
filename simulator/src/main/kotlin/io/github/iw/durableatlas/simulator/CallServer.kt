package io.github.iw.durableatlas.simulator

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI

/**
 * Where an application's downstream requests arrive in a simulation. [socket] listens on the loopback
 * interface; [key] is the configuration key pointed at it ([Kind.KEY]), or none for the proxy that the
 * default proxy selector sends plain HTTP to ([Kind.PROXY]). [original] is the key's value before it was
 * redirected, which a request's URL is shown with.
 */
class CallRoute(val kind: Kind, val key: String?, val socket: ServerSocket, val original: String?, val redirect: String?) {
    enum class Kind { KEY, PROXY }

    val name: String get() = key ?: "proxy"
}

/** One request on one connection; answered once, or dropped. */
class Exchange internal constructor(private val socket: Socket) {
    @Volatile
    var done = false
        private set

    @Synchronized
    fun respond(status: Int, headers: List<Pair<String, String>>, body: ByteArray) {
        if (done) return
        done = true
        try {
            val head = StringBuilder("HTTP/1.1 $status ${reason(status)}\r\n")
            headers.filterNot { it.first.equals("Content-Length", true) || it.first.equals("Connection", true) || it.first.equals("Transfer-Encoding", true) }
                .forEach { (name, value) -> head.append(name).append(": ").append(value).append("\r\n") }
            val sent = if (status == 204 || status == 304 || status in 100..199) ByteArray(0) else body
            if (status != 204 && status != 304 && status !in 100..199) head.append("Content-Length: ").append(sent.size).append("\r\n")
            head.append("Connection: close\r\n\r\n")
            socket.getOutputStream().apply {
                write(head.toString().toByteArray(Charsets.ISO_8859_1))
                write(sent)
                flush()
            }
        } catch (_: IOException) {
            // The client gave up first.
        } finally {
            close()
        }
    }

    /** Closes the connection without a response. */
    @Synchronized
    fun abort() {
        done = true
        close()
    }

    /** Resets the connection: the client sees it reset by the peer. */
    @Synchronized
    fun reset() {
        done = true
        try {
            socket.setSoLinger(true, 0)
        } catch (_: IOException) {
        }
        close()
    }

    private fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private companion object {
        fun reason(status: Int) = when (status) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            204 -> "No Content"
            301 -> "Moved Permanently"
            302 -> "Found"
            304 -> "Not Modified"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            402 -> "Payment Required"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            422 -> "Unprocessable Content"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Status"
        }
    }
}

/** A request read off a route, with what is needed to tell where it was going. */
class ReceivedRequest(val route: CallRoute, val method: String, val target: String, val headers: List<Pair<String, String>>, val body: ByteArray) {
    /** The path of the request, without the query. */
    val path: String get() = pathAndQuery.substringBefore('?')

    private val absolute get() = target.startsWith("http://") || target.startsWith("https://")

    private val pathAndQuery: String get() = when {
        method == "CONNECT" -> ""
        absolute -> URI(target).let { (it.rawPath?.ifEmpty { "/" } ?: "/") + (it.rawQuery?.let { q -> "?$q" } ?: "") }
        else -> target
    }

    /**
     * The URL the code addressed: through the proxy, the absolute URL it sent; through a key, the
     * key's original scheme, host and port with the path the code sent (which kept the original's own path).
     */
    val url: String get() = when {
        method == "CONNECT" -> "https://$target"
        absolute -> target
        else -> origin(route.original) + target
    }

    fun toCall(): CallRequest = CallRequest(method, url, headers, body, route.kind.name.lowercase(), route.key)

    private fun origin(original: String?): String {
        val expanded = original?.let { io.github.iw.durableatlas.simulator.agent.Routes.expand(it) }
        val uri = expanded?.let { runCatching { URI(it) }.getOrNull() }
        if (uri?.scheme == null || uri.rawAuthority == null) return "http://${route.socket.inetAddress.hostAddress}:${route.socket.localPort}"
        return "${uri.scheme}://${uri.rawAuthority}"
    }
}

/**
 * A minimal HTTP/1.1 server on the simulator's listeners: one request per connection, absolute-form
 * requests from proxy clients, CONNECT (which the simulation refuses: it does not end TLS). Each
 * request is handed to [handler] with its exchange, on a thread of its own, which may answer later.
 */
class CallServer(private val handler: (ReceivedRequest, Exchange) -> Unit) {
    fun serve(route: CallRoute) {
        val server = route.socket
        Thread({
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread({ handle(route, socket) }, "durable-atlas-call").apply { isDaemon = true }.start()
            }
        }, "durable-atlas-listener-${route.name}").apply { isDaemon = true }.start()
    }

    private fun handle(route: CallRoute, socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val parts = (readLine(input) ?: return socket.close()).split(" ")
            if (parts.size < 3) return socket.close()
            val (method, target) = parts
            val headers = mutableListOf<Pair<String, String>>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers += line.substring(0, colon).trim() to line.substring(colon + 1).trim()
            }
            fun header(name: String) = headers.firstOrNull { it.first.equals(name, true) }?.second
            val body = when {
                method == "CONNECT" -> ByteArray(0)
                header("Transfer-Encoding")?.contains("chunked", true) == true -> readChunked(input)
                header("Content-Length") != null -> input.readNBytes(header("Content-Length")!!.trim().toInt())
                else -> ByteArray(0)
            }
            handler(ReceivedRequest(route, method, target, headers, body), Exchange(socket))
        } catch (_: Exception) {
            socket.close()
        }
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1)
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = (readLine(input) ?: break).substringBefore(';').trim().toInt(16)
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            out.write(input.readNBytes(size))
            readLine(input)
        }
        return out.toByteArray()
    }
}
