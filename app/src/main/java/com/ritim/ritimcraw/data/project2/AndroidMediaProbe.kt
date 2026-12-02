package com.ritim.ritimcraw.data.project2

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * The device implementation of [MediaProbe] over `File` / `ContentResolver`.
 * Host tests never call it (they use a fake); it only has to compile, and the
 * owner exercises it on a device.
 *
 * Handles three location shapes: a plain absolute path, `file://`, and
 * `content://` (SAF documents, MediaStore). Every method refuses to run on the
 * main thread (the "no IO on main" rule), and never swallows interrupts: the
 * checker cancels a stuck provider call by interrupting its thread.
 */
internal class AndroidMediaProbe(context: Context) : MediaProbe {

    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override fun hasPersistedPermission(uri: String): Boolean {
        assertNotMain()
        val u = parse(uri)
        if (u.scheme != "content") return true // a path has no grant; exists()/read surface the failure
        if (u.authority == MediaStore.AUTHORITY) return true // gated by the media runtime permission, not a URI grant
        return try {
            val s = u.toString()
            val persisted = resolver.persistedUriPermissions.any { it.isReadPermission && s.startsWith(it.uri.toString()) }
            persisted || app.checkUriPermission(
                u, android.os.Process.myPid(), android.os.Process.myUid(),
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: SecurityException) {
            false
        }
    }

    override fun exists(uri: String): Boolean {
        assertNotMain()
        val u = parse(uri)
        if (u.scheme != "content") return fileOf(u).exists()
        return try {
            resolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { it.moveToFirst() } ?: false
        } catch (e: SecurityException) {
            throw e
        } catch (e: IllegalArgumentException) {
            false // "Unknown URI": the provider no longer knows the document
        } catch (e: FileNotFoundException) {
            false
        } catch (e: RuntimeException) {
            throw IOException("provider failed: ${e.message}", e) // ambiguous → temporary, never "gone"
        }
    }

    override fun isStorageReachable(uri: String): Boolean {
        return try {
            val u = parse(uri)
            if (u.scheme != "content") return storageUp(fileOf(u))
            when (u.authority) {
                "com.android.externalstorage.documents" -> {
                    val volume = documentId(u)?.substringBefore(':')
                    volume == null || volume == "primary" || File("/storage/$volume").exists()
                }
                MediaStore.AUTHORITY, "com.android.providers.downloads.documents", "com.android.providers.media.documents" -> true
                else -> online() // a third-party/cloud provider: "missing" while offline is NOT deleted
            }
        } catch (e: Exception) {
            true
        }
    }

    override fun size(uri: String): Long {
        assertNotMain()
        val u = parse(uri)
        if (u.scheme != "content") return fileOf(u).let { if (it.exists()) it.length() else -1L }
        return queryLong(u, OpenableColumns.SIZE)
    }

    override fun lastModified(uri: String): Long {
        assertNotMain()
        val u = parse(uri)
        if (u.scheme != "content") return fileOf(u).lastModified().let { if (it > 0) it else -1L }
        return queryLong(u, DocumentsContract.Document.COLUMN_LAST_MODIFIED).let { if (it > 0) it else -1L }
    }

    override fun displayName(uri: String): String? {
        assertNotMain()
        val u = parse(uri)
        if (u.scheme != "content") return fileOf(u).name
        return resolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }

    override fun durationMs(uri: String): Long {
        assertNotMain()
        val u = parse(uri)
        val r = MediaMetadataRetriever()
        return try {
            if (u.scheme == "content") r.setDataSource(app, u) else r.setDataSource(fileOf(u).path)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } catch (e: SecurityException) {
            throw e
        } catch (e: RuntimeException) {
            -1L // a custom container (.mcraw) has no retriever duration: unknown, not an error
        } finally {
            try { r.release() } catch (_: Exception) { }
        }
    }

    override fun openSample(uri: String, offset: Long, length: Int): ByteArray {
        assertNotMain()
        val u = parse(uri)
        val buf = ByteArray(length)
        var read = 0
        if (u.scheme != "content") {
            RandomAccessFile(fileOf(u), "r").use { f ->
                f.seek(offset)
                read = readFully(buf) { b, o, l -> f.read(b, o, l) }
            }
        } else {
            val pfd = resolver.openFileDescriptor(u, "r") ?: throw FileNotFoundException(uri)
            try {
                // AutoCloseInputStream owns (and closes) the descriptor exactly once.
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { s ->
                    s.channel.position(offset) // seekable providers: the bytes before offset are never read
                    read = readFully(buf) { b, o, l -> s.read(b, o, l) }
                }
            } catch (e: java.io.InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                // Not seekable (pipe-backed provider): fall back to skipping.
                val stream: InputStream = resolver.openInputStream(u) ?: throw FileNotFoundException(uri)
                stream.use { s ->
                    skipFully(s, offset)
                    read = readFully(buf) { b, o, l -> s.read(b, o, l) }
                }
            }
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    // ---- helpers ----

    private fun parse(uri: String): Uri = Uri.parse(uri)

    private fun fileOf(u: Uri): File = if (u.scheme == "file") File(requireNotNull(u.path)) else File(u.toString())

    private fun queryLong(u: Uri, column: String): Long =
        resolver.query(u, arrayOf(column), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L

    private fun documentId(u: Uri): String? = try {
        DocumentsContract.getDocumentId(u)
    } catch (e: Exception) {
        null
    }

    /** `/storage/<uuid>/...` is only reachable while that volume is mounted. */
    private fun storageUp(f: File): Boolean {
        val parts = f.absolutePath.split('/')
        if (parts.size > 2 && parts[1] == "storage" && parts[2] != "emulated" && parts[2] != "self") {
            return File("/storage/${parts[2]}").exists()
        }
        return true
    }

    private fun online(): Boolean = try {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: SecurityException) {
        true // ACCESS_NETWORK_STATE not granted: do not guess the device offline
    }

    private inline fun readFully(buf: ByteArray, read: (ByteArray, Int, Int) -> Int): Int {
        var n = 0
        while (n < buf.size) {
            val r = read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun skipFully(s: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = s.skip(left)
            if (skipped <= 0) {
                if (s.read() < 0) throw IOException("end of stream before offset $count")
                left--
            } else {
                left -= skipped
            }
        }
    }

    private fun assertNotMain() {
        check(Looper.getMainLooper() != Looper.myLooper()) { "media probe called on the main thread" }
    }
}
