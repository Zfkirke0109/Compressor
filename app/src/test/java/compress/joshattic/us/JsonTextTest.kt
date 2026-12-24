package compress.joshattic.us

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonTextTest {

    @Test
    fun aRecordIsOneLineAndReadsBackAsItWasWritten() {
        val record = linkedMapOf(
            "text" to "a \"quoted\" \\ name\nwith a second line, a tab\t and \u0001 and é and 漢",
            "whole" to 694_386_352L, "negative" to -46_439L, "ratio" to 0.77, "small" to 1.0E-7,
            "yes" to true, "no" to false, "nothing" to null,
            "windows" to listOf(listOf(0L, 6_000_000L), emptyList<Any?>()), "nested" to mapOf("empty" to emptyMap<String, Any?>())
        )
        val line = JsonText.line(record)
        assertFalse(line, line.contains('\n'))
        assertEquals(record, JsonText.parse(line))
        // The indented form says the same.
        assertEquals(record, JsonText.parse(JsonText.render(record)))
    }

    @Test
    fun whatOrgJsonWritesIsReadToo() {
        // A session record as the app's recorder writes it, escaped slashes included.
        val read = JsonText.parse("""{"eventType":"job","sourceMime":"video\/hevc","fps":29.97,"w":1080,"fail":[],"note":"\u00e9","error":null} """)
        assertEquals(
            mapOf("eventType" to "job", "sourceMime" to "video/hevc", "fps" to 29.97, "w" to 1080L, "fail" to emptyList<Any?>(), "note" to "é", "error" to null),
            read
        )
        assertNull(JsonText.parse("null"))
        assertEquals(12.0, JsonText.parse("1.2e1"))
        // Too large for a Long, still a number.
        assertEquals(1.0E19, JsonText.parse("10000000000000000000"))
    }

    @Test
    fun aLineThatIsNotWholeIsRefusedRatherThanHalfRead() {
        val line = JsonText.line(mapOf("bytes" to 12L, "fp" to "ab\\c", "list" to listOf(1L, true)))
        for (cut in 0 until line.length) assertThrows("cut at $cut", IllegalArgumentException::class.java) { JsonText.parse(line.substring(0, cut)) }
        for (wrong in listOf("{}{}", "{\"a\" 1}", "{\"a\":1,}", "[1 2]", "nul", "tru", "-", "1.", "\"\\x\"", "\"\\u12\"", "\"\\uzzzz\"", "{1:2}", "NaN")) {
            assertThrows(wrong, IllegalArgumentException::class.java) { JsonText.parse(wrong) }
        }
    }
}
