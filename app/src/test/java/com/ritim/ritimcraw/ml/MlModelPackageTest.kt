package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.update.HttpTextResponse
import com.ritim.ritimcraw.update.UpdateDownloader
import com.ritim.ritimcraw.update.UpdateException
import com.ritim.ritimcraw.update.UpdateHttp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** WP 11.2 · manifest parsing + hash verification (package pin and model hash). */
class MlModelPackageTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun manifestJson(id: String = ID, sha256: String, input: String = "[1, 256, 256, 3]") = """
        { "id": "$id", "name": "Test", "version": "1", "license": "MIT",
          "sourceUrl": "https://example.org/m", "sha256": "$sha256",
          "input": $input, "dtype": "float16", "domain": "srgb-0-1",
          "recommendedStrength": 0.7, "future": {"x": 1} }
    """.trimIndent()

    private fun rmlp(manifest: String, model: ByteArray): File {
        val f = tmp.newFile("p${System.nanoTime()}.rmlp")
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("model.tflite")); z.write(model); z.closeEntry()
        }
        return f
    }

    @Test
    fun manifest_parses_and_rejects_bad_fields() {
        val m = MlModelManifest.parse(manifestJson(sha256 = "AB:".repeat(31) + "AB"))
        assertEquals(ID, m.id)
        assertEquals("ab".repeat(32), m.sha256)
        assertEquals(256, m.tileW)
        assertTrue(m.fp16)
        assertEquals(0.7f, m.recommendedStrength, 1e-6f)
        for (bad in listOf(
            manifestJson(sha256 = "00".repeat(32), input = "[1, 512, 512, 3]"),
            manifestJson(sha256 = "xyz"),
            manifestJson(id = "../evil", sha256 = "00".repeat(32)),
            manifestJson(sha256 = "00".repeat(32)).replace("srgb-0-1", "linear"),
            "[]",
        )) {
            try {
                MlModelManifest.parse(bad)
                fail("accepted: $bad")
            } catch (expected: MlModelException) {
            }
        }
        for (e in MlModelCatalog.entries) {
            assertTrue(MlModelManifest.ID.matches(e.id))
            assertTrue(e.assetUrl.startsWith("https://") && e.assetUrl.endsWith("/${e.id}.rmlp"))
            assertEquals(64, e.packageSha256.length)
        }
    }

    @Test
    fun install_checks_model_hash_and_id_and_leaves_nothing_on_failure() {
        val root = tmp.newFolder("ml")
        val store = MlModelStore(root)
        val model = ByteArray(5000) { (it * 7).toByte() }

        val ok = store.install(rmlp(manifestJson(sha256 = sha(model)), model), ID)
        assertTrue(ok.modelFile.readBytes().contentEquals(model))
        assertEquals(ID, store.installed(ID)?.manifest?.id)

        val tampered = model.copyOf().also { it[0] = 99 }
        for ((pkg, id) in listOf(
            rmlp(manifestJson(sha256 = sha(model)), tampered) to ID,
            rmlp(manifestJson(sha256 = sha(model)), model) to "other-model",
        )) {
            try {
                store.install(pkg, id)
                fail("installed a bad package")
            } catch (expected: MlModelException) {
            }
        }
        // The good install is untouched, no staging dir or foreign id is left behind.
        assertEquals(listOf(ID), root.list()!!.toList())
        assertTrue(store.installed(ID)!!.modelFile.readBytes().contentEquals(model))
        assertTrue(store.delete(ID))
        assertEquals(null, store.installed(ID))
    }

    @Test
    fun downloader_deletes_a_package_whose_pinned_hash_does_not_match() = runBlocking {
        val body = ByteArray(1234) { it.toByte() }
        val http = object : UpdateHttp {
            override fun getText(url: String, headers: Map<String, String>) = HttpTextResponse(404, emptyMap(), "")
            override fun <T> stream(url: String, headers: Map<String, String>, block: (InputStream, Long) -> T): T =
                block(body.inputStream(), body.size.toLong())
        }
        val to = File(tmp.newFolder("cache"), "$ID.rmlp")
        try {
            UpdateDownloader(http).download("https://x/$ID.rmlp", "11".repeat(32), body.size.toLong(), to) {}
            fail("accepted a mismatched hash")
        } catch (expected: UpdateException) {
        }
        assertFalse(to.exists())
        assertTrue(to.parentFile!!.list()!!.isEmpty())
        val got = UpdateDownloader(http).download("https://x/$ID.rmlp", sha(body), body.size.toLong(), to) {}
        assertTrue(got.readBytes().contentEquals(body))
    }

    private companion object {
        const val ID = "nafnet-sidd-w32-v1"
    }
}
