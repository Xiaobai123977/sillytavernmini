package com.stmini.core.engine.macro

import java.time.Clock
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random

/** Macro input fields supplied by a prompt-generation caller. */
data class MacroContext(
    val char: String = "", val user: String = "", val original: String = "",
    val description: String = "", val personality: String = "", val scenario: String = "",
    val persona: String = "", val mesExamples: String = "", val messages: List<MacroMessage> = emptyList(),
    val clock: Clock = Clock.systemDefaultZone(), val random: Random = Random.Default,
    val chatSeed: String = "", val macroOffset: Int = 0,
)
data class MacroMessage(val text: String, val isUser: Boolean, val isSystem: Boolean = false)
data class MacroResult(val text: String, val localVariables: Map<String, String>, val globalVariables: Map<String, String>)

/** Parses and evaluates the legacy SillyTavern {{macro}} forms. Variable maps are copied per call. */
class MacroEngine {
    fun evaluate(
        source: String,
        context: MacroContext = MacroContext(),
        localVariables: Map<String, String> = emptyMap(),
        globalVariables: Map<String, String> = emptyMap(),
    ): MacroResult {
        val local = localVariables.toMutableMap()
        val global = globalVariables.toMutableMap()
        val output = render(source, context, local, global, 0, source, context.macroOffset).replace(TRIM_MACRO_REGEX, "")
        return MacroResult(output, local.toMap(), global.toMap())
    }

    private fun render(
        source: String,
        c: MacroContext,
        local: MutableMap<String, String>,
        global: MutableMap<String, String>,
        depth: Int,
        rawContent: String,
        baseOffset: Int,
    ): String {
        if (depth > MAX_NESTING) return source
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            if (source.startsWith("\\{{", i)) { out.append("{{"); i += 3; continue }
            if (!source.startsWith("{{", i)) { out.append(source[i++]); continue }
            val end = findEnd(source, i + 2)
            if (end < 0) { out.append(source.substring(i)); break }
            val body = source.substring(i + 2, end)
            out.append(resolve(body, c, local, global, depth + 1, rawContent, baseOffset + i))
            i = end + 2
        }
        return out.toString()
    }

    private fun findEnd(source: String, start: Int): Int {
        var nested = 0
        var i = start
        while (i < source.length - 1) {
            when {
                source.startsWith("\\{{", i) -> i += 3
                source.startsWith("{{", i) -> { nested++; i += 2 }
                source.startsWith("}}", i) -> if (nested == 0) return i else { nested--; i += 2 }
                else -> i++
            }
        }
        return -1
    }

    private fun resolve(
        body: String,
        c: MacroContext,
        local: MutableMap<String, String>,
        global: MutableMap<String, String>,
        depth: Int,
        rawContent: String,
        macroOffset: Int,
    ): String {
        if (body.startsWith("//")) return ""
        val parts = splitArguments(body)
        val name = parts.firstOrNull()?.trim()?.substringBefore(':')?.lowercase().orEmpty()
        val args = parts.drop(1).map { render(it, c, local, global, depth, rawContent, macroOffset) }
        val list = randomList(args)
        val clock = c.clock
        return when (name) {
            "char" -> c.char
            "user" -> c.user
            "original" -> c.original
            "description" -> c.description
            "personality" -> c.personality
            "scenario" -> c.scenario
            "persona" -> c.persona
            "mesexamples" -> c.mesExamples
            "random" -> list.getOrNull(c.random.nextInt(list.size.coerceAtLeast(1))) ?: ""
            "pick" -> list.getOrNull(stableIndex(c, rawContent, macroOffset, list.size)) ?: ""
            "roll" -> roll(body.substringAfter(':', ""), c.random)
            "getvar" -> local[args.getOrNull(0).orEmpty()] ?: ""
            "setvar" -> { if (args.size >= 2) local[args[0]] = args[1]; "" }
            "addvar" -> { if (args.size >= 2) local[args[0]] = add(local[args[0]], args[1]); "" }
            "incvar" -> increment(local, args.getOrNull(0), 1)
            "decvar" -> increment(local, args.getOrNull(0), -1)
            "getglobalvar" -> global[args.getOrNull(0).orEmpty()] ?: ""
            "setglobalvar" -> { if (args.size >= 2) global[args[0]] = args[1]; "" }
            "addglobalvar" -> { if (args.size >= 2) global[args[0]] = add(global[args[0]], args[1]); "" }
            "incglobalvar" -> increment(global, args.getOrNull(0), 1)
            "decglobalvar" -> increment(global, args.getOrNull(0), -1)
            "lastmessage" -> c.messages.lastOrNull()?.text ?: ""
            "lastusermessage" -> c.messages.lastOrNull { it.isUser && !it.isSystem }?.text ?: ""
            "lastcharmessage" -> c.messages.lastOrNull { !it.isUser && !it.isSystem }?.text ?: ""
            "lastmessageid" -> c.messages.lastIndex.takeIf { it >= 0 }?.toString() ?: ""
            "time" -> DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(clock.instant().atZone(clock.zone))
            "date" -> DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US).format(clock.instant().atZone(clock.zone))
            "weekday" -> DateTimeFormatter.ofPattern("EEEE", Locale.US).format(clock.instant().atZone(clock.zone))
            "isotime" -> DateTimeFormatter.ISO_OFFSET_TIME.format(clock.instant().atZone(clock.zone))
            "isodate" -> DateTimeFormatter.ISO_LOCAL_DATE.format(clock.instant().atZone(clock.zone))
            "newline" -> "\n"
            "trim" -> "{{trim}}"
            "reverse" -> args.joinToString("::").reversed()
            else -> "{{$body}}"
        }
    }

    private fun splitArguments(body: String): List<String> {
        val result = mutableListOf<String>(); var depth = 0; var start = 0; var i = 0
        while (i < body.length) {
            when {
                body.startsWith("\\::", i) -> i += 3
                body.startsWith("{{", i) -> { depth++; i += 2 }
                body.startsWith("}}", i) && depth > 0 -> { depth--; i += 2 }
                body.startsWith("::", i) && depth == 0 -> { result += body.substring(start, i).replace("\\::", "::"); i += 2; start = i }
                else -> i++
            }
        }
        result += body.substring(start).replace("\\::", "::")
        return result
    }

    private fun randomList(args: List<String>): List<String> {
        if (args.size != 1) return args.map(::unescapeComma)
        val value = args[0]
        if (value.contains("::")) return value.split("::").map { it.trim() }.map(::unescapeComma)
        if (!value.contains(',')) return listOf(unescapeComma(value).trim())
        val marker = "\u0000"
        return value.replace("\\,", marker).split(',').map { it.trim().replace(marker, ",") }
    }

    private fun unescapeComma(value: String): String = value.replace("\\,", ",")

    private fun stableIndex(c: MacroContext, rawContent: String, macroOffset: Int, size: Int): Int {
        if (size <= 0) return 0
        var hash = -3750763034362895579L
        val seed = "${c.chatSeed}\u0000$rawContent\u0000$macroOffset"
        for (character in seed) hash = (hash xor character.code.toLong()) * 1099511628211L
        return Math.floorMod(hash, size.toLong()).toInt()
    }
    private fun add(old: String?, value: String): String {
        val a = old?.toDoubleOrNull(); val b = value.toDoubleOrNull()
        return if (a != null && b != null) formatNumber(a + b) else (old.orEmpty() + value)
    }
    private fun increment(map: MutableMap<String, String>, key: String?, amount: Int): String {
        if (key == null) return ""
        val value = (map[key]?.toDoubleOrNull() ?: 0.0) + amount
        val formatted = formatNumber(value); map[key] = formatted; return formatted
    }
    private fun formatNumber(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
    private fun roll(spec: String, random: Random): String {
        val match = ROLL_SPEC_REGEX.matchEntire(spec.trim()) ?: return ""
        val count = match.groupValues[1].toIntOrNull()?.coerceIn(0, 1000) ?: return ""
        val sides = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: return ""
        val modifier = match.groupValues[3].toIntOrNull() ?: 0
        return (repeat(count) { random.nextInt(1, sides + 1) }.sum() + modifier).toString()
    }
    private fun repeat(count: Int, block: () -> Int): List<Int> = List(count) { block() }
    private companion object {
        const val MAX_NESTING = 64
        val TRIM_MACRO_REGEX = Regex("(?:\\r?\\n)*\\{\\{trim\\}\\}(?:\\r?\\n)*", RegexOption.IGNORE_CASE)
        val ROLL_SPEC_REGEX = Regex("^(\\d+)[dD](\\d+)([+-]\\d+)?$")
    }
}
