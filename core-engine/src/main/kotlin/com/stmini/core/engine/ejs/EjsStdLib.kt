package com.stmini.core.engine.ejs

import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.PI
import kotlin.math.E
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.truncate
import kotlin.random.Random

/**
 * Standard JavaScript built-ins (`String`, `Array`, `Object`, `Number`, `Boolean`, `Math`,
 * `JSON`, `RegExp`, `Date`, `Set`, `Map`, `console`, `Error`) plus high-frequency Lodash (`_`)
 * helpers used by ST-Prompt-Template community cards.
 */
object EjsStdLib {
    private val PATH_TOKEN_REGEX = Regex("""[^.\[\]]+|\[(?:'([^']*)'|"([^"]*)"|([^\]]*))\]""")
    private val ESCAPE_REGEX_CHARS = Regex("""[.*+?^${'$'}()|\[\]\\\{\}]""")

    fun installGlobals(env: EjsEnvironment) {
        env.defineConst("NaN", EjsValue.Num(Double.NaN))
        env.defineConst("Infinity", EjsValue.Num(Double.POSITIVE_INFINITY))
        env.defineConst("undefined", EjsValue.Undefined)

        env.defineConst("parseInt", EjsValue.NativeFunc("parseInt") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined }).trim()
            val radix = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
            parseIntJs(s, radix)
        })
        env.defineConst("parseFloat", EjsValue.NativeFunc("parseFloat") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined }).trim()
            parseFloatJs(s)
        })
        env.defineConst("isNaN", EjsValue.NativeFunc("isNaN") { _, args, _ ->
            EjsValue.Bool(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined }).isNaN())
        })
        env.defineConst("isFinite", EjsValue.NativeFunc("isFinite") { _, args, _ ->
            val n = EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })
            EjsValue.Bool(!n.isNaN() && !n.isInfinite())
        })
        env.defineConst("encodeURIComponent", EjsValue.NativeFunc("encodeURIComponent") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
            EjsValue.Str(URLEncoder.encode(s, "UTF-8").replace("+", "%20"))
        })
        env.defineConst("decodeURIComponent", EjsValue.NativeFunc("decodeURIComponent") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
            EjsValue.Str(URLDecoder.decode(s, "UTF-8"))
        })

        // Constructors
        env.defineConst("String", createStringConstructor())
        env.defineConst("Number", createNumberConstructor())
        env.defineConst("Boolean", EjsValue.NativeFunc("Boolean") { _, args, _ ->
            EjsValue.Bool(EjsValues.toTruthy(args.getOrElse(0) { EjsValue.Undefined }))
        })
        env.defineConst("Array", createArrayConstructor())
        env.defineConst("Object", createObjectConstructor())
        env.defineConst("Math", createMathObject())
        env.defineConst("JSON", createJsonObject())
        env.defineConst("RegExp", createRegExpConstructor())
        env.defineConst("Date", createDateConstructor())
        env.defineConst("Set", createSetConstructor())
        env.defineConst("Map", createMapConstructor())
        env.defineConst("Error", createErrorConstructor("Error"))
        env.defineConst("TypeError", createErrorConstructor("TypeError"))
        env.defineConst("RangeError", createErrorConstructor("RangeError"))
        env.defineConst("SyntaxError", createErrorConstructor("SyntaxError"))
        env.defineConst("console", createConsoleObject())
        env.defineConst("_", createLodashObject())
    }

    private fun createStringConstructor(): EjsValue.NativeFunc {
        val fn = EjsValue.NativeFunc("String") { _, args, _ ->
            if (args.isEmpty()) EjsValue.Str("") else EjsValue.Str(EjsValues.toJsString(args[0]))
        }
        fn.properties["fromCharCode"] = EjsValue.NativeFunc("fromCharCode") { _, args, _ ->
            val sb = StringBuilder(args.size)
            for (arg in args) {
                sb.append((EjsValues.toJsNumber(arg).toInt() and 0xFFFF).toChar())
            }
            EjsValue.Str(sb.toString())
        }
        return fn
    }

    private fun createNumberConstructor(): EjsValue.NativeFunc {
        val fn = EjsValue.NativeFunc("Number") { _, args, _ ->
            if (args.isEmpty()) EjsValue.Num(0.0) else EjsValue.Num(EjsValues.toJsNumber(args[0]))
        }
        fn.properties["isNaN"] = EjsValue.NativeFunc("isNaN") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            EjsValue.Bool(v is EjsValue.Num && v.value.isNaN())
        }
        fn.properties["isFinite"] = EjsValue.NativeFunc("isFinite") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            EjsValue.Bool(v is EjsValue.Num && !v.value.isNaN() && !v.value.isInfinite())
        }
        fn.properties["isInteger"] = EjsValue.NativeFunc("isInteger") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            EjsValue.Bool(v is EjsValue.Num && !v.value.isNaN() && !v.value.isInfinite() && floor(v.value) == v.value)
        }
        fn.properties["isSafeInteger"] = EjsValue.NativeFunc("isSafeInteger") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            EjsValue.Bool(
                v is EjsValue.Num && !v.value.isNaN() && !v.value.isInfinite() &&
                    floor(v.value) == v.value && abs(v.value) <= 9007199254740991.0,
            )
        }
        fn.properties["parseInt"] = EjsValue.NativeFunc("parseInt") { _, args, _ ->
            parseIntJs(
                EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined }).trim(),
                args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0,
            )
        }
        fn.properties["parseFloat"] = EjsValue.NativeFunc("parseFloat") { _, args, _ ->
            parseFloatJs(EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined }).trim())
        }
        fn.properties["MAX_SAFE_INTEGER"] = EjsValue.Num(9007199254740991.0)
        fn.properties["MIN_SAFE_INTEGER"] = EjsValue.Num(-9007199254740991.0)
        fn.properties["NaN"] = EjsValue.Num(Double.NaN)
        fn.properties["POSITIVE_INFINITY"] = EjsValue.Num(Double.POSITIVE_INFINITY)
        fn.properties["NEGATIVE_INFINITY"] = EjsValue.Num(Double.NEGATIVE_INFINITY)
        return fn
    }

    private fun createArrayConstructor(): EjsValue.NativeFunc {
        val fn = EjsValue.NativeFunc("Array") { _, args, _ ->
            if (args.size == 1 && args[0] is EjsValue.Num) {
                val n = (args[0] as EjsValue.Num).value.toInt().coerceIn(0, 100_000)
                EjsValue.Arr(MutableList(n) { EjsValue.Undefined })
            } else {
                EjsValue.Arr(args.toMutableList())
            }
        }
        fn.properties["isArray"] = EjsValue.NativeFunc("isArray") { _, args, _ ->
            EjsValue.Bool(args.firstOrNull() is EjsValue.Arr)
        }
        fn.properties["of"] = EjsValue.NativeFunc("of") { _, args, _ ->
            EjsValue.Arr(args.toMutableList())
        }
        fn.properties["from"] = EjsValue.NativeFunc("from") { _, args, evaluator ->
            val src = args.getOrElse(0) { EjsValue.Undefined }
            val mapper = args.getOrNull(1) as? EjsValue.Func
            val list = iterableToList(src).toMutableList()
            if (mapper != null) {
                for (i in list.indices) {
                    list[i] = evaluator.invokeFunction(mapper, EjsValue.Undefined, listOf(list[i], EjsValue.Num(i.toDouble())))
                }
            }
            EjsValue.Arr(list)
        }
        return fn
    }

    private fun createObjectConstructor(): EjsValue.NativeFunc {
        val fn = EjsValue.NativeFunc("Object") { _, args, _ ->
            val first = args.firstOrNull()
            if (first is EjsValue.Obj) first else EjsValue.Obj()
        }
        fn.properties["keys"] = EjsValue.NativeFunc("keys") { _, args, _ ->
            when (val target = args.firstOrNull()) {
                is EjsValue.Obj -> EjsValue.Arr(target.allKeys().mapTo(mutableListOf()) { EjsValue.Str(it) })
                is EjsValue.Arr -> EjsValue.Arr(target.elements.indices.mapTo(mutableListOf()) { EjsValue.Str(it.toString()) })
                is EjsValue.Str -> EjsValue.Arr(target.value.indices.mapTo(mutableListOf()) { EjsValue.Str(it.toString()) })
                else -> EjsValue.Arr()
            }
        }
        fn.properties["values"] = EjsValue.NativeFunc("values") { _, args, _ ->
            when (val target = args.firstOrNull()) {
                is EjsValue.Obj -> EjsValue.Arr(target.snapshotProperties().values.toMutableList())
                is EjsValue.Arr -> EjsValue.Arr(target.elements.toMutableList())
                is EjsValue.Str -> EjsValue.Arr(target.value.mapTo(mutableListOf()) { EjsValue.Str(it.toString()) })
                else -> EjsValue.Arr()
            }
        }
        fn.properties["entries"] = EjsValue.NativeFunc("entries") { _, args, _ ->
            when (val target = args.firstOrNull()) {
                is EjsValue.Obj -> EjsValue.Arr(
                    target.snapshotProperties().entries.mapTo(mutableListOf()) { (k, v) ->
                        EjsValue.Arr(mutableListOf(EjsValue.Str(k), v))
                    },
                )
                is EjsValue.Arr -> EjsValue.Arr(
                    target.elements.mapIndexedTo(mutableListOf()) { i, v ->
                        EjsValue.Arr(mutableListOf(EjsValue.Str(i.toString()), v))
                    },
                )
                else -> EjsValue.Arr()
            }
        }
        fn.properties["assign"] = EjsValue.NativeFunc("assign") { _, args, _ ->
            val target = args.firstOrNull() as? EjsValue.Obj ?: return@NativeFunc EjsValue.Obj()
            for (i in 1 until args.size) {
                val src = args[i]
                if (src is EjsValue.Obj) {
                    for ((k, v) in src.snapshotProperties()) target.setProp(k, v)
                }
            }
            target
        }
        fn.properties["fromEntries"] = EjsValue.NativeFunc("fromEntries") { _, args, _ ->
            val out = EjsValue.Obj()
            for (entry in iterableToList(args.getOrElse(0) { EjsValue.Undefined })) {
                if (entry is EjsValue.Arr && entry.elements.size >= 2) {
                    out.setProp(EjsValues.toJsString(entry.elements[0]), entry.elements[1])
                }
            }
            out
        }
        fn.properties["hasOwn"] = EjsValue.NativeFunc("hasOwn") { _, args, _ ->
            val target = args.getOrNull(0)
            val key = EjsValues.toJsString(args.getOrElse(1) { EjsValue.Undefined })
            val result = when (target) {
                is EjsValue.Obj -> target.hasOwn(key)
                is EjsValue.Arr -> key.toIntOrNull()?.let { it in target.elements.indices } ?: false
                else -> false
            }
            EjsValue.Bool(result)
        }
        fn.properties["freeze"] = EjsValue.NativeFunc("freeze") { _, args, _ ->
            args.firstOrNull() ?: EjsValue.Undefined
        }
        fn.properties["create"] = EjsValue.NativeFunc("create") { _, args, _ ->
            val proto = args.firstOrNull()
            if (proto is EjsValue.Obj) EjsValues.deepClone(proto) else EjsValue.Obj()
        }
        return fn
    }

    private fun createMathObject(): EjsValue.Obj {
        val m = EjsValue.Obj()
        m.setProp("PI", EjsValue.Num(PI))
        m.setProp("E", EjsValue.Num(E))
        m.setProp("floor", EjsValue.NativeFunc("floor") { _, args, _ ->
            EjsValue.Num(floor(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("ceil", EjsValue.NativeFunc("ceil") { _, args, _ ->
            EjsValue.Num(ceil(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("round", EjsValue.NativeFunc("round") { _, args, _ ->
            val x = EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })
            EjsValue.Num(if (x.isNaN() || x.isInfinite()) x else floor(x + 0.5))
        })
        m.setProp("trunc", EjsValue.NativeFunc("trunc") { _, args, _ ->
            EjsValue.Num(truncate(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("abs", EjsValue.NativeFunc("abs") { _, args, _ ->
            EjsValue.Num(abs(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("sign", EjsValue.NativeFunc("sign") { _, args, _ ->
            EjsValue.Num(sign(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("min", EjsValue.NativeFunc("min") { _, args, _ ->
            if (args.isEmpty()) return@NativeFunc EjsValue.Num(Double.POSITIVE_INFINITY)
            var best = Double.POSITIVE_INFINITY
            for (arg in args) {
                val n = EjsValues.toJsNumber(arg)
                if (n.isNaN()) return@NativeFunc EjsValue.Num(Double.NaN)
                if (n < best) best = n
            }
            EjsValue.Num(best)
        })
        m.setProp("max", EjsValue.NativeFunc("max") { _, args, _ ->
            if (args.isEmpty()) return@NativeFunc EjsValue.Num(Double.NEGATIVE_INFINITY)
            var best = Double.NEGATIVE_INFINITY
            for (arg in args) {
                val n = EjsValues.toJsNumber(arg)
                if (n.isNaN()) return@NativeFunc EjsValue.Num(Double.NaN)
                if (n > best) best = n
            }
            EjsValue.Num(best)
        })
        m.setProp("random", EjsValue.NativeFunc("random") { _, _, _ ->
            EjsValue.Num(Random.nextDouble())
        })
        m.setProp("pow", EjsValue.NativeFunc("pow") { _, args, _ ->
            val a = EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })
            val b = EjsValues.toJsNumber(args.getOrElse(1) { EjsValue.Undefined })
            EjsValue.Num(a.pow(b))
        })
        m.setProp("sqrt", EjsValue.NativeFunc("sqrt") { _, args, _ ->
            EjsValue.Num(sqrt(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("log", EjsValue.NativeFunc("log") { _, args, _ ->
            EjsValue.Num(ln(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("log10", EjsValue.NativeFunc("log10") { _, args, _ ->
            EjsValue.Num(log10(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("sin", EjsValue.NativeFunc("sin") { _, args, _ ->
            EjsValue.Num(sin(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("cos", EjsValue.NativeFunc("cos") { _, args, _ ->
            EjsValue.Num(cos(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        m.setProp("tan", EjsValue.NativeFunc("tan") { _, args, _ ->
            EjsValue.Num(tan(EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Undefined })))
        })
        return m
    }

    private fun createJsonObject(): EjsValue.Obj {
        val j = EjsValue.Obj()
        j.setProp("parse", EjsValue.NativeFunc("parse") { _, args, _ ->
            val text = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
            try {
                val elem = kotlinx.serialization.json.Json.parseToJsonElement(text)
                EjsValues.fromJsonElement(elem)
            } catch (e: Exception) {
                throw EjsRuntimeException("JSON.parse error: ${e.message}", cause = e)
            }
        })
        j.setProp("stringify", EjsValue.NativeFunc("stringify") { _, args, _ ->
            val value = args.getOrElse(0) { EjsValue.Undefined }
            if (value === EjsValue.Undefined || value is EjsValue.Func) return@NativeFunc EjsValue.Undefined
            val spaceArg = args.getOrNull(2)
            val indent = when (spaceArg) {
                is EjsValue.Num -> " ".repeat(spaceArg.value.toInt().coerceIn(0, 10))
                is EjsValue.Str -> spaceArg.value.take(10)
                else -> null
            }
            EjsValue.Str(stringifyJson(value, indent))
        })
        return j
    }

    fun stringifyJson(value: EjsValue, indent: String? = null, depth: Int = 0): String {
        if (depth > 64) return "null"
        return when (value) {
            EjsValue.Undefined, EjsValue.Null, is EjsValue.Func -> "null"
            is EjsValue.Bool -> value.value.toString()
            is EjsValue.Num -> if (value.value.isNaN() || value.value.isInfinite()) "null" else EjsValues.formatNumber(value.value)
            is EjsValue.Str -> quoteJson(value.value)
            is EjsValue.DateVal -> quoteJson(value.toString())
            is EjsValue.RegexVal -> "{}"
            is EjsValue.Arr -> {
                if (value.elements.isEmpty()) return "[]"
                val sb = StringBuilder("[")
                val childIndent = indent?.repeat(depth + 1)
                val closeIndent = indent?.repeat(depth)
                for (i in value.elements.indices) {
                    if (i > 0) sb.append(',')
                    if (childIndent != null) sb.append('\n').append(childIndent)
                    sb.append(stringifyJson(value.elements[i], indent, depth + 1))
                }
                if (closeIndent != null) sb.append('\n').append(closeIndent)
                sb.append(']')
                sb.toString()
            }
            is EjsValue.Obj -> {
                val props = value.snapshotProperties().entries.filter { (_, v) ->
                    v !== EjsValue.Undefined && v !is EjsValue.Func
                }
                if (props.isEmpty()) return "{}"
                val sb = StringBuilder("{")
                val childIndent = indent?.repeat(depth + 1)
                val closeIndent = indent?.repeat(depth)
                for (i in props.indices) {
                    val (k, v) = props[i]
                    if (i > 0) sb.append(',')
                    if (childIndent != null) sb.append('\n').append(childIndent)
                    sb.append(quoteJson(k)).append(if (indent != null) ": " else ":")
                    sb.append(stringifyJson(v, indent, depth + 1))
                }
                if (closeIndent != null) sb.append('\n').append(closeIndent)
                sb.append('}')
                sb.toString()
            }
            is EjsValue.SetVal -> "{}"
            is EjsValue.MapVal -> "{}"
        }
    }

    private fun quoteJson(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    private fun createRegExpConstructor(): EjsValue.NativeFunc =
        EjsValue.NativeFunc("RegExp") { _, args, _ ->
            val first = args.getOrElse(0) { EjsValue.Str("") }
            val flags = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) }
            when (first) {
                is EjsValue.RegexVal -> EjsValue.RegexVal(first.pattern, flags ?: first.flags)
                else -> EjsValue.RegexVal(EjsValues.toJsString(first), flags ?: "")
            }
        }

    private fun createDateConstructor(): EjsValue.NativeFunc {
        val fn = EjsValue.NativeFunc("Date") { _, args, _ ->
            val millis = when {
                args.isEmpty() -> System.currentTimeMillis()
                args.size == 1 -> when (val a = args[0]) {
                    is EjsValue.Num -> a.value.toLong()
                    is EjsValue.DateVal -> a.epochMillis
                    is EjsValue.Str -> runCatching { Instant.parse(a.value).toEpochMilli() }
                        .getOrElse { System.currentTimeMillis() }
                    else -> System.currentTimeMillis()
                }
                else -> {
                    val year = EjsValues.toJsNumber(args[0]).toInt()
                    val month = (EjsValues.toJsNumber(args.getOrElse(1) { EjsValue.Num(0.0) }).toInt() + 1).coerceIn(1, 12)
                    val day = EjsValues.toJsNumber(args.getOrElse(2) { EjsValue.Num(1.0) }).toInt().coerceIn(1, 31)
                    val hour = EjsValues.toJsNumber(args.getOrElse(3) { EjsValue.Num(0.0) }).toInt().coerceIn(0, 23)
                    val minute = EjsValues.toJsNumber(args.getOrElse(4) { EjsValue.Num(0.0) }).toInt().coerceIn(0, 59)
                    val second = EjsValues.toJsNumber(args.getOrElse(5) { EjsValue.Num(0.0) }).toInt().coerceIn(0, 59)
                    runCatching {
                        ZonedDateTime.of(year, month, day, hour, minute, second, 0, ZoneId.systemDefault())
                            .toInstant().toEpochMilli()
                    }.getOrElse { System.currentTimeMillis() }
                }
            }
            EjsValue.DateVal(millis)
        }
        fn.properties["now"] = EjsValue.NativeFunc("now") { _, _, _ ->
            EjsValue.Num(System.currentTimeMillis().toDouble())
        }
        return fn
    }

    private fun createSetConstructor(): EjsValue.NativeFunc =
        EjsValue.NativeFunc("Set") { _, args, _ ->
            val set = LinkedHashSet<EjsValue>()
            args.firstOrNull()?.let { set.addAll(iterableToList(it)) }
            EjsValue.SetVal(set)
        }

    private fun createMapConstructor(): EjsValue.NativeFunc =
        EjsValue.NativeFunc("Map") { _, args, _ ->
            val map = LinkedHashMap<EjsValue, EjsValue>()
            args.firstOrNull()?.let { src ->
                for (entry in iterableToList(src)) {
                    if (entry is EjsValue.Arr && entry.elements.size >= 2) {
                        map[entry.elements[0]] = entry.elements[1]
                    }
                }
            }
            EjsValue.MapVal(map)
        }

    private fun createErrorConstructor(name: String): EjsValue.NativeFunc =
        EjsValue.NativeFunc(name) { _, args, _ ->
            val msg = args.firstOrNull()?.let { EjsValues.toJsString(it) } ?: ""
            EjsValue.Obj().apply {
                setProp("name", EjsValue.Str(name))
                setProp("message", EjsValue.Str(msg))
            }
        }

    private fun createConsoleObject(): EjsValue.Obj {
        val noop = EjsValue.NativeFunc("noop") { _, _, _ -> EjsValue.Undefined }
        return EjsValue.Obj().apply {
            setProp("log", noop)
            setProp("info", noop)
            setProp("debug", noop)
            setProp("warn", noop)
            setProp("error", noop)
        }
    }

    /**
     * Resolves member properties/methods on primitive and built-in JS values.
     */
    fun getMemberProperty(target: EjsValue, key: String, evaluator: EjsScriptEvaluator): EjsValue = when (target) {
        is EjsValue.Str -> getStringProperty(target.value, key)
        is EjsValue.Arr -> getArrayProperty(target, key)
        is EjsValue.Obj -> {
            if (target.hasOwn(key)) target.getProp(key)
            else getObjectProtoProperty(target, key)
        }
        is EjsValue.Num -> getNumberProperty(target.value, key)
        is EjsValue.Bool -> when (key) {
            "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str(target.value.toString()) }
            else -> EjsValue.Undefined
        }
        is EjsValue.RegexVal -> getRegexProperty(target, key)
        is EjsValue.DateVal -> getDateProperty(target, key)
        is EjsValue.SetVal -> getSetProperty(target, key)
        is EjsValue.MapVal -> getMapProperty(target, key)
        is EjsValue.Func -> {
            target.properties[key] ?: when (key) {
                "name" -> EjsValue.Str(target.name)
                "call" -> EjsValue.NativeFunc("call") { _, args, ev ->
                    val thisArg = args.firstOrNull() ?: EjsValue.Undefined
                    ev.invokeFunction(target, thisArg, if (args.size > 1) args.drop(1) else emptyList())
                }
                "apply" -> EjsValue.NativeFunc("apply") { _, args, ev ->
                    val thisArg = args.firstOrNull() ?: EjsValue.Undefined
                    val argArr = (args.getOrNull(1) as? EjsValue.Arr)?.elements ?: emptyList()
                    ev.invokeFunction(target, thisArg, argArr)
                }
                "bind" -> EjsValue.NativeFunc("bind") { _, args, _ ->
                    val boundThis = args.firstOrNull() ?: EjsValue.Undefined
                    val presetArgs = if (args.size > 1) args.drop(1) else emptyList()
                    EjsValue.NativeFunc(target.name) { _, callArgs, ev ->
                        ev.invokeFunction(target, boundThis, presetArgs + callArgs)
                    }
                }
                else -> EjsValue.Undefined
            }
        }
        EjsValue.Undefined, EjsValue.Null -> {
            throw EjsRuntimeException("Cannot read properties of ${EjsValues.toJsString(target)} (reading '$key')")
        }
    }

    private fun getObjectProtoProperty(obj: EjsValue.Obj, key: String): EjsValue = when (key) {
        "hasOwnProperty" -> EjsValue.NativeFunc("hasOwnProperty") { _, args, _ ->
            EjsValue.Bool(obj.hasOwn(EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })))
        }
        "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str("[object Object]") }
        else -> EjsValue.Undefined
    }

    private fun getNumberProperty(n: Double, key: String): EjsValue = when (key) {
        "toFixed" -> EjsValue.NativeFunc("toFixed") { _, args, _ ->
            val digits = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() }?.coerceIn(0, 20) ?: 0
            if (n.isNaN() || n.isInfinite()) EjsValue.Str(EjsValues.formatNumber(n))
            else EjsValue.Str(String.format(java.util.Locale.US, "%.${digits}f", n))
        }
        "toString" -> EjsValue.NativeFunc("toString") { _, args, _ ->
            val radix = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 10
            if (radix == 10 || n.isNaN() || n.isInfinite()) {
                EjsValue.Str(EjsValues.formatNumber(n))
            } else {
                EjsValue.Str(n.toLong().toString(radix.coerceIn(2, 36)))
            }
        }
        else -> EjsValue.Undefined
    }

    private fun getStringProperty(s: String, key: String): EjsValue {
        if (key == "length") return EjsValue.Num(s.length.toDouble())
        key.toIntOrNull()?.let { idx ->
            return if (idx in s.indices) EjsValue.Str(s[idx].toString()) else EjsValue.Undefined
        }
        return when (key) {
            "includes" -> EjsValue.NativeFunc("includes") { _, args, _ ->
                val needle = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
                val pos = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt().coerceAtLeast(0) } ?: 0
                EjsValue.Bool(s.indexOf(needle, pos) >= 0)
            }
            "startsWith" -> EjsValue.NativeFunc("startsWith") { _, args, _ ->
                val prefix = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
                val pos = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt().coerceAtLeast(0) } ?: 0
                EjsValue.Bool(s.startsWith(prefix, pos))
            }
            "endsWith" -> EjsValue.NativeFunc("endsWith") { _, args, _ ->
                val suffix = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
                val endPos = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt().coerceIn(0, s.length) } ?: s.length
                EjsValue.Bool(s.substring(0, endPos).endsWith(suffix))
            }
            "indexOf" -> EjsValue.NativeFunc("indexOf") { _, args, _ ->
                val needle = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
                val from = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt().coerceAtLeast(0) } ?: 0
                EjsValue.Num(s.indexOf(needle, from).toDouble())
            }
            "lastIndexOf" -> EjsValue.NativeFunc("lastIndexOf") { _, args, _ ->
                val needle = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
                val from = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt().coerceIn(0, s.length) } ?: s.length
                EjsValue.Num(s.lastIndexOf(needle, from).toDouble())
            }
            "slice" -> EjsValue.NativeFunc("slice") { _, args, _ ->
                val len = s.length
                var start = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                var end = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: len
                if (start < 0) start = max(len + start, 0) else start = min(start, len)
                if (end < 0) end = max(len + end, 0) else end = min(end, len)
                EjsValue.Str(if (end <= start) "" else s.substring(start, end))
            }
            "substring" -> EjsValue.NativeFunc("substring") { _, args, _ ->
                val len = s.length
                var start = (args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0).coerceIn(0, len)
                var end = (args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: len).coerceIn(0, len)
                if (start > end) {
                    val tmp = start; start = end; end = tmp
                }
                EjsValue.Str(s.substring(start, end))
            }
            "substr" -> EjsValue.NativeFunc("substr") { _, args, _ ->
                val len = s.length
                var start = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                if (start < 0) start = max(len + start, 0)
                if (start >= len) return@NativeFunc EjsValue.Str("")
                val count = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: (len - start)
                if (count <= 0) return@NativeFunc EjsValue.Str("")
                EjsValue.Str(s.substring(start, min(len, start + count)))
            }
            "split" -> EjsValue.NativeFunc("split") { _, args, _ ->
                val sep = args.getOrNull(0)
                val limit = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt().coerceAtLeast(0) }
                val parts = when {
                    sep == null || sep === EjsValue.Undefined -> listOf(s)
                    sep is EjsValue.RegexVal -> sep.compiled.split(s)
                    else -> {
                        val sepStr = EjsValues.toJsString(sep)
                        if (sepStr.isEmpty()) s.map { it.toString() } else s.split(sepStr)
                    }
                }
                val limited = if (limit != null) parts.take(limit) else parts
                EjsValue.Arr(limited.mapTo(mutableListOf()) { EjsValue.Str(it) })
            }
            "trim" -> EjsValue.NativeFunc("trim") { _, _, _ -> EjsValue.Str(s.trim()) }
            "trimStart", "trimLeft" -> EjsValue.NativeFunc("trimStart") { _, _, _ -> EjsValue.Str(s.trimStart()) }
            "trimEnd", "trimRight" -> EjsValue.NativeFunc("trimEnd") { _, _, _ -> EjsValue.Str(s.trimEnd()) }
            "toLowerCase", "toLocaleLowerCase" -> EjsValue.NativeFunc("toLowerCase") { _, _, _ -> EjsValue.Str(s.lowercase()) }
            "toUpperCase", "toLocaleUpperCase" -> EjsValue.NativeFunc("toUpperCase") { _, _, _ -> EjsValue.Str(s.uppercase()) }
            "repeat" -> EjsValue.NativeFunc("repeat") { _, args, _ ->
                val count = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                if (count < 0) throw EjsRuntimeException("Invalid count value for String.repeat: $count")
                EjsValue.Str(s.repeat(count.coerceAtMost(100_000)))
            }
            "padStart" -> EjsValue.NativeFunc("padStart") { _, args, _ ->
                val targetLen = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val pad = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) } ?: " "
                EjsValue.Str(padString(s, targetLen, pad, start = true))
            }
            "padEnd" -> EjsValue.NativeFunc("padEnd") { _, args, _ ->
                val targetLen = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val pad = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) } ?: " "
                EjsValue.Str(padString(s, targetLen, pad, start = false))
            }
            "charAt" -> EjsValue.NativeFunc("charAt") { _, args, _ ->
                val idx = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                EjsValue.Str(if (idx in s.indices) s[idx].toString() else "")
            }
            "charCodeAt" -> EjsValue.NativeFunc("charCodeAt") { _, args, _ ->
                val idx = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                EjsValue.Num(if (idx in s.indices) s[idx].code.toDouble() else Double.NaN)
            }
            "at" -> EjsValue.NativeFunc("at") { _, args, _ ->
                val raw = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val idx = if (raw < 0) s.length + raw else raw
                if (idx in s.indices) EjsValue.Str(s[idx].toString()) else EjsValue.Undefined
            }
            "concat" -> EjsValue.NativeFunc("concat") { _, args, _ ->
                EjsValue.Str(s + args.joinToString("") { EjsValues.toJsString(it) })
            }
            "replace" -> EjsValue.NativeFunc("replace") { _, args, ev ->
                val search = args.getOrElse(0) { EjsValue.Undefined }
                val repl = args.getOrElse(1) { EjsValue.Undefined }
                EjsValue.Str(jsStringReplace(s, search, repl, replaceAll = false, evaluator = ev))
            }
            "replaceAll" -> EjsValue.NativeFunc("replaceAll") { _, args, ev ->
                val search = args.getOrElse(0) { EjsValue.Undefined }
                val repl = args.getOrElse(1) { EjsValue.Undefined }
                EjsValue.Str(jsStringReplace(s, search, repl, replaceAll = true, evaluator = ev))
            }
            "match" -> EjsValue.NativeFunc("match") { _, args, _ ->
                val pat = args.getOrElse(0) { EjsValue.Str("") }
                val regexVal = if (pat is EjsValue.RegexVal) pat else EjsValue.RegexVal(EjsValues.toJsString(pat))
                if (regexVal.isGlobal) {
                    val all = regexVal.compiled.findAll(s).mapTo(mutableListOf<EjsValue>()) { EjsValue.Str(it.value) }
                    if (all.isEmpty()) EjsValue.Null else EjsValue.Arr(all)
                } else {
                    val m = regexVal.compiled.find(s) ?: return@NativeFunc EjsValue.Null
                    EjsValue.Arr(m.groupValues.mapTo(mutableListOf()) { EjsValue.Str(it) })
                }
            }
            "matchAll" -> EjsValue.NativeFunc("matchAll") { _, args, _ ->
                val pat = args.getOrElse(0) { EjsValue.Str("") }
                val regexVal = if (pat is EjsValue.RegexVal) pat else EjsValue.RegexVal(EjsValues.toJsString(pat), "g")
                val out = regexVal.compiled.findAll(s).mapTo(mutableListOf<EjsValue>()) { mr ->
                    EjsValue.Arr(mr.groupValues.mapTo(mutableListOf()) { EjsValue.Str(it) })
                }
                EjsValue.Arr(out)
            }
            "search" -> EjsValue.NativeFunc("search") { _, args, _ ->
                val pat = args.getOrElse(0) { EjsValue.Str("") }
                val regexVal = if (pat is EjsValue.RegexVal) pat else EjsValue.RegexVal(EjsValues.toJsString(pat))
                val m = regexVal.compiled.find(s)
                EjsValue.Num((m?.range?.first ?: -1).toDouble())
            }
            "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str(s) }
            else -> EjsValue.Undefined
        }
    }

    private fun padString(s: String, targetLen: Int, pad: String, start: Boolean): String {
        if (s.length >= targetLen || pad.isEmpty()) return s
        val needed = (targetLen - s.length).coerceAtMost(100_000)
        val sb = StringBuilder(needed)
        while (sb.length < needed) sb.append(pad)
        val filler = sb.substring(0, needed)
        return if (start) filler + s else s + filler
    }

    private fun jsStringReplace(
        input: String,
        search: EjsValue,
        repl: EjsValue,
        replaceAll: Boolean,
        evaluator: EjsScriptEvaluator,
    ): String {
        val invokeReplacer: ((MatchResult) -> CharSequence)? = if (repl is EjsValue.Func) {
            { mr ->
                val cbArgs = mutableListOf<EjsValue>()
                for (g in mr.groupValues) cbArgs += EjsValue.Str(g)
                cbArgs += EjsValue.Num(mr.range.first.toDouble())
                cbArgs += EjsValue.Str(input)
                EjsValues.toJsString(evaluator.invokeFunction(repl, EjsValue.Undefined, cbArgs))
            }
        } else {
            null
        }

        if (search is EjsValue.RegexVal) {
            val all = replaceAll || search.isGlobal
            return if (invokeReplacer != null) {
                if (all) search.compiled.replace(input, invokeReplacer)
                else {
                    val m = search.compiled.find(input) ?: return input
                    input.replaceRange(m.range, invokeReplacer(m))
                }
            } else {
                val replStr = EjsValues.toJsString(repl)
                if (all) {
                    search.compiled.replace(input) { mr -> EjsTempRegexManager.expandJsReplacement(replStr, mr, input) }
                } else {
                    val m = search.compiled.find(input) ?: return input
                    input.replaceRange(m.range, EjsTempRegexManager.expandJsReplacement(replStr, m, input))
                }
            }
        }

        val needle = EjsValues.toJsString(search)
        if (repl is EjsValue.Func) {
            if (!replaceAll) {
                val idx = input.indexOf(needle)
                if (idx == -1) return input
                val rep = EjsValues.toJsString(
                    evaluator.invokeFunction(
                        repl,
                        EjsValue.Undefined,
                        listOf(EjsValue.Str(needle), EjsValue.Num(idx.toDouble()), EjsValue.Str(input)),
                    ),
                )
                return input.replaceRange(idx, idx + needle.length, rep)
            }
            if (needle.isEmpty()) return input
            val sb = StringBuilder(input.length)
            var cursor = 0
            while (true) {
                val idx = input.indexOf(needle, cursor)
                if (idx == -1) {
                    sb.append(input, cursor, input.length)
                    break
                }
                sb.append(input, cursor, idx)
                val rep = EjsValues.toJsString(
                    evaluator.invokeFunction(
                        repl,
                        EjsValue.Undefined,
                        listOf(EjsValue.Str(needle), EjsValue.Num(idx.toDouble()), EjsValue.Str(input)),
                    ),
                )
                sb.append(rep)
                cursor = idx + needle.length
            }
            return sb.toString()
        }

        val replStr = EjsValues.toJsString(repl)
        return if (replaceAll) input.replace(needle, replStr) else input.replaceFirst(needle, replStr)
    }

    private fun getArrayProperty(arr: EjsValue.Arr, key: String): EjsValue {
        if (key == "length") return EjsValue.Num(arr.elements.size.toDouble())
        key.toIntOrNull()?.let { idx ->
            return if (idx in arr.elements.indices) arr.elements[idx] else EjsValue.Undefined
        }
        return when (key) {
            "push" -> EjsValue.NativeFunc("push") { _, args, _ ->
                arr.elements.addAll(args)
                EjsValue.Num(arr.elements.size.toDouble())
            }
            "pop" -> EjsValue.NativeFunc("pop") { _, _, _ ->
                if (arr.elements.isEmpty()) EjsValue.Undefined else arr.elements.removeAt(arr.elements.lastIndex)
            }
            "shift" -> EjsValue.NativeFunc("shift") { _, _, _ ->
                if (arr.elements.isEmpty()) EjsValue.Undefined else arr.elements.removeAt(0)
            }
            "unshift" -> EjsValue.NativeFunc("unshift") { _, args, _ ->
                arr.elements.addAll(0, args)
                EjsValue.Num(arr.elements.size.toDouble())
            }
            "slice" -> EjsValue.NativeFunc("slice") { _, args, _ ->
                val len = arr.elements.size
                var start = args.getOrNull(0)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                var end = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsNumber(it).toInt() } ?: len
                if (start < 0) start = max(len + start, 0) else start = min(start, len)
                if (end < 0) end = max(len + end, 0) else end = min(end, len)
                if (end <= start) EjsValue.Arr() else EjsValue.Arr(arr.elements.subList(start, end).toMutableList())
            }
            "splice" -> EjsValue.NativeFunc("splice") { _, args, _ ->
                val len = arr.elements.size
                if (args.isEmpty()) return@NativeFunc EjsValue.Arr()
                var start = EjsValues.toJsNumber(args[0]).toInt()
                start = if (start < 0) max(len + start, 0) else min(start, len)
                val deleteCount = if (args.size >= 2) {
                    EjsValues.toJsNumber(args[1]).toInt().coerceIn(0, len - start)
                } else {
                    len - start
                }
                val removed = mutableListOf<EjsValue>()
                repeat(deleteCount) { removed += arr.elements.removeAt(start) }
                val insertItems = if (args.size > 2) args.drop(2) else emptyList()
                arr.elements.addAll(start, insertItems)
                EjsValue.Arr(removed)
            }
            "concat" -> EjsValue.NativeFunc("concat") { _, args, _ ->
                val out = arr.elements.toMutableList()
                for (arg in args) {
                    if (arg is EjsValue.Arr) out.addAll(arg.elements) else out.add(arg)
                }
                EjsValue.Arr(out)
            }
            "join" -> EjsValue.NativeFunc("join") { _, args, _ ->
                val sep = args.firstOrNull()?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) } ?: ","
                EjsValue.Str(arr.elements.joinToString(sep) {
                    if (it === EjsValue.Undefined || it === EjsValue.Null) "" else EjsValues.toJsString(it)
                })
            }
            "includes" -> EjsValue.NativeFunc("includes") { _, args, _ ->
                val needle = args.getOrElse(0) { EjsValue.Undefined }
                val from = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val start = if (from < 0) max(arr.elements.size + from, 0) else from
                for (i in start until arr.elements.size) {
                    val el = arr.elements[i]
                    if (EjsValues.strictEquals(el, needle) ||
                        (el is EjsValue.Num && needle is EjsValue.Num && el.value.isNaN() && needle.value.isNaN())
                    ) {
                        return@NativeFunc EjsValue.Bool(true)
                    }
                }
                EjsValue.Bool(false)
            }
            "indexOf" -> EjsValue.NativeFunc("indexOf") { _, args, _ ->
                val needle = args.getOrElse(0) { EjsValue.Undefined }
                val from = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val start = if (from < 0) max(arr.elements.size + from, 0) else from
                for (i in start until arr.elements.size) {
                    if (EjsValues.strictEquals(arr.elements[i], needle)) return@NativeFunc EjsValue.Num(i.toDouble())
                }
                EjsValue.Num(-1.0)
            }
            "lastIndexOf" -> EjsValue.NativeFunc("lastIndexOf") { _, args, _ ->
                val needle = args.getOrElse(0) { EjsValue.Undefined }
                val from = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: (arr.elements.size - 1)
                val start = (if (from < 0) arr.elements.size + from else from).coerceAtMost(arr.elements.lastIndex)
                for (i in start downTo 0) {
                    if (EjsValues.strictEquals(arr.elements[i], needle)) return@NativeFunc EjsValue.Num(i.toDouble())
                }
                EjsValue.Num(-1.0)
            }
            "at" -> EjsValue.NativeFunc("at") { _, args, _ ->
                val raw = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                val idx = if (raw < 0) arr.elements.size + raw else raw
                arr.elements.getOrElse(idx) { EjsValue.Undefined }
            }
            "find" -> EjsValue.NativeFunc("find") { _, args, ev ->
                val cb = requireCallback(args, "find")
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc snapshot[i]
                    }
                }
                EjsValue.Undefined
            }
            "findIndex" -> EjsValue.NativeFunc("findIndex") { _, args, ev ->
                val cb = requireCallback(args, "findIndex")
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc EjsValue.Num(i.toDouble())
                    }
                }
                EjsValue.Num(-1.0)
            }
            "findLast" -> EjsValue.NativeFunc("findLast") { _, args, ev ->
                val cb = requireCallback(args, "findLast")
                val snapshot = arr.elements.toList()
                for (i in snapshot.lastIndex downTo 0) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc snapshot[i]
                    }
                }
                EjsValue.Undefined
            }
            "findLastIndex" -> EjsValue.NativeFunc("findLastIndex") { _, args, ev ->
                val cb = requireCallback(args, "findLastIndex")
                val snapshot = arr.elements.toList()
                for (i in snapshot.lastIndex downTo 0) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc EjsValue.Num(i.toDouble())
                    }
                }
                EjsValue.Num(-1.0)
            }
            "filter" -> EjsValue.NativeFunc("filter") { _, args, ev ->
                val cb = requireCallback(args, "filter")
                val out = mutableListOf<EjsValue>()
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        out += snapshot[i]
                    }
                }
                EjsValue.Arr(out)
            }
            "map" -> EjsValue.NativeFunc("map") { _, args, ev ->
                val cb = requireCallback(args, "map")
                val snapshot = arr.elements.toList()
                val out = ArrayList<EjsValue>(snapshot.size)
                for (i in snapshot.indices) {
                    out += ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr))
                }
                EjsValue.Arr(out)
            }
            "flatMap" -> EjsValue.NativeFunc("flatMap") { _, args, ev ->
                val cb = requireCallback(args, "flatMap")
                val out = mutableListOf<EjsValue>()
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    val mapped = ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr))
                    if (mapped is EjsValue.Arr) out.addAll(mapped.elements) else out += mapped
                }
                EjsValue.Arr(out)
            }
            "reduce" -> EjsValue.NativeFunc("reduce") { _, args, ev ->
                val cb = requireCallback(args, "reduce")
                val snapshot = arr.elements.toList()
                var acc: EjsValue
                var startIdx: Int
                if (args.size >= 2) {
                    acc = args[1]
                    startIdx = 0
                } else {
                    if (snapshot.isEmpty()) throw EjsRuntimeException("Reduce of empty array with no initial value")
                    acc = snapshot[0]
                    startIdx = 1
                }
                for (i in startIdx until snapshot.size) {
                    acc = ev.invokeFunction(cb, EjsValue.Undefined, listOf(acc, snapshot[i], EjsValue.Num(i.toDouble()), arr))
                }
                acc
            }
            "reduceRight" -> EjsValue.NativeFunc("reduceRight") { _, args, ev ->
                val cb = requireCallback(args, "reduceRight")
                val snapshot = arr.elements.toList()
                var acc: EjsValue
                var startIdx: Int
                if (args.size >= 2) {
                    acc = args[1]
                    startIdx = snapshot.lastIndex
                } else {
                    if (snapshot.isEmpty()) throw EjsRuntimeException("Reduce of empty array with no initial value")
                    acc = snapshot.last()
                    startIdx = snapshot.lastIndex - 1
                }
                for (i in startIdx downTo 0) {
                    acc = ev.invokeFunction(cb, EjsValue.Undefined, listOf(acc, snapshot[i], EjsValue.Num(i.toDouble()), arr))
                }
                acc
            }
            "forEach" -> EjsValue.NativeFunc("forEach") { _, args, ev ->
                val cb = requireCallback(args, "forEach")
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr))
                }
                EjsValue.Undefined
            }
            "some" -> EjsValue.NativeFunc("some") { _, args, ev ->
                val cb = requireCallback(args, "some")
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    if (EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc EjsValue.Bool(true)
                    }
                }
                EjsValue.Bool(false)
            }
            "every" -> EjsValue.NativeFunc("every") { _, args, ev ->
                val cb = requireCallback(args, "every")
                val snapshot = arr.elements.toList()
                for (i in snapshot.indices) {
                    if (!EjsValues.toTruthy(ev.invokeFunction(cb, EjsValue.Undefined, listOf(snapshot[i], EjsValue.Num(i.toDouble()), arr)))) {
                        return@NativeFunc EjsValue.Bool(false)
                    }
                }
                EjsValue.Bool(true)
            }
            "flat" -> EjsValue.NativeFunc("flat") { _, args, _ ->
                val depth = args.firstOrNull()?.let { EjsValues.toJsNumber(it).toInt() } ?: 1
                EjsValue.Arr(flattenList(arr.elements, depth))
            }
            "reverse" -> EjsValue.NativeFunc("reverse") { _, _, _ ->
                arr.elements.reverse()
                arr
            }
            "sort" -> EjsValue.NativeFunc("sort") { _, args, ev ->
                val cmp = args.firstOrNull() as? EjsValue.Func
                if (cmp == null) {
                    arr.elements.sortBy { EjsValues.toJsString(it) }
                } else {
                    arr.elements.sortWith { a, b ->
                        val res = EjsValues.toJsNumber(ev.invokeFunction(cmp, EjsValue.Undefined, listOf(a, b)))
                        when {
                            res.isNaN() || res == 0.0 -> 0
                            res < 0.0 -> -1
                            else -> 1
                        }
                    }
                }
                arr
            }
            "fill" -> EjsValue.NativeFunc("fill") { _, args, _ ->
                val v = args.getOrElse(0) { EjsValue.Undefined }
                val len = arr.elements.size
                var start = args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 0
                var end = args.getOrNull(2)?.let { EjsValues.toJsNumber(it).toInt() } ?: len
                if (start < 0) start = max(len + start, 0) else start = min(start, len)
                if (end < 0) end = max(len + end, 0) else end = min(end, len)
                for (i in start until end) arr.elements[i] = v
                arr
            }
            "keys" -> EjsValue.NativeFunc("keys") { _, _, _ ->
                EjsValue.Arr(arr.elements.indices.mapTo(mutableListOf()) { EjsValue.Num(it.toDouble()) })
            }
            "values" -> EjsValue.NativeFunc("values") { _, _, _ ->
                EjsValue.Arr(arr.elements.toMutableList())
            }
            "entries" -> EjsValue.NativeFunc("entries") { _, _, _ ->
                EjsValue.Arr(arr.elements.mapIndexedTo(mutableListOf()) { i, v ->
                    EjsValue.Arr(mutableListOf(EjsValue.Num(i.toDouble()), v))
                })
            }
            "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str(arr.toString()) }
            else -> EjsValue.Undefined
        }
    }

    private fun getRegexProperty(regex: EjsValue.RegexVal, key: String): EjsValue = when (key) {
        "source" -> EjsValue.Str(regex.pattern)
        "flags" -> EjsValue.Str(regex.flags)
        "global" -> EjsValue.Bool(regex.isGlobal)
        "ignoreCase" -> EjsValue.Bool(regex.isIgnoreCase)
        "multiline" -> EjsValue.Bool(regex.isMultiline)
        "lastIndex" -> EjsValue.Num(regex.lastIndex.toDouble())
        "test" -> EjsValue.NativeFunc("test") { _, args, _ ->
            val input = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
            val start = if (regex.isGlobal) regex.lastIndex.coerceIn(0, input.length) else 0
            val m = regex.compiled.find(input, start)
            if (regex.isGlobal) {
                regex.lastIndex = if (m != null) m.range.last + 1 else 0
            }
            EjsValue.Bool(m != null)
        }
        "exec" -> EjsValue.NativeFunc("exec") { _, args, _ ->
            val input = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Undefined })
            val start = if (regex.isGlobal) regex.lastIndex.coerceIn(0, input.length) else 0
            val m = regex.compiled.find(input, start)
            if (regex.isGlobal) {
                regex.lastIndex = if (m != null) m.range.last + 1 else 0
            }
            if (m == null) EjsValue.Null
            else EjsValue.Arr(m.groupValues.mapTo(mutableListOf()) { EjsValue.Str(it) })
        }
        "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str(regex.toString()) }
        else -> EjsValue.Undefined
    }

    private fun getDateProperty(date: EjsValue.DateVal, key: String): EjsValue {
        fun zdt(): ZonedDateTime = Instant.ofEpochMilli(date.epochMillis).atZone(ZoneId.systemDefault())
        return when (key) {
            "getTime" -> EjsValue.NativeFunc("getTime") { _, _, _ -> EjsValue.Num(date.epochMillis.toDouble()) }
            "getFullYear" -> EjsValue.NativeFunc("getFullYear") { _, _, _ -> EjsValue.Num(zdt().year.toDouble()) }
            "getMonth" -> EjsValue.NativeFunc("getMonth") { _, _, _ -> EjsValue.Num((zdt().monthValue - 1).toDouble()) }
            "getDate" -> EjsValue.NativeFunc("getDate") { _, _, _ -> EjsValue.Num(zdt().dayOfMonth.toDouble()) }
            "getDay" -> EjsValue.NativeFunc("getDay") { _, _, _ -> EjsValue.Num((zdt().dayOfWeek.value % 7).toDouble()) }
            "getHours" -> EjsValue.NativeFunc("getHours") { _, _, _ -> EjsValue.Num(zdt().hour.toDouble()) }
            "getMinutes" -> EjsValue.NativeFunc("getMinutes") { _, _, _ -> EjsValue.Num(zdt().minute.toDouble()) }
            "getSeconds" -> EjsValue.NativeFunc("getSeconds") { _, _, _ -> EjsValue.Num(zdt().second.toDouble()) }
            "toISOString" -> EjsValue.NativeFunc("toISOString") { _, _, _ -> EjsValue.Str(Instant.ofEpochMilli(date.epochMillis).toString()) }
            "toLocaleDateString" -> EjsValue.NativeFunc("toLocaleDateString") { _, _, _ -> EjsValue.Str(zdt().toLocalDate().toString()) }
            "toLocaleTimeString" -> EjsValue.NativeFunc("toLocaleTimeString") { _, _, _ -> EjsValue.Str(zdt().toLocalTime().withNano(0).toString()) }
            "toString" -> EjsValue.NativeFunc("toString") { _, _, _ -> EjsValue.Str(date.toString()) }
            else -> EjsValue.Undefined
        }
    }

    private fun getSetProperty(set: EjsValue.SetVal, key: String): EjsValue = when (key) {
        "size" -> EjsValue.Num(set.items.size.toDouble())
        "add" -> EjsValue.NativeFunc("add") { _, args, _ ->
            set.items.add(args.getOrElse(0) { EjsValue.Undefined })
            set
        }
        "has" -> EjsValue.NativeFunc("has") { _, args, _ ->
            EjsValue.Bool(args.getOrElse(0) { EjsValue.Undefined } in set.items)
        }
        "delete" -> EjsValue.NativeFunc("delete") { _, args, _ ->
            EjsValue.Bool(set.items.remove(args.getOrElse(0) { EjsValue.Undefined }))
        }
        "clear" -> EjsValue.NativeFunc("clear") { _, _, _ ->
            set.items.clear()
            EjsValue.Undefined
        }
        "values" -> EjsValue.NativeFunc("values") { _, _, _ ->
            EjsValue.Arr(set.items.toMutableList())
        }
        "forEach" -> EjsValue.NativeFunc("forEach") { _, args, ev ->
            val cb = requireCallback(args, "Set.forEach")
            for (item in set.items.toList()) {
                ev.invokeFunction(cb, EjsValue.Undefined, listOf(item, item, set))
            }
            EjsValue.Undefined
        }
        else -> EjsValue.Undefined
    }

    private fun getMapProperty(map: EjsValue.MapVal, key: String): EjsValue = when (key) {
        "size" -> EjsValue.Num(map.entries.size.toDouble())
        "get" -> EjsValue.NativeFunc("get") { _, args, _ ->
            map.entries[args.getOrElse(0) { EjsValue.Undefined }] ?: EjsValue.Undefined
        }
        "set" -> EjsValue.NativeFunc("set") { _, args, _ ->
            map.entries[args.getOrElse(0) { EjsValue.Undefined }] = args.getOrElse(1) { EjsValue.Undefined }
            map
        }
        "has" -> EjsValue.NativeFunc("has") { _, args, _ ->
            EjsValue.Bool(args.getOrElse(0) { EjsValue.Undefined } in map.entries)
        }
        "delete" -> EjsValue.NativeFunc("delete") { _, args, _ ->
            EjsValue.Bool(map.entries.remove(args.getOrElse(0) { EjsValue.Undefined }) != null)
        }
        "clear" -> EjsValue.NativeFunc("clear") { _, _, _ ->
            map.entries.clear()
            EjsValue.Undefined
        }
        "keys" -> EjsValue.NativeFunc("keys") { _, _, _ -> EjsValue.Arr(map.entries.keys.toMutableList()) }
        "values" -> EjsValue.NativeFunc("values") { _, _, _ -> EjsValue.Arr(map.entries.values.toMutableList()) }
        "entries" -> EjsValue.NativeFunc("entries") { _, _, _ ->
            EjsValue.Arr(map.entries.entries.mapTo(mutableListOf()) { (k, v) -> EjsValue.Arr(mutableListOf(k, v)) })
        }
        else -> EjsValue.Undefined
    }

    /**
     * Lodash (`_`) helper object covering high-frequency ST-Prompt-Template card utilities.
     */
    fun createLodashObject(): EjsValue.Obj {
        val lo = EjsValue.Obj()
        lo.setProp("get", EjsValue.NativeFunc("_.get") { _, args, _ ->
            getPath(
                args.getOrElse(0) { EjsValue.Undefined },
                args.getOrElse(1) { EjsValue.Undefined },
                args.getOrElse(2) { EjsValue.Undefined },
            )
        })
        lo.setProp("set", EjsValue.NativeFunc("_.set") { _, args, _ ->
            setPath(
                args.getOrElse(0) { EjsValue.Undefined },
                args.getOrElse(1) { EjsValue.Undefined },
                args.getOrElse(2) { EjsValue.Undefined },
            )
        })
        lo.setProp("unset", EjsValue.NativeFunc("_.unset") { _, args, _ ->
            EjsValue.Bool(unsetPath(args.getOrElse(0) { EjsValue.Undefined }, args.getOrElse(1) { EjsValue.Undefined }))
        })
        lo.setProp("has", EjsValue.NativeFunc("_.has") { _, args, _ ->
            EjsValue.Bool(hasPath(args.getOrElse(0) { EjsValue.Undefined }, args.getOrElse(1) { EjsValue.Undefined }))
        })
        lo.setProp("merge", EjsValue.NativeFunc("_.merge") { _, args, _ ->
            if (args.isEmpty()) return@NativeFunc EjsValue.Obj()
            var acc = args[0]
            for (i in 1 until args.size) acc = mergeValues(acc, args[i], replaceArrays = false)
            acc
        })
        lo.setProp("mergeWith", EjsValue.NativeFunc("_.mergeWith") { _, args, ev ->
            if (args.isEmpty()) return@NativeFunc EjsValue.Obj()
            val customizer = args.lastOrNull() as? EjsValue.Func
            val sourcesEnd = if (customizer != null) args.size - 1 else args.size
            var acc = args[0]
            for (i in 1 until sourcesEnd) {
                acc = mergeValues(acc, args[i], replaceArrays = false, customizer = customizer, evaluator = ev)
            }
            acc
        })
        lo.setProp("defaults", EjsValue.NativeFunc("_.defaults") { _, args, _ ->
            val target = args.firstOrNull() as? EjsValue.Obj ?: return@NativeFunc args.firstOrNull() ?: EjsValue.Obj()
            for (i in 1 until args.size) {
                val src = args[i] as? EjsValue.Obj ?: continue
                for ((k, v) in src.snapshotProperties()) {
                    if (!target.hasOwn(k) || target.getProp(k) === EjsValue.Undefined) target.setProp(k, v)
                }
            }
            target
        })
        lo.setProp("clone", EjsValue.NativeFunc("_.clone") { _, args, _ ->
            when (val v = args.getOrElse(0) { EjsValue.Undefined }) {
                is EjsValue.Arr -> EjsValue.Arr(v.elements.toMutableList())
                is EjsValue.Obj -> EjsValue.Obj(LinkedHashMap(v.snapshotProperties()))
                else -> v
            }
        })
        lo.setProp("cloneDeep", EjsValue.NativeFunc("_.cloneDeep") { _, args, _ ->
            EjsValues.deepClone(args.getOrElse(0) { EjsValue.Undefined })
        })
        lo.setProp("isEmpty", EjsValue.NativeFunc("_.isEmpty") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            val empty = when (v) {
                EjsValue.Undefined, EjsValue.Null, is EjsValue.Bool, is EjsValue.Num -> true
                is EjsValue.Str -> v.value.isEmpty()
                is EjsValue.Arr -> v.elements.isEmpty()
                is EjsValue.Obj -> v.allKeys().isEmpty()
                is EjsValue.SetVal -> v.items.isEmpty()
                is EjsValue.MapVal -> v.entries.isEmpty()
                else -> false
            }
            EjsValue.Bool(empty)
        })
        lo.setProp("isEqual", EjsValue.NativeFunc("_.isEqual") { _, args, _ ->
            EjsValue.Bool(EjsValues.deepEquals(args.getOrElse(0) { EjsValue.Undefined }, args.getOrElse(1) { EjsValue.Undefined }))
        })
        lo.setProp("isArray", EjsValue.NativeFunc("_.isArray") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Arr) })
        lo.setProp("isPlainObject", EjsValue.NativeFunc("_.isPlainObject") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Obj) })
        lo.setProp("isObject", EjsValue.NativeFunc("_.isObject") { _, args, _ ->
            val v = args.firstOrNull()
            EjsValue.Bool(v is EjsValue.Obj || v is EjsValue.Arr || v is EjsValue.Func || v is EjsValue.RegexVal || v is EjsValue.DateVal)
        })
        lo.setProp("isString", EjsValue.NativeFunc("_.isString") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Str) })
        lo.setProp("isNumber", EjsValue.NativeFunc("_.isNumber") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Num) })
        lo.setProp("isBoolean", EjsValue.NativeFunc("_.isBoolean") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Bool) })
        lo.setProp("isNil", EjsValue.NativeFunc("_.isNil") { _, args, _ ->
            val v = args.getOrElse(0) { EjsValue.Undefined }
            EjsValue.Bool(v === EjsValue.Undefined || v === EjsValue.Null)
        })
        lo.setProp("isNull", EjsValue.NativeFunc("_.isNull") { _, args, _ -> EjsValue.Bool(args.firstOrNull() === EjsValue.Null) })
        lo.setProp("isUndefined", EjsValue.NativeFunc("_.isUndefined") { _, args, _ ->
            EjsValue.Bool(args.getOrElse(0) { EjsValue.Undefined } === EjsValue.Undefined)
        })
        lo.setProp("isFunction", EjsValue.NativeFunc("_.isFunction") { _, args, _ -> EjsValue.Bool(args.firstOrNull() is EjsValue.Func) })
        lo.setProp("clamp", EjsValue.NativeFunc("_.clamp") { _, args, _ ->
            val n = EjsValues.toJsNumber(args.getOrElse(0) { EjsValue.Num(0.0) })
            if (args.size == 2) {
                val upper = EjsValues.toJsNumber(args[1])
                EjsValue.Num(min(n, upper))
            } else {
                val lower = EjsValues.toJsNumber(args.getOrElse(1) { EjsValue.Num(Double.NEGATIVE_INFINITY) })
                val upper = EjsValues.toJsNumber(args.getOrElse(2) { EjsValue.Num(Double.POSITIVE_INFINITY) })
                EjsValue.Num(n.coerceIn(min(lower, upper), max(lower, upper)))
            }
        })
        lo.setProp("random", EjsValue.NativeFunc("_.random") { _, args, _ ->
            var lower = 0.0
            var upper = 1.0
            var floating = false
            when (args.size) {
                0 -> { lower = 0.0; upper = 1.0 }
                1 -> {
                    val a = args[0]
                    if (a is EjsValue.Bool) floating = a.value
                    else upper = EjsValues.toJsNumber(a)
                }
                else -> {
                    lower = EjsValues.toJsNumber(args[0])
                    upper = EjsValues.toJsNumber(args[1])
                    if (args.size >= 3) floating = EjsValues.toTruthy(args[2])
                }
            }
            if (lower > upper) {
                val tmp = lower; lower = upper; upper = tmp
            }
            if (floating || floor(lower) != lower || floor(upper) != upper) {
                EjsValue.Num(lower + Random.nextDouble() * (upper - lower))
            } else {
                val loInt = lower.toInt()
                val hiInt = upper.toInt()
                EjsValue.Num(if (loInt == hiInt) loInt.toDouble() else Random.nextInt(loInt, hiInt + 1).toDouble())
            }
        })
        lo.setProp("sample", EjsValue.NativeFunc("_.sample") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined })
            if (list.isEmpty()) EjsValue.Undefined else list[Random.nextInt(list.size)]
        })
        lo.setProp("sampleSize", EjsValue.NativeFunc("_.sampleSize") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined }).toMutableList()
            val n = (args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 1).coerceIn(0, list.size)
            list.shuffle()
            EjsValue.Arr(list.take(n).toMutableList())
        })
        lo.setProp("shuffle", EjsValue.NativeFunc("_.shuffle") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined }).toMutableList()
            list.shuffle()
            EjsValue.Arr(list)
        })
        lo.setProp("uniq", EjsValue.NativeFunc("_.uniq") { _, args, _ ->
            val out = mutableListOf<EjsValue>()
            for (item in collectionValues(args.getOrElse(0) { EjsValue.Undefined })) {
                if (out.none { EjsValues.strictEquals(it, item) }) out += item
            }
            EjsValue.Arr(out)
        })
        lo.setProp("compact", EjsValue.NativeFunc("_.compact") { _, args, _ ->
            EjsValue.Arr(collectionValues(args.getOrElse(0) { EjsValue.Undefined }).filterTo(mutableListOf()) { EjsValues.toTruthy(it) })
        })
        lo.setProp("flatten", EjsValue.NativeFunc("_.flatten") { _, args, _ ->
            val src = (args.firstOrNull() as? EjsValue.Arr)?.elements ?: emptyList()
            EjsValue.Arr(flattenList(src, 1))
        })
        lo.setProp("flattenDeep", EjsValue.NativeFunc("_.flattenDeep") { _, args, _ ->
            val src = (args.firstOrNull() as? EjsValue.Arr)?.elements ?: emptyList()
            EjsValue.Arr(flattenList(src, 64))
        })
        lo.setProp("concat", EjsValue.NativeFunc("_.concat") { _, args, _ ->
            val out = mutableListOf<EjsValue>()
            for (arg in args) {
                if (arg is EjsValue.Arr) out.addAll(arg.elements) else out += arg
            }
            EjsValue.Arr(out)
        })
        lo.setProp("sum", EjsValue.NativeFunc("_.sum") { _, args, _ ->
            var total = 0.0
            for (item in collectionValues(args.getOrElse(0) { EjsValue.Undefined })) {
                val n = EjsValues.toJsNumber(item)
                if (!n.isNaN()) total += n
            }
            EjsValue.Num(total)
        })
        lo.setProp("min", EjsValue.NativeFunc("_.min") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined })
            list.minByOrNull { EjsValues.toJsNumber(it) } ?: EjsValue.Undefined
        })
        lo.setProp("max", EjsValue.NativeFunc("_.max") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined })
            list.maxByOrNull { EjsValues.toJsNumber(it) } ?: EjsValue.Undefined
        })
        lo.setProp("groupBy", EjsValue.NativeFunc("_.groupBy") { _, args, ev ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined })
            val iteratee = args.getOrNull(1)
            val grouped = EjsValue.Obj()
            for (item in list) {
                val key = when (iteratee) {
                    is EjsValue.Func -> EjsValues.toJsString(ev.invokeFunction(iteratee, EjsValue.Undefined, listOf(item)))
                    is EjsValue.Str -> EjsValues.toJsString(getPath(item, iteratee))
                    else -> EjsValues.toJsString(item)
                }
                val bucket = (grouped.getProp(key) as? EjsValue.Arr) ?: EjsValue.Arr().also { grouped.setProp(key, it) }
                bucket.elements.add(item)
            }
            grouped
        })
        lo.setProp("pick", EjsValue.NativeFunc("_.pick") { _, args, _ ->
            val src = args.getOrNull(0) ?: return@NativeFunc EjsValue.Obj()
            val out = EjsValue.Obj()
            val keys = args.drop(1).flatMap { if (it is EjsValue.Arr) it.elements else listOf(it) }
            for (k in keys) {
                if (hasPath(src, k)) setPath(out, k, getPath(src, k))
            }
            out
        })
        lo.setProp("omit", EjsValue.NativeFunc("_.omit") { _, args, _ ->
            val src = args.getOrNull(0) ?: return@NativeFunc EjsValue.Obj()
            val out = EjsValues.deepClone(src)
            val keys = args.drop(1).flatMap { if (it is EjsValue.Arr) it.elements else listOf(it) }
            for (k in keys) unsetPath(out, k)
            out
        })
        lo.setProp("keys", EjsValue.NativeFunc("_.keys") { _, args, _ ->
            when (val target = args.firstOrNull()) {
                is EjsValue.Obj -> EjsValue.Arr(target.allKeys().mapTo(mutableListOf()) { EjsValue.Str(it) })
                is EjsValue.Arr -> EjsValue.Arr(target.elements.indices.mapTo(mutableListOf()) { EjsValue.Str(it.toString()) })
                else -> EjsValue.Arr()
            }
        })
        lo.setProp("values", EjsValue.NativeFunc("_.values") { _, args, _ ->
            EjsValue.Arr(collectionValues(args.getOrElse(0) { EjsValue.Undefined }).toMutableList())
        })
        lo.setProp("entries", EjsValue.NativeFunc("_.entries") { _, args, _ ->
            when (val target = args.firstOrNull()) {
                is EjsValue.Obj -> EjsValue.Arr(
                    target.snapshotProperties().entries.mapTo(mutableListOf()) { (k, v) ->
                        EjsValue.Arr(mutableListOf(EjsValue.Str(k), v))
                    },
                )
                is EjsValue.Arr -> EjsValue.Arr(
                    target.elements.mapIndexedTo(mutableListOf()) { i, v ->
                        EjsValue.Arr(mutableListOf(EjsValue.Str(i.toString()), v))
                    },
                )
                else -> EjsValue.Arr()
            }
        })
        lo.setProp("castArray", EjsValue.NativeFunc("_.castArray") { _, args, _ ->
            val v = args.firstOrNull() ?: return@NativeFunc EjsValue.Arr()
            if (v is EjsValue.Arr) v else EjsValue.Arr(mutableListOf(v))
        })
        lo.setProp("size", EjsValue.NativeFunc("_.size") { _, args, _ ->
            val sz = when (val v = args.getOrElse(0) { EjsValue.Undefined }) {
                is EjsValue.Arr -> v.elements.size
                is EjsValue.Obj -> v.allKeys().size
                is EjsValue.Str -> v.value.length
                is EjsValue.SetVal -> v.items.size
                is EjsValue.MapVal -> v.entries.size
                else -> 0
            }
            EjsValue.Num(sz.toDouble())
        })
        lo.setProp("range", EjsValue.NativeFunc("_.range") { _, args, _ ->
            val start: Double
            val end: Double
            val step: Double
            when (args.size) {
                0 -> return@NativeFunc EjsValue.Arr()
                1 -> {
                    start = 0.0
                    end = EjsValues.toJsNumber(args[0])
                    step = if (end < 0) -1.0 else 1.0
                }
                2 -> {
                    start = EjsValues.toJsNumber(args[0])
                    end = EjsValues.toJsNumber(args[1])
                    step = if (end < start) -1.0 else 1.0
                }
                else -> {
                    start = EjsValues.toJsNumber(args[0])
                    end = EjsValues.toJsNumber(args[1])
                    step = EjsValues.toJsNumber(args[2])
                }
            }
            val out = mutableListOf<EjsValue>()
            if (step == 0.0) return@NativeFunc EjsValue.Arr(out)
            var cur = start
            var guard = 0
            while ((if (step > 0) cur < end else cur > end) && guard++ < 10_000) {
                out += EjsValue.Num(cur)
                cur += step
            }
            EjsValue.Arr(out)
        })
        lo.setProp("escapeRegExp", EjsValue.NativeFunc("_.escapeRegExp") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            EjsValue.Str(ESCAPE_REGEX_CHARS.replace(s) { "\\${it.value}" })
        })
        lo.setProp("capitalize", EjsValue.NativeFunc("_.capitalize") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") }).lowercase()
            EjsValue.Str(s.replaceFirstChar { it.uppercaseChar() })
        })
        lo.setProp("trim", EjsValue.NativeFunc("_.trim") { _, args, _ ->
            val s = EjsValues.toJsString(args.getOrElse(0) { EjsValue.Str("") })
            val chars = args.getOrNull(1)?.takeUnless { it === EjsValue.Undefined }?.let { EjsValues.toJsString(it) }
            EjsValue.Str(if (chars == null) s.trim() else s.trim { it in chars })
        })
        lo.setProp("chunk", EjsValue.NativeFunc("_.chunk") { _, args, _ ->
            val list = collectionValues(args.getOrElse(0) { EjsValue.Undefined })
            val size = (args.getOrNull(1)?.let { EjsValues.toJsNumber(it).toInt() } ?: 1).coerceAtLeast(1)
            EjsValue.Arr(list.chunked(size).mapTo(mutableListOf()) { EjsValue.Arr(it.toMutableList()) })
        })
        lo.setProp("noop", EjsValue.NativeFunc("_.noop") { _, _, _ -> EjsValue.Undefined })
        return lo
    }

    // ---- Lodash-compatible path helpers (shared with EjsVariableStore) ----

    fun parseLodashPath(path: EjsValue): List<String> = when (path) {
        is EjsValue.Arr -> path.elements.map { EjsValues.toJsString(it) }
        is EjsValue.Num -> listOf(EjsValues.formatNumber(path.value))
        is EjsValue.Str -> parseLodashPathString(path.value)
        EjsValue.Undefined, EjsValue.Null -> emptyList()
        else -> parseLodashPathString(EjsValues.toJsString(path))
    }

    fun parseLodashPathString(path: String): List<String> {
        if (path.isEmpty()) return emptyList()
        val parts = mutableListOf<String>()
        for (match in PATH_TOKEN_REGEX.findAll(path)) {
            val part = match.groups[1]?.value
                ?: match.groups[2]?.value
                ?: match.groups[3]?.value
                ?: match.value
            parts += part
        }
        return parts
    }

    fun getPath(root: EjsValue, path: EjsValue, defaultValue: EjsValue = EjsValue.Undefined): EjsValue {
        val parts = parseLodashPath(path)
        if (parts.isEmpty()) return defaultValue
        var cur = root
        for (seg in parts) {
            cur = when (cur) {
                is EjsValue.Obj -> if (cur.hasOwn(seg)) cur.getProp(seg) else return defaultValue
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull() ?: return defaultValue
                    if (idx in cur.elements.indices) cur.elements[idx] else return defaultValue
                }
                else -> return defaultValue
            }
        }
        return if (cur === EjsValue.Undefined) defaultValue else cur
    }

    fun hasPath(root: EjsValue, path: EjsValue): Boolean {
        val parts = parseLodashPath(path)
        if (parts.isEmpty()) return false
        var cur = root
        for (seg in parts) {
            cur = when (cur) {
                is EjsValue.Obj -> if (cur.hasOwn(seg)) cur.getProp(seg) else return false
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull() ?: return false
                    if (idx in cur.elements.indices) cur.elements[idx] else return false
                }
                else -> return false
            }
        }
        return true
    }

    fun setPath(root: EjsValue, path: EjsValue, value: EjsValue): EjsValue {
        val parts = parseLodashPath(path)
        if (parts.isEmpty()) return root
        if (root !is EjsValue.Obj && root !is EjsValue.Arr) return root
        var cur = root
        for (i in 0 until parts.lastIndex) {
            val seg = parts[i]
            val nextIsIndex = parts[i + 1].toIntOrNull() != null
            cur = when (cur) {
                is EjsValue.Obj -> {
                    val existing = cur.getProp(seg)
                    if (existing is EjsValue.Obj || existing is EjsValue.Arr) {
                        existing
                    } else {
                        val created: EjsValue = if (nextIsIndex) EjsValue.Arr() else EjsValue.Obj()
                        cur.setProp(seg, created)
                        created
                    }
                }
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull() ?: return root
                    while (cur.elements.size <= idx) cur.elements.add(EjsValue.Undefined)
                    val existing = cur.elements[idx]
                    if (existing is EjsValue.Obj || existing is EjsValue.Arr) {
                        existing
                    } else {
                        val created: EjsValue = if (nextIsIndex) EjsValue.Arr() else EjsValue.Obj()
                        cur.elements[idx] = created
                        created
                    }
                }
                else -> return root
            }
        }
        val last = parts.last()
        when (cur) {
            is EjsValue.Obj -> cur.setProp(last, value)
            is EjsValue.Arr -> {
                val idx = last.toIntOrNull() ?: return root
                while (cur.elements.size <= idx) cur.elements.add(EjsValue.Undefined)
                cur.elements[idx] = value
            }
            else -> Unit
        }
        return root
    }

    fun unsetPath(root: EjsValue, path: EjsValue): Boolean {
        val parts = parseLodashPath(path)
        if (parts.isEmpty()) return false
        var cur = root
        for (i in 0 until parts.lastIndex) {
            val seg = parts[i]
            cur = when (cur) {
                is EjsValue.Obj -> if (cur.hasOwn(seg)) cur.getProp(seg) else return false
                is EjsValue.Arr -> {
                    val idx = seg.toIntOrNull() ?: return false
                    if (idx in cur.elements.indices) cur.elements[idx] else return false
                }
                else -> return false
            }
        }
        val last = parts.last()
        return when (cur) {
            is EjsValue.Obj -> cur.removeProp(last)
            is EjsValue.Arr -> {
                val idx = last.toIntOrNull() ?: return false
                if (idx in cur.elements.indices) {
                    cur.elements.removeAt(idx)
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }

    fun mergeValues(
        target: EjsValue,
        source: EjsValue,
        replaceArrays: Boolean = true,
        customizer: EjsValue.Func? = null,
        evaluator: EjsScriptEvaluator? = null,
        depth: Int = 0,
    ): EjsValue {
        if (depth > 64) return target
        if (target !is EjsValue.Obj || source !is EjsValue.Obj) return EjsValues.deepClone(source)
        for ((k, srcVal) in source.snapshotProperties()) {
            val dstVal = target.getProp(k)
            if (customizer != null && evaluator != null) {
                val custom = evaluator.invokeFunction(customizer, EjsValue.Undefined, listOf(dstVal, srcVal, EjsValue.Str(k), target, source))
                if (custom !== EjsValue.Undefined) {
                    target.setProp(k, EjsValues.deepClone(custom))
                    continue
                }
            }
            when {
                srcVal is EjsValue.Arr && replaceArrays -> target.setProp(k, EjsValues.deepClone(srcVal))
                dstVal is EjsValue.Obj && srcVal is EjsValue.Obj -> {
                    mergeValues(dstVal, srcVal, replaceArrays, customizer, evaluator, depth + 1)
                }
                else -> target.setProp(k, EjsValues.deepClone(srcVal))
            }
        }
        return target
    }

    internal fun iterableToList(value: EjsValue): List<EjsValue> = when (value) {
        is EjsValue.Arr -> value.elements.toList()
        is EjsValue.Str -> value.value.map { EjsValue.Str(it.toString()) }
        is EjsValue.SetVal -> value.items.toList()
        is EjsValue.MapVal -> value.entries.entries.map { (k, v) -> EjsValue.Arr(mutableListOf(k, v)) }
        else -> emptyList()
    }

    private fun collectionValues(value: EjsValue): List<EjsValue> = when (value) {
        is EjsValue.Arr -> value.elements
        is EjsValue.Obj -> value.snapshotProperties().values.toList()
        is EjsValue.Str -> value.value.map { EjsValue.Str(it.toString()) }
        is EjsValue.SetVal -> value.items.toList()
        is EjsValue.MapVal -> value.entries.values.toList()
        else -> emptyList()
    }

    private fun flattenList(items: List<EjsValue>, depth: Int): MutableList<EjsValue> {
        val out = mutableListOf<EjsValue>()
        for (item in items) {
            if (depth > 0 && item is EjsValue.Arr) {
                out.addAll(flattenList(item.elements, depth - 1))
            } else {
                out += item
            }
        }
        return out
    }

    private fun requireCallback(args: List<EjsValue>, methodName: String): EjsValue.Func =
        args.firstOrNull() as? EjsValue.Func
            ?: throw EjsRuntimeException("Array.$methodName requires a function callback")

    private fun parseIntJs(s: String, rawRadix: Int): EjsValue.Num {
        if (s.isEmpty()) return EjsValue.Num(Double.NaN)
        var sign = 1
        var idx = 0
        if (s[0] == '-') {
            sign = -1; idx = 1
        } else if (s[0] == '+') {
            idx = 1
        }
        var radix = rawRadix
        if (radix == 0) {
            if (idx + 2 <= s.length && (s.startsWith("0x", idx, ignoreCase = true))) {
                radix = 16; idx += 2
            } else {
                radix = 10
            }
        } else if (radix == 16 && idx + 2 <= s.length && s.startsWith("0x", idx, ignoreCase = true)) {
            idx += 2
        }
        if (radix !in 2..36) return EjsValue.Num(Double.NaN)
        var acc = 0.0
        var digits = 0
        while (idx < s.length) {
            val d = Character.digit(s[idx], radix)
            if (d < 0) break
            acc = acc * radix + d
            digits++
            idx++
        }
        return if (digits == 0) EjsValue.Num(Double.NaN) else EjsValue.Num(sign * acc)
    }

    private fun parseFloatJs(s: String): EjsValue.Num {
        if (s.isEmpty()) return EjsValue.Num(Double.NaN)
        if (s.startsWith("Infinity") || s.startsWith("+Infinity")) return EjsValue.Num(Double.POSITIVE_INFINITY)
        if (s.startsWith("-Infinity")) return EjsValue.Num(Double.NEGATIVE_INFINITY)
        val m = FLOAT_PREFIX_REGEX.find(s) ?: return EjsValue.Num(Double.NaN)
        return EjsValue.Num(m.value.toDoubleOrNull() ?: Double.NaN)
    }

    private val FLOAT_PREFIX_REGEX = Regex("""^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")
}
