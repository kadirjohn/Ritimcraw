package com.ritim.ritimcraw.update

import com.ritim.ritimcraw.ml.MlModelCatalog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

/** A network stack that refuses (missing INTERNET permission) must fail cleanly, never crash. */
class UpdateCheckerErrorTest {

    private val deniedHttp = object : UpdateHttp {
        override fun getText(url: String, headers: Map<String, String>): HttpTextResponse =
            throw SecurityException("Permission denied (missing INTERNET permission?)")

        override fun <T> stream(url: String, headers: Map<String, String>, block: (InputStream, Long) -> T): T =
            throw SecurityException("Permission denied (missing INTERNET permission?)")
    }

    private val prefs = object : UpdatePrefs {
        override fun etag(key: String): String? = null
        override fun cachedBody(key: String): String? = null
        override fun storeConditional(key: String, etag: String, body: String) {}
        override var rateLimitedUntilMs: Long = 0L
        override var lastCheckMs: Long = 0L
    }

    @Test
    fun securityExceptionBecomesError() {
        val checker = UpdateChecker(deniedHttp, prefs, "owner/repo", { 1L }, 36, { 1_000L })
        val r = checker.checkBlocking(Channel.STABLE)
        assertTrue(r.toString(), r is CheckResult.Error)
    }

    @Test
    fun placeholderCatalogEntryIsNotPublished() {
        assertFalse(MlModelCatalog.entries.first().published)
    }
}
