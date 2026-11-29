package com.ritim.ritimcraw

import com.ritim.ritimcraw.data.ShareIntents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * F-01's manifest cross-lock: the three intent-filters the manifest
 * declares (SEND / SEND_MULTIPLE / VIEW) and the MIME set each one
 * claims are LOCKED against [ShareIntents.CLAIMED_MIMES] — the pure
 * rules and the manifest can never drift apart silently (a filter that
 * claims a type the code refuses to sniff, or a claimed type missing
 * from a filter, both surface here). The [ProguardKeepRulesTest]/
 * [StringsParityTest] shape: a source-scanning JVM test with the
 * walk-up file location, regex-level parsing (no Android resource
 * machinery on the JVM), and a RED path that names what drifted.
 *
 * What each assertion proves:
 *  - the activity declares singleTop (a WARM share lands in
 *    onNewIntent, never a recreate — the editor state survives);
 *  - exactly three share/open filters exist, with the right actions
 *    and CATEGORY_DEFAULT on every one (a filter without DEFAULT
 *    never resolves an implicit share);
 *  - SEND and SEND_MULTIPLE claim EXACTLY the claimed set (mime only);
 *  - VIEW claims the SAME set AND the content scheme AND
 *    CATEGORY_BROWSABLE, and ONLY the content scheme ([R-T8]: a
 *    content URI does not have to carry the file name, so a
 *    pathPattern can never be the sole filter; the app has no business
 *    reading file:// paths directly);
 *  - NO filter anywhere uses pathPattern/pathSuffix/pathExtension —
 *    the [R-T8] rule that extras/ClipData-only intents still match.
 */
class ShareManifestTest {

    // ---- the manifest source, walk-up located --------------------------

    private fun manifest(): File {
        val suffixes = listOf(
            "src/main/AndroidManifest.xml",
            "app/src/main/AndroidManifest.xml",
        )
        val candidates = mutableListOf<File>()
        var dir: File? = File(".").absoluteFile.canonicalFile
        var depth = 0
        while (dir != null && depth < 8) {
            for (suffix in suffixes) {
                val candidate = File(dir, suffix)
                candidates.add(candidate)
                if (candidate.isFile) return candidate
            }
            dir = dir.parentFile
            depth++
        }
        throw AssertionError(
            "cannot locate AndroidManifest.xml; tried " +
                candidates.joinToString(", ") { it.absolutePath },
        )
    }

    private fun manifestText(): String = manifest().readText()

    // ---- intent-filter parsing (regex level, no XML machinery) ----------

    /** Every <intent-filter>...</intent-filter> block's inner text. */
    private fun filters(): List<String> =
        Regex("""<intent-filter[^>]*>(.*?)</intent-filter>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(manifestText())
            .map { it.groupValues[1] }
            .toList()

    /** The share/open filters: the ones declaring one of the F-01 actions. */
    private fun shareFilters(): List<String> = filters().filter { body ->
        ShareIntents.ACTIONS.any { action ->
            """<action android:name="$action" />""".toRegex().containsMatchIn(body)
        }
    }

    private fun actionsOf(filter: String): List<String> =
        Regex("""<action android:name="([^"]+)" />""").findAll(filter).map { it.groupValues[1] }.toList()

    private fun categoriesOf(filter: String): List<String> =
        Regex("""<category android:name="([^"]+)" />""").findAll(filter).map { it.groupValues[1] }.toList()

    private fun mimesOf(filter: String): List<String> =
        Regex("""<data android:mimeType="([^"]+)" />""").findAll(filter).map { it.groupValues[1] }.toList()

    private fun schemesOf(filter: String): List<String> =
        Regex("""<data android:scheme="([^"]+)" />""").findAll(filter).map { it.groupValues[1] }.toList()

    // ---- the lock --------------------------------------------------------

    @Test
    fun the_activity_is_single_top_so_a_warm_share_never_recreates() {
        val activity = Regex("""<activity[^>]*android:name=".MainActivity"[^>]*>""")
            .find(manifestText())?.value
            ?: throw AssertionError("MainActivity's <activity> tag not found")
        assertTrue(
            "MainActivity must declare android:launchMode=\"singleTop\" (F-01: a warm share " +
                "delivery lands in onNewIntent, never a recreate — the editor state survives)",
            """android:launchMode="singleTop"""".toRegex().containsMatchIn(activity),
        )
    }

    @Test
    fun exactly_three_share_filters_exist_with_the_right_actions() {
        val filters = shareFilters()
        assertEquals(
            "expected exactly the SEND / SEND_MULTIPLE / VIEW filters, found " +
                filters.map { actionsOf(it) },
            3,
            filters.size,
        )
        val actions = filters.flatMap { actionsOf(it) }.toSet()
        assertEquals(ShareIntents.ACTIONS, actions)
    }

    @Test
    fun every_share_filter_declares_category_default() {
        // Without CATEGORY_DEFAULT an implicit share (chooser resolution)
        // never matches the component.
        shareFilters().forEach { filter ->
            val actions = actionsOf(filter)
            assertTrue(
                "filter for $actions must declare " +
                    "android.intent.category.DEFAULT (implicit shares resolve on it)",
                "android.intent.category.DEFAULT" in categoriesOf(filter),
            )
        }
    }

    @Test
    fun send_and_send_multiple_claim_exactly_the_claimed_mimes() {
        ShareIntents.ACTIONS.filter { it != "android.intent.action.VIEW" }.forEach { action ->
            val filter = shareFilters().first { actionsOf(it).contains(action) }
            val mimes = mimesOf(filter).toSet()
            assertEquals(
                "the $action filter's MIME set drifted from ShareIntents.CLAIMED_MIMES " +
                    "(claimed: ${mimes.sorted()}, expected: ${ShareIntents.CLAIMED_MIMES.sorted()})",
                ShareIntents.CLAIMED_MIMES,
                mimes,
            )
        }
    }

    @Test
    fun view_claims_the_same_mimes_plus_the_content_scheme() {
        val view = shareFilters().first { actionsOf(it).contains("android.intent.action.VIEW") }
        assertEquals(
            "the VIEW filter's MIME set drifted from the SEND filters' claimed set",
            ShareIntents.CLAIMED_MIMES,
            mimesOf(view).toSet(),
        )
        assertEquals(
            "the VIEW filter must declare ONLY the content scheme ([R-T8]: no file:// reads; " +
                "a content URI carries no file name so pathPattern can never be the sole filter)",
            listOf("content"),
            schemesOf(view),
        )
        assertTrue(
            "the VIEW filter also declares CATEGORY_BROWSABLE (the standard VIEW pair)",
            "android.intent.category.BROWSABLE" in categoriesOf(view),
        )
    }

    @Test
    fun no_filter_anywhere_uses_path_or_extension_matching() {
        // The [R-T8] rule: a pathPattern/pathSuffix/pathExtension filter
        // would MISS every intent that carries its URI in extras or
        // ClipData only (ACTION_SEND does exactly that).
        val pathish = Regex("""android:path(Pattern|Suffix|Prefix)|android:path\b""")
        val hits = filters().filter { pathish.containsMatchIn(it) }
        assertTrue(
            "intent-filters must not use path/extension matching (R-T8: extras/ClipData-only " +
                "intents would never match; the byte gate decides acceptance, the mime only " +
                "claims): ${hits.map { actionsOf(it) }}",
            hits.isEmpty(),
        )
    }

    @Test
    fun the_filters_do_not_claim_more_than_the_sniff_can_accept() {
        // The cross-lock's other direction: nothing in the manifest
        // claims a type ShareIntents.isClaimedMime would refuse — a
        // claimed-but-refused type would be a guaranteed bad UX (the
        // user picks us, we reject the file).
        shareFilters().flatMap { mimesOf(it) }.forEach { mime ->
            assertTrue(
                "the manifest claims $mime but ShareIntents refuses it",
                ShareIntents.isClaimedMime(mime),
            )
        }
    }
}
