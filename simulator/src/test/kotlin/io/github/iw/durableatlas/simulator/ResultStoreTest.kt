package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResultStoreTest {
    private fun scenario(vararg actions: String) = Scenario.parse(
        Payloads.json.readTree(
            """{"schemaVersion": 1, "workflow": {"type": "Shop", "taskQueue": "shop", "id": "Shop-1"},
                "input": [], "actions": [${actions.joinToString(",") { """{"signal": "$it"}""" }}]}""",
        ),
    )

    private fun result(padding: Int = 0): ObjectNode = Payloads.json.createObjectNode().put("status", "waiting").put("padding", "x".repeat(padding))

    @Test
    fun `keeps the latest results within a number`() {
        val store = ResultStore(maxResults = 3)
        val ids = (1..5).map { store.put(result(), scenario()) }
        assertEquals(listOf("r1", "r2", "r3", "r4", "r5"), ids)
        assertNull(store.get("r2"))
        assertNotNull(store.get("r3"))
        assertEquals(listOf("r5", "r4", "r3"), store.list().map { it.path("id").asText() })
    }

    @Test
    fun `keeps the latest results within a size, and always the last`() {
        val store = ResultStore(maxBytes = 2_500)
        store.put(result(1_000), scenario())
        store.put(result(1_000), scenario())
        store.put(result(1_000), scenario())
        assertEquals(listOf("r3", "r2"), store.list().map { it.path("id").asText() })
        store.put(result(10_000), scenario())
        assertEquals(listOf("r4"), store.list().map { it.path("id").asText() })
    }

    @Test
    fun `marks a result that a later one went on from`() {
        val store = ResultStore()
        store.put(result(), scenario("a"))
        store.put(result(), scenario("a", "b"))
        store.put(result(), scenario("c"))
        store.put(result(), scenario("a", "b"))
        val superseded = store.list().associate { it.path("id").asText() to it.path("superseded").asBoolean() }
        assertEquals(mapOf("r4" to false, "r3" to false, "r2" to true, "r1" to true), superseded)
    }
}

class DiagramsTest {
    @Test
    fun `finds each workflow type's diagram and leaves the overlays out`() {
        val dir = Files.createTempDirectory("diagrams")
        try {
            fun svg(path: String, type: String?) = dir.resolve(path).also { it.parent.createDirectories() }.apply {
                writeText(
                    "<svg xmlns=\"http://www.w3.org/2000/svg\"><metadata>" +
                        (type?.let { "<atlas:diagram xmlns:atlas=\"urn:durable-atlas:svg-diagram:1\" workflowType=\"$it\"/>" } ?: "") +
                        "</metadata></svg>",
                )
            }
            svg("old/Shop.svg", "Shop").also { Files.setLastModifiedTime(it, FileTime.fromMillis(1_000)) }
            svg("new/Shop.svg", "Shop")
            svg("new/Shop.coverage.svg", "Shop")
            svg("new/executions/Shop.paid.svg", "Shop")
            svg("new/Packer.svg", "Packer")
            svg("new/Plain.svg", null)
            val diagrams = Diagrams.scan(dir)
            assertEquals(setOf("Shop", "Packer"), diagrams.types)
            assertTrue(diagrams.list().single { it.first == "Shop" }.second.endsWith("new/Shop.svg"))
            assertNull(diagrams.svg("Plain"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
