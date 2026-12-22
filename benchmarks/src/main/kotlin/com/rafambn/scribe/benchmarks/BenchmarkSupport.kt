package com.rafambn.scribe.benchmarks

import com.rafambn.scribe.Archivist
import com.rafambn.scribe.Scribe
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.time.DurationUnit

internal const val ITERATIONS = 100_000
private const val WARMUPS = 2
private const val RUNS = 5

internal fun benchmarkScribe(archivist: Archivist, defaultBuffer: Boolean = false): Scribe = object : Scribe() {
    override val archivists = listOf(archivist)
    override val bufferCapacity = if (defaultBuffer) super.bufferCapacity else Channel.UNLIMITED
    override val bufferOverflow = if (defaultBuffer) super.bufferOverflow else BufferOverflow.SUSPEND
    override val onError = null
}.also { it.hire() }

internal suspend fun benchmark(
    name: String,
    iterations: Int = ITERATIONS,
    run: suspend () -> BenchmarkResult,
) {
    val samples = List(WARMUPS + RUNS) { run() }.drop(WARMUPS)
    val median = samples.sortedBy { it.duration }[RUNS / 2]
    val seconds = median.duration.toDouble(DurationUnit.SECONDS)
    println("$name ($WARMUPS warmups, median run by duration out of $RUNS)")
    println("  $iterations operations in ${median.duration}, ${(iterations / seconds).toLong()} ops/s")
    median.delivered?.let { delivered ->
        val rate = (delivered / seconds).toLong()
        println("  $delivered delivered, ${iterations - delivered} dropped, $rate delivered/s")
    }
    median.detail?.let { println("  $it") }
}
