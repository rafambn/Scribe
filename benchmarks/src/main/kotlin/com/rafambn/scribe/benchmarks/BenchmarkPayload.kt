package com.rafambn.scribe.benchmarks

import kotlinx.serialization.Serializable

@Serializable
internal data class BenchmarkPayload(val attempt: Int, val accepted: Boolean)
