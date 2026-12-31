package com.photodigitizer.app.network

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Exponential backoff with jitter: starts at 2 s, doubles each attempt, caps at 5 min, never gives up.
 */
object BackoffCalculator {
    const val INITIAL_DELAY_MS = 2_000L
    const val MAX_DELAY_MS = 5 * 60 * 1_000L // 5 minutes
    private const val JITTER_FRACTION = 0.2

    fun nextDelayMs(attemptNumber: Int, random: Random = Random.Default): Long {
        val exponent = (attemptNumber - 1).coerceAtLeast(0).coerceAtMost(12)
        val raw = (INITIAL_DELAY_MS * 2.0.pow(exponent.toDouble())).toLong()
        val capped = min(raw, MAX_DELAY_MS)
        val jitterRange = (capped * JITTER_FRACTION).toLong()
        val offset = if (jitterRange > 0) random.nextLong(-jitterRange, jitterRange + 1) else 0L
        return (capped + offset).coerceIn(1_000L, MAX_DELAY_MS)
    }
}
