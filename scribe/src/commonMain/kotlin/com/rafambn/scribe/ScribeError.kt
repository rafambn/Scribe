package com.rafambn.scribe

import kotlin.time.Duration

/** Internal failure reported to [Scribe]'s `onError`. Printing [ArchiveFailed] omits the entry and the exception message. */
sealed interface ScribeError {
    class SerializationFailed(
        val scrollId: String?,
        val field: String,
        val message: String,
    ) : ScribeError {
        override fun toString(): String {
            val scroll = scrollId?.let { " of scroll $it" }.orEmpty()
            return "Scribe could not serialize field \"$field\"$scroll: $message"
        }
    }

    class ArchiveFailed(
        val archivist: Archivist,
        val entry: Entry,
        val cause: Throwable,
    ) : ScribeError {
        override fun toString(): String {
            val name = archivist::class.simpleName?.let { " $it" }.orEmpty()
            return "Scribe archivist$name failed to write an entry: ${cause::class.simpleName ?: "Throwable"}"
        }
    }

    class EntriesDropped(
        val archivist: Archivist,
        val count: Int,
    ) : ScribeError {
        override fun toString(): String {
            val name = archivist::class.simpleName?.let { " $it" }.orEmpty()
            return "Scribe archivist$name lost entries because its buffer was full: $count"
        }
    }

    class ShutdownTimeout(
        val timeout: Duration,
    ) : ScribeError {
        override fun toString() =
            "Scribe timed out after $timeout during JVM shutdown. Some logs may still be pending."
    }
}
