package com.rafambn.scribe

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ScribeErrorTest {
    private val marker = JsonPrimitive("!SERIALIZATION_ERROR")
    private val errors = mutableListOf<ScribeError>()

    @Test
    fun invalid_fields_are_marked_and_reported_without_losing_the_event() = runSuspend {
        val shelf = RecordingShelf()
        val scribe = scribeWithScrollShelves(shelf, onError = { errors += it })
        val scroll = scribe.newScroll("order-42")
        val unsupported: Any = "sensitive value"

        scroll["amount"] = Double.NaN
        scroll["metadata"] = unsupported
        scroll["attempt"] = 2
        scroll.seal(scribe)
        scribe.retire()

        val event = shelf.events.single()
        assertEquals(marker, event["amount"])
        assertEquals(marker, event["metadata"])
        assertEquals(JsonPrimitive(2), event["attempt"])
        val failures = errors.map { assertIs<ScribeError.SerializationFailed>(it) }
        assertEquals(listOf("amount", "metadata"), failures.map { it.field })
        assertTrue(failures.all { it.scrollId == "order-42" })
        assertTrue(failures.first().message.contains("NaN"))
        assertEquals(setOf("scroll_id", "amount", "metadata", "attempt"), event.keys)
    }

    @Test
    fun errors_reach_the_scribe_that_delivers_the_entry() = runSuspend {
        val failure = IllegalStateException("sensitive exception")
        val failing = Archivist { throw failure }
        val shelf = RecordingShelf()
        val sourceErrors = mutableListOf<ScribeError>()
        val source = scribeWithScrollShelves(RecordingShelf(), onError = { sourceErrors += it })
        val scribe = scribeWithScrollShelves(failing, shelf, onError = { errors += it })
        val scroll = source.newScroll()
        scroll["data"] = "sensitive value"
        scroll["amount"] = Double.NaN
        val entry = scroll.seal(scribe)
        source.retire()
        scribe.retire()

        assertTrue(sourceErrors.isEmpty())
        assertSame(entry, shelf.events.single())
        assertEquals(2, errors.size)
        assertIs<ScribeError.SerializationFailed>(errors.first())
        val error = assertIs<ScribeError.ArchiveFailed>(errors.last())
        assertSame(failing, error.archivist)
        assertSame(entry, error.entry)
        assertSame(failure, error.cause)
        assertFalse(error.toString().contains("sensitive"))
    }

    @Test
    fun a_failing_error_handler_does_not_stop_logging() = runSuspend {
        val shelf = RecordingShelf()
        val scribe = scribeWithScrollShelves(
            Archivist { error("write failed") },
            shelf,
            onError = {
                errors += it
                error("handler failed")
            },
        )

        val scroll = scribe.newScroll("first")
        scroll["amount"] = Double.NaN
        val first = scroll.seal(scribe)
        val second = scribe.newScroll("second").seal(scribe)
        scribe.retire()

        assertEquals(listOf(first, second), shelf.events)
        assertEquals(3, errors.size)
    }

    @Test
    fun errors_that_are_not_exceptions_do_not_reach_the_caller() {
        val broken: List<Int> = object : AbstractList<Int>() {
            override val size = 1
            override fun get(index: Int): Int = throw AssertionError("broken")
        }
        val scroll: Scroll = mutableMapOf()
        scroll["items"] = broken
        assertEquals(marker, scroll["items"])
    }

    @Test
    fun fields_are_marked_without_a_handler() {
        val silent = object : Scribe() {
            override val onError = null
        }
        val scroll: Scroll = mutableMapOf()
        scroll["amount"] = Double.NaN
        assertEquals(mapOf("amount" to marker), scroll.seal(silent))
    }

    @Test
    fun cancellation_while_encoding_a_field_is_propagated_instead_of_reported() = runSuspend {
        val scribe = scribeWithScrollShelves(RecordingShelf(), onError = { errors += it })
        val cancelled: List<Int> = object : AbstractList<Int>() {
            override val size = 1
            override fun get(index: Int): Int = throw CancellationException("cancelled")
        }

        val scroll = scribe.newScroll()
        assertFailsWith<CancellationException> { scroll["amount"] = cancelled }
        scroll.seal(scribe)
        scribe.retire()

        assertTrue(errors.isEmpty())
    }

    @Test
    fun an_archivist_that_times_out_is_reported() = runSuspend {
        val scribe = scribeWithScrollShelves(
            Archivist { withTimeout(1.milliseconds) { awaitCancellation() } },
            onError = { errors += it },
        )

        val entries = List(2) { scribe.newScroll().seal(scribe) }
        scribe.retire()

        val failures = errors.map { assertIs<ScribeError.ArchiveFailed>(it) }
        assertEquals(entries, failures.map { it.entry })
        assertTrue(failures.all { it.cause is TimeoutCancellationException })
    }

    @Test
    fun an_archivist_that_cancels_its_own_coroutine_keeps_receiving_entries() = runSuspend {
        val written = mutableListOf<Entry>()
        val scribe = scribeWithScrollShelves(
            Archivist { entry ->
                if (entry["scroll_id"] == JsonPrimitive("0")) {
                    currentCoroutineContext().cancel()
                    awaitCancellation()
                }
                written += entry
            },
            onError = { errors += it },
        )

        val entries = List(3) { scribe.newScroll(id = "$it").seal(scribe) }
        scribe.retire()

        assertEquals(entries.drop(1), written)
        assertSame(entries.first(), assertIs<ScribeError.ArchiveFailed>(errors.single()).entry)
    }

    @Test
    fun replaced_fields_and_misuse_of_the_reserved_field_are_not_reported() = runSuspend {
        val scribe = scribeWithScrollShelves(RecordingShelf(), onError = { errors += it })
        val source: Scroll = mutableMapOf()
        source["total"] = Double.NaN
        val replaced: Scroll = mutableMapOf("total" to JsonPrimitive(10))
        replaced.extend(source)
        replaced["amount"] = Double.NaN
        replaced["amount"] = 1
        val misused: Scroll = mutableMapOf(SERIALIZATION_ERRORS_KEY to JsonObject(mapOf("a" to JsonObject(emptyMap()))))

        assertEquals(mapOf("total" to JsonPrimitive(10), "amount" to JsonPrimitive(1)), replaced.seal(scribe))
        assertTrue(misused.seal(scribe).isEmpty())
        scribe.retire()

        assertTrue(errors.isEmpty())
    }

    @Test
    fun errors_from_combined_scrolls_are_reported_and_removed_from_the_entry() = runSuspend {
        val scribe = scribeWithScrollShelves(RecordingShelf(), onError = { errors += it })
        val shared: Scroll = mutableMapOf()
        shared["total"] = Double.NaN
        val nested: Scroll = mutableMapOf()
        nested["amount"] = Double.NaN
        val scroll = scribe.newScroll().extend(shared)
        scroll["price"] = Double.NaN

        val entry = scroll.append("payment", nested).seal(scribe)
        scribe.retire()

        assertEquals(setOf("scroll_id", "price", "total", "payment"), entry.keys)
        assertEquals(JsonObject(mapOf("amount" to marker)), entry["payment"])
        assertEquals(
            listOf("total", "price", "payment.amount"),
            errors.map { assertIs<ScribeError.SerializationFailed>(it).field },
        )
    }

    @Test
    fun entries_lost_to_a_full_buffer_are_counted_for_every_policy() = runSuspend {
        BufferOverflow.entries.forEach { policy ->
            errors.clear()
            val shelf = RecordingShelf()
            val scribe = scribeWithScrollShelves(
                shelf,
                bufferCapacity = 2,
                bufferOverflow = policy,
                startProcessing = false,
                onError = { errors += it },
            )
            val entries = List(5) { scribe.newScroll("$it").seal(scribe) }
            scribe.retire()

            val kept = if (policy == BufferOverflow.DROP_OLDEST) entries.takeLast(2) else entries.take(2)
            assertEquals(kept, shelf.events, "$policy")
            val error = assertIs<ScribeError.EntriesDropped>(errors.single())
            assertSame(shelf, error.archivist)
            assertEquals(3, error.count, "$policy")
        }
    }

    @Test
    fun lost_entries_are_reported_in_groups_while_delivery_is_paused() = runSuspend {
        val reports = Channel<ScribeError>(Channel.UNLIMITED)
        val scribe = scribeWithScrollShelves(
            RecordingShelf(),
            bufferCapacity = 1,
            startProcessing = false,
            onError = { reports.trySend(it) },
        )

        repeat(4) { scribe.newScroll().seal(scribe) }
        assertEquals(3, assertIs<ScribeError.EntriesDropped>(reports.receive()).count)

        repeat(2) { scribe.newScroll().seal(scribe) }
        scribe.retire()
        assertEquals(2, assertIs<ScribeError.EntriesDropped>(reports.tryReceive().getOrNull()).count)
        assertTrue(reports.tryReceive().isFailure)
    }

    @Test
    fun printed_errors_omit_missing_names() {
        val serialization = ScribeError.SerializationFailed(null, "amount", "invalid")
        val archive = ScribeError.ArchiveFailed(Archivist { }, emptyMap(), IllegalStateException())
        val named = ScribeError.ArchiveFailed(RecordingShelf(), emptyMap(), IllegalStateException())

        assertEquals("Scribe could not serialize field \"amount\": invalid", serialization.toString())
        assertFalse(archive.toString().contains("null"))
        assertEquals(
            "Scribe archivist RecordingShelf failed to write an entry: IllegalStateException",
            named.toString(),
        )
        assertEquals(
            "Scribe archivist RecordingShelf lost entries because its buffer was full: 3",
            ScribeError.EntriesDropped(RecordingShelf(), 3).toString(),
        )
    }
}
