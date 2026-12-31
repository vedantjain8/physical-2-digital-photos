package com.photodigitizer.app

import com.photodigitizer.app.network.BackoffCalculator
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffCalculatorTest {

    @Test
    fun backoffDoublesAndCapsAtFiveMinutes() {
        val rng = Random(42)
        val first = BackoffCalculator.nextDelayMs(1, rng)
        assertTrue("first delay $first should be near 2s", first in 1_600L..2_400L)

        val third = BackoffCalculator.nextDelayMs(3, rng)
        assertTrue("third delay $third should be near 8s", third in 6_400L..9_600L)

        for (attempt in 15..50) {
            val capped = BackoffCalculator.nextDelayMs(attempt, rng)
            assertTrue("attempt $attempt delay $capped exceeded 5m cap", capped <= BackoffCalculator.MAX_DELAY_MS)
            assertTrue("attempt $attempt delay $capped too small", capped >= 200_000L)
        }
    }
}
