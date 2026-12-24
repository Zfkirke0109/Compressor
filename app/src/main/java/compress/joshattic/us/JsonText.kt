package compress.joshattic.us

/**
 * A minimal JSON emitter with no Android dependency, so the diagnostics manifest can be built and
 * unit-tested on the JVM (org.json is an unmocked stub there). Handles what the manifest needs:
 * null, booleans, numbers, strings, lists and string-keyed maps, with proper escaping. For files
 * that hold one record a line it also writes a value without line breaks, and reads one back.
 */
object JsonText {

    fun render(value: Any?, indent: Int = 2): String = StringBuilder().also { write(it, value, indent, 0) }.toString()

    /** [value] on one line. */
    fun line(value: Any?): String = StringBuilder().also { compact(it, value) }.toString()

    private fun compact(out: StringBuilder, value: Any?) {
        when (value) {
            is Map<*, *> -> value.entries.joinTo(out, ",", "{", "}") { (k, v) -> "${line(k.toString())}:${line(v)}" }
            is Iterable<*> -> value.joinTo(out, ",", "[", "]") { line(it) }
            else -> write(out, value, 0, 0)
        }
    }

    /**
     * What [text] says: a map, a list, a string, a boolean, null, or a number (a Long when it is a
     * whole one that fits, else a Double). Throws [IllegalArgumentException] for anything that is
     * not exactly one JSON value, such as a line a killed process left half written.
     */
    fun parse(text: String): Any? = Reader(text).whole()

    private class Reader(private val text: String) {
        private var at = 0

        fun whole(): Any? = value().also { space(); if (at != text.length) fail("text after the value") }

        private fun value(): Any? {
            space()
            return when (peek()) {
                '{' -> {
                    val fields = LinkedHashMap<String, Any?>()
                    members('{', '}') { space(); val key = string(); space(); expect(':'); fields[key] = value() }
                    fields
                }
                '[' -> ArrayList<Any?>().also { items -> members('[', ']') { items += value() } }
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> number()
            }
        }

        private inline fun members(open: Char, close: Char, one: () -> Unit) {
            expect(open)
            space()
            if (peek() == close) { at++; return }
            while (true) {
                one()
                space()
                if (peek() == ',') at++ else { expect(close); return }
            }
        }

        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                when (val c = next()) {
                    '"' -> return out.toString()
                    '\\' -> when (val escaped = next()) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        '"', '\\', '/' -> out.append(escaped)
                        'u' -> {
                            if (at + 4 > text.length) fail("a cut off escape")
                            out.append((text.substring(at, at + 4).toIntOrNull(16) ?: fail("a bad escape")).toChar())
                            at += 4
                        }
                        else -> fail("a bad escape")
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Number {
            val from = at
            while (at < text.length && (text[at].isLetterOrDigit() || text[at] in "+-.")) at++
            val digits = text.substring(from, at)
            if (!NUMBER.matches(digits)) fail("no value")
            return digits.toLongOrNull() ?: digits.toDouble()
        }

        private fun <T> word(word: String, meaning: T): T {
            if (!text.startsWith(word, at)) fail("no value")
            at += word.length
            return meaning
        }

        private fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }
        private fun peek(): Char = if (at < text.length) text[at] else fail("the end")
        private fun next(): Char = peek().also { at++ }
        private fun expect(c: Char) { if (next() != c) fail("no '$c'") }
        private fun fail(what: String): Nothing = throw IllegalArgumentException("not JSON: $what at $at")
    }

    private val NUMBER = Regex("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")

    private fun write(out: StringBuilder, value: Any?, indent: Int, depth: Int) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is Number -> out.append(if (value is Double || value is Float) value.toString() else value.toString())
            is String -> quote(out, value)
            is Map<*, *> -> {
                if (value.isEmpty()) { out.append("{}"); return }
                out.append("{\n")
                var first = true
                for ((k, v) in value) {
                    if (!first) out.append(",\n")
                    first = false
                    pad(out, indent, depth + 1)
                    quote(out, k.toString())
                    out.append(": ")
                    write(out, v, indent, depth + 1)
                }
                out.append("\n"); pad(out, indent, depth); out.append("}")
            }
            is Iterable<*> -> {
                val items = value.toList()
                if (items.isEmpty()) { out.append("[]"); return }
                out.append("[\n")
                items.forEachIndexed { i, v ->
                    if (i > 0) out.append(",\n")
                    pad(out, indent, depth + 1)
                    write(out, v, indent, depth + 1)
                }
                out.append("\n"); pad(out, indent, depth); out.append("]")
            }
            else -> quote(out, value.toString())
        }
    }

    private fun pad(out: StringBuilder, indent: Int, depth: Int) { repeat(indent * depth) { out.append(' ') } }

    private fun quote(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }
}
