package com.photodigitizer.app.capture

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

object HashUtils {

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Computes 64-bit difference hash (dHash) from a 9x8 grayscale intensity array (length 72). */
    fun computeDHash9x8(gray9x8: IntArray): Long {
        require(gray9x8.size == 72) { "Expected 9x8=72 pixels, got ${gray9x8.size}" }
        var hash = 0L
        var bit = 0
        for (row in 0 until 8) {
            val base = row * 9
            for (col in 0 until 8) {
                if (gray9x8[base + col] > gray9x8[base + col + 1]) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)
}
