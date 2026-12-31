package com.photodigitizer.app

import com.photodigitizer.app.network.LocalNetworkGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkGuardTest {

    @Test
    fun allowsOwnedHostsOnly() {
        assertTrue(LocalNetworkGuard.isOwnedHost("127.0.0.1"))
        assertTrue(LocalNetworkGuard.isOwnedHost("localhost"))
        assertTrue(LocalNetworkGuard.isOwnedHost("192.168.1.50"))
        assertTrue(LocalNetworkGuard.isOwnedHost("10.0.0.5"))
        assertTrue(LocalNetworkGuard.isOwnedHost("172.16.4.2"))
        assertTrue(LocalNetworkGuard.isOwnedHost("100.64.0.10"))   // Tailscale CGNAT
        assertTrue(LocalNetworkGuard.isOwnedHost("100.127.255.1")) // Tailscale CGNAT upper
        assertTrue(LocalNetworkGuard.isOwnedHost("nas.local"))
        assertTrue(LocalNetworkGuard.isOwnedHost("laptop.ts.net"))
        assertTrue(LocalNetworkGuard.isOwnedHost("photo-server"))
        assertTrue(LocalNetworkGuard.isOwnedHost("fd7a:115c:a1e0::1"))

        assertFalse(LocalNetworkGuard.isOwnedHost("example.com"))
        assertFalse(LocalNetworkGuard.isOwnedHost("8.8.8.8"))
        assertFalse(LocalNetworkGuard.isOwnedHost("1.1.1.1"))
        assertFalse(LocalNetworkGuard.isOwnedHost("100.63.255.255"))
        assertFalse(LocalNetworkGuard.isOwnedHost("100.128.0.1"))
        assertFalse(LocalNetworkGuard.isOwnedHost("api.google.com"))
    }
}
