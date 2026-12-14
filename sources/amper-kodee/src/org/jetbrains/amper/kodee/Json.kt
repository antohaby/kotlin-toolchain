/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

/**
 * A deliberately minimal JSON reader/writer for the MCP server and the KoDeE control
 * clients: values are Map<String, Any?>, List<Any?>, String, Double/Long, Boolean and null.
 * No dependencies — the layer must stay backportable into the Kotlin repo as-is.
 */
object Json {

    fun parse(text: String): Any? = Parser(text).parseDocument()

    fun write(value: Any?): String = StringBuilder().also { writeInto(value, it) }.toString()

    private fun writeInto(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(value, out)
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value.toString())
            is Double -> if (value == value.toLong().toDouble()) out.append(value.toLong()) else out.append(value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for (entry in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(entry.key.toString(), out)
                    out.append(':')
                    writeInto(entry.value, out)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (v in value) {
                    if (!first) out.append(',')
                    first = false
                    writeInto(v, out)
                }
                out.append(']')
            }
            else -> writeString(value.toString(), out)
        }
    }

    private fun writeString(s: String, out: StringBuilder) {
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

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseDocument(): Any? {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            if (pos != text.length) error("Trailing characters at $pos in JSON document")
            return value
        }

        private fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) error("Unexpected end of JSON")
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) parseNumber() else error("Unexpected character '$c' at $pos")
            }
        }

        private fun literal(name: String, value: Any?): Any? {
            require(text.regionMatches(pos, name, 0, name.length)) { "Invalid literal at $pos" }
            pos += name.length
            return value
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return result
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                require(text[pos] == ':') { "Expected ':' at $pos" }
                pos++
                result[key] = parseValue()
                skipWhitespace()
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return result
                    }
                    else -> error("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return result
            }
            while (true) {
                result.add(parseValue())
                skipWhitespace()
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return result
                    }
                    else -> error("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            require(text[pos] == '"') { "Expected string at $pos" }
            pos++
            val out = StringBuilder()
            while (true) {
                when (val c = text[pos]) {
                    '"' -> {
                        pos++
                        return out.toString()
                    }
                    '\\' -> {
                        pos++
                        when (val e = text[pos]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                out.append(text.substring(pos + 1, pos + 5).toInt(16).toChar())
                                pos += 4
                            }
                            else -> error("Invalid escape '\\$e' at $pos")
                        }
                        pos++
                    }
                    else -> {
                        out.append(c)
                        pos++
                    }
                }
            }
        }

        private fun parseNumber(): Any {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            val token = text.substring(start, pos)
            return token.toLongOrNull() ?: token.toDoubleOrNull() ?: error("Invalid number '$token'")
        }
    }
}
