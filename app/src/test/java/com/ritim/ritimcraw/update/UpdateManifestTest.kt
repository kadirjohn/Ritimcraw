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

    /**
     * WP 12.2 acceptance: the exact shape tools/make-release-manifest.sh
     * writes (python json.dump, indent=2, ensure_ascii=False, lowercase hex,
     * multi-line UTF-8 notes) is accepted by the parser.
     */
    @Test
    fun acceptsReleaseToolOutput() {
        val sample = """
            {
              "versionCode": 12,
              "versionName": "1.4.0-rc1",
              "minSdk": 34,
              "apkName": "Ritimcraw-1.4.0-rc1.apk",
              "apkSha256": "${"0f".repeat(32)}",
              "apkSize": 48213377,
              "signingCertSha256": [
                "${"a1".repeat(32)}",
                "${"b2".repeat(32)}"
              ],
              "notes": "- Geçişler\n- \"Quoted\" fix"
            }
        """.trimIndent() + "\n"
        val m = UpdateManifest.parse(sample)
        assertEquals(12L, m.versionCode)
        assertEquals("1.4.0-rc1", m.versionName)
        assertEquals(34, m.minSdk)
        assertEquals("Ritimcraw-1.4.0-rc1.apk", m.apkName)
        assertEquals("0f".repeat(32), m.apkSha256)
        assertEquals(48213377L, m.apkSize)
        assertEquals(listOf("a1".repeat(32), "b2".repeat(32)), m.signingCertSha256)
        assertEquals("- Geçişler\n- \"Quoted\" fix", m.notes)
    }
}
