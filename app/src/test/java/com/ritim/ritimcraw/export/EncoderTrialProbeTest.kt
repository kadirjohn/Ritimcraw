package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.timeline.FrameRate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * WP 0.4: the trial's stage/failure classification through a fake codec
 * factory, and the cache contract (key shape, transient never stored,
 * stored verdicts answer [EncoderTrialProbe.bestFor] without a new trial).
 */
class EncoderTrialProbeTest {

    private val intent = TrialIntent(
        mime = "video/hevc", width = 64, height = 32, rate = FrameRate(30), profile = 2,
        bitDepth = 10, chroma = Chroma.C420, transfer = TrialTransfer.HLG, input = TrialInput.P010,
    )

    private class Boom(val transient: Boolean) : RuntimeException("boom")

    /** Each codec name scripts its behaviour: which stage throws, or what the decode-back reads. */
    private class FakeCodecs(private val dir: File) : CodecFactory {
        val opened = ArrayList<String>()
        override fun candidates(intent: TrialIntent) = listOf("cfg", "busy", "eightbit", "good")
        override fun tempFile(): File = File.createTempFile("trial", ".mp4", dir)
        override fun classify(t: Throwable) = TrialError(t.message, (t as? Boom)?.transient ?: false)

        override fun encoder(codecName: String): TrialEncoder {
            opened += codecName
            return object : TrialEncoder {
                var fed = 0
                override fun configure(intent: TrialIntent) { if (codecName == "cfg") throw Boom(false) }
                override fun start() { if (codecName == "busy") throw Boom(true) }
                override fun feed(frame: TrialFrame, ptsUs: Long) { fed++ }
                override fun finish() = EncodedStream(
                    object : TrialFormat { override fun describe() = mapOf("mime" to codecName) },
                    List(fed) { EncodedSample(ByteArray(1), it * 33_333L, it == 0) },
                )
                override fun close() = Unit
            }
        }

        /** The mux leaves the codec name in the file so the decode-back can script per codec. */
        override fun mux(file: File, stream: EncodedStream) = file.writeText(stream.format.describe().getValue("mime"))

        override fun decodeBack(file: File, intent: TrialIntent): DecodedTrial {
            val frame = TrialPattern.base(intent.width, intent.height, intent.chroma)
            fun row(y: Int) = IntArray(intent.width) { frame.planes[y * intent.width + it].toInt() }
            val name = file.readText()
            return DecodedTrial(
                bitDepth = if (name == "eightbit") 8 else 10,
                cicp = Cicp.expected(TrialTransfer.HLG),
                ptsUs = List(EncoderTrialProbe.FRAMES) { it * 33_333L },
                rampRow = row(TrialPattern.rampRow(intent.height)),
                darkRow = row(TrialPattern.darkRow(intent.height)),
            )
        }
    }

    @Test
    fun stagesAreClassifiedAndTheFirstPassWins(): Unit = runBlocking {
        val dir = Files.createTempDirectory("trial").toFile()
        val store = EncoderTrialStore(File(dir, "device/encoder-trials.json"), "fp/1")
        val probe = EncoderTrialProbe(FakeCodecs(dir), TrialPattern(), store)

        val results = probe.trial(intent)
        val cfg = results[0] as TrialResult.Fail
        assertEquals(TrialResult.Stage.CONFIGURE, cfg.stage)
        assertFalse(cfg.transient)
        val busy = results[1] as TrialResult.Fail
        assertEquals(TrialResult.Stage.START, busy.stage)
        assertTrue(busy.transient)
        val eight = results[2] as TrialResult.Fail
        assertEquals(TrialResult.Stage.VERIFY, eight.stage)
        val good = results[3] as TrialResult.Pass
        assertEquals(10, good.decodedBitDepth)
        assertTrue(good.rampMonotonic)

        assertEquals(EncoderTrialGate.Enabled(good), EncoderTrialGate.of(results))
        assertEquals(EncoderTrialGate.Reason.BUSY, (EncoderTrialGate.of(listOf(busy)) as EncoderTrialGate.Disabled).reason)
        assertEquals(EncoderTrialGate.Verifying, EncoderTrialGate.of(null))

        // SURFACE input is an honest unwired fail, never stored.
        val surface = probe.trial(intent.copy(input = TrialInput.SURFACE, bitDepth = 10))
        assertTrue(surface.all { (it as TrialResult.Fail).diagnostic == EncoderTrialProbe.SURFACE_NOT_WIRED })
        assertNull(store.get("good", intent.copy(input = TrialInput.SURFACE)))
        dir.deleteRecursively()
    }

    @Test
    fun cacheKeyAndTransientResultsAreNeverStored(): Unit = runBlocking {
        val dir = Files.createTempDirectory("trial").toFile()
        val file = EncoderTrialStore.at(dir)
        assertEquals(File(dir, "device/encoder-trials.json"), file)
        val store = EncoderTrialStore(file, "fp/1")
        assertEquals("c2.x|fp/1|${intent.hash()}|${EncoderTrialProbe.PROBE_VERSION}", store.key("c2.x", intent))
        assertEquals(16, intent.hash().length)

        EncoderTrialProbe(FakeCodecs(dir), TrialPattern(), store).trial(intent)

        // A fresh store over the same file: hard verdicts survive, the transient one was never written.
        val reread = EncoderTrialStore(file, "fp/1")
        assertNull(reread.get("busy", intent))
        assertEquals(TrialResult.Stage.CONFIGURE, (reread.get("cfg", intent) as TrialResult.Fail).stage)
        assertTrue(reread.get("good", intent) is TrialResult.Pass)
        // Another ROM fingerprint never reads them.
        assertNull(EncoderTrialStore(file, "fp/2").get("good", intent))

        // bestFor answers from the cache: only the never-stored transient candidate is tried again.
        val counting = FakeCodecs(dir)
        val probe = EncoderTrialProbe(counting, TrialPattern(), reread)
        val best = probe.bestFor(intent)
        assertEquals("good", best?.codecName)
        assertEquals(listOf("busy"), counting.opened)
        dir.deleteRecursively()
    }
}
