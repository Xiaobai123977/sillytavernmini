package com.stmini.core.engine.stscript

import com.stmini.core.model.DomainError

class StscriptParseException(message: String, val errorCode: String = "stscript_parse") : IllegalArgumentException(message)

/** A parsed STscript argument. A closure remains lazy until the command evaluates it. */
sealed interface StscriptValue {
    data class Text(val value: String) : StscriptValue
    data class Closure(val value: StscriptClosure) : StscriptValue
}

data class StscriptCommandCall(
    val name: String,
    val namedArguments: Map<String, StscriptValue> = emptyMap(),
    val unnamedArguments: List<StscriptValue> = emptyList(),
    val injectPipe: Boolean = true,
)

data class StscriptProgram(val commands: List<StscriptCommandCall>)

/** Small recursive-descent parser for the STscript command language. */
class StscriptParser(
    private val knownCommands: Set<String> = emptySet(),
    private val maxInputLength: Int = 4 * 1024 * 1024,
    private val maxClosureDepth: Int = 32,
) {
    fun parse(source: String, verifyCommandNames: Boolean = false): StscriptProgram {
        if (source.length > maxInputLength) throw StscriptParseException("STscript input exceeds $maxInputLength characters", "max_input_length_exceeded")
        return Cursor(source).parseProgram(null, verifyCommandNames, 0)
    }

    private inner class Cursor(private val source: String) {
        private var index = 0

        fun parseProgram(end: String?, verify: Boolean, closureDepth: Int): StscriptProgram {
            val commands = mutableListOf<StscriptCommandCall>()
            var inject = true
            while (true) {
                skipSpace()
                if (end != null && source.startsWith(end, index)) {
                    index += end.length
                    return StscriptProgram(commands)
                }
                if (index >= source.length) {
                    if (end != null) throw error("Unclosed closure")
                    return StscriptProgram(commands)
                }
                if (source.startsWith("/*", index)) {
                    skipBlockComment()
                    continue
                }
                if (source.startsWith("/#", index) || source.startsWith("//", index)) {
                    skipComment()
                    continue
                }
                if (source[index] == '|') {
                    if (source.startsWith("||", index)) {
                        index += 2
                        inject = false
                    } else {
                        index++
                        inject = true
                    }
                    continue
                }
                if (source[index] != '/') {
                    skipPlainText(end)
                    continue
                }
                index++
                val nameStart = index
                while (index < source.length && !source[index].isWhitespace() && source[index] != '|' && !source.startsWith(":}", index)) index++
                if (nameStart == index) throw error("Expected command name")
                val name = source.substring(nameStart, index)
                if (verify && name !in knownCommands) throw error("Unknown command /$name")
                val named = linkedMapOf<String, StscriptValue>()
                skipSpace()
                while (true) {
                    val mark = index
                    val key = readNamedKey() ?: run { index = mark; break }
                    named[key] = readValue(closureDepth)
                    skipSpace()
                }
                val unnamed = mutableListOf<StscriptValue>()
                while (index < source.length && !source[index].isWhitespace() && source[index] != '|' && !source.startsWith(":}", index)) {
                    unnamed += readValue(closureDepth)
                    if (index < source.length && source[index].isWhitespace()) {
                        skipSpace()
                        if (index >= source.length || source[index] == '|' || source.startsWith(":}", index)) break
                        if (source.startsWith("/#", index) || source.startsWith("//", index)) break
                    }
                }
                commands += StscriptCommandCall(name, named, unnamed, inject)
                if (index < source.length && source[index] == '|') {
                    if (source.startsWith("||", index)) { index += 2; inject = false } else { index++; inject = true }
                } else if (index < source.length && source.startsWith(":}", index)) {
                    // The enclosing parse loop consumes the closure terminator.
                } else if (index < source.length && (source.startsWith("/#", index) || source.startsWith("//", index))) {
                    skipComment()
                    inject = true
                }
            }
        }

        private fun readNamedKey(): String? {
            val start = index
            while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
            if (start == index || index >= source.length || source[index] != '=') {
                index = start
                return null
            }
            index++
            return source.substring(start, index - 1)
        }

        private fun readValue(closureDepth: Int): StscriptValue {
            if (source.startsWith("{:", index)) {
                if (closureDepth >= maxClosureDepth) throw StscriptParseException("STscript closure depth exceeds $maxClosureDepth", "max_closure_depth_exceeded")
                index += 2
                skipSpace()
                val argumentNames = mutableListOf<String>()
                val argumentDefaults = linkedMapOf<String, StscriptValue>()
                while (true) {
                    val mark = index
                    val key = readNamedKey() ?: run { index = mark; break }
                    argumentNames += key
                    argumentDefaults[key] = readValue(closureDepth + 1)
                    skipSpace()
                }
                val body = parseProgram(":}", false, closureDepth + 1)
                return StscriptValue.Closure(StscriptClosure(body, argumentNames, argumentDefaults))
            }
            if (index < source.length && source[index] == '"') return StscriptValue.Text(readQuoted())
            val out = StringBuilder()
            while (index < source.length) {
                if (source.startsWith("{:", index) || source[index].isWhitespace() || source[index] == '|' || source.startsWith(":}", index)) break
                if (source[index] == '\\') {
                    if (index + 1 >= source.length) throw error("Dangling escape")
                    val next = source[index + 1]
                    if (next in "|/{}\"\\") { out.append(next); index += 2 } else { out.append(next); index += 2 }
                } else {
                    out.append(source[index++])
                }
            }
            if (out.isEmpty()) throw error("Expected argument")
            return StscriptValue.Text(out.toString())
        }

        private fun readQuoted(): String {
            index++
            val out = StringBuilder()
            while (index < source.length) {
                when (val c = source[index++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (index >= source.length) throw error("Dangling escape in quoted value")
                        out.append(source[index++])
                    }
                    else -> out.append(c)
                }
            }
            throw error("Unclosed quoted value")
        }

        private fun skipSpace() { while (index < source.length && source[index].isWhitespace()) index++ }
        private fun skipComment() { while (index < source.length && source[index] != '|') index++; if (index < source.length) index++ }
        private fun skipBlockComment() {
            index += 2
            val end = source.indexOf("*|", index)
            if (end < 0) throw error("Unclosed block comment")
            index = end + 2
        }
        private fun skipPlainText(end: String?) {
            while (index < source.length && source[index] != '|' && (end == null || !source.startsWith(end, index))) index++
        }
        private fun error(message: String) = StscriptParseException("$message at position $index")
    }
}

internal fun unsupported(command: String): DomainError = com.stmini.core.model.CapabilityUnsupportedError("stscript.$command")
