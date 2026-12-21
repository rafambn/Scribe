package com.rafambn.scribe.benchmarks

import com.rafambn.scribe.Archivist
import com.rafambn.scribe.slf4j.ScribeBackend
import com.rafambn.scribe.slf4j.Slf4jScribe
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import org.slf4j.LoggerFactory
import org.slf4j.MarkerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.measureTime

@ScribeBackend
internal object BenchmarkBackend : Slf4jScribe() {
    private lateinit var pending: CountDownLatch
    override val bufferCapacity = Channel.UNLIMITED
    override val bufferOverflow = BufferOverflow.SUSPEND
    override val archivists = listOf(Archivist { pending.countDown() })

    inline fun measure(log: (Int) -> Unit): BenchmarkResult {
        pending = CountDownLatch(ITERATIONS)
        val duration = measureTime {
            repeat(ITERATIONS, log)
            check(pending.await(1, TimeUnit.MINUTES)) { "${pending.count} log entries still pending." }
        }
        return BenchmarkResult(duration, ITERATIONS)
    }
}

internal suspend fun measureSlf4jThroughput() {
    val logger = LoggerFactory.getLogger("Orders")
    val marker = MarkerFactory.getMarker("CHECKOUT")
    BenchmarkBackend.hire()
    try {
        benchmark("SLF4J classic") {
            BenchmarkBackend.measure { logger.info("Order {} accepted", it) }
        }
        benchmark("SLF4J fluent") {
            BenchmarkBackend.measure { logger.atInfo().log("Order {} accepted", it) }
        }
        benchmark("SLF4J fluent with marker and key-value pair") {
            BenchmarkBackend.measure { index ->
                logger.atInfo().addMarker(marker).addKeyValue("order_id", index).log("Order {} accepted", index)
            }
        }
    } finally {
        BenchmarkBackend.retire()
    }
}
