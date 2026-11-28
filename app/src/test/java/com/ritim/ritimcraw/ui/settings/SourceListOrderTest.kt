package com.ritim.ritimcraw.ui.settings

import com.ritim.ritimcraw.data.SourceKind2
import com.ritim.ritimcraw.data.SourceRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Sources list's ordering rule (brief 04 storage, A3): the last
 * used source floats to the top, the store's save order otherwise.
 */
class SourceListOrderTest {

    private fun rec(uri: String) = SourceRecord(uri, uri, SourceKind2.DEVICE)

    @Test
    fun the_last_used_source_floats_to_the_top() {
        val sources = listOf(rec("a"), rec("b"), rec("c"))
        assertEquals(
            listOf(rec("c"), rec("a"), rec("b")),
            SourceListOrder.reorder(sources, "c"),
        )
    }

    @Test
    fun an_already_first_source_stays_put() {
        val sources = listOf(rec("a"), rec("b"))
        assertEquals(sources, SourceListOrder.reorder(sources, "a"))
    }

    @Test
    fun a_null_last_used_keeps_the_save_order() {
        val sources = listOf(rec("a"), rec("b"))
        assertEquals(sources, SourceListOrder.reorder(sources, null))
    }

    @Test
    fun an_unknown_last_used_keeps_the_save_order() {
        val sources = listOf(rec("a"), rec("b"))
        assertEquals(sources, SourceListOrder.reorder(sources, "removed"))
    }

    @Test
    fun an_empty_list_stays_empty() {
        assertEquals(emptyList<SourceRecord>(), SourceListOrder.reorder(emptyList(), "a"))
    }
}
