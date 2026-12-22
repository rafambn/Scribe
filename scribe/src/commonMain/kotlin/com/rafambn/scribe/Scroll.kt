package com.rafambn.scribe

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.uuid.Uuid

typealias Scroll = MutableMap<String, JsonElement>

internal const val SERIALIZATION_ERRORS_KEY = "__scribe_serialization_errors"
internal val SERIALIZATION_ERROR = JsonPrimitive("!SERIALIZATION_ERROR")

/**
 * Encodes [value] as JSON before storing it in this scroll.
 *
 * If encoding fails, stores `"!SERIALIZATION_ERROR"` in the field and keeps the error message in a reserved
 * field. [seal] removes the reserved field and reports its messages to the receiving [Scribe].
 */
inline operator fun <reified T> Scroll.set(key: String, value: T) {
    try {
        put(key, if (value is JsonElement) value else Json.encodeToJsonElement(value))
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        serializationFailed(key, error)
    }
}

@PublishedApi
internal fun Scroll.serializationFailed(key: String, cause: Throwable) {
    put(key, SERIALIZATION_ERROR)
    addSerializationErrors(mapOf(key to JsonPrimitive(cause.message ?: cause.toString())))
}

private val Scroll.serializationErrors: Map<String, JsonElement>
    get() = this[SERIALIZATION_ERRORS_KEY] as? JsonObject ?: emptyMap()

private fun Scroll.addSerializationErrors(errors: Map<String, JsonElement>) {
    if (errors.isNotEmpty()) put(SERIALIZATION_ERRORS_KEY, JsonObject(serializationErrors + errors))
}

/** Immutable structured log emitted when a [Scroll] is sealed. */
typealias Entry = Map<String, JsonElement>

val Scroll.id: String
    get() = this["scroll_id"]?.let { (it as? JsonPrimitive)?.content } ?: error("Invalid scroll id metadata.")

internal fun newScrollId(): String = Uuid.random().toString()

fun Scroll.seal(scribe: Scribe): Entry {
    scribe.applyFooter(this)
    scribe.reportSerializationErrors(this)
    val result: Entry = toMap()
    scribe.enqueue(result)
    return result
}

/**
 * Copies only missing keys and values from [scroll] into this scroll.
 */
fun Scroll.extend(scroll: Scroll): Scroll {
    scroll.forEach { (key, value) ->
        if (!containsKey(key)) {
            this[key] = value
        }
    }
    return this
}

/**
 * Appends [scroll] into this scroll as a nested JSON element using [key].
 */
fun Scroll.append(key: String, scroll: Scroll): Scroll {
    this[key] = JsonObject(scroll - SERIALIZATION_ERRORS_KEY)
    addSerializationErrors(scroll.serializationErrors.mapKeys { "$key.${it.key}" })
    return this
}
