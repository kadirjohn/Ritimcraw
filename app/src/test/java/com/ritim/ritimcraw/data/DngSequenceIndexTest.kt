package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.engine.DngSequence
import com.ritim.ritimcraw.engine.WavBinding
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** WP 7.3 acceptance: index file round-trip; grouping in a folder with several sequences. */
class DngSequenceIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun indexRoundTripsThroughTheFileAndRejectsCorruption() {
        val index = DngSequenceIndex(
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FA001",
            entries = listOf(
                DngIndexEntry(1, "primary:DCIM/A001/A001_C001_000001.dng", 12_582_912, 1_764_000_000_000),
                DngIndexEntry(2, "primary:DCIM/A001/A001_C001_000002.dng", 12_582_913, 1_764_000_000_041),
                DngIndexEntry(5, "primary:DCIM/A001/çekim_🎬_000005.dng", 12_582_914, 1_764_000_000_166),
            ),
            fpsNum = 24000, fpsDen = 1001, width = 4096, height = 2160, cfa = 2,
            compression = 7, bitsPerSample = 12,
            timecode = byteArrayOf(0x01, 0x00, 0x30, 0x10, 0, 0, 0, 0),
            gapPolicy = DngGapPolicy.BLACK,
            wavDocId = "primary:DCIM/A001/A001_C001.wav",
        )
        val file = DngSequenceIndex.fileFor(tmp.root, "src-42")
        assertEquals("sources/src-42/dngseq.idx", file.relativeTo(tmp.root).path)
        DngSequenceIndex.write(file, index)
        val back = DngSequenceIndex.read(file)
        assertEquals(index, back)
        // HOLD/BLACK span frames 1..5 with the two missing slots at -1.
        assertArrayEquals(intArrayOf(0, 1, -1, -1, 2), back!!.slotToFile())
        assertArrayEquals(IntArray(0), back.copy(gapPolicy = DngGapPolicy.SKIP).slotToFile())

        val bytes = file.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x5A).toByte()
        file.writeBytes(bytes)
        assertNull("a corrupt index reads as absent (re-index)", DngSequenceIndex.read(file))
    }

    @Test
    fun folderWithSeveralSequencesGroupsEachOnItsOwn() {
        val names = listOf(
            "A001_C002_000010.dng", "A001_C001_000003.dng", "A001_C001_000001.DNG",
            "A001_C002_000011.dng", "A001_C001_000002.dng", "A001_C002_000013.dng",
            "A001_C002_000012.dng", "A001_C001.wav", "IMG_0001.dng", "notes.txt",
            "B_0001.dng", "B_1.dng", "cover.dng",
        )
        val scan = DngSequence.groupFolder(names)
        assertEquals(listOf("A001_C002_", "A001_C001_", "B_"), scan.candidates.map { it.prefix })

        val c2 = scan.candidates[0]
        assertEquals(listOf(10L, 11L, 12L, 13L), c2.frames!!.frames.map { it.frameNumber })
        assertEquals(WavBinding.None, c2.wav)

        val c1 = scan.candidates[1]
        assertEquals(listOf("A001_C001_000001.DNG", "A001_C001_000002.dng", "A001_C001_000003.dng"),
            c1.frames!!.frames.map { it.fileName })
        assertEquals(WavBinding.One("A001_C001.wav"), c1.wav)

        // B_0001 and B_1 claim the same slot: rejected on its own candidate, not the folder.
        val b = scan.candidates[2]
        assertTrue(!b.isValid)
        assertEquals(1L, b.error?.duplicateSlots?.single()?.frameNumber ?: fail())

        assertEquals(listOf("IMG_0001.dng"), scan.stills)
        assertEquals(listOf("cover.dng"), scan.unparsed)
    }
}
