package io.github.iw.durableatlas.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.NullNode
import com.google.protobuf.ByteString
import io.temporal.api.common.v1.Payload
import io.temporal.api.common.v1.Payloads
import io.temporal.common.converter.EncodedValues
import io.temporal.common.converter.RawValue
import java.util.Base64

/**
 * Values cross between a scenario and the workflow as JSON payloads, the way the default data
 * converter writes them. The workflow decodes them into its own types with its own converter, so
 * the simulator never needs to know those types.
 */
object Payloads {
    val json: ObjectMapper = ObjectMapper()

    private const val ENCODING = "encoding"
    private const val JSON_PLAIN = "json/plain"
    private const val BINARY_NULL = "binary/null"

    /** A payload that the default converter would have written for [value]. */
    fun payload(value: JsonNode?): Payload {
        if (value == null || value.isNull) {
            return Payload.newBuilder().putMetadata(ENCODING, ByteString.copyFromUtf8(BINARY_NULL)).build()
        }
        return Payload.newBuilder()
            .putMetadata(ENCODING, ByteString.copyFromUtf8(JSON_PLAIN))
            .setData(ByteString.copyFrom(json.writeValueAsBytes(value)))
            .build()
    }

    /** A value that every data converter passes through as it is. */
    fun raw(value: JsonNode?): RawValue = RawValue(payload(value))

    /** What a payload says, as JSON: the value itself where it is JSON, else its encoding and bytes. */
    fun json(payload: Payload): JsonNode {
        val encoding = payload.metadataMap[ENCODING]?.toStringUtf8()
        return when (encoding) {
            BINARY_NULL -> NullNode.instance
            JSON_PLAIN, "json/protobuf" -> json.readTree(payload.data.toByteArray())
            else -> JsonNodeFactory.instance.objectNode()
                .put("encoding", encoding ?: "")
                .put("base64", Base64.getEncoder().encodeToString(payload.data.toByteArray()))
        }
    }

    fun json(payloads: Payloads?): List<JsonNode> = payloads?.payloadsList.orEmpty().map(::json)

    /** The arguments of a call to the user's code, as [converter] writes them. */
    fun json(values: Array<out Any?>, converter: io.temporal.common.converter.DataConverter): List<JsonNode> =
        values.map { value -> if (value is RawValue) json(value.payload) else json(converter.toPayload(value).get()) }

    /** The fields of a JSON object, in order; nothing for any other value. */
    fun entries(node: JsonNode): List<Pair<String, JsonNode>> =
        if (!node.isObject) emptyList() else node.fieldNames().asSequence().map { it to node.get(it) }.toList()

    /** The arguments of a dynamic call, without converting them to any type. */
    fun json(values: EncodedValues): List<JsonNode> =
        (0 until values.size).map { json(values.get(it, RawValue::class.java).payload) }
}
