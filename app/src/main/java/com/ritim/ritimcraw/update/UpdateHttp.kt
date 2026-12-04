package com.ritim.ritimcraw.update

import android.content.Context
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The tiny HTTP surface the updater needs (WP 12.1). An interface so the
 * checker and downloader logic runs on the JVM against a fake; the real
 * implementation is plain [HttpURLConnection] (no networking library).
 * HTTPS only: a plain `http://` URL is refused before any connection.
 */
interface UpdateHttp {

    /** A GET whose body is read whole as UTF-8 text. Header names are lowercase. */
    fun getText(url: String, headers: Map<String, String>): HttpTextResponse

    /**
     * A streaming GET. [block] runs only on a 2xx response with the body
     * stream and the declared content length (-1 when unknown); any other
     * status throws [UpdateException].
     */
    fun <T> stream(url: String, headers: Map<String, String>, block: (InputStream, Long) -> T): T
}

data class HttpTextResponse(
    val code: Int,
    /** Lowercase header name → first value. */
    val headers: Map<String, String>,
    val body: String,
)

/** Persisted checker state (ETag cache + rate-limit backoff). */
interface UpdatePrefs {
    fun etag(key: String): String?
    fun cachedBody(key: String): String?
    fun storeConditional(key: String, etag: String, body: String)
    var rateLimitedUntilMs: Long
    var lastCheckMs: Long
}

internal class UrlConnectionHttp(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : UpdateHttp {

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection {
        val u = URL(url)
        if (u.protocol != "https") throw UpdateException("refusing non-https url")
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeoutMs
        // https → https redirects (GitHub asset → CDN) are followed by
        // HttpURLConnection itself; it never follows a protocol change.
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return c
    }

    private fun HttpURLConnection.lowerHeaders(): Map<String, String> =
        headerFields.orEmpty().entries
            .filter { it.key != null && !it.value.isNullOrEmpty() }
            .associate { it.key.lowercase() to it.value.first() }

    override fun getText(url: String, headers: Map<String, String>): HttpTextResponse {
        val c = open(url, headers)
        try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.use { s ->
                // update.json and release listings are small; cap defends memory.
                val bytes = s.readNBytes(MAX_TEXT_BYTES + 1)
                if (bytes.size > MAX_TEXT_BYTES) throw UpdateException("response too large")
                String(bytes, Charsets.UTF_8)
            } ?: ""
            return HttpTextResponse(code, c.lowerHeaders(), body)
        } finally {
            c.disconnect()
        }
    }

    override fun <T> stream(url: String, headers: Map<String, String>, block: (InputStream, Long) -> T): T {
        val c = open(url, headers)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw UpdateException("download http $code")
            return c.inputStream.use { block(it, c.contentLengthLong) }
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val USER_AGENT = "Ritimcraw-Updater"
        private const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    }
}

internal class SharedUpdatePrefs(context: Context) : UpdatePrefs {
    private val sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun etag(key: String): String? = sp.getString("etag.$key", null)
    override fun cachedBody(key: String): String? = sp.getString("body.$key", null)
    override fun storeConditional(key: String, etag: String, body: String) {
        sp.edit().putString("etag.$key", etag).putString("body.$key", body).apply()
    }

    override var rateLimitedUntilMs: Long
        get() = sp.getLong("rateLimitedUntil", 0L)
        set(v) = sp.edit().putLong("rateLimitedUntil", v).apply()

    override var lastCheckMs: Long
        get() = sp.getLong("lastCheck", 0L)
        set(v) = sp.edit().putLong("lastCheck", v).apply()

    private companion object {
        const val FILE = "ritim_updater"
    }
}
