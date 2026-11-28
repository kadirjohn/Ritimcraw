package com.ritim.ritimcraw.ui.settings

import com.ritim.ritimcraw.data.SourceKind2

/**
 * The add-source pick's pure rules (brief 04 storage, A2): how a landed
 * SAF tree pick maps onto the saved record's fields — the TYPE from the
 * tree's own volume story, the NAME from its folder segment. Pure and
 * JVM-tested; the picker (AppNav) calls these so the record is built by
 * ONE rule, not by UI string surgery.
 */
object SourcePickRules {

    /**
     * The pick's type (A1: Cihaz / Harici): a tree whose document id
     * starts with the PRIMARY volume's marker ("primary:") is a DEVICE
     * folder; every other volume (a USB SSD's "1111-2222:", an SD
     * card's uuid, a DocumentsProvider's own authority) reads as
     * EXTERNAL — the honest default for removable media, and a provider
     * tree (Drive, Downloads provider) is at least not the phone's own
     * storage. The RAW tree uri string carries the document id as its
     * last path segment (percent-encoded).
     */
    fun kindOf(treeUri: String): SourceKind2 {
        val noQuery = treeUri.substringBefore('?')
        val last = percentDecode(noQuery.substringAfterLast('/'))
        return if (last.startsWith("primary:")) SourceKind2.DEVICE else SourceKind2.EXTERNAL
    }

    /** Decodes %XX escapes; a malformed escape passes through as-is. */
    private fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar())
                    i += 3
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }
}
