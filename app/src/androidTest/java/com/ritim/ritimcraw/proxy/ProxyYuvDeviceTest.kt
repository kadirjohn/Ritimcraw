package com.ritim.ritimcraw.proxy

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritim.ritimcraw.engine.EncodedOpenOutcome
import com.ritim.ritimcraw.engine.MediaExtractorTrackReader
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device verification for the fixed proxy encoders:
 *  - Encoded Mi-Log 10-bit proxy via ProxyTransformerEncoder -> ProxyYuvEncoder
 *  - Keeps output MP4s under cacheDir/verify-proxies if keepOut=1 is passed so host ffprobe/ffmpeg can inspect tags + YUV parity.
 */
@RunWith(AndroidJUnit4::class)
class ProxyYuvDeviceTest {

    @Test
    fun encodeRealLogMp4Proxy() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val path = args.getString("logClip")
            ?: File(ctx.cacheDir, "verify_log.mp4").takeIf { it.exists() }?.absolutePath
            ?: "/sdcard/DCIM/Camera/VID_20261127_202218.mp4"
        val file = File(path)
        assertTrue("log clip missing: $path", file.exists())

        val reader = MediaExtractorTrackReader()
        val opened = try {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
            reader.open(fd)
        } finally {
            runCatching { reader.release() }
        }
        assertTrue("open failed: $opened", opened is EncodedOpenOutcome.Opened)
        val info = opened as EncodedOpenOutcome.Opened
        val frames = info.index.frameCount.toLong()
        val durationUs = info.index.ptsUs.lastOrNull() ?: 0L

        val outDir = File(ctx.cacheDir, "verify-proxies").apply {
            deleteRecursively()
            mkdirs()
        }
        val cache = ProxyCache(DirProxyStorage(outDir))
        val sig = ProxySignature(
            sourceFingerprint = "testlogmp4",
            sourceSize = file.length(),
            sourceModifiedMs = 0L,
            colorSpecKey = "bt2020-full-untagged-10",
            kind = ProxySourceKind.ENCODED,
        )
        val spec = ProxyBuildSpec(sig, frameCount = frames, durationUs = durationUs)
        val handle = cache.begin(sig)
        val encoder = ProxyTransformerEncoder(
            context = ctx,
            openFd = { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd() },
        )
        val t0 = System.nanoTime()
        val result = encoder.run(
            spec = spec,
            handle = handle,
            onProgress = { done, total ->
                if (done == 1L || done == total || done % 120L == 0L) {
                    Log.i(TAG, "progress $done/$total")
                }
            },
            isCancelled = { false },
            pacer = {},
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        Log.i(TAG, "clip=$path frames=$frames elapsedMs=$elapsedMs result=$result tmpBytes=${handle.videoFile.length()}")
        if (result !is ProxyEncodeResult.Ok) {
            handle.abort()
        } else {
            val entry = handle.commit(spec.durationUs, spec.frameCount)
            Log.i(TAG, "committed=${entry?.file?.absolutePath} bytes=${entry?.bytes}")
        }
        if (args.getString("keepOut") != "1") {
            outDir.deleteRecursively()
        }
        assertTrue("Encoded Log proxy failed: $result", result is ProxyEncodeResult.Ok)
    }

    private companion object {
        const val TAG = "ritim-log-proxy-test"
    }
}
