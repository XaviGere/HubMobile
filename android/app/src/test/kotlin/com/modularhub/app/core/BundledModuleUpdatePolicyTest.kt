package com.modularhub.app.core

import org.json.JSONException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledModuleUpdatePolicyTest {
    private val bundledV1 = """{"id":"heartbeat","version":"0.1.0"}"""
    private val bundledV2 = """{"id":"heartbeat","version":"0.2.0"}"""

    @Test
    fun `replaces when the installed manifest is missing`() {
        assertTrue(BundledModuleUpdatePolicy.shouldReplaceInstalledModule(null, bundledV1))
    }

    @Test
    fun `replaces when versions differ`() {
        assertTrue(BundledModuleUpdatePolicy.shouldReplaceInstalledModule(bundledV1, bundledV2))
    }

    @Test
    fun `keeps the module when versions match`() {
        assertFalse(BundledModuleUpdatePolicy.shouldReplaceInstalledModule(bundledV1, bundledV1))
    }

    @Test
    fun `replaces when the installed manifest is malformed`() {
        assertTrue(BundledModuleUpdatePolicy.shouldReplaceInstalledModule("not json", bundledV1))
    }

    @Test
    fun `replaces when the installed version is missing`() {
        assertTrue(
            BundledModuleUpdatePolicy.shouldReplaceInstalledModule(
                """{"id":"heartbeat"}""",
                bundledV1,
            ),
        )
    }

    @Test
    fun `fails when the bundled version is missing`() {
        assertThrows(JSONException::class.java) {
            BundledModuleUpdatePolicy.shouldReplaceInstalledModule(
                bundledV1,
                """{"id":"heartbeat"}""",
            )
        }
    }
}
