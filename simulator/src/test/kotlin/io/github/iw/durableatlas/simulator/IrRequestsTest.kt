package io.github.iw.durableatlas.simulator

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IrRequestsTest {
    private val inventory = Payloads.json.readTree(
        """
        {"activityInterfaces": [{"activities": [
          {"name": "Charge", "requests": [
            {"kind": "http", "service": "payments", "method": "POST", "target": "{payments.url}/v1/charges", "keys": ["payments.url"],
             "receives": {"kind": "json", "type": "com.example.Receipt"}},
            {"kind": "http", "service": "payments", "method": "GET", "target": "{payments.url}/v1/charges/{id}", "keys": ["payments.url"]}
          ]},
          {"name": "Track", "requests": [
            {"kind": "http", "service": "tracking", "method": "PUT", "target": "http://tracking.example.com/v1/parcels/{n}", "hosts": []}
          ]},
          {"name": "Award", "requests": [
            {"kind": "client", "client": "ServiceClient", "operation": "loyalty-award", "receives": {"type": "com.example.Points"}}
          ]}
        ]}],
         "types": {
           "com.example.Receipt": {"kind": "object", "properties": [{"name": "reference", "type": "kotlin.String"}, {"name": "cents", "type": "kotlin.Long"},
                                                                     {"name": "lines", "type": "kotlin.collections.List<com.example.Line>"}]},
           "com.example.Line": {"kind": "object", "properties": [{"name": "sku", "type": "kotlin.String?"}]}
         }}
        """,
    )
    private val ir = IrRequests(inventory)
    private val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())

    @AfterTest
    fun close() = socket.close()

    private fun request(key: String?, method: String, target: String): ReceivedRequest {
        val route = if (key == null) CallRoute(CallRoute.Kind.PROXY, null, socket, null, null)
        else CallRoute(CallRoute.Kind.KEY, key, socket, "http://payments.example.com", null)
        return ReceivedRequest(route, method, target, emptyList(), ByteArray(0))
    }

    @Test
    fun `matches a request through a key by key, method and path, and offers the model of what the code reads`() {
        val match = ir.match("Charge", request("payments.url", "POST", "/v1/charges"))
        assertEquals("exact", match.get("match").asText())
        assertEquals(0, match.get("index").asInt())
        assertEquals("com.example.Receipt", match.get("receives").asText())
        val model = match.get("model")
        assertEquals(listOf("reference", "cents", "lines"), model.get("properties").map { it.get("name").asText() })
        assertEquals("""{"reference":"","cents":0,"lines":[]}""", model.get("example").toString())
        assertTrue(model.get("properties")[2].get("items").get("properties")[0].get("nullable").asBoolean())

        val byId = ir.match("Charge", request("payments.url", "GET", "/v1/charges/ch-1"))
        assertEquals(1, byId.get("index").asInt())
    }

    @Test
    fun `matches a request through the proxy by its host`() {
        val match = ir.match("Track", request(null, "PUT", "http://tracking.example.com/v1/parcels/TRK-1"))
        assertEquals("exact", match.get("match").asText())
        assertNull(match.get("receives"))
    }

    @Test
    fun `matches a client library's call weakly by its operation, and says when nothing matches`() {
        assertEquals("weak", ir.match("Award", request("functions.endpoint", "POST", "/functions/loyalty-award/invocations")).get("match").asText())
        val none = ir.match("Charge", request("other.url", "POST", "/v1/charges"))
        assertEquals("none", none.get("match").asText())
        assertEquals("the analysis found no request in Unknown", ir.match("Unknown", request("k", "GET", "/")).get("why").asText())
    }
}
