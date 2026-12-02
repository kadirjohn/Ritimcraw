package com.ritim.ritimcraw.ui.projects

import android.content.Context
import android.net.Uri
import com.ritim.ritimcraw.data.project2.ArchiveLibrary
import com.ritim.ritimcraw.data.project2.SourceId
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

/** WP 7.1: [ProjectArchiveHost] over SAF (ContentResolver) and the thumbnail store. */
internal class AndroidProjectArchiveHost(
    context: Context,
    override val library: ArchiveLibrary,
    override val appVersion: String,
    /** The poster image file of a source (the Projects row's poster), or null. */
    private val posterFile: (SourceId) -> File?,
) : ProjectArchiveHost {
    private val resolver = context.applicationContext.contentResolver

    override fun openInput(uri: String): InputStream =
        resolver.openInputStream(Uri.parse(uri)) ?: throw FileNotFoundException(uri)

    // "wt": truncate when the user picked an existing document to overwrite.
    override fun openOutput(uri: String): OutputStream =
        resolver.openOutputStream(Uri.parse(uri), "wt") ?: throw FileNotFoundException(uri)

    override fun poster(posterSourceId: SourceId?): Pair<String, ByteArray>? {
        val f = posterSourceId?.let(posterFile)?.takeIf { it.isFile && it.length() in 1..MAX_POSTER } ?: return null
        val name = if (f.extension.equals("png", ignoreCase = true)) "poster.png" else "poster.jpg"
        return name to f.readBytes()
    }

    private companion object {
        const val MAX_POSTER = 4L * 1024 * 1024
    }
}
