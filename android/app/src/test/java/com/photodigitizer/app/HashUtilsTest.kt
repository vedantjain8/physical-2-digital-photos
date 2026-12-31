package com.photodigitizer.app

import com.photodigitizer.app.capture.HashUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HashUtilsTest {

    @Test
    fun sha256MatchesKnownDigest() {
        val digest = HashUtils.sha256Hex("hello".toByteArray())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", digest)
    }

    @Test
    fun dHashIdenticalHasZeroDistanceAndFlippedIsLarge() {
        val ramp = IntArray(72) { i -> (i % 9) * 28 }
        val inverted = IntArray(72) { i -> 255 - ramp[i] }

        val h1 = HashUtils.computeDHash9x8(ramp)
        val h2 = HashUtils.computeDHash9x8(ramp)
        val h3 = HashUtils.computeDHash9x8(inverted)

        assertEquals(0, HashUtils.hammingDistance(h1, h2))
        assertTrue(HashUtils.hammingDistance(h1, h3) > 32)
    }
}
