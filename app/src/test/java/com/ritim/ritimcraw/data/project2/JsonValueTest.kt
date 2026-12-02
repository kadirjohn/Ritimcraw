package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.StrictJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class JsonValueTest {

    @Test
    fun numbersRoundTripLosslessly() {
        val src = """{"a": 3, "b": 3.0, "c": 12345678901234567890, "d": -0.5e-3, "e": 1E+2}"""
        val v = JsonValues.parse(src) as JsonValue.Obj
        val out = JsonValues.render(v)
        assertEquals(v, JsonValues.parse(out))
        assertTrue(out.contains("12345678901234567890"))
        assertTrue(out.contains("\"a\": 3,"))
        assertTrue(out.contains("\"b\": 3.0,"))
        assertTrue(StrictJson.isValid(out))
    }

    @Test
    fun orderAndNestingPreserved() {
        val v = JsonValues.parse("""{"z":[1,{"y":null,"x":[]}],"a":{}}""") as JsonValue.Obj
        assertEquals(listOf("z", "a"), v.fields.keys.toList())
        assertEquals(v, JsonValues.parse(JsonValues.render(v)))
    }

    @Test
    fun stringsAreEscapedByTheSingleWriterAndValidStrict() {
        val nasty = "line1\nline2\r\n\ttab \"q\" back\\slash \u0001 \u001f \b \u000C 😀 çğış"
        val text = JsonValues.render(obj("k" to str(nasty)))
        assertTrue(StrictJson.isValid(text))
        val back = (JsonValues.parse(text) as JsonValue.Obj)["k"] as JsonValue.Str
        assertEquals(nasty, back.value)
    }

    @Test
    fun legacyRawControlCharactersInStringsAreReadable() {
        // Pre-WP-1.0 builds wrote raw newlines; reading them must not lose the file.
        val v = JsonValues.parse("{\"k\":\"a\nb\"}") as JsonValue.Obj
        assertEquals("a\nb", (v["k"] as JsonValue.Str).value)
    }

    @Test
    fun bomAndSurroundingWhitespaceAreAccepted() {
        assertEquals(JsonValue.Num.of(1), JsonValues.parse("\uFEFF  1 \n"))
    }

    @Test
    fun damageIsRejected() {
        for (bad in listOf(
            "", "   ", "{", "{\"a\":", "{\"a\":1", "[1,2", "{\"a\":1} x", "{\"a\" 1}", "[1 2]",
            "\"abc", "{\"a\":\"\\u12\"}", "{\"a\":\"\\q\"}", "tru", "nul", "01", "1.", "-", "1e", "+1", "NaN",
            "{\"a\":1,}",
        )) {
            try {
                JsonValues.parse(bad)
                fail("accepted: <$bad>")
            } catch (e: JsonSyntaxException) {
                // expected
            }
        }
    }

    @Test
    fun absurdNestingFailsInsteadOfOverflowingTheStack() {
        val deep = "[".repeat(5000) + "]".repeat(5000)
        try {
            JsonValues.parse(deep)
            fail("accepted")
        } catch (e: JsonSyntaxException) {
            // expected
        }
    }

    @Test
    fun numFactoriesRejectNonFinite() {
        try {
            JsonValue.Num.of(Double.NaN)
            fail()
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals(5L, JsonValue.Num("5.0").asLong())
        assertEquals(null, JsonValue.Num("5.5").asLong())
    }
}
