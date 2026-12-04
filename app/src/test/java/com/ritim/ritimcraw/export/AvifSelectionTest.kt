package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** WP 9.3 acceptance: AV1 trial results -> the AVIF row (checking / available / hidden). */
class AvifSelectionTest {

    private fun pass(name: String) = TrialResult.Pass(
        codecName = name, outFormat = emptyMap(), decodedBitDepth = 10,
        cicp = Cicp.expected(TrialTransfer.PQ), rampMonotonic = true, ms = 1,
    )

    private fun avifRow(choice: AvifChoice?) =
        PhotoExportModel.formats(apiLevel = 35, avif = choice).firstOrNull { it.format == PhotoExportFormat.AVIF_HDR }

    @Test
    fun trial_verdict_decides_the_avif_row() {
        val hw = setOf("c2.vendor.av1.encoder")
        val candidates = listOf("c2.vendor.av1.encoder", "c2.android.av1.encoder")

        // Still running: listed, disabled with the "checking" reason.
        val checking = AvifChoice.of(candidates, best = null, finished = false, isHardware = hw::contains)
        assertEquals(AvifChoice.Checking, checking)
        assertEquals(PhotoExportUnavailable.CHECKING, avifRow(checking)!!.unavailable)

        // A pass: that encoder (and its side) is used, the row is enabled after Ultra HDR.
        val sw = AvifChoice.of(candidates, pass("c2.android.av1.encoder"), finished = true, isHardware = hw::contains)
        assertEquals(AvifChoice.Encoder("c2.android.av1.encoder", hardware = false), sw)
        assertEquals(true, avifRow(sw)!!.enabled)
        assertEquals(PhotoExportFormat.AVIF_HDR, PhotoExportModel.formats(35, sw)[2].format)

        // Every candidate failed, or no AV1 encoder at all, or never asked: hidden.
        val failed = AvifChoice.of(candidates, best = null, finished = true, isHardware = hw::contains)
        assertEquals(AvifChoice.Unavailable(AvifChoice.Reason.FAILED), failed)
        val none = AvifChoice.of(emptyList(), best = null, finished = true, isHardware = hw::contains)
        assertEquals(AvifChoice.Unavailable(AvifChoice.Reason.NO_ENCODER), none)
        for (hidden in listOf(failed, none, null)) assertEquals(null, avifRow(hidden))

        // A picked AVIF falls back once the row is gone; the job is always PQ.
        assertEquals(PhotoExportFormat.JPEG, PhotoExportModel.resolve(PhotoExportFormat.AVIF_HDR, PhotoExportModel.formats(35, failed)))
        assertFalse(PhotoExportOption.HDR_TRANSFER in PhotoExportModel.options(PhotoExportFormat.AVIF_HDR))
        assertEquals(
            StillExportSettings(StillFormat.AVIF, HdrDelivery.PQ, 90),
            PhotoExportRequest(PhotoExportFormat.AVIF_HDR, hdr = HdrDelivery.HLG, quality = 90).stillSettings(),
        )
    }
}
