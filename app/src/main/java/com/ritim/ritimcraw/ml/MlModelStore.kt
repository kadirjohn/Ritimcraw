package com.ritim.ritimcraw.ml

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** A model unpacked under `files/ml/<id>/`. */
data class InstalledMlModel(
    val manifest: MlModelManifest,
    val modelFile: File,
    /** Bytes on disk (model + manifest). */
    val sizeBytes: Long,
)

/**
 * The on-disk model store (WP 11.2): `<root>/<id>/model.tflite` +
 * `<root>/<id>/manifest.json`, where root is `filesDir/ml`.
 *
 * [install] unpacks a `.rmlp` whose package hash the downloader has already
 * checked against [MlModelCatalog]: only the two known entries are read (no
 * path from the zip is ever used as a file name), the manifest must name the
 * catalogue id, and the extracted model's SHA-256 must equal the manifest's.
 * Work happens in a staging directory that replaces the model directory only
 * when everything passed; any failure deletes the staging directory.
 */
class MlModelStore(private val root: File) {

    fun dir(id: String): File = File(root, id)

    /** The installed model, or null when absent or incomplete. */
    fun installed(id: String): InstalledMlModel? {
        if (!MlModelManifest.ID.matches(id)) return null
        val d = dir(id)
        val manifestFile = File(d, MlModelManifest.FILE_NAME)
        val model = File(d, MODEL_FILE)
        if (!manifestFile.isFile || !model.isFile) return null
        val manifest = try {
            MlModelManifest.parse(manifestFile.readText())
        } catch (e: MlModelException) {
            return null
        }
        if (manifest.id != id) return null
        return InstalledMlModel(manifest, model, model.length() + manifestFile.length())
    }

    /** Unpacks [rmlp] for [expectedId]; throws [MlModelException] and leaves no partial state. */
    fun install(rmlp: File, expectedId: String): InstalledMlModel {
        if (!MlModelManifest.ID.matches(expectedId)) throw MlModelException("bad model id")
        root.mkdirs()
        val staging = File(root, ".staging-$expectedId")
        staging.deleteRecursively()
        var ok = false
        try {
            if (!staging.mkdirs()) throw MlModelException("cannot create staging dir")
            val manifest: MlModelManifest
            try {
                ZipFile(rmlp).use { zip ->
                    val mEntry = zip.getEntry(MlModelManifest.FILE_NAME)
                        ?: throw MlModelException("package has no manifest.json")
                    val modelEntry = zip.getEntry(MODEL_FILE)
                        ?: throw MlModelException("package has no model.tflite")
                    val manifestBytes = zip.getInputStream(mEntry).use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
                    if (manifestBytes.size > MAX_MANIFEST_BYTES) throw MlModelException("manifest.json too large")
                    val manifestText = String(manifestBytes, Charsets.UTF_8)
                    manifest = MlModelManifest.parse(manifestText)
                    if (manifest.id != expectedId) {
                        throw MlModelException("manifest id ${manifest.id} != $expectedId")
                    }
                    val actual = zip.getInputStream(modelEntry).use { input ->
                        FileOutputStream(File(staging, MODEL_FILE)).use { out ->
                            val md = MessageDigest.getInstance("SHA-256")
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_MODEL_BYTES) throw MlModelException("model.tflite too large")
                                md.update(buf, 0, n)
                                out.write(buf, 0, n)
                            }
                            if (total == 0L) throw MlModelException("model.tflite empty")
                            out.fd.sync()
                            md.digest().joinToString("") { "%02x".format(it) }
                        }
                    }
                    if (actual != manifest.sha256) throw MlModelException("model sha256 mismatch")
                    File(staging, MlModelManifest.FILE_NAME).writeText(manifestText)
                }
            } catch (e: java.util.zip.ZipException) {
                throw MlModelException("not a model package: ${e.message}", e)
            }
            val target = dir(expectedId)
            target.deleteRecursively()
            if (!staging.renameTo(target)) throw MlModelException("cannot move model into place")
            ok = true
            return installed(expectedId) ?: throw MlModelException("installed model unreadable")
        } finally {
            if (!ok) staging.deleteRecursively()
        }
    }

    /** Removes the model directory; true when nothing is left. */
    fun delete(id: String): Boolean {
        if (!MlModelManifest.ID.matches(id)) return false
        val d = dir(id)
        return d.deleteRecursively() || !d.exists()
    }

    companion object {
        const val MODEL_FILE = "model.tflite"
        private const val MAX_MANIFEST_BYTES = 64 * 1024
        private const val MAX_MODEL_BYTES = 512L * 1024 * 1024
    }
}
