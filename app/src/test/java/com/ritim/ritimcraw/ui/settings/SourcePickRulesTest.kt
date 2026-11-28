package com.ritim.ritimcraw.ui.settings

import com.ritim.ritimcraw.data.SourceKind2
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The add-source pick's pure rules (brief 04 storage, A2): the type a
 * landed tree pick maps onto — primary volume = device, anything else
 * (a USB SSD, an SD card, a provider tree) = external.
 */
class SourcePickRulesTest {

    @Test
    fun a_primary_volume_tree_reads_device() {
        assertEquals(
            SourceKind2.DEVICE,
            SourcePickRules.kindOf(
                "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMotionCam",
            ),
        )
    }

    @Test
    fun a_removable_volume_tree_reads_external() {
        // The SAF volume id of a USB/OTG SSD: a hex uuid, not "primary".
        assertEquals(
            SourceKind2.EXTERNAL,
            SourcePickRules.kindOf(
                "content://com.android.externalstorage.documents/tree/1111-2222%3ASSD%2FMotionCam",
            ),
        )
    }

    @Test
    fun an_sd_card_uuid_volume_reads_external() {
        assertEquals(
            SourceKind2.EXTERNAL,
            SourcePickRules.kindOf(
                "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3ADCIM",
            ),
        )
    }

    @Test
    fun a_non_storage_provider_tree_reads_external() {
        // A DocumentsProvider that is not the phone's own storage (the
        // honest default — never claims "device" for a cloud tree).
        assertEquals(
            SourceKind2.EXTERNAL,
            SourcePickRules.kindOf("content://com.some.provider.documents/tree/abc"),
        )
    }

    @Test
    fun a_query_suffix_is_ignored() {
        assertEquals(
            SourceKind2.DEVICE,
            SourcePickRules.kindOf(
                "content://com.android.externalstorage.documents/tree/primary%3ADoc?extra=1",
            ),
        )
    }
}
