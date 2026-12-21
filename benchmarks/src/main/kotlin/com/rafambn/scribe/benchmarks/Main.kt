package com.rafambn.scribe.benchmarks

import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    measureScrollOperations()
    for (producers in listOf(1, 10)) {
        measureInMemoryThroughput(producers, defaultBuffer = true)
        measureInMemoryThroughput(producers, defaultBuffer = false)
    }
    measureSlf4jThroughput()
    benchmark("Concurrent JSON file delivery", FILE_ITERATIONS, ::measureFileThroughput)
}
