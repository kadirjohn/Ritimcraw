package com.ritim.ritimcraw.proxy

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritim.ritimcraw.engine.NativeSource
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Device reproduction test for MCRAW neutral develop proxy encoding.
 * Runs ProxyMcrawEncoder against a real .mcraw file (default: files/clip57.mcraw)
 * and logs the exact result / failure reason under tag "ritim-mcraw-proxy-test".
 */
@RunWith(AndroidJUnit4::class)
class ProxyMcrawDeviceTest {

    @Test
    fun encodeRealMcrawProxy() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        val path = args.getString("clip")
            ?: File(ctx.filesDir, "clip57.mcraw").takeIf { it.exists() }?.absolutePath
            ?: "/sdcard/Documents/MotionCam/261109_191117_VIDEO_24mm.mcraw"
        val file = File(path)
        assertTrue("clip missing: $path", file.exists())
        assertTrue("native unavailable", NativeSource.nativeAvailable)

        val probeFd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
        val info = NativeSource.jniPreviewOpen(probeFd)
        ParcelFileDescriptor.adoptFd(probeFd).close()
        assertTrue("jniPreviewOpen failed: ${NativeSource.previewLastError()}", info != null && info[0] != 0)
        val clipHandle = info!![0].toLong()
        val frames = info[1].toLong()
        val lastPts = if (frames > 0) NativeSource.jniFramePtsUs(clipHandle, (frames - 1).toInt()) else 0L
        NativeSource.jniCloseSource(clipHandle)

        val tmpDir = File(ctx.cacheDir, "mcraw-proxy-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val cache = ProxyCache(DirProxyStorage(tmpDir))
        val sig = ProxySignature(
            sourceFingerprint = "testmcraw",
            sourceSize = file.length(),
            sourceModifiedMs = 0L,
            colorSpecKey = ProxyMcrawSpec.colorSpecKey(),
            kind = ProxySourceKind.MCRAW,
            mcrawTransferVersion = ProxyMcrawSpec.MCRAW_TRANSFER_VERSION,
        )
        val spec = ProxyBuildSpec(sig, frameCount = frames, durationUs = lastPts)
        val handle = cache.begin(sig)
        val encoder = ProxyMcrawEncoder(
            openFd = { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd() },
        )
        val result = encoder.run(
            spec = spec,
            handle = handle,
            onProgress = { done, total ->
                if (done == 0L || done == 1L || done == total || done % 30L == 0L) {
                    Log.i(TAG, "progress $done/$total")
                }
            },
            isCancelled = { false },
            pacer = {},
        )
        Log.i(TAG, "clip=$path frames=$frames result=$result tmpBytes=${handle.videoFile.length()}")
        if (result !is ProxyEncodeResult.Ok) {
            handle.abort()
        } else {
            val entry = handle.commit(spec.durationUs, spec.frameCount)
            Log.i(TAG, "committed=${entry?.file?.absolutePath} bytes=${entry?.bytes}")
        }
        if (args.getString("keepOut") != "1") {
            tmpDir.deleteRecursively()
        }
        assertTrue("MCRAW proxy failed: $result", result is ProxyEncodeResult.Ok)
    }

    private companion object {
        const val TAG = "ritim-mcraw-proxy-test"
    }
}
