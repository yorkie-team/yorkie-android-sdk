package dev.yorkie.document.json

/**
 * Escapes the given string for a JSON string literal.
 *
 * Besides the short escapes JS `escapeString` (`document/json/strings.ts`) writes, every other
 * control character below U+0020 becomes `\u00xx` and a lone surrogate becomes `\udxxx`, as JS
 * `JSON.stringify` does, so the result is always valid JSON (JS `escapeString` leaves those raw, so
 * its `toJSON` of such a value is not parseable). U+2028 and U+2029 are escaped as in JS
 * `escapeString`.
 */
internal fun escapeString(str: String): String {
    val out = StringBuilder(str.length + 8)
    var i = 0
    while (i < str.length) {
        val c = str[i]
        when {
            c == '\\' -> out.append("\\\\")
            c == '"' -> out.append("\\\"")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\b' -> out.append("\\b")
            c == '\t' -> out.append("\\t")
            c == '\u000c' -> out.append("\\f")
            c == '\u2028' -> out.append("\\u2028")
            c == '\u2029' -> out.append("\\u2029")
            c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            Character.isHighSurrogate(c) && i + 1 < str.length &&
                Character.isLowSurrogate(str[i + 1]) -> {
                out.append(c).append(str[i + 1])
                i++
            }
            Character.isSurrogate(c) ->
                out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}
