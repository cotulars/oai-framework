package dev.oai.client

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.json.*

/**
 * Produce an OpenAI strict JSON schema for a serializable record. Every key is required;
 * nullable values are represented by an explicit null. For custom serializers, recursive
 * or polymorphic types, supply your own schema.
 */
fun strictSchema(serializer: KSerializer<*>): JsonObject {
    val root = serializer.descriptor
    require(!root.isNullable && root.kind in setOf(StructureKind.CLASS, StructureKind.OBJECT)) {
        "Expected a non-null record at the schema root"
    }
    return schema(root, emptyList())
}

@OptIn(ExperimentalSerializationApi::class)
private fun schema(d: SerialDescriptor, parents: List<SerialDescriptor>): JsonObject {
    require(parents.size < 64 && parents.none { it === d }) { "Recursive types need an explicit schema" }
    fun child(index: Int) = schema(d.getElementDescriptor(index), parents + d)
    val fields = 0 until d.elementsCount
    fun type(name: String) = buildJsonObject { put("type", name) }
    val value = if (d.isInline) child(0) else when (d.kind) {
        PrimitiveKind.BOOLEAN -> type("boolean")
        PrimitiveKind.CHAR, PrimitiveKind.STRING -> type("string")
        PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")
        PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> type("integer")
        SerialKind.ENUM -> buildJsonObject {
            put("type", "string")
            putJsonArray("enum") { fields.forEach { add(d.getElementName(it)) } }
        }
        StructureKind.LIST -> buildJsonObject {
            put("type", "array")
            put("items", child(0))
        }
        StructureKind.CLASS, StructureKind.OBJECT -> buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") { fields.forEach { put(d.getElementName(it), child(it)) } }
            putJsonArray("required") { fields.forEach { add(d.getElementName(it)) } }
        }
        else -> throw IllegalArgumentException("Supply an explicit schema for ${d.serialName}")
    }
    return if (d.isNullable) buildJsonObject {
        putJsonArray("anyOf") { add(value); add(type("null")) }
    } else value
}

data class ParsedOutput<T, R>(val value: T, val response: R)
class OutputRefusedException(val refusal: String) : OpenAIException("Model declined to produce structured output")
class IncompleteOutputException(val reason: String) : OpenAIException("Incomplete model output")

internal fun strictFormat(name: String, schema: JsonObject) = buildJsonObject {
    put("name", name)
    put("strict", true)
    put("schema", schema)
}
