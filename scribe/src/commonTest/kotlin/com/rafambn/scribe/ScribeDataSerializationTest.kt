package com.rafambn.scribe

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class ScribeDataSerializationTest {
    @Test
    fun set_preserves_existing_json_element() {
        val scroll: Scroll = mutableMapOf()
        val metadata = JsonObject(mapOf("attempt" to JsonPrimitive(2)))

        scroll["metadata"] = metadata

        assertSame(metadata, scroll["metadata"])
    }

    @Test
    fun set_stores_serializable_object_value() {
        runSuspend {
            val shelf = RecordingShelf()
            val scribe = scribeWithScrollShelves(shelf)
            val scroll = scribe.newScroll()

            scroll["meta"] = GatewayMeta(retries = 2)
            scroll.seal(scribe)
            shelf.awaitEvents(1)
            scribe.retire()

            val event = shelf.events.single()
            assertEquals(JsonObject(mapOf("retries" to JsonPrimitive(2))), event["meta"])
        }
    }

    @Test
    fun set_stores_json_safe_values() {
        runSuspend {
            val shelf = RecordingShelf()
            val scribe = scribeWithScrollShelves(shelf)
            val scroll = scribe.newScroll()

            scroll["message"] = "accepted"
            scroll["attempt"] = 3
            scroll["retry"] = false
            scroll["meta"] = GatewayMeta(retries = 2)
            scroll.seal(scribe)
            shelf.awaitEvents(1)
            scribe.retire()

            val event = shelf.events.single()
            assertEquals(JsonPrimitive("accepted"), event["message"])
            assertEquals(JsonPrimitive(3), event["attempt"])
            assertEquals(JsonPrimitive(false), event["retry"])
        }
    }

    @Test
    fun map_can_store_serializable_json_value() {
        runSuspend {
            val scribe = scribeWithScrollShelves(RecordingShelf())
            val scroll = scribe.newScroll()

            scroll["meta"] = GatewayMeta(retries = 2)
            assertEquals(JsonObject(mapOf("retries" to JsonPrimitive(2))), scroll["meta"])
        }
    }

    @Test
    fun map_accepts_numeric_values() {
        runSuspend {
            val scribe = scribeWithScrollShelves(RecordingShelf())
            val scroll = scribe.newScroll()

            scroll["latency_ms"] = 123
            assertEquals(JsonPrimitive(123), scroll["latency_ms"])
        }
    }

    @Test
    fun map_accepts_collections_and_null_values() {
        runSuspend {
            val scribe = scribeWithScrollShelves(RecordingShelf())
            val scroll = scribe.newScroll()

            scroll["gateways"] = listOf("stripe", "adyen")
            scroll["metadata"] = mapOf("attempt" to 2)
            scroll["missing"] = null

            assertEquals(
                JsonArray(listOf(JsonPrimitive("stripe"), JsonPrimitive("adyen"))),
                scroll["gateways"],
            )
            assertEquals(JsonObject(mapOf("attempt" to JsonPrimitive(2))), scroll["metadata"])
            assertEquals(JsonNull, scroll["missing"])
        }
    }

    @Test
    fun scroll_read_and_erase_work() {
        runSuspend {
            val shelf = RecordingShelf()
            val scribe = scribeWithScrollShelves(shelf)
            val scroll = scribe.newScroll()

            scroll["key"] = JsonPrimitive("value")
            assertEquals(JsonPrimitive("value"), scroll["key"])
            val removed = scroll.remove("key")
            assertEquals(JsonPrimitive("value"), removed)
            assertNull(scroll["key"])
            scribe.retire()
        }
    }

    @Test
    fun erase_after_seal_does_not_mutate_sealed_event_snapshot() {
        runSuspend {
            val shelf = RecordingShelf()
            val scribe = scribeWithScrollShelves(shelf)
            val scroll = scribe.newScroll()

            scroll["key"] = JsonPrimitive("value")
            scroll.seal(scribe)
            assertEquals(JsonPrimitive("value"), scroll.remove("key"))
            shelf.awaitEvents(1)
            scribe.retire()

            val event = shelf.events.single()
            assertEquals(JsonPrimitive("value"), event["key"])
        }
    }

    @Test
    fun extend_copies_only_missing_values_into_target_scroll() {
        runSuspend {
            val scribe = scribeWithScrollShelves(RecordingShelf())
            val target = scribe.newScroll(id = "target")
            val source = scribe.newScroll(id = "source")

            target["gateway"] = JsonPrimitive("adyen")
            source["gateway"] = JsonPrimitive("stripe")
            source["attempt"] = JsonPrimitive(2)
            target.extend(source)

            assertEquals(JsonPrimitive("adyen"), target["gateway"])
            assertEquals(JsonPrimitive(2), target["attempt"])
            assertEquals(JsonPrimitive("target"), target["scroll_id"])
        }
    }

    @Test
    fun append_adds_scroll_as_nested_json_object() {
        runSuspend {
            val scribe = scribeWithScrollShelves(RecordingShelf())
            val target = scribe.newScroll(id = "target")
            val source = scribe.newScroll(id = "child")

            source["gateway"] = JsonPrimitive("stripe")
            source["attempt"] = JsonPrimitive(2)
            target.append("payment", source)

            val nested = target["payment"] as? JsonObject
            assertEquals(JsonPrimitive("child"), nested?.get("scroll_id"))
            assertEquals(JsonPrimitive("stripe"), nested?.get("gateway"))
            assertEquals(JsonPrimitive(2), nested?.get("attempt"))
            assertEquals(JsonPrimitive("target"), target["scroll_id"])
        }
    }
}
