package com.rafambn.scribe.benchmarks

import kotlin.time.Duration

internal data class BenchmarkResult(
    val duration: Duration,
    val delivered: Int? = null,
    val detail: String? = null,
)
