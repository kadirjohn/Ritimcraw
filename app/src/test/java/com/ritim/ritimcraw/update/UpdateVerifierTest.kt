package com.ritim.ritimcraw.update

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** WP 12.1 acceptance: verifier rejections with a fake PackageManager. */
class UpdateVerifierTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val keyA = "a".repeat(64)
    private val keyB = "b".repeat(64)
    private val pkg = "com.kadirjohn.ritimcraw"

    private class FakePm(val installed: ApkIdentity, val archive: ApkIdentity?) : PackageIdentitySource {
        override fun installed() = installed
        override fun archive(apk: File) = archive
    }

    private fun id(name: String = pkg, vc: Long = 3, signers: Set<String> = setOf(keyA), lineage: Set<String> = signers) =
        ApkIdentity(name, vc, signers, lineage)

    private fun run(archive: ApkIdentity?, pins: List<String> = listOf(keyA), tamper: Boolean = false): VerifyResult {
        val apk = tmp.newFile("u.apk").apply { writeBytes(ByteArray(100) { it.toByte() }) }
        val m = UpdateManifest(3, "1.1", 34, "u.apk", UpdateDownloader.sha256(apk), apk.length(), pins, "")
        if (tamper) apk.writeBytes(ByteArray(100))
        val r = UpdateVerifier(FakePm(id(vc = 2), archive)).verify(apk, m)
        apk.delete()
        return r
    }

    private fun rejected(r: VerifyResult.Reason) = VerifyResult.Rejected(r)

    @Test
    fun acceptsAndRejects() {
        assertEquals(VerifyResult.Ok, run(id()))
        assertEquals(rejected(VerifyResult.Reason.HASH_MISMATCH), run(id(), tamper = true))
        assertEquals(rejected(VerifyResult.Reason.UNREADABLE_ARCHIVE), run(null))
        assertEquals(rejected(VerifyResult.Reason.WRONG_PACKAGE), run(id(name = "com.example.other")))
        assertEquals(rejected(VerifyResult.Reason.VERSION_MISMATCH), run(id(vc = 4)))
        assertEquals(rejected(VerifyResult.Reason.SIGNER_NOT_IN_MANIFEST), run(id(signers = setOf(keyB)), pins = listOf(keyA)))
        assertEquals(rejected(VerifyResult.Reason.SIGNER_MISMATCH), run(id(signers = setOf(keyB)), pins = listOf(keyB)))
        // Key rotation A → B with a lineage proving A: accepted.
        assertEquals(VerifyResult.Ok, run(id(signers = setOf(keyB), lineage = setOf(keyA, keyB)), pins = listOf(keyB)))
    }

    @Test
    fun rejectsNotNewer() {
        val apk = tmp.newFile("v.apk").apply { writeBytes(ByteArray(10)) }
        val m = UpdateManifest(2, "1.0", 34, "v.apk", UpdateDownloader.sha256(apk), 10, listOf(keyA), "")
        val r = UpdateVerifier(FakePm(id(vc = 2), id(vc = 2))).verify(apk, m)
        assertEquals(rejected(VerifyResult.Reason.NOT_NEWER), r)
    }
}
