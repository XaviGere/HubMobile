package com.modularhub.app.modules

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkHostMatcherTest {
    @Test
    fun `exact host matches only itself`() {
        val patterns = listOf("tile.openstreetmap.org")

        assertTrue(NetworkHostMatcher.matches(patterns, "tile.openstreetmap.org"))
        assertTrue(NetworkHostMatcher.matches(patterns, "TILE.OPENSTREETMAP.ORG"))
        assertFalse(NetworkHostMatcher.matches(patterns, "a.tile.openstreetmap.org"))
        assertFalse(NetworkHostMatcher.matches(patterns, "openstreetmap.org"))
    }

    @Test
    fun `wildcard prefix matches subdomains only`() {
        val patterns = listOf("*.openstreetmap.org")

        assertTrue(NetworkHostMatcher.matches(patterns, "tile.openstreetmap.org"))
        assertTrue(NetworkHostMatcher.matches(patterns, "a.tile.openstreetmap.org"))
        assertFalse(NetworkHostMatcher.matches(patterns, "openstreetmap.org"))
    }

    @Test
    fun `http is rejected even when host is allowlisted`() {
        val patterns = listOf("tile.openstreetmap.org")

        assertTrue(NetworkHostMatcher.isRequestAllowed(patterns, "https", "tile.openstreetmap.org"))
        assertFalse(NetworkHostMatcher.isRequestAllowed(patterns, "http", "tile.openstreetmap.org"))
    }

    @Test
    fun `similar hostile host does not match`() {
        val patterns = listOf("openstreetmap.org", "*.openstreetmap.org")

        assertFalse(NetworkHostMatcher.matches(patterns, "evilopenstreetmap.org"))
        assertFalse(NetworkHostMatcher.matches(patterns, "openstreetmap.org.evil.example"))
    }

    @Test
    fun `pattern validation rejects schemes ports and misplaced wildcards`() {
        assertTrue(NetworkHostMatcher.isValidPattern("tile.openstreetmap.org"))
        assertTrue(NetworkHostMatcher.isValidPattern("*.openstreetmap.org"))
        assertFalse(NetworkHostMatcher.isValidPattern("https://tile.openstreetmap.org"))
        assertFalse(NetworkHostMatcher.isValidPattern("tile.openstreetmap.org:443"))
        assertFalse(NetworkHostMatcher.isValidPattern("*openstreetmap.org"))
        assertFalse(NetworkHostMatcher.isValidPattern("tile.*.org"))
        assertFalse(NetworkHostMatcher.isValidPattern("bad host.org"))
    }
}
