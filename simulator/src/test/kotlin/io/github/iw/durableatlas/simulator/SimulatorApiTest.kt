package io.github.iw.durableatlas.simulator

import io.temporal.common.converter.GlobalDataConverter
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SimulatorApiTest {
    private val api = SimulatorApi(
        Simulator(
            SimulatorConfig(
                implementations = listOf(ShopImpl::class.java, PackerImpl::class.java).flatMap { WorkflowImplementation.of(it, null) },
                dataConverter = GlobalDataConverter.get(),
            ),
        ),
    )

    private fun scenario(vararg actions: String) = Payloads.json.readTree(
        """{"schemaVersion": 1, "workflow": {"type": "Shop", "taskQueue": "shop", "id": "Shop-1"},
            "input": [{"name": "lamp", "cents": 1999}], "actions": [${actions.joinToString(",")}]}""",
    )

    private val check = """{"answer": "Check", "result": null}"""
    private val approve = """{"signal": "approve"}"""
    private val charge = """{"answer": "Charge", "result": "ref-1"}"""
    private val pack = """{"child": "Packer", "run": true}"""
    private val box = """{"answer": "Box", "result": "box-7", "in": "pack-lamp"}"""

    @Test
    fun `describes the workflow types, their handlers and the JSON of their input`() {
        val session = api.session()
        val shop = session.path("workflows").first { it.path("type").asText() == "Shop" }
        assertEquals("buy", shop.path("method").asText())
        assertEquals(listOf("approve"), shop.path("signals").map { it.path("name").asText() })
        val item = shop.path("input")[0]
        assertEquals("object", item.path("kind").asText())
        assertEquals(listOf("cents", "name"), item.path("properties").map { it.path("name").asText() }.sorted())
        assertEquals("""{"name":"","cents":0}""", item.path("example").toString())
        assertEquals("Receipt", shop.path("returns").path("type").asText().substringAfterLast('.'))
        assertTrue(shop.path("taskQueue").isMissingNode)
        assertEquals("run", session.path("defaults").path("children").asText())

        api.run(scenario(check, approve, charge))
        val learnt = api.session().path("workflows").associate { it.path("type").asText() to it.path("taskQueue").asText() }
        assertEquals(mapOf("Packer" to "packing", "Shop" to "shop"), learnt)
    }

    @Test
    fun `gives each question the skeleton of its answer`() {
        val charging = api.run(scenario(check, approve)).path("questions")[0]
        assertEquals("activity", charging.path("kind").asText())
        assertEquals("java.lang.String", charging.path("returns").path("type").asText())

        val checking = api.run(scenario()).path("questions")[0]
        assertEquals("localActivity", checking.path("kind").asText())
        assertEquals("none", checking.path("returns").path("kind").asText())

        // Children are asked unless the scenario says to run them; the child's type gives its result.
        val child = api.run(scenario(check, approve, charge)).path("questions")[0]
        assertEquals("child", child.path("kind").asText())
        assertEquals("string", child.path("returns").path("kind").asText())
        assertEquals("Shop-1.1", child.path("run").path("parentKey").asText())
    }

    @Test
    fun `tells where each action was applied in every run`() {
        val result = api.run(scenario(check, approve, charge, pack, box))
        assertEquals("ended", result.path("status").asText())
        val progress = result.path("progress")
        assertEquals(5, progress.size())
        val shop = progress.map { it.path("Shop-1.1").asInt() }
        assertEquals(shop.sorted(), shop)
        assertTrue(progress[0].path("pack-lamp.1").isMissingNode)
        assertTrue(progress[4].path("pack-lamp.1").asInt() > 0)
        assertEquals(listOf("Shop-1.1", "pack-lamp.1"), result.path("runs").map { it.path("key").asText() })
        assertEquals("Shop-1.1", result.path("runs")[1].path("parentKey").asText())

        val waited = api.run(scenario(check, """{"advance": "PT1H"}"""))
        val advance = waited.path("log").single { it.has("advance") }
        assertEquals(2, advance.path("action").asInt())
    }

    @Test
    fun `keeps results, and marks those a later run went on from`() {
        val first = api.run(scenario(check)).path("id").asText()
        val second = api.run(scenario(check, approve)).path("id").asText()
        val other = api.run(scenario(charge)).path("id").asText()
        val list = api.results().associateBy { it.path("id").asText() }
        assertTrue(list.getValue(first).path("superseded").asBoolean())
        assertFalse(list.getValue(second).has("superseded"))
        assertFalse(list.getValue(other).has("superseded"))
        assertEquals("mismatch", list.getValue(other).path("status").asText())
        assertEquals(2, api.resultScenario(second)!!.path("actions").size())
    }

    @Test
    fun `refuses what is not a scenario`() {
        val refused = assertFailsWith<SimulatorApi.Refused> { api.run(Payloads.json.readTree("""{"actions": []}""")) }
        assertEquals(400, refused.status)
    }

    @Test
    fun `lists saved scenarios and reads them back`() {
        val dir = Files.createTempDirectory("scenarios")
        try {
            dir.resolve("Shop.lamp.scenario.json").writeText(scenario(check).toString())
            dir.resolve("broken.json").writeText("{")
            val api = SimulatorApi(
                Simulator(SimulatorConfig(WorkflowImplementation.of(ShopImpl::class.java, null), GlobalDataConverter.get())),
                scenarios = dir,
            )
            val saved = api.session().path("scenarios").associateBy { it.path("name").asText() }
            assertEquals(1, saved.getValue("Shop.lamp").path("actions").asInt())
            assertEquals("shop", saved.getValue("Shop.lamp").path("taskQueue").asText())
            assertTrue(saved.getValue("broken").has("error"))
            assertEquals("Shop-1", api.scenario("Shop.lamp")!!.path("workflow").path("id").asText())
            assertEquals(null, api.scenario("../broken"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
