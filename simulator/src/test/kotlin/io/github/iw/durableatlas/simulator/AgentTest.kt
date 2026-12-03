package io.github.iw.durableatlas.simulator

import io.github.iw.durableatlas.simulator.agent.DenyingProxySelector
import io.github.iw.durableatlas.simulator.agent.Resolution
import io.github.iw.durableatlas.simulator.agent.Routes
import io.github.iw.durableatlas.simulator.agent.Shared
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

class AgentTest {
    @Test
    fun `sends plain http and https to the proxy listener, loopback direct, and refuses every other socket`() {
        val selector = DenyingProxySelector(4321)
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("http://127.0.0.1:8080/x")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("socket://localhost:5432")))
        val proxied = selector.select(URI("http://catalog.example.com/v1")).single()
        assertEquals(Proxy.Type.HTTP, proxied.type())
        assertEquals(4321, (proxied.address() as java.net.InetSocketAddress).port)
        assertEquals(proxied, selector.select(URI("https://catalog.example.com/v1")).single())

        val before = Shared.DENIALS.size
        assertFailsWith<ConnectException> { selector.select(URI("socket://ledger-db.example.com:5432")) }
        selector.connectFailed(null, null, IOException(DenyingProxySelector.MARK + "/192.0.2.10:7000"))
        val recorded = Shared.DENIALS.drop(before).map { it.split('\t') }
        assertEquals(listOf("connect" to "ledger-db.example.com:5432", "connect" to "192.0.2.10:7000"), recorded.map { it[0] to it[1] })
        assertEquals(Thread.currentThread().name, recorded[0][2])
    }

    @Test
    fun `finds the keys of downstream services in an analysis, and points them at a listener with their path`() {
        val dir = Files.createTempDirectory("ir")
        val inventory = dir.resolve("abc/inventory.json")
        Files.createDirectories(inventory.parent)
        Files.writeString(
            inventory,
            """{"activityInterfaces": [{"activities": [{"name": "Charge", "requests": [
                 {"kind": "http", "target": "{payments.url}/v1/charges", "keys": ["payments.url"],
                  "hosts": [{"key": "payments.url", "value": "http://payments.example.com/api", "file": "a.yaml"},
                            {"key": "payments.url", "value": "https://payments.example.com/api", "profile": "prod", "file": "a.yaml"}]},
                 {"kind": "http", "target": "http://tracking.example.com/v1", "keys": []}]}]}]}""",
        )
        assertEquals(inventory, Routes.inventory(dir))
        val keys = Routes.keys(inventory)
        assertEquals(setOf("payments.url"), keys.keys)
        assertEquals(mapOf("" to "http://payments.example.com/api", "prod" to "https://payments.example.com/api"), keys["payments.url"])

        val properties = Routes.redirection("payments.url", keys.getValue("payments.url"), 4000)
        assertEquals("http://127.0.0.1:4000/api", properties["payments.url"])
        assertEquals("http://127.0.0.1:4000/api", properties["%prod.payments.url"])
        assertEquals("http://carrier.example.com", Routes.expand("\${CARRIER_URL_NOT_SET_IN_TESTS:http://carrier.example.com}"))
    }

    @Test
    fun `resolves loopback names only, on JDK 18 and later`() {
        assumeTrue(Runtime.version().feature() >= 18)
        val provider = object : ClassLoader(AgentTest::class.java.classLoader) {
            fun load(): Class<*> {
                val bytes = Resolution::class.java.getDeclaredMethod("providerClass").also { it.isAccessible = true }.invoke(null) as ByteArray
                return defineClass(null, bytes, 0, bytes.size)
            }
        }.load()
        assertEquals("java.net.spi.InetAddressResolverProvider", provider.superclass.name)

        val resolver = Resolution.resolver(FakeConfiguration())
        val lookup = Class.forName("java.net.spi.InetAddressResolver").methods.single { it.name == "lookupByName" }
        val policy = Class.forName("java.net.spi.InetAddressResolver\$LookupPolicy")
        val ipv4 = policy.getMethod("of", Int::class.java).invoke(null, policy.getField("IPV4").getInt(null))
        val before = Shared.DENIALS.size
        val error = assertFailsWith<java.lang.reflect.InvocationTargetException> { lookup.invoke(resolver, "catalog.example.com", ipv4) }
        assertTrue(error.cause is UnknownHostException)
        assertContains(Shared.DENIALS.drop(before).single(), "resolve\tcatalog.example.com")
        @Suppress("UNCHECKED_CAST")
        val local = lookup.invoke(resolver, "localhost", ipv4) as java.util.stream.Stream<InetAddress>
        assertTrue(local.toList().all { it.isLoopbackAddress })
    }

    /** The two methods of the JDK's configuration the resolver reads. */
    class FakeConfiguration {
        fun builtinResolver(): Any = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Class.forName("java.net.spi.InetAddressResolver")),
        ) { _, method, _ ->
            when (method.name) {
                "lookupByName" -> java.util.stream.Stream.of(InetAddress.getLoopbackAddress())
                else -> throw UnsupportedOperationException(method.name)
            }
        }

        fun lookupLocalHostName(): String = "this-machine"
    }

    @Test
    fun `writes the socket guard into the JDK's connect method, on JDK 24 and later`() {
        assumeTrue(Runtime.version().feature() >= 24)
        val original = ClassLoader.getSystemResourceAsStream("sun/nio/ch/Net.class")!!.use { it.readAllBytes() }
        val guard = Class.forName("io.github.iw.durableatlas.simulator.agent.ConnectGuard")
        val rewrite = guard.getDeclaredMethod("rewrite", ByteArray::class.java).also { it.isAccessible = true }
        val rewritten = rewrite.invoke(null, original) as ByteArray

        assertTrue(rewritten.size > original.size)
        assertContains(String(rewritten, Charsets.ISO_8859_1), DenyingProxySelector.MARK)
        // The class-file API reads it back: the guarded class is well formed.
        val classFile = Class.forName("java.lang.classfile.ClassFile")
        classFile.getMethod("parse", ByteArray::class.java).invoke(classFile.getMethod("of").invoke(null), rewritten)
    }
}
