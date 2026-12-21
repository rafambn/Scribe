package com.rafambn.scribe.benchmarks

import com.rafambn.scribe.Archivist
import com.rafambn.scribe.seal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.measureTime

internal suspend fun measureInMemoryThroughput(producers: Int, defaultBuffer: Boolean) {
    val buffer = if (defaultBuffer) "default" else "unlimited"
    val mode = if (producers == 1) "Sequential" else "Concurrent ($producers producers)"
    benchmark("$mode in-memory delivery, $buffer buffer") {
        var delivered = 0
        val scribe = benchmarkScribe(Archivist { delivered++ }, defaultBuffer)

        val duration = measureTime {
            coroutineScope {
                repeat(producers) { producer ->
                    launch(Dispatchers.Default) {
                        for (index in producer until ITERATIONS step producers) {
                            val scroll = scribe.newScroll()
                            scroll["producer"] = JsonPrimitive(producer)
                            scroll["index"] = JsonPrimitive(index)
                            scroll.seal(scribe)
                        }
                    }
                }
            }
            scribe.retire()
        }

        check(delivered in 1..ITERATIONS && (defaultBuffer || delivered == ITERATIONS)) {
            "Delivered $delivered of $ITERATIONS entries with the $buffer buffer."
        }
        BenchmarkResult(duration, delivered)
    }
}
