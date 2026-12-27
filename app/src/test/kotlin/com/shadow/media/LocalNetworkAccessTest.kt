package com.shadow.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkAccessTest {
    @Test fun detectsLocalServersWithoutResolvingPublicHostnames() {
        for (url in listOf("nas:8096", "https://nas.local./", "10.0.0.1", "172.16.1.1", "172.31.255.255",
            "192.168.5.2", "169.254.42.1", "http://[fd01::1]/", "http://[fe80::7]:8096")) {
            assertTrue(url, isLocalServer(url))
        }
        for (url in listOf("", "http://", "localhost", "127.0.0.1", "[::1]", "172.15.1.1", "172.32.1.1",
            "10.example.org", "https://192.168.1.1@example.org", "https://[2001:db8::1]/")) {
            assertFalse(url, isLocalServer(url))
        }
    }
}
