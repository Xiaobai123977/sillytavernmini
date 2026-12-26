package com.stmini.core.engine.ejs

import com.stmini.core.engine.regex.JsRegexTranslator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.floor

/**
 * Base exception for EJS template compilation and execution errors.
 */
open class EjsException(
    message: String,
    val line: Int? = null,
    val column: Int? = null,
    val snippet: String? = null,
    cause: Throwable? = null,
) : RuntimeException(buildDiagnosticMessage(message, line, column, snippet), cause) {
    val rawMessage: String = message

    companion object {
        private fun buildDiagnosticMessage(
            message: String,
            line: Int?,
            column: Int?,
            snippet: String?,
        ): String = buildString {
            append(message)
            if (line != null) {
                append(" (at line ").append(line)
                if (column != null) append(", column ").append(column)
                append(')')
            }
            if (!snippet.isNullOrBlank()) {
                append('\n').append(snippet)
            }
        }
    }
}

class EjsSyntaxException(
    message: String,
    line: Int? = null,
    column: Int? = null,
    snippet: String? = null,
    cause: Throwable? = null,
) : EjsException(message, line, column, snippet, cause)

open class EjsRuntimeException(
    message: String,
    line: Int? = null,
    column: Int? = null,
    snippet: String? = null,
    cause: Throwable? = null,
) : EjsException(message, line, column, snippet, cause)

class EjsLimitExceededException(
    message: String,
    line: Int? = null,
    column: Int? = null,
) : EjsRuntimeException(message, line, column)

/**
 * Runtime value hierarchy for the pure-Kotlin EJS JavaScript subset interpreter.
 */
sealed class EjsValue {
    data object Undefined : EjsValue() {
        override fun toString(): String = "undefined"
    }

    data object Null : EjsValue() {
        override fun toString(): String = "null"
    }

    data class Bool(val value: Boolean) : EjsValue() {
        override fun toString(): String = value.toString()
    }

    data class Num(val value: Double) : EjsValue() {
        override fun toString(): String = EjsValues.formatNumber(value)
    }

    data class Str(val value: String) : EjsValue() {
        override fun toString(): String = value
    }

    class Arr(val elements: MutableList<EjsValue> = mutableListOf()) : EjsValue() {
        override fun toString(): String = elements.joinToString(",") {
            if (it === Undefined || it === Null) "" else EjsValues.toJsString(it)
        }
    }

    class Obj(
        val properties: LinkedHashMap<String, EjsValue> = LinkedHashMap(),
        val getters: MutableMap<String, () -> EjsValue> = LinkedHashMap(),
    ) : EjsValue() {
        fun getProp(key: String): EjsValue {
            getters[key]?.let { return it() }
            return properties[key] ?: Undefined
        }

        fun hasOwn(key: String): Boolean = key in properties || key in getters

        fun setProp(key: String, value: EjsValue) {
            getters.remove(key)
            properties[key] = value
        }

        fun removeProp(key: String): Boolean {
            val removedGetter = getters.remove(key) != null
            val removedProp = properties.remove(key) != null
            return removedGetter || removedProp
        }

        fun allKeys(): List<String> {
            if (getters.isEmpty()) return properties.keys.toList()
            val merged = LinkedHashSet<String>(properties.size + getters.size)
            merged.addAll(properties.keys)
            merged.addAll(getters.keys)
            return merged.toList()
        }

        fun snapshotProperties(): LinkedHashMap<String, EjsValue> {
            val out = LinkedHashMap<String, EjsValue>(properties.size + getters.size)
            for ((k, v) in properties) out[k] = v
            for ((k, g) in getters) out[k] = g()
            return out
        }

        override fun toString(): String = "[object Object]"
    }

    class RegexVal(
        val pattern: String,
        val flags: String = "",
        var lastIndex: Int = 0,
    ) : EjsValue() {
        val isGlobal: Boolean = 'g' in flags
        val isIgnoreCase: Boolean = 'i' in flags
        val isMultiline: Boolean = 'm' in flags
        val isDotAll: Boolean = 's' in flags

        val compiled: Regex by lazy {
            val options = mutableSetOf<RegexOption>()
            if (isIgnoreCase) options += RegexOption.IGNORE_CASE
            if (isMultiline) options += RegexOption.MULTILINE
            if (isDotAll) options += RegexOption.DOT_MATCHES_ALL
            val icuPattern = JsRegexTranslator.toAndroidIcuPattern(pattern)
            try {
                Regex(icuPattern, options)
            } catch (e: Exception) {
                throw EjsRuntimeException("Invalid regular expression /$pattern/$flags: ${e.message}", cause = e)
            }
        }

        override fun toString(): String = "/$pattern/$flags"
    }

    class DateVal(val epochMillis: Long) : EjsValue() {
        override fun toString(): String = java.time.Instant.ofEpochMilli(epochMillis).toString()
    }

    class SetVal(val items: LinkedHashSet<EjsValue> = LinkedHashSet()) : EjsValue() {
        override fun toString(): String = "[object Set]"
    }

    class MapVal(val entries: LinkedHashMap<EjsValue, EjsValue> = LinkedHashMap()) : EjsValue() {
        override fun toString(): String = "[object Map]"
    }

    sealed class Func(val name: String) : EjsValue() {
        val properties: LinkedHashMap<String, EjsValue> = LinkedHashMap()
        override fun toString(): String = "function $name() { [native code] }"
    }

    class NativeFunc(
        name: String,
        val impl: (thisArg: EjsValue, args: List<EjsValue>, evaluator: EjsScriptEvaluator) -> EjsValue,
    ) : Func(name)

    class UserFunc(
        name: String,
        val params: List<EjsParam>,
        val body: EjsFuncBody,
        val closure: EjsEnvironment,
        val isArrow: Boolean,
        val boundThis: EjsValue? = null,
    ) : Func(name) {
        override fun toString(): String = "function $name() { [ejs code] }"
    }
}

/**
 * JavaScript value conversion, equality, cloning, and interop helpers.
 */
object EjsValues {
    fun of(value: Boolean): EjsValue.Bool = EjsValue.Bool(value)
    fun of(value: Int): EjsValue.Num = EjsValue.Num(value.toDouble())
    fun of(value: Long): EjsValue.Num = EjsValue.Num(value.toDouble())
    fun of(value: Double): EjsValue.Num = EjsValue.Num(value)
    fun of(value: String): EjsValue.Str = EjsValue.Str(value)

    fun toTruthy(value: EjsValue): Boolean = when (value) {
        EjsValue.Undefined, EjsValue.Null -> false
        is EjsValue.Bool -> value.value
        is EjsValue.Num -> !value.value.isNaN() && value.value != 0.0
        is EjsValue.Str -> value.value.isNotEmpty()
        is EjsValue.Arr,
        is EjsValue.Obj,
        is EjsValue.RegexVal,
        is EjsValue.DateVal,
        is EjsValue.SetVal,
        is EjsValue.MapVal,
        is EjsValue.Func,
        -> true
    }

    fun formatNumber(value: Double): String {
        if (value.isNaN()) return "NaN"
        if (value == Double.POSITIVE_INFINITY) return "Infinity"
        if (value == Double.NEGATIVE_INFINITY) return "-Infinity"
        if (value == 0.0) return "0"
        if (floor(value) == value && value >= -9007199254740991.0 && value <= 9007199254740991.0) {
            return value.toLong().toString()
        }
        return value.toString()
    }

    fun toJsString(value: EjsValue): String = when (value) {
        EjsValue.Undefined -> "undefined"
        EjsValue.Null -> "null"
        is EjsValue.Bool -> value.value.toString()
        is EjsValue.Num -> formatNumber(value.value)
        is EjsValue.Str -> value.value
        is EjsValue.Arr -> value.elements.joinToString(",") {
            if (it === EjsValue.Undefined || it === EjsValue.Null) "" else toJsString(it)
        }
        is EjsValue.Obj -> {
            val customToString = value.properties["toString"]
            if (customToString is EjsValue.Str) customToString.value else "[object Object]"
        }
        is EjsValue.RegexVal -> value.toString()
        is EjsValue.DateVal -> value.toString()
        is EjsValue.SetVal -> "[object Set]"
        is EjsValue.MapVal -> "[object Map]"
        is EjsValue.Func -> value.toString()
    }

    fun toJsNumber(value: EjsValue): Double = when (value) {
        EjsValue.Undefined -> Double.NaN
        EjsValue.Null -> 0.0
        is EjsValue.Bool -> if (value.value) 1.0 else 0.0
        is EjsValue.Num -> value.value
        is EjsValue.Str -> parseJsNumberString(value.value)
        is EjsValue.DateVal -> value.epochMillis.toDouble()
        is EjsValue.Arr -> when (value.elements.size) {
            0 -> 0.0
            1 -> toJsNumber(value.elements[0])
            else -> Double.NaN
        }
        else -> Double.NaN
    }

    fun parseJsNumberString(raw: String): Double {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0.0
        if (trimmed == "Infinity" || trimmed == "+Infinity") return Double.POSITIVE_INFINITY
        if (trimmed == "-Infinity") return Double.NEGATIVE_INFINITY
        if (trimmed.startsWith("0x", ignoreCase = true)) {
            return trimmed.substring(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
        }
        if (trimmed.startsWith("0b", ignoreCase = true)) {
            return trimmed.substring(2).toLongOrNull(2)?.toDouble() ?: Double.NaN
        }
        if (trimmed.startsWith("0o", ignoreCase = true)) {
            return trimmed.substring(2).toLongOrNull(8)?.toDouble() ?: Double.NaN
        }
        return trimmed.toDoubleOrNull() ?: Double.NaN
    }

    fun typeOf(value: EjsValue): String = when (value) {
        EjsValue.Undefined -> "undefined"
        EjsValue.Null -> "object"
        is EjsValue.Bool -> "boolean"
        is EjsValue.Num -> "number"
        is EjsValue.Str -> "string"
        is EjsValue.Func -> "function"
        is EjsValue.Arr,
        is EjsValue.Obj,
        is EjsValue.RegexVal,
        is EjsValue.DateVal,
        is EjsValue.SetVal,
        is EjsValue.MapVal,
        -> "object"
    }

    fun strictEquals(a: EjsValue, b: EjsValue): Boolean {
        if (a === b) {
            return if (a is EjsValue.Num) !a.value.isNaN() else true
        }
        return when {
            a is EjsValue.Undefined && b is EjsValue.Undefined -> true
            a is EjsValue.Null && b is EjsValue.Null -> true
            a is EjsValue.Bool && b is EjsValue.Bool -> a.value == b.value
            a is EjsValue.Num && b is EjsValue.Num -> !a.value.isNaN() && !b.value.isNaN() && a.value == b.value
            a is EjsValue.Str && b is EjsValue.Str -> a.value == b.value
            else -> false
        }
    }

    fun abstractEquals(a: EjsValue, b: EjsValue): Boolean {
        if (a::class == b::class) return strictEquals(a, b)
        if ((a is EjsValue.Null && b is EjsValue.Undefined) || (a is EjsValue.Undefined && b is EjsValue.Null)) {
            return true
        }
        if (a is EjsValue.Num && b is EjsValue.Str) {
            return strictEquals(a, EjsValue.Num(toJsNumber(b)))
        }
        if (a is EjsValue.Str && b is EjsValue.Num) {
            return strictEquals(EjsValue.Num(toJsNumber(a)), b)
        }
        if (a is EjsValue.Bool) return abstractEquals(EjsValue.Num(if (a.value) 1.0 else 0.0), b)
        if (b is EjsValue.Bool) return abstractEquals(a, EjsValue.Num(if (b.value) 1.0 else 0.0))
        return false
    }

    fun deepEquals(a: EjsValue, b: EjsValue, depth: Int = 0): Boolean {
        if (depth > 64) return false
        if (strictEquals(a, b)) return true
        return when {
            a is EjsValue.Num && b is EjsValue.Num -> a.value.isNaN() && b.value.isNaN()
            a is EjsValue.Arr && b is EjsValue.Arr -> {
                if (a.elements.size != b.elements.size) return false
                for (i in a.elements.indices) {
                    if (!deepEquals(a.elements[i], b.elements[i], depth + 1)) return false
                }
                true
            }
            a is EjsValue.Obj && b is EjsValue.Obj -> {
                val propsA = a.snapshotProperties()
                val propsB = b.snapshotProperties()
                if (propsA.size != propsB.size) return false
                for ((k, v) in propsA) {
                    val other = propsB[k] ?: return false
                    if (!deepEquals(v, other, depth + 1)) return false
                }
                true
            }
            a is EjsValue.RegexVal && b is EjsValue.RegexVal -> a.pattern == b.pattern && a.flags == b.flags
            a is EjsValue.DateVal && b is EjsValue.DateVal -> a.epochMillis == b.epochMillis
            else -> false
        }
    }

    fun deepClone(value: EjsValue, depth: Int = 0): EjsValue {
        if (depth > 64) return value
        return when (value) {
            EjsValue.Undefined,
            EjsValue.Null,
            is EjsValue.Bool,
            is EjsValue.Num,
            is EjsValue.Str,
            is EjsValue.Func,
            -> value
            is EjsValue.RegexVal -> EjsValue.RegexVal(value.pattern, value.flags, value.lastIndex)
            is EjsValue.DateVal -> EjsValue.DateVal(value.epochMillis)
            is EjsValue.Arr -> EjsValue.Arr(value.elements.mapTo(mutableListOf()) { deepClone(it, depth + 1) })
            is EjsValue.Obj -> {
                val out = LinkedHashMap<String, EjsValue>()
                for ((k, v) in value.snapshotProperties()) {
                    out[k] = deepClone(v, depth + 1)
                }
                EjsValue.Obj(out)
            }
            is EjsValue.SetVal -> EjsValue.SetVal(value.items.mapTo(LinkedHashSet()) { deepClone(it, depth + 1) })
            is EjsValue.MapVal -> {
                val out = LinkedHashMap<EjsValue, EjsValue>()
                for ((k, v) in value.entries) {
                    out[deepClone(k, depth + 1)] = deepClone(v, depth + 1)
                }
                EjsValue.MapVal(out)
            }
        }
    }

    fun isPlainObject(value: EjsValue): Boolean = value is EjsValue.Obj

    fun fromJsonElement(element: JsonElement?): EjsValue = when (element) {
        null -> EjsValue.Undefined
        JsonNull -> EjsValue.Null
        is JsonPrimitive -> {
            if (element.isString) {
                EjsValue.Str(element.content)
            } else {
                element.booleanOrNull?.let { EjsValue.Bool(it) }
                    ?: element.longOrNull?.let { EjsValue.Num(it.toDouble()) }
                    ?: element.doubleOrNull?.let { EjsValue.Num(it) }
                    ?: EjsValue.Str(element.content)
            }
        }
        is JsonArray -> EjsValue.Arr(element.mapTo(mutableListOf()) { fromJsonElement(it) })
        is JsonObject -> {
            val map = LinkedHashMap<String, EjsValue>(element.size)
            for ((k, v) in element) map[k] = fromJsonElement(v)
            EjsValue.Obj(map)
        }
    }

    fun toJsonElement(value: EjsValue, depth: Int = 0): JsonElement {
        if (depth > 64) return JsonNull
        return when (value) {
            EjsValue.Undefined, EjsValue.Null, is EjsValue.Func -> JsonNull
            is EjsValue.Bool -> JsonPrimitive(value.value)
            is EjsValue.Num -> {
                val d = value.value
                if (d.isNaN() || d.isInfinite()) {
                    JsonNull
                } else if (floor(d) == d && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) {
                    JsonPrimitive(d.toLong())
                } else {
                    JsonPrimitive(d)
                }
            }
            is EjsValue.Str -> JsonPrimitive(value.value)
            is EjsValue.DateVal -> JsonPrimitive(value.toString())
            is EjsValue.RegexVal -> JsonObject(emptyMap())
            is EjsValue.Arr -> JsonArray(value.elements.map { toJsonElement(it, depth + 1) })
            is EjsValue.Obj -> {
                val map = LinkedHashMap<String, JsonElement>()
                for ((k, v) in value.snapshotProperties()) {
                    if (v !is EjsValue.Undefined && v !is EjsValue.Func) {
                        map[k] = toJsonElement(v, depth + 1)
                    }
                }
                JsonObject(map)
            }
            is EjsValue.SetVal -> JsonArray(value.items.map { toJsonElement(it, depth + 1) })
            is EjsValue.MapVal -> {
                val map = LinkedHashMap<String, JsonElement>()
                for ((k, v) in value.entries) {
                    map[toJsString(k)] = toJsonElement(v, depth + 1)
                }
                JsonObject(map)
            }
        }
    }

    fun fromAny(raw: Any?): EjsValue = when (raw) {
        null -> EjsValue.Null
        is EjsValue -> raw
        is JsonElement -> fromJsonElement(raw)
        is Boolean -> EjsValue.Bool(raw)
        is Number -> EjsValue.Num(raw.toDouble())
        is String -> EjsValue.Str(raw)
        is Char -> EjsValue.Str(raw.toString())
        is Iterable<*> -> EjsValue.Arr(raw.mapTo(mutableListOf()) { fromAny(it) })
        is Array<*> -> EjsValue.Arr(raw.mapTo(mutableListOf()) { fromAny(it) })
        is Map<*, *> -> {
            val map = LinkedHashMap<String, EjsValue>(raw.size)
            for ((k, v) in raw) {
                if (k != null) map[k.toString()] = fromAny(v)
            }
            EjsValue.Obj(map)
        }
        else -> EjsValue.Str(raw.toString())
    }

    fun toKotlinValue(value: EjsValue, depth: Int = 0): Any? {
        if (depth > 64) return null
        return when (value) {
            EjsValue.Undefined, EjsValue.Null -> null
            is EjsValue.Bool -> value.value
            is EjsValue.Num -> value.value
            is EjsValue.Str -> value.value
            is EjsValue.DateVal -> value.epochMillis
            is EjsValue.RegexVal -> value.toString()
            is EjsValue.Arr -> value.elements.map { toKotlinValue(it, depth + 1) }
            is EjsValue.Obj -> {
                val out = LinkedHashMap<String, Any?>()
                for ((k, v) in value.snapshotProperties()) {
                    out[k] = toKotlinValue(v, depth + 1)
                }
                out
            }
            is EjsValue.SetVal -> value.items.mapTo(LinkedHashSet()) { toKotlinValue(it, depth + 1) }
            is EjsValue.MapVal -> {
                val out = LinkedHashMap<Any?, Any?>()
                for ((k, v) in value.entries) {
                    out[toKotlinValue(k, depth + 1)] = toKotlinValue(v, depth + 1)
                }
                out
            }
            is EjsValue.Func -> value.toString()
        }
    }

    fun escapeHtml(markup: String): String {
        if (markup.isEmpty()) return markup
        val out = StringBuilder(markup.length + 16)
        for (ch in markup) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&#34;")
                '\'' -> out.append("&#39;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    /**
     * Deterministic djb2 hash matching ST-Prompt-Template's `hasher.ts` fallback.
     */
    fun djb2HashHex(content: String): String {
        var hash = 5381
        var i = content.length
        while (i > 0) {
            hash = ((hash shl 5) + hash + content[--i].code)
        }
        return Integer.toHexString(hash)
    }

    fun formatSnippet(source: String, line: Int, column: Int, contextLines: Int = 2): String {
        val lines = source.split('\n')
        if (lines.isEmpty()) return ""
        val zeroLine = (line - 1).coerceIn(0, lines.lastIndex)
        val start = (zeroLine - contextLines).coerceAtLeast(0)
        val end = (zeroLine + contextLines).coerceAtMost(lines.lastIndex)
        return buildString {
            for (idx in start..end) {
                val marker = if (idx == zeroLine) " >> " else "    "
                append(marker).append(idx + 1).append("| ").append(lines[idx].trimEnd('\r'))
                if (idx < end || idx == zeroLine) append('\n')
                if (idx == zeroLine && column > 0) {
                    val prefixWidth = marker.length + (idx + 1).toString().length + 2
                    append(" ".repeat(prefixWidth + (column - 1).coerceAtLeast(0))).append('^')
                    if (idx < end) append('\n')
                }
            }
        }
    }
}
