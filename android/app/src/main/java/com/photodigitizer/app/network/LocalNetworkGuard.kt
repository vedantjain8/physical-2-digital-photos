package com.photodigitizer.app.network

/**
 * Ensures the Android app only ever uploads photos to systems you own:
 * loopback, RFC1918 private LAN, Tailscale CGNAT (100.64.0.0/10),
 * IPv6 link-local / ULA, single-label hostnames, and local suffixes.
 */
object LocalNetworkGuard {

    private val LOCAL_SUFFIXES = listOf(
        ".local",
        ".lan",
        ".home",
        ".internal",
        ".ts.net",
        ".localhost",
    )

    fun isOwnedHost(rawHost: String): Boolean {
        val cleaned = rawHost.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
            .substringBefore("?")
            .trim('[', ']')
            .let { h ->
                // Strip :port for IPv4 / hostname while preserving IPv6 literals.
                if (h.count { it == ':' } == 1) h.substringBefore(':') else h
            }
            .lowercase()
            .trimEnd('.')

        if (cleaned.isEmpty()) return false
        if (cleaned == "localhost") return true
        if (LOCAL_SUFFIXES.any { cleaned.endsWith(it) }) return true

        // Single-label LAN / Docker hostname (no dots or colons).
        if (!cleaned.contains('.') && !cleaned.contains(':')) return true

        // IPv4 literal checks.
        val ipv4 = parseIpv4(cleaned)
        if (ipv4 != null) {
            val a = ipv4[0]
            val b = ipv4[1]
            return a == 127 ||                                // loopback
                a == 10 ||                                    // 10.0.0.0/8
                (a == 172 && b in 16..31) ||                  // 172.16.0.0/12
                (a == 192 && b == 168) ||                     // 192.168.0.0/16
                (a == 169 && b == 254) ||                     // link-local
                (a == 100 && b in 64..127)                    // Tailscale CGNAT 100.64.0.0/10
        }

        // IPv6 literal checks (loopback, ULA fc00::/7, link-local fe80::/10).
        if (cleaned.contains(':')) {
            return cleaned == "::1" ||
                cleaned.startsWith("fc") ||
                cleaned.startsWith("fd") ||
                cleaned.startsWith("fe8") ||
                cleaned.startsWith("fe9") ||
                cleaned.startsWith("fea") ||
                cleaned.startsWith("feb")
        }

        return false
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }
}
