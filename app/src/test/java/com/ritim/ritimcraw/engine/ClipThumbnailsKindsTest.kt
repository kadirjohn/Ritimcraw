package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.ThumbnailStore
import com.ritim.ritimcraw.export.Mp4Session
import com.ritim.ritimcraw.export.PngWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 2.2: the thumbnail pass routes by KIND before the video engines —
 * an image takes the decoder seam (same <id>.png cache key), audio and
 * unknown kinds never open anything.
 */
class ClipThumbnailsKindsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class RecordingPng : PngWriter {
        val writes = mutableListOf<Triple<Int, Int, String>>()
        override fun write(argb: IntArray, width: Int, height: Int, outPath: String): Boolean {
            writes += Triple(width, height, outPath)
            File(outPath).writeText("png")
            return true
        }
    }

    /** Any call into the video session is a routing bug. */
    private val noVideo = java.lang.reflect.Proxy.newProxyInstance(
        Mp4Session::class.java.classLoader, arrayOf(Mp4Session::class.java),
    ) { _, m, _ -> throw AssertionError("video session touched: ${m.name}") } as Mp4Session

    private fun thumbs(store: ThumbnailStore, png: PngWriter, images: ImageThumbnailDecoder) = ClipThumbnails(
        store = store,
        pngWriter = png,
        engine = Executors.newSingleThreadExecutor(),
        mp4Session = noVideo,
        exportEngine = Executors.newSingleThreadExecutor(),
        scaledFrames = { _, _ -> throw AssertionError("frame grabber touched") },
        images = images,
        io = Dispatchers.Unconfined,
    )

    private fun pending(kind: SourceKind, onStats: (Int, Int, Int, Long) -> Unit = { _, _, _, _ -> }, onOrientation: (Int) -> Unit = {}) =
        ClipThumbnails.PendingClip(
            media = MediaSource("id1", "content://x", "f", kind, Access.OK),
            path = SourcePath.MCRAW, // the video decision a non-video kind must ignore
            fdProvider = { 3 },
            onStats = onStats,
            onOrientation = onOrientation,
        )

    @Test
    fun an_image_is_decoded_upright_and_written_at_the_shared_cache_key() = runBlocking {
        val store = ThumbnailStore(tmp.newFolder("thumbs"))
        val png = RecordingPng()
        var stats: List<Any>? = null
        var orientation = -1
        val decoder = ImageThumbnailDecoder { _, maxDim ->
            assertEquals(256, maxDim)
            DecodedImage(IntArray(144 * 256), 144, 256, storedWidth = 4032, storedHeight = 3024, exifOrientation = 6)
        }
        thumbs(store, png, decoder).generate(
            pending(SourceKind.IMAGE, onStats = { w, h, f, d -> stats = listOf<Any>(w, h, f, d) }, onOrientation = { orientation = it }),
        )
        assertEquals(listOf(Triple(144, 256, store.targetPath("id1"))), png.writes)
        assertTrue(store.has("id1"))
        assertEquals(listOf<Any>(4032, 3024, 0, 0L), stats)
        assertEquals(90, orientation)
    }

    @Test
    fun a_failed_image_decode_writes_nothing() = runBlocking {
        val store = ThumbnailStore(tmp.newFolder("thumbs"))
        val png = RecordingPng()
        var statsCalled = false
        thumbs(store, png) { _, _ -> null }.generate(pending(SourceKind.IMAGE, onStats = { _, _, _, _ -> statsCalled = true }))
        assertTrue(png.writes.isEmpty())
        assertFalse(statsCalled)
    }

    @Test
    fun audio_and_unknown_kinds_open_nothing() = runBlocking {
        val store = ThumbnailStore(tmp.newFolder("thumbs"))
        val png = RecordingPng()
        val decoder = ImageThumbnailDecoder { _, _ -> throw AssertionError("image decoder touched") }
        for (kind in listOf(SourceKind.AUDIO, SourceKind.UNKNOWN)) {
            thumbs(store, png, decoder).generate(pending(kind, onStats = { _, _, _, _ -> throw AssertionError("stats") }))
        }
        assertTrue(png.writes.isEmpty())
    }
}
