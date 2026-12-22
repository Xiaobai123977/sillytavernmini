package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

class VareventEngine {
    data class EventDescriptor(
        val order: Int,
        val id: String,
        val condition: String?,
        val variableTargets: List<String>,
        val actions: Map<String, String>,
        val rawPayload: String,
        val blockIndex: Int = 0,
    )
    data class VareventBlock(val events: List<EventDescriptor>)
    class ParsedVarevents internal constructor(val blocks: List<VareventBlock>) : AbstractList<EventDescriptor>() {
        private val flattened = blocks.flatMap { it.events }
        override val size: Int get() = flattened.size
        override fun get(index: Int): EventDescriptor = flattened[index]
    }
    data class Evaluation(val event: EventDescriptor, val matched: Boolean, val display: String?)

    fun parse(source: String): ParsedVarevents {
        val blocks = Regex("<varevent\\b[^>]*>([\\s\\S]*?)</varevent>", RegexOption.IGNORE_CASE).findAll(source)
        val output = mutableListOf<VareventBlock>()
        var order = 0
        blocks.forEachIndexed { blockIndex, block ->
            val body = block.groupValues[1]
            val sections = Regex("(?m)^\\s*\\[event\\.([^]]+)]\\s*$").findAll(body).toList()
            val events = mutableListOf<EventDescriptor>()
            sections.forEachIndexed { index, heading ->
                val start = heading.range.last + 1
                val end = sections.getOrNull(index + 1)?.range?.first ?: body.length
                val raw = body.substring(start, end).trim()
                val fields = linkedMapOf<String, String>()
                raw.lineSequence().forEach { line ->
                    val split = line.indexOf(':')
                    if (split > 0) {
                        val key = line.substring(0, split).trim()
                        val value = line.substring(split + 1).trim()
                        fields[key] = unquote(value)
                    }
                }
                val targets = Regex("var\\s*\\(\\s*[`'\"]([^`'\"]+)[`'\"]\\s*\\)")
                    .findAll(fields["condition"].orEmpty()).map { it.groupValues[1] }.distinct().toList()
                events += EventDescriptor(order++, heading.groupValues[1], fields["condition"], targets,
                    fields.filterKeys { it !in setOf("condition", "once", "trigger") }, raw, blockIndex)
            }
            output += VareventBlock(events)
        }
        return ParsedVarevents(output)
    }

    fun evaluate(events: ParsedVarevents, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> =
        evaluateBlocks(events.blocks, readPath)

    fun evaluate(events: List<EventDescriptor>, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> =
        evaluateBlocks(listOf(VareventBlock(events)), readPath)

    private fun evaluateBlocks(blocks: List<VareventBlock>, readPath: (String) -> JsonElement?): DomainResult<List<Evaluation>> {
        val result = mutableListOf<Evaluation>()
        for (block in blocks) {
            block.events.forEach { event ->
                val unknown = event.actions.keys - setOf("display", "js_execute")
                if (unknown.isNotEmpty()) {
                    return DomainResult.Err(DomainError.Validation(
                        "varevent_unsupported_action",
                        "Unsupported varevent action(s): ${unknown.joinToString()}",
                    ))
                }
            }
            for (event in block.events.asReversed()) {
                if (event.actions["display"].isNullOrBlank() && event.actions["js_execute"].isNullOrBlank()) continue
                val condition = event.condition
                val matched = if (condition.isNullOrBlank()) true else try {
                    ConditionParser(condition, readPath).parse()
                } catch (error: UnsupportedOperationException) {
                    return DomainResult.Err(DomainError.Validation("varevent_unsupported_condition", error.message ?: "Unsupported varevent condition"))
                } catch (error: IllegalArgumentException) {
                    return DomainResult.Err(DomainError.Validation("varevent_invalid_condition", error.message ?: "Invalid varevent condition"))
                }
                if (matched) {
                    result += Evaluation(event, true, event.actions["display"])
                    break
                }
            }
        }
        return DomainResult.Ok(result)
    }

    private fun unquote(value: String): String = if (value.length >= 2 && value.first() in "\"'" && value.last() == value.first()) value.substring(1, value.length - 1) else value

    private class ConditionParser(private val source: String, private val readPath: (String) -> JsonElement?) {
        private val tokens = Regex("var\\s*\\(\\s*[`'\"]([^`'\"]+)[`'\"]\\s*\\)(?:\\.length)?|&&|\\|\\||>=|<=|==|!=|>|<|\\(|\\)|-?\\d+(?:\\.\\d+)?|true|false|'[^']*'|\\\"[^\\\"]*\\\"", RegexOption.IGNORE_CASE)
            .findAll(source).map { it.value }.toList()
        private var index = 0
        fun parse(): Boolean {
            if (tokens.isEmpty()) throw UnsupportedOperationException("Unsupported varevent condition syntax")
            val value = parseOr()
            if (index != tokens.size) throw UnsupportedOperationException("Unsupported varevent condition near '${tokens[index]}'")
            return truth(value)
        }
        private fun parseOr(): Any? { var value = parseAnd(); while (take("||")) { val right = parseAnd(); value = truth(value) || truth(right) }; return value }
        private fun parseAnd(): Any? { var value = parseCompare(); while (take("&&")) { val right = parseCompare(); value = truth(value) && truth(right) }; return value }
        private fun parseCompare(): Any? {
            var left = parseAtom()
            if (index < tokens.size && tokens[index] in setOf(">", "<", ">=", "<=", "==", "!=")) {
                val operator = tokens[index++]; val right = parseAtom()
                val a = number(left); val b = number(right)
                left = when (operator) {
                    ">" -> a > b; "<" -> a < b; ">=" -> a >= b; "<=" -> a <= b
                    "==" -> if (left is Number && right is Number) a == b else left == right
                    else -> if (left is Number && right is Number) a != b else left != right
                }
            }
            return left
        }
        private fun parseAtom(): Any? {
            if (take("(")) { val value = parseOr(); if (!take(")")) throw IllegalArgumentException("Missing ')' in varevent condition"); return value }
            if (index >= tokens.size) throw IllegalArgumentException("Incomplete varevent condition")
            val token = tokens[index++]
            if (token.startsWith("var")) {
                val path = Regex("[`'\"]([^`'\"]+)[`'\"]").find(token)?.groupValues?.get(1) ?: throw IllegalArgumentException("Invalid var() expression")
                val value = readPath(path)
                return if (token.endsWith(".length")) when (value) {
                    is kotlinx.serialization.json.JsonArray -> value.size
                    is kotlinx.serialization.json.JsonObject -> value.size
                    else -> throw UnsupportedOperationException(".length requires a YAML/JSON array or object")
                } else primitive(value)
            }
            return when {
                token.equals("true", true) -> true
                token.equals("false", true) -> false
                token.firstOrNull() in listOf('\'', '\"') -> token.substring(1, token.length - 1)
                token.toDoubleOrNull() != null -> token.toDouble()
                else -> throw UnsupportedOperationException("Unsupported varevent token '$token'")
            }
        }
        private fun take(token: String): Boolean = if (tokens.getOrNull(index) == token) { index++; true } else false
        private fun primitive(value: JsonElement?): Any? = when (value) {
            is JsonPrimitive -> value.booleanOrNull ?: value.content.toDoubleOrNull() ?: value.contentOrNull
            null -> null
            else -> value.toString()
        }
        private fun truth(value: Any?): Boolean = when (value) { is Boolean -> value; is Number -> value.toDouble() != 0.0; null -> false; else -> value.toString().isNotEmpty() }
        private fun number(value: Any?): Double = (value as? Number)?.toDouble() ?: value?.toString()?.toDoubleOrNull() ?: Double.NaN
    }
}
