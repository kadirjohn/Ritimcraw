package com.ritim.ritimcraw.ui.library

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.ritim.ritimcraw.data.ImageSourceInfo
import com.ritim.ritimcraw.data.ImportGateVerdict
import com.ritim.ritimcraw.data.MediaSignatures
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceImportGate
import com.ritim.ritimcraw.data.AudioProbeCache
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.data.audio.AndroidAudioExtractorPort
import com.ritim.ritimcraw.data.audio.AndroidCodecAvailability
import com.ritim.ritimcraw.data.audio.AudioProbe
import com.ritim.ritimcraw.data.audio.AudioProbeRequest
import com.ritim.ritimcraw.data.audio.AudioProbeResult
import com.ritim.ritimcraw.engine.BitmapImageThumbnailDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The device half of the WP 2.2 import gate and facts pass (docs/SOURCE_KINDS.md).
 * Thin: it reads bytes / runs the platform probes and hands everything to
 * the pure [SourceImportGate] / [MediaSignatures] rules. Never throws; all
 * blocking work runs on the IO dispatcher. Device-gated (not run on the JVM).
 */
internal object SourceImportRunner {

    /** How many head bytes the gate sniffs (the share gate's budget). */
    private const val HEAD_BYTES = 4096

    /** How many head bytes the image animation sniff reads (GIF loop extensions, APNG acTL, WebP VP8X). */
    private const val ANIMATION_HEAD_BYTES = 64 * 1024

    /**
     * The gate for one picked document: sniff the head; bytes that prove
     * audio run the WP 4.7 probe (decoder trial included) and its advice
     * decides. A document whose head cannot be read is ACCEPTED with no
     * kind — the import itself then reports the failure exactly as before.
     */
    suspend fun gate(context: Context, uri: String): ImportGateVerdict = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        val parsed = Uri.parse(uri)
        val head = try {
            cr.openInputStream(parsed)?.use { input ->
                val buf = ByteArray(HEAD_BYTES)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            }
        } catch (e: Exception) {
            null
        } ?: return@withContext ImportGateVerdict.Accept(null)
        val name = displayName(context, uri)
        val size = sizeOf(context, uri)
        val mime = runCatching { cr.getType(parsed) }.getOrNull()
        val byteKind = MediaSignatures.kindOf(head, size, name)
        val audio = if (SourceImportGate.needsAudioProbe(byteKind)) {
            probeAudio(context, SourceImportGate.audioRequest(uri, name, mime))
        } else {
            null
        }
        if (audio is AudioProbeResult.Supported) AudioProbeCache.put(uri, audio)
        SourceImportGate.decide(byteKind, name, audio)
    }

    /** The WP 4.7 probe on the platform port. Suspends; never throws. */
    suspend fun probeAudio(context: Context, request: AudioProbeRequest): AudioProbeResult =
        AudioProbe(AndroidAudioExtractorPort(context), AndroidCodecAvailability()).probe(request)

    /**
     * The post-import facts pass for the NEW kinds (WP 2.2): AUDIO takes the
     * gate's cached probe answer (or probes again) and persists duration /
     * rate / channels / codec; IMAGE reads bounds + EXIF + color space and
     * sniffs animation, and persists them. Returns the updated record, or
     * null when nothing was written (video kinds, failures — never thrown).
     */
    suspend fun probeAndPersist(context: Context, repo: SourceRepository, source: MediaSource): MediaSource? =
        when (source.kind) {
            SourceKind.AUDIO -> persistAudio(context, repo, source)
            SourceKind.IMAGE -> persistImage(context, repo, source)
            SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.DNG_SEQUENCE, SourceKind.UNKNOWN -> null
        }

    private suspend fun persistAudio(context: Context, repo: SourceRepository, source: MediaSource): MediaSource? {
        val supported = AudioProbeCache.take(source.uri) ?: run {
            val name = displayName(context, source.uri)
            val mime = runCatching { context.contentResolver.getType(Uri.parse(source.uri)) }.getOrNull()
            probeAudio(context, SourceImportGate.audioRequest(source.uri, name, mime)) as? AudioProbeResult.Supported
        } ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                repo.setAudioInfo(source.id, supported.durationUs, SourceImportGate.audioInfoOf(supported))
            }.getOrNull()
        }
    }

    private suspend fun persistImage(context: Context, repo: SourceRepository, source: MediaSource): MediaSource? =
        withContext(Dispatchers.IO) {
            val fd = {
                try {
                    context.contentResolver.openFileDescriptor(Uri.parse(source.uri), "r")?.detachFd() ?: -1
                } catch (e: Exception) {
                    -1
                }
            }
            val facts = BitmapImageThumbnailDecoder.readFacts(fd) ?: return@withContext null
            val head = BitmapImageThumbnailDecoder.readHead(fd, ANIMATION_HEAD_BYTES)
            val sig = MediaSignatures.detect(head)
            val info = ImageSourceInfo(
                format = MediaSignatures.imageFormatOf(sig).ifBlank { formatOfMime(facts.mimeType) },
                exifOrientation = facts.exifOrientation,
                colorSpace = facts.colorSpace.orEmpty(),
                animated = MediaSignatures.isAnimated(head, sig),
            )
            runCatching { repo.setImageInfo(source.id, facts.width, facts.height, info) }.getOrNull()
        }

    /** "image/jpeg" → "jpeg" (the decoder's own answer when the head sniff had none). */
    private fun formatOfMime(mime: String?): String =
        mime?.substringAfter("image/", "")?.lowercase().orEmpty()

    private fun displayName(context: Context, uri: String): String? = try {
        context.contentResolver.query(Uri.parse(uri), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    private fun sizeOf(context: Context, uri: String): Long = try {
        context.contentResolver.query(Uri.parse(uri), arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
    } catch (e: Exception) {
        -1L
    }
}
