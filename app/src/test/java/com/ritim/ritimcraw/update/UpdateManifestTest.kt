package com.ritim.ritimcraw.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** WP 12.1 acceptance: update.json parse + version compare. */
class UpdateManifestTest {

    private val sha = "AB".repeat(32)
    private val cert = (0 until 32).joinToString(":") { "CD" }

    private fun json(versionCode: String = "3", apkName: String = "Ritimcraw-1.1-arm64-v8a.apk", extra: String = "") = """
        { "versionCode": $versionCode, "versionName": "1.1", "minSdk": 34,
          "apkName": "$apkName", "apkSha256": "$sha", "apkSize": 1234,
          "signingCertSha256": ["$cert"], "notes": "Fixes", "future": {"x": 1} $extra }
    """.trimIndent()

    @Test
    fun parsesAndNormalisesAndCompares() {
        val m = UpdateManifest.parse(json())
        assertEquals(3L, m.versionCode)
        assertEquals("ab".repeat(32), m.apkSha256)
        assertEquals(listOf("cd".repeat(32)), m.signingCertSha256)
        assertEquals("Fixes", m.notes)
        assertTrue(m.isNewerThan(2))
        assertFalse(m.isNewerThan(3))
        assertFalse(m.isNewerThan(4))
        assertTrue(m.supportsSdk(34))
        assertFalse(m.supportsSdk(33))
    }

    @Test
    fun rejectsUnsafeOrMissingFields() {
        listOf(
            json(apkName = "../evil.apk"),
            json(versionCode = "0"),
            json(versionCode = "\"3\""),
            json().replace("\"apkSha256\": \"$sha\"", "\"apkSha256\": \"abc\""),
            json().replace("[\"$cert\"]", "[]"),
            "[1]",
            "{",
        ).forEach {
            try {
                UpdateManifest.parse(it)
                fail("accepted: $it")
            } catch (_: UpdateException) {
            }
        }
    }
}
