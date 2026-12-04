package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** WP 9.4 acceptance: format -> option visibility (and the device gates of the format list). */
class PhotoExportModelTest {

    @Test
    fun each_format_shows_its_own_options() {
        assertEquals(
            setOf(PhotoExportOption.GRADE_MODE, PhotoExportOption.QUALITY),
            PhotoExportModel.options(PhotoExportFormat.JPEG),
        )
        assertEquals(
            setOf(PhotoExportOption.GRADE_MODE, PhotoExportOption.QUALITY, PhotoExportOption.HDR_TRANSFER),
            PhotoExportModel.options(PhotoExportFormat.ULTRA_HDR),
        )
        assertEquals(setOf(PhotoExportOption.GRADE_MODE), PhotoExportModel.options(PhotoExportFormat.PNG))
        assertEquals(emptySet<PhotoExportOption>(), PhotoExportModel.options(PhotoExportFormat.DNG))
        assertEquals(setOf(PhotoExportOption.STACK), PhotoExportModel.options(PhotoExportFormat.STACKED_DNG))
    }

    @Test
    fun ultra_hdr_is_disabled_with_a_reason_below_api_35_and_avif_hidden_until_probed() {
        val api34 = PhotoExportModel.formats(apiLevel = 34)
        val ultra34 = api34.first { it.format == PhotoExportFormat.ULTRA_HDR }
        assertEquals(PhotoExportUnavailable.NEEDS_ANDROID_15, ultra34.unavailable)
        assertFalse(api34.any { it.format == PhotoExportFormat.AVIF_HDR })
        assertEquals(PhotoExportFormat.JPEG, PhotoExportModel.resolve(PhotoExportFormat.ULTRA_HDR, api34))

        val api35 = PhotoExportModel.formats(apiLevel = 35)
        assertNull(api35.first { it.format == PhotoExportFormat.ULTRA_HDR }.unavailable)
        assertEquals(
            listOf(
                PhotoExportFormat.JPEG, PhotoExportFormat.ULTRA_HDR, PhotoExportFormat.PNG,
                PhotoExportFormat.DNG, PhotoExportFormat.STACKED_DNG,
            ),
            api35.map { it.format },
        )
        // WP 9.3's probe result slots AVIF in after Ultra HDR.
        assertEquals(
            PhotoExportFormat.AVIF_HDR,
            PhotoExportModel.formats(apiLevel = 36, avif = AvifChoice.Encoder("c2.test.av1.encoder", hardware = true))[2].format,
        )
    }
}
