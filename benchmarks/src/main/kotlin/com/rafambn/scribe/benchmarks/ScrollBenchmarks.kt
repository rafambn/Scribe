package com.rafambn.scribe.benchmarks

import com.rafambn.scribe.Scribe
import com.rafambn.scribe.Scroll
import com.rafambn.scribe.set
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.time.measureTime

internal suspend fun measureScrollOperations() {
    val scribe = object : Scribe() {}
    try {
        benchmark("Create a scroll with a generated ID") {
            val scrolls = arrayOfNulls<Scroll>(ITERATIONS)
            val duration = measureTime {
                repeat(ITERATIONS) { scrolls[it] = scribe.newScroll() }
            }
            check(scrolls.all { it?.containsKey("scroll_id") == true })
            BenchmarkResult(duration)
        }
    } finally {
        scribe.retire()
    }

    measureAssignment("Int", 42)
    measureAssignment("Boolean", true)
    measureAssignment("String", "accepted")
    measureAssignment("existing JsonElement", JsonPrimitive(42))
    measureAssignment("serializable object", BenchmarkPayload(42, true))
}

private suspend inline fun <reified T> measureAssignment(name: String, value: T) {
    val expected = Json.encodeToJsonElement(value)
    benchmark("Assign $name") {
        val scroll: Scroll = mutableMapOf()
        val duration = measureTime {
            repeat(ITERATIONS) { scroll["value"] = value }
        }
        check(scroll["value"] == expected)
        BenchmarkResult(duration)
    }
}
