package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.audio.AudioStore
import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.SubtitleCueWire
import com.ritim.ritimcraw.data.text.TextCue
import com.ritim.ritimcraw.data.timeline.TimelineStore
import com.ritim.ritimcraw.export.ExportJob
import com.ritim.ritimcraw.export.ExportReport
import com.ritim.ritimcraw.export.ExportStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * WP 1.0 (docs/TIMELINE_REFRESH_PLAN.md D16): ONE correct JSON string writer.
 * Every output below is checked by [StrictJson] (RFC 8259, raw control
 * characters rejected), not by the app's own lenient [JsonParser].
 */
class JsonWireTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun resetGate() = ProjectFile.resetForTest()

    @After
    fun resetGateAfter() = ProjectFile.resetForTest()

    private fun strictRoundTrip(s: String): String {
        val q = JsonWire.quote(s)
        return StrictJson.parse(q) as String
    }

    // ------------------------------------------------------------ the escaper

    @Test
    fun empty_and_plain() {
        assertEquals("\"\"", JsonWire.quote(""))
        assertEquals("\"abc\"", JsonWire.quote("abc"))
        assertEquals("", strictRoundTrip(""))
    }

    @Test
    fun quote_and_backslash() {
        assertEquals("\"q\\\"b\\\\\"", JsonWire.quote("q\"b\\"))
        assertEquals("\"\\\\\\\\\"", JsonWire.quote("\\\\"))
        assertEquals("q\"b\\", strictRoundTrip("q\"b\\"))
    }

    @Test
    fun short_escapes() {
        assertEquals("\"a\\nb\"", JsonWire.quote("a\nb"))
        assertEquals("\"a\\rb\"", JsonWire.quote("a\rb"))
        assertEquals("\"a\\tb\"", JsonWire.quote("a\tb"))
        assertEquals("\"a\\bb\"", JsonWire.quote("a\bb"))
        assertEquals("\"a\\fb\"", JsonWire.quote("a\u000Cb"))
    }

    @Test
    fun every_control_character_0x00_to_0x1f_is_escaped_and_round_trips() {
        for (code in 0x00..0x1F) {
            val s = "x" + code.toChar() + "y"
            val q = JsonWire.quote(s)
            assertTrue("0x%02x raw in output".format(code), q.none { it.code < 0x20 })
            assertEquals("0x%02x round trip".format(code), s, StrictJson.parse(q))
        }
        // the non-short ones use the lower-case 4-digit form
        assertEquals("\"\\u0000\"", JsonWire.quote("\u0000"))
        assertEquals("\"\\u001f\"", JsonWire.quote("\u001F"))
        assertEquals("\"\\u000b\"", JsonWire.quote("\u000B"))
        // the whole range in ONE string
        val all = (0x00..0x1F).map { it.toChar() }.joinToString("")
        assertEquals(all, strictRoundTrip(all))
    }

    @Test
    fun above_0x1f_is_written_as_is() {
        assertEquals("\"\u007f\"", JsonWire.quote("\u007f"))
        assertEquals("\"çğıöşü İ\"", JsonWire.quote("çğıöşü İ"))
        assertEquals("\"/\"", JsonWire.quote("/")) // '/' is never escaped
        assertEquals("\"\u2028\u2029\"", JsonWire.quote("\u2028\u2029"))
    }

    @Test
    fun surrogate_pairs_stay_as_is() {
        val emoji = "a\uD83C\uDFACb \uD83D\uDE00" // 🎬 😀
        assertEquals("\"$emoji\"", JsonWire.quote(emoji))
        assertEquals(emoji, strictRoundTrip(emoji))
        // the app's own parser agrees
        assertEquals(emoji, JsonParser(JsonWire.quote(emoji)).parseValue())
    }

    @Test
    fun long_mixed_text() {
        val sb = StringBuilder()
        repeat(5000) { i ->
            sb.append("line ").append(i).append(": \"quoted\" \\ path\\to\tTAB\r\n")
            sb.append('\u0001').append("emoji \uD83C\uDFAC")
        }
        val s = sb.toString()
        val q = JsonWire.quote(s)
        assertTrue(q.none { it.code < 0x20 })
        assertEquals(s, StrictJson.parse(q))
        assertEquals(s, JsonParser(q).parseValue())
    }

    @Test
    fun quoteTo_appends_the_same_text() {
        val sb = StringBuilder("[")
        JsonWire.quoteTo("a\nb", sb)
        sb.append(']')
        assertEquals("[" + JsonWire.quote("a\nb") + "]", sb.toString())
    }

    @Test
    fun every_house_copy_now_agrees_with_the_one_writer() {
        val tricky = "a\"b\\c\nd\re\tf\u0000g\u001fh\uD83C\uDFAC"
        assertEquals(JsonWire.quote(tricky), ProjectJson.quote(tricky))
        val cue = StyledCue(TextCue(0, 1_000_000, tricky, tricky), CueStyle.DEFAULT)
        val rendered = SubtitleCueWire.render(cue)
        assertTrue(StrictJson.isValid(rendered))
        assertTrue(rendered.contains(JsonWire.quote(tricky)))
    }

    // ----------------- the app's own reader still decodes it (round trip)

    @Test
    fun app_parser_reads_back_the_same_string() {
        val samples = listOf(
            "", "plain", "a\nb", "a\r\nb", "tab\there", "q\"b\\", "\u0000\u0001\u001f",
            "ERROR: 0:52: 'foo' : undeclared identifier\nERROR: 1 compilation errors.\n",
            "\uD83C\uDFAC",
        )
        for (s in samples) {
            assertEquals(s, JsonParser(JsonWire.quote(s)).parseValue())
            assertEquals(s, JsonParser2(JsonWire.quote(s)).parseValue())
        }
    }

    // ------------- a valid file stays valid after an unrelated store write

    private fun install(name: String): File {
        val text = (javaClass.classLoader!!.getResourceAsStream("fixtures/project/$name")
            ?: error("fixture missing: $name")).use { String(it.readBytes(), Charsets.UTF_8) }
        val f = File(tmp.newFolder(), "project.json")
        f.writeText(text, Charsets.UTF_8)
        return f
    }

    @Test
    fun withSection_keeps_a_valid_file_strictly_valid() {
        val escaped = (javaClass.classLoader!!.getResourceAsStream("fixtures/project/device_project_anonymised_escaped.json")!!)
            .use { String(it.readBytes(), Charsets.UTF_8) }
        assertTrue("fixture precondition", StrictJson.isValid(escaped))
        val before = StrictJson.parse(escaped) as Map<*, *>

        // Re-write an unrelated section: everything else goes through renderRaw -> quote.
        val after = ProjectJson.withSection(escaped, "metadata", "{\"version\":1}", 2)
        assertTrue("strict-valid after withSection", StrictJson.isValid(after))
        val a = StrictJson.parse(after) as Map<*, *>
        for ((k, v) in before) if (k != "metadata" && k != "version") assertEquals("section $k", v, a[k])
    }

    @Test
    fun a_raw_legacy_file_is_read_then_healed_by_the_first_write() {
        val raw = (javaClass.classLoader!!.getResourceAsStream("fixtures/project/device_project_anonymised.json")!!)
            .use { String(it.readBytes(), Charsets.UTF_8) }
        assertFalse("legacy fixture is invalid for a strict reader", StrictJson.isValid(raw))
        val healed = ProjectJson.withSection(raw, "metadata", "{\"version\":1}", 2)
        assertTrue(StrictJson.isValid(healed))
        // identical data to the escaped twin
        val escaped = (javaClass.classLoader!!.getResourceAsStream("fixtures/project/device_project_anonymised_escaped.json")!!)
            .use { String(it.readBytes(), Charsets.UTF_8) }
        val viaEscaped = ProjectJson.withSection(escaped, "metadata", "{\"version\":1}", 2)
        assertEquals(viaEscaped, healed)
    }

    @Test
    fun a_store_save_over_the_device_fixture_yields_strict_json() {
        for (name in listOf("device_project_anonymised.json", "device_project_anonymised_escaped.json")) {
            val f = install(name)
            TimelineStore(f).save(TimelineStore(f).load())
            val t = f.readText(Charsets.UTF_8)
            assertTrue("$name strict-valid after a timeline save", StrictJson.isValid(t))
            AudioStore(f).save(AudioStore(f).load())
            assertTrue("$name strict-valid after an audio save", StrictJson.isValid(f.readText(Charsets.UTF_8)))
        }
    }

    // ------------------- the four real-world producers, end to end

    @Test
    fun multiline_text_clip_round_trips_and_stays_valid() {
        val f = install("timeline_v1_multi_clip_captions.json")
        val p = TimelineStore(f).load()
        val title = "Line 1\nLine \"2\"\n\tindented \\ back\r\nend"
        TimelineStore(f).save(p.copy(clips = p.clips.map { if (it.id == "c-title") it.copy(text = title) else it }))
        val t = f.readText(Charsets.UTF_8)
        assertTrue(StrictJson.isValid(t))
        assertEquals(title, TimelineStore(f).load().clip("c-title")!!.text)
    }

    @Test
    fun subtitle_cue_survives_an_unrelated_store_write_still_escaped() {
        val f = install("timeline_v1_multi_clip_captions.json")
        assertTrue(f.readText(Charsets.UTF_8).contains("Line one\\nLine two"))
        AudioStore(f).save(AudioStore(f).load())
        val t = f.readText(Charsets.UTF_8)
        assertTrue("cue newline stays escaped", t.contains("Line one\\nLine two"))
        assertTrue(StrictJson.isValid(t))
        assertEquals(
            "Line one\nLine two",
            TimelineStore(f).load().clip("c-1")!!.subtitleCues!![0].cue.cleanText,
        )
    }

    @Test
    fun export_report_with_a_shader_error_round_trips_and_stays_valid() {
        val shaderLog = "ERROR: 0:52: 'x' : undeclared identifier\nERROR: 0:60: '}' : syntax error\n" +
            "\tat \"main\" \\ line 3\r\nERROR: 3 compilation errors. No code generated."
        val report = ExportReport(
            encoder = "c2.qti.\"avc\".encoder", hardware = true, mime = "video/avc",
            width = 1920, height = 1080, fps = 24.0, bitDepth = 8, rateMode = "VBR", profile = null,
            keyframeSec = 1f, requestedBps = 10_000_000, audioKbps = 192, fileBytes = null, durationSec = null,
            steps = listOf(shaderLog, "second\nstep"), issues = listOf("KIND:a,b"),
        )
        val f = File(tmp.newFolder(), "project.json")
        ExportStore(f).add(
            ExportJob(
                id = "j1", sourceId = "s1", snapshot = GradeK(), target = com.ritim.ritimcraw.export.Target.MP4,
                state = com.ritim.ritimcraw.export.State.FAILED, detail = shaderLog, outputName = "a\nb.mp4",
                report = report,
            ),
        )
        val t = f.readText(Charsets.UTF_8)
        assertTrue(StrictJson.isValid(t))
        val job = ExportStore(f).all().single()
        assertEquals(shaderLog, job.detail)
        assertEquals("a\nb.mp4", job.outputName)
        assertEquals(listOf(shaderLog, "second\nstep"), job.report!!.steps)
        // an unrelated write keeps it valid
        AudioStore(f).save(AudioStore(f).load())
        assertTrue(StrictJson.isValid(f.readText(Charsets.UTF_8)))
        assertEquals(shaderLog, ExportStore(f).all().single().detail)
    }
}
