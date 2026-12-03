package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import java.time.Instant
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

enum class Size { SMALL, LARGE }

data class Crate(
    val label: String = "",
    val size: Size = Size.SMALL,
    val grams: Int = 0,
    val note: String? = null,
    val tags: List<String> = emptyList(),
    val stock: Map<String, Long> = emptyMap(),
    val packedAt: Instant? = null,
    val inner: Crate? = null,
    @get:JsonProperty("sealed_by") val sealedBy: Optional<String> = Optional.empty(),
)

class SkeletonsTest {
    private val skeletons = Skeletons(JacksonJsonPayloadConverter.newDefaultObjectMapper())

    private fun JsonNode.property(name: String) = path("properties").first { it.path("name").asText() == name }

    @Test
    fun `describes an object property by property, as the mapper names them`() {
        val crate = skeletons.of(Crate::class.java)
        assertEquals("object", crate.path("kind").asText())
        assertEquals(
            listOf("grams", "inner", "label", "note", "packedAt", "sealed_by", "size", "stock", "tags"),
            crate.path("properties").map { it.path("name").asText() }.sorted(),
        )
        assertEquals(listOf("SMALL", "LARGE"), crate.property("size").path("values").map { it.asText() })
        assertEquals("integer", crate.property("grams").path("kind").asText())
        assertFalse(crate.property("grams").path("nullable").asBoolean(true))
        assertTrue(crate.property("note").path("nullable").asBoolean())
        assertEquals("string", crate.property("tags").path("items").path("kind").asText())
        assertEquals("integer", crate.property("stock").path("values").path("kind").asText())
        assertEquals("date-time", crate.property("packedAt").path("format").asText())
        assertTrue(crate.property("inner").path("recursive").asBoolean())
        assertTrue(crate.property("sealed_by").path("nullable").asBoolean())
        assertEquals("SMALL", crate.path("example").path("size").asText())
        assertEquals(0, crate.path("example").path("grams").asInt(-1))
    }

    @Test
    fun `describes plain values, and nothing for void`() {
        assertEquals("none", skeletons.of(Void.TYPE).path("kind").asText())
        assertEquals("integer", skeletons.of(java.lang.Long.TYPE).path("kind").asText())
        assertEquals("number", skeletons.of(Double::class.javaObjectType).path("kind").asText())
        assertEquals("boolean", skeletons.of(Boolean::class.javaObjectType).path("kind").asText())
        assertEquals("string", skeletons.of(String::class.java).path("kind").asText())
        assertEquals("", skeletons.of(String::class.java).path("example").asText("x"))
        assertEquals("any", skeletons.of(Any::class.java).path("kind").asText())
        val list = skeletons.of(Shop::class.java.methods.first { it.name == "buy" }.genericReturnType)
        assertEquals("Receipt", list.path("type").asText().substringAfterLast('.'))
    }

    @Test
    fun `reads the user's mapper out of their data converter`() {
        val mapper = JacksonJsonPayloadConverter.newDefaultObjectMapper()
        val converter = DefaultDataConverter.newDefaultInstance().withPayloadConverterOverrides(JacksonJsonPayloadConverter(mapper))
        val (found, own) = Skeletons.mapperOf(converter)
        assertTrue(own)
        assertSame(mapper, found)
    }
}
