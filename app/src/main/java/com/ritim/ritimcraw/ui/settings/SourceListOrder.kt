package com.ritim.ritimcraw.ui.settings

import com.ritim.ritimcraw.data.SourceRecord

/**
 * The Sources list's ordering rule (brief 04 storage, A3: "son
 * kullanılan üstte"): the LAST-USED source floats to the top, every
 * other source keeps the store's save order. Pure and JVM-tested —
 * the screen stays a thin shell over it (the LibrarySort shape).
 */
object SourceListOrder {

    /**
     * Reorders [sources] so the [lastUsedUri] entry (when present in
     * the list) comes FIRST; the rest keep their order. A null or
     * unknown last-used uri (a removed source, a first run) returns
     * the list unchanged.
     */
    fun reorder(sources: List<SourceRecord>, lastUsedUri: String?): List<SourceRecord> {
        if (lastUsedUri == null) return sources
        val index = sources.indexOfFirst { it.uri == lastUsedUri }
        if (index <= 0) return sources // unknown or already first
        return listOf(sources[index]) + sources.filterIndexed { i, _ -> i != index }
    }
}
