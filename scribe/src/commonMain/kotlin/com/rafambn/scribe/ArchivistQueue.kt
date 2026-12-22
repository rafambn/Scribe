package com.rafambn.scribe

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration.Companion.seconds

private const val BATCH_SIZE = 64
private val DROP_REPORT_INTERVAL = 1.seconds

/** Private buffer of one [archivist], delivered independently from its peers. */
@OptIn(ExperimentalAtomicApi::class)
internal class ArchivistQueue(
    private val archivist: Archivist,
    capacity: Int,
    overflow: BufferOverflow,
    private val scope: CoroutineScope,
    private val processingEnabled: StateFlow<Boolean>,
    private val reportError: (ScribeError) -> Unit,
) {
    private val dropped = AtomicInt(0)
    private val channel = if (overflow == BufferOverflow.DROP_LATEST) {
        Channel(capacity.coerceAtLeast(1))
    } else {
        Channel<Entry>(capacity, overflow) { countDropped() }
    }

    fun offer(entry: Entry) {
        val result = channel.trySend(entry)
        if (result.isFailure && !result.isClosed) countDropped()
    }

    suspend fun deliver() {
        val batch = ArrayList<Entry>(BATCH_SIZE)
        for (first in channel) {
            batch += first
            while (batch.size < BATCH_SIZE) {
                batch += channel.tryReceive().getOrNull() ?: break
            }
            batch.forEach { entry ->
                processingEnabled.first { it }
                write(entry)
            }
            batch.clear()
            yield()
        }
    }

    fun close() {
        channel.close()
    }

    fun reportDropped() {
        val count = dropped.exchange(0)
        if (count > 0) reportError(ScribeError.EntriesDropped(archivist, count))
    }

    private fun countDropped() {
        if (dropped.fetchAndIncrement() == 0) {
            scope.launch {
                delay(DROP_REPORT_INTERVAL)
                reportDropped()
            }
        }
    }

    private suspend fun write(entry: Entry) {
        val failure = try {
            coroutineScope { runCatching { archivist.write(entry) }.exceptionOrNull() }
        } catch (e: Throwable) {
            e
        } ?: return
        if (failure is CancellationException) currentCoroutineContext().ensureActive()
        reportError(ScribeError.ArchiveFailed(archivist, entry, failure))
    }
}
