package dev.oai.client.models

import kotlinx.serialization.json.*

/** A lossless JSON view. Fields absent from the current schema are kept in [json]. */
interface ApiValue {
    val json: JsonElement
}

abstract class ApiModel(final override val json: JsonObject) : ApiValue {
    /** Typed accessors return null for either case. Use these to distinguish the two. */
    fun has(field: String): Boolean = field in json
    fun isNull(field: String): Boolean = json[field] == JsonNull

    protected fun value(field: String): JsonElement? = json[field]?.takeUnless { it == JsonNull }

    final override fun equals(other: Any?): Boolean =
        other is ApiModel && javaClass == other.javaClass && json == other.json

    final override fun hashCode(): Int = 31 * javaClass.hashCode() + json.hashCode()
}

/** A union that can include primitive values and arrays. */
abstract class UnionValue(final override val json: JsonElement) : ApiValue {
    final override fun equals(other: Any?): Boolean =
        other is UnionValue && javaClass == other.javaClass && json == other.json

    final override fun hashCode(): Int = 31 * javaClass.hashCode() + json.hashCode()
}

internal fun encodeValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is ApiValue -> value.json
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map(::encodeValue))
    else -> error("Unsupported JSON value ${value.javaClass.name}")
}

internal fun fields(extra: JsonObject?, vararg entries: Pair<String, Any?>): JsonObject =
    buildJsonObject {
        extra?.forEach { (key, value) -> put(key, value) }
        for ((key, value) in entries) if (value != null) put(key, encodeValue(value))
    }
