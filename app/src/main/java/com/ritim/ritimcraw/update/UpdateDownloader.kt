package com.ritim.ritimcraw.update

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Streams the release APK into `<to>.part`, hashing as it goes (WP 12.1).
 * Only a complete file whose size and SHA-256 match the manifest is renamed
 * to [to]; every other outcome (cancel, short read, oversize, hash mismatch)
 * deletes the `.part` and throws.
 */
class UpdateDownloader(private val http: UpdateHttp) {

    suspend fun download(
        url: String,
        expectedSha256: String,
        size: Long,
        to: File,
        progress: (Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val expected = UpdateManifest.normalizeSha256(expectedSha256)
            ?: throw UpdateException("bad expected sha256")
        to.parentFile?.mkdirs()
        val part = File(to.parentFile, to.name + PART_SUFFIX)
        part.delete()
        var ok = false
        try {
            val ctx = currentCoroutineContext()
            val actual = http.stream(url, emptyMap()) { input, declared ->
                if (declared >= 0 && declared != size) throw UpdateException("content-length $declared != $size")
                FileOutputStream(part).use { out ->
                    val hex = copyHashing(input, out, size, progress) { ctx.ensureActive() }
                    out.fd.sync()
                    hex
                }
            }
            if (actual != expected) throw UpdateException("sha256 mismatch")
            to.delete()
            if (!part.renameTo(to)) throw UpdateException("rename failed")
            ok = true
            to
        } finally {
            if (!ok) part.delete()
        }
    }

    companion object {
        const val PART_SUFFIX = ".part"

        /** `cacheDir/updates/<apkName>` — the manifest's apkName is already path-safe. */
        fun targetFile(cacheDir: File, manifest: UpdateManifest): File =
            File(File(cacheDir, "updates"), manifest.apkName)

        /**
         * Copies exactly [size] bytes, returning the lowercase hex SHA-256.
         * More or fewer bytes than [size] throws.
         */
        internal fun copyHashing(
            input: InputStream,
            out: java.io.OutputStream,
            size: Long,
            progress: (Long) -> Unit,
            checkCancel: () -> Unit = {},
        ): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                checkCancel()
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > size) throw UpdateException("download larger than manifest size")
                md.update(buf, 0, n)
                out.write(buf, 0, n)
                progress(total)
            }
            if (total != size) throw UpdateException("download truncated: $total of $size")
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Streaming SHA-256 of a file, lowercase hex. */
        internal fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { s ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
