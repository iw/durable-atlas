package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import java.lang.reflect.Modifier
import java.lang.reflect.Type
import java.math.BigInteger
import java.time.temporal.Temporal
import java.time.temporal.TemporalAmount
import java.util.Optional
import java.util.UUID
import kotlin.reflect.KProperty

/**
 * Describes the JSON a value of a Java type is read from, so that a page can offer a form for it:
 * property names, kinds, the values of enums, and what can be told of nullability and defaults. It
 * looks at the user's classes through the ObjectMapper of their data converter, so names follow
 * the same annotations and naming strategy as the payloads.
 *
 * Each description is an object with a `kind`: `none` (no value: `void`, `Unit`), `boolean`,
 * `integer`, `number`, `string` (with a `format` for times and ids), `enum` (`values`), `array`
 * (`items`), `map` (`values`), `object` (`properties`, each a description with its `name`) or `any`
 * (anything JSON). `type` names the Java type. A property says `nullable: true` where null is
 * known to be allowed (a default of null, an `Optional`, a `@Nullable` the JVM can see, or Kotlin's
 * own types where kotlin-reflect is on the classpath) and `false` where it is known not to be; its
 * `default` is the value a new object has. The description at the top has an `example`.
 */
class Skeletons(private val mapper: ObjectMapper) {
    fun of(type: Type): ObjectNode {
        val javaType = mapper.typeFactory.constructType(type)
        val node = describe(javaType, ArrayDeque(), 0)
        node.set<JsonNode>("example", example(node, javaType))
        return node
    }

    private fun describe(type: JavaType, path: ArrayDeque<Class<*>>, depth: Int): ObjectNode {
        val raw = type.rawClass
        val node = obj().put("type", name(type))
        return when {
            raw == Void.TYPE || raw == Void::class.java || raw.name == "kotlin.Unit" -> node.put("kind", "none")
            raw == java.lang.Boolean.TYPE || raw == Boolean::class.javaObjectType -> node.put("kind", "boolean")
            raw.isPrimitive && raw != java.lang.Character.TYPE ->
                node.put("kind", if (raw == java.lang.Float.TYPE || raw == java.lang.Double.TYPE) "number" else "integer")
            raw in INTEGERS -> node.put("kind", "integer")
            Number::class.java.isAssignableFrom(raw) -> node.put("kind", "number")
            raw.isEnum -> node.put("kind", "enum").also { e ->
                e.putArray("values").also { values -> raw.enumConstants.forEach { values.add(mapper.valueToTree<JsonNode>(it).asText()) } }
            }
            stringLike(raw) -> node.put("kind", "string").also { s -> format(raw)?.let { s.put("format", it) } }
            raw == ByteArray::class.java -> node.put("kind", "string").put("format", "base64")
            raw == Optional::class.java -> describe(type.containedTypeOrUnknown(0), path, depth).put("nullable", true)
            type.isArrayType || type.isCollectionLikeType ->
                node.put("kind", "array").also { it.set<JsonNode>("items", describe(type.contentType, path, depth + 1)) }
            type.isMapLikeType -> node.put("kind", "map").also { it.set<JsonNode>("values", describe(type.contentType, path, depth + 1)) }
            raw == Any::class.java || JsonNode::class.java.isAssignableFrom(raw) || raw.name.startsWith("java.") -> node.put("kind", "any")
            raw in path -> node.put("kind", "object").put("recursive", true)
            depth > MAX_DEPTH -> node.put("kind", "any")
            else -> bean(type, node, path, depth)
        }
    }

    private fun bean(type: JavaType, node: ObjectNode, path: ArrayDeque<Class<*>>, depth: Int): ObjectNode {
        val raw = type.rawClass
        val properties = runCatching { mapper.serializationConfig.introspect(type).findProperties() }.getOrDefault(emptyList())
            .filter { it.couldSerialize() }
        if (properties.isEmpty()) return node.put("kind", if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) "any" else "object")
        val defaults = defaults(raw)
        val kotlinNullable = kotlinNullability(raw)
        node.put("kind", "object")
        val list = node.putArray("properties")
        path.addLast(raw)
        try {
            for (property in properties) {
                val described = describe(property.primaryType, path, depth + 1)
                val entry = obj().put("name", property.name)
                entry.setAll<JsonNode>(described)
                val default = defaults?.get(property.name)
                val nullable = when {
                    described.path("nullable").asBoolean(false) -> true
                    property.primaryType.isPrimitive -> false
                    default is NullNode -> true
                    else -> kotlinNullable[property.internalName] ?: annotatedNullable(property)
                }
                nullable?.let { entry.put("nullable", it) }
                default?.let { entry.set<JsonNode>("default", it) }
                list.add(entry)
            }
        } finally {
            path.removeLast()
        }
        return node
    }

    /** The JSON of a new object of [type], where it has a constructor without arguments. */
    private fun defaults(type: Class<*>): ObjectNode? = runCatching {
        if (type.isInterface || Modifier.isAbstract(type.modifiers)) return null
        val constructor = type.getDeclaredConstructor().also { it.isAccessible = true }
        mapper.valueToTree<JsonNode>(constructor.newInstance()) as? ObjectNode
    }.getOrNull()

    /**
     * Kotlin's nullability of the properties of [type], by name. Only kotlin-reflect can read it; without
     * that library on the classpath the standard library refuses, and nothing is known.
     */
    @Suppress("NO_REFLECTION_IN_CLASS_PATH")
    private fun kotlinNullability(type: Class<*>): Map<String, Boolean> =
        if (!type.isAnnotationPresent(Metadata::class.java)) emptyMap()
        else try {
            type.kotlin.members.filterIsInstance<KProperty<*>>().associate { it.name to it.returnType.isMarkedNullable }
        } catch (_: Throwable) {
            emptyMap()
        }

    private fun annotatedNullable(property: com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition): Boolean? {
        val names = listOfNotNull(property.getter, property.field, property.setter)
            .flatMap { member -> member.annotated.annotations.map { it.annotationClass.simpleName } }
        return when {
            names.any { it == "Nullable" || it == "CheckForNull" } -> true
            names.any { it == "NonNull" || it == "Nonnull" || it == "NotNull" } -> false
            else -> null
        }
    }

    /** A value that fits [node]: what a new object holds where there is one, else the plainest value of each kind. */
    private fun example(node: JsonNode, type: JavaType?): JsonNode {
        if (type != null && node.path("kind").asText() == "object") defaults(type.rawClass)?.let { return it }
        return when (node.path("kind").asText()) {
            "boolean" -> JsonNodeFactory.instance.booleanNode(false)
            "integer", "number" -> JsonNodeFactory.instance.numberNode(0)
            "string" -> JsonNodeFactory.instance.textNode("")
            "enum" -> node.path("values").firstOrNull() ?: NullNode.instance
            "array" -> JsonNodeFactory.instance.arrayNode()
            "map" -> JsonNodeFactory.instance.objectNode()
            "object" -> obj().also { o ->
                if (!node.path("recursive").asBoolean()) {
                    node.path("properties").forEach { p -> o.set<JsonNode>(p.path("name").asText(), p.get("default") ?: example(p, null)) }
                }
            }
            else -> NullNode.instance
        }
    }

    private fun stringLike(raw: Class<*>) =
        CharSequence::class.java.isAssignableFrom(raw) || raw == Char::class.javaObjectType || raw == java.lang.Character.TYPE ||
            raw == UUID::class.java || raw == java.net.URI::class.java || raw == java.net.URL::class.java ||
            Temporal::class.java.isAssignableFrom(raw) || TemporalAmount::class.java.isAssignableFrom(raw) ||
            raw == java.util.Date::class.java || raw == java.time.ZoneId::class.java || raw == java.util.Currency::class.java ||
            raw == java.util.Locale::class.java

    private fun format(raw: Class<*>): String? = when {
        raw == java.time.LocalDate::class.java -> "date"
        raw == java.time.LocalTime::class.java || raw == java.time.OffsetTime::class.java -> "time"
        raw == java.time.Duration::class.java -> "duration"
        raw == java.time.Period::class.java -> "period"
        Temporal::class.java.isAssignableFrom(raw) || raw == java.util.Date::class.java -> "date-time"
        raw == UUID::class.java -> "uuid"
        raw == java.net.URI::class.java || raw == java.net.URL::class.java -> "uri"
        else -> null
    }

    private fun name(type: JavaType): String = if (type.rawClass.name == "kotlin.Unit") "kotlin.Unit" else type.toCanonical()

    private fun obj() = JsonNodeFactory.instance.objectNode()

    companion object {
        private const val MAX_DEPTH = 12

        private val INTEGERS = setOf(
            Byte::class.javaObjectType, Short::class.javaObjectType, Int::class.javaObjectType, Long::class.javaObjectType,
            BigInteger::class.java, java.util.concurrent.atomic.AtomicInteger::class.java, java.util.concurrent.atomic.AtomicLong::class.java,
        )

        /**
         * The ObjectMapper of the Jackson converter inside [converter], which is what decodes the answers.
         * The SDK keeps both private, so they are read by reflection; any other converter gets the SDK's
         * default mapper.
         */
        fun mapperOf(converter: DataConverter): Pair<ObjectMapper, Boolean> {
            val found = runCatching {
                val converters = generateSequence<Class<*>>(converter.javaClass) { it.superclass }
                    .mapNotNull { type -> type.declaredFields.firstOrNull { it.name == "converters" } }
                    .first().also { it.isAccessible = true }.get(converter) as List<*>
                val jackson = converters.filterIsInstance<JacksonJsonPayloadConverter>().first()
                JacksonJsonPayloadConverter::class.java.getDeclaredField("mapper").also { it.isAccessible = true }.get(jackson) as ObjectMapper
            }.getOrNull()
            return if (found != null) found to true else JacksonJsonPayloadConverter.newDefaultObjectMapper() to false
        }
    }
}
