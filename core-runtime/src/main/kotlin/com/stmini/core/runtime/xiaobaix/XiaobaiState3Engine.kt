package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.LlmToolCall
import com.stmini.core.model.LlmToolDefinition
import com.stmini.core.model.LlmToolResult
import com.stmini.core.model.ScopeKey
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

enum class State3ValueType {
    NUMBER, STRING, BOOLEAN, ARRAY, OBJECT, ANY;

    companion object {
        fun parse(raw: String?): State3ValueType = when (raw?.trim()?.lowercase()) {
            "number", "num", "int", "integer", "float", "double", "numeric" -> NUMBER
            "string", "str", "text" -> STRING
            "boolean", "bool" -> BOOLEAN
            "array", "list" -> ARRAY
            "object", "map", "dict" -> OBJECT
            else -> ANY
        }
    }
}

data class State3FieldDefinition(
    val key: String,
    val type: State3ValueType = State3ValueType.ANY,
    val defaultValue: JsonElement? = null,
    val min: Double? = null,
    val max: Double? = null,
    val enumValues: List<String> = emptyList(),
    val maxLength: Int? = null,
    val expression: String? = null,
    val label: String = "",
    val description: String = "",
    val mutable: Boolean = true,
) {
    val computed: Boolean get() = !expression.isNullOrBlank()
}

data class State3SettlementRule(
    val name: String,
    val condition: String? = null,
    val set: Map<String, JsonElement> = emptyMap(),
    val add: Map<String, Double> = emptyMap(),
    val message: String? = null,
)

data class State3ValidationRule(
    val name: String,
    val path: String? = null,
    val expression: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val required: Boolean = true,
    val message: String? = null,
)

data class State3SettlementConfig(
    val enabled: Boolean = true,
    val clamp: Boolean = true,
    val rules: List<State3SettlementRule> = emptyList(),
    val validationRules: List<State3ValidationRule> = emptyList(),
    val maxRuleSteps: Int = 64,
)

data class State3Definition(
    val id: String = "default",
    val title: String = "",
    val version: Int = 3,
    val fields: List<State3FieldDefinition> = emptyList(),
    val settlement: State3SettlementConfig = State3SettlementConfig(),
    val raw: JsonObject? = null,
) {
    val digest: String
        get() {
            var hash = 1125899906842597L
            val text = buildString {
                append(id).append('|').append(title).append('|').append(version)
                for (field in fields) {
                    append('|').append(field.key).append(':').append(field.type.name)
                    append(':').append(field.defaultValue?.toString() ?: "")
                    append(':').append(field.min ?: "").append(':').append(field.max ?: "")
                    append(':').append(field.enumValues.joinToString(",")).append(':').append(field.expression ?: "")
                }
                for (rule in settlement.rules) {
                    append("|r:").append(rule.name).append(':').append(rule.condition ?: "")
                    append(':').append(rule.set.toString()).append(':').append(rule.add.toString())
                }
            }
            for (ch in text) hash = 31 * hash + ch.code
            return java.lang.Long.toHexString(hash)
        }
}

enum class State3DiagnosticSeverity { ERROR, WARNING, INFO }

data class State3Diagnostic(
    val code: String,
    val path: String? = null,
    val message: String,
    val severity: State3DiagnosticSeverity = State3DiagnosticSeverity.ERROR,
)

data class State3FieldView(
    val key: String,
    val label: String,
    val type: State3ValueType,
    val value: JsonElement?,
    val min: Double? = null,
    val max: Double? = null,
    val enumValues: List<String> = emptyList(),
    val computed: Boolean = false,
    val mutable: Boolean = true,
    val description: String = "",
)

data class State3SettlementResult(
    val definitionId: String,
    val event: String,
    val before: JsonObject,
    val after: JsonObject,
    val appliedRules: List<String>,
    val diagnostics: List<State3Diagnostic>,
    val fields: List<State3FieldView>,
    val changed: Boolean,
    val valid: Boolean,
    val diffs: List<VariableDiffEntry>,
)

data class State3Checkpoint(
    val id: String,
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val floor: Int = -1,
    val sequence: Long = 0L,
    val createdAtEpochMs: Long = 0L,
    val definitionId: String = "",
    val definitionDigest: String = "",
    val label: String? = null,
    val state: JsonObject = JsonObject(emptyMap()),
)

data class State3Alignment(
    val chatId: String,
    val messageId: String,
    val swipeId: String,
    val aligned: Boolean,
    val restoredFromMessageId: String? = null,
    val restoredFromSwipeId: String? = null,
    val state: JsonObject,
    val needsRebuild: Boolean = false,
    val diagnostics: List<String> = emptyList(),
)

data class State3ToolSession(
    var state: JsonObject,
    val definition: State3Definition,
    val event: String = "turn",
)

/** Compiles lwb-state3 definitions from JSON objects, YAML-like documents or line declarations. */
class State3DefinitionCompiler {
    fun compile(source: String): DomainResult<State3Definition> {
        val text = source.trim()
        if (text.isEmpty()) return DomainResult.Err(DomainError.Validation("state3_definition_empty", "状态 3 定义不能为空"))
        if (text.length > MAX_DEFINITION_CHARS) {
            return DomainResult.Err(DomainError.Validation("state3_definition_too_large", "状态 3 定义超过长度上限"))
        }
        if (text.startsWith("{")) {
            val json = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            if (json is JsonObject) return compile(json)
        }
        val yaml = XiaobaiVarResolver.parseYaml(text)
        if (yaml is JsonObject && (yaml.containsKey("fields") || yaml.containsKey("schema") || yaml.containsKey("definition"))) {
            return compile(yaml)
        }
        return compileLineDeclaration(text)
    }

    fun compile(root: JsonObject): DomainResult<State3Definition> {
        val nested = root["definition"] as? JsonObject
        if (nested != null && !root.containsKey("fields")) return compile(nested)
        val id = root.text("id") ?: root.text("key") ?: root.text("name") ?: "default"
        val title = root.text("title") ?: root.text("label") ?: ""
        val version = root.text("version")?.toIntOrNull() ?: 3
        val fieldsRaw = root["fields"] ?: root["schema"] ?: root["stateFields"] ?: root["state_fields"]
        val fields = mutableListOf<State3FieldDefinition>()
        if (fieldsRaw is JsonArray) {
            fieldsRaw.forEachIndexed { index, item ->
                val obj = item as? JsonObject ?: return@forEachIndexed
                val key = obj.text("key") ?: obj.text("id") ?: obj.text("name") ?: obj.text("path")
                if (key.isNullOrBlank()) return@forEachIndexed
                fields += parseField(key, obj)
            }
        } else if (fieldsRaw is JsonObject) {
            for ((key, value) in fieldsRaw) {
                when (value) {
                    is JsonObject -> fields += parseField(key, value)
                    is JsonPrimitive -> fields += State3FieldDefinition(key = key, type = State3ValueType.ANY, defaultValue = value, label = key)
                    else -> Unit
                }
            }
        } else if (fieldsRaw == null) {
            val metaKeys = setOf("id", "key", "name", "title", "label", "version", "settlement", "settle", "rules", "settlementRules", "settlement_rules", "validation", "validationRules", "validation_rules", "computed", "derived", "description", "definition")
            for ((key, value) in root) {
                if (key in metaKeys) continue
                when (value) {
                    is JsonObject -> fields += parseField(key, value)
                    is JsonPrimitive -> fields += State3FieldDefinition(key = key, type = State3ValueType.ANY, defaultValue = value, label = key)
                    else -> Unit
                }
            }
        }
        val fieldMap = LinkedHashMap<String, State3FieldDefinition>()
        for (field in fields) fieldMap[field.key] = field
        // computed / derived declarations
        val computedRaw = root["computed"] ?: root["derived"]
        if (computedRaw is JsonArray) {
            for (item in computedRaw) {
                val obj = item as? JsonObject ?: continue
                val key = obj.text("key") ?: obj.text("path") ?: obj.text("name") ?: continue
                val expr = obj.text("expression") ?: obj.text("expr") ?: obj.text("formula") ?: continue
                val existing = fieldMap[key]
                fieldMap[key] = if (existing != null) existing.copy(expression = expr, mutable = false) else State3FieldDefinition(
                    key = key, type = State3ValueType.ANY, expression = expr, mutable = false, label = obj.text("label") ?: key,
                )
            }
        } else if (computedRaw is JsonObject) {
            for ((key, value) in computedRaw) {
                val expr = when (value) {
                    is JsonPrimitive -> value.contentOrNull
                    is JsonObject -> value.text("expression") ?: value.text("expr") ?: value.text("formula")
                    else -> null
                } ?: continue
                val existing = fieldMap[key]
                fieldMap[key] = if (existing != null) existing.copy(expression = expr, mutable = false) else State3FieldDefinition(
                    key = key, type = State3ValueType.ANY, expression = expr, mutable = false, label = key,
                )
            }
        }
        // settlement config
        val settlementRaw = root["settlement"] as? JsonObject ?: root["settle"] as? JsonObject
        val settlementRulesRaw = (settlementRaw?.get("rules") as? JsonArray)
            ?: (root["settlementRules"] as? JsonArray)
            ?: (root["settlement_rules"] as? JsonArray)
            ?: (root["rules"] as? JsonArray)?.takeIf { array -> array.any { isSettlementRuleObject(it) } }
        val settlementRules = parseSettlementRules(settlementRulesRaw)
        val settlementValidation = settlementRaw?.get("validation") ?: settlementRaw?.get("validationRules") ?: settlementRaw?.get("validation_rules")
        val validationRaw = (root["validation"] as? JsonArray)
            ?: (root["validationRules"] as? JsonArray)
            ?: (root["validation_rules"] as? JsonArray)
            ?: (settlementValidation as? JsonArray)
            ?: (settlementValidation as? JsonObject)?.get("rules") as? JsonArray
            ?: (root["validation"] as? JsonObject)?.get("rules") as? JsonArray
            ?: (root["rules"] as? JsonArray)?.takeIf { array -> array.any { isValidationRuleObject(it) } }
        val validationRules = parseValidationRules(validationRaw)
        val clamp = (settlementRaw?.get("clamp") as? JsonPrimitive)?.booleanOrNull ?: true
        val enabled = (settlementRaw?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
        val maxRuleSteps = ((settlementRaw?.get("maxRuleSteps") ?: settlementRaw?.get("max_steps") ?: root["maxRuleSteps"]) as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.coerceIn(1, 1024) ?: 64
        val settlement = State3SettlementConfig(
            enabled = enabled, clamp = clamp, rules = settlementRules, validationRules = validationRules, maxRuleSteps = maxRuleSteps,
        )
        if (fieldMap.isEmpty() && settlementRules.isEmpty()) {
            return DomainResult.Err(DomainError.Validation("state3_definition_no_fields", "状态 3 定义没有可用的字段"))
        }
        return DomainResult.Ok(
            State3Definition(
                id = id, title = title, version = version,
                fields = fieldMap.values.toList(),
                settlement = settlement, raw = root,
            )
        )
    }

    private fun compileLineDeclaration(text: String): DomainResult<State3Definition> {
        val fields = mutableListOf<State3FieldDefinition>()
        var title = ""
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            if (line.startsWith("title:") || line.startsWith("title ")) {
                title = line.substringAfter("title").trim().trimStart(':', '=').trim().trim('"', '\'')
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            var rest = line.substring(colon + 1).trim()
            if (key.isEmpty() || rest.isEmpty()) continue
            // bounds "[min..max]" or "[min,max]"
            var min: Double? = null
            var max: Double? = null
            val bracketStart = rest.indexOf('[')
            val bracketEnd = rest.indexOf(']')
            if (bracketStart >= 0 && bracketEnd > bracketStart) {
                val inner = rest.substring(bracketStart + 1, bracketEnd).trim()
                val parts = inner.split("..", ",").map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size == 2) {
                    min = parts[0].toDoubleOrNull()
                    max = parts[1].toDoubleOrNull()
                }
                rest = rest.removeRange(bracketStart, bracketEnd + 1).trim()
            }
            var computedExpr: String? = null
            val exprIdx = rest.indexOf("=").let { if (it >= 0) it else rest.indexOf("<-") }
            val typeToken: String
            var defaultText = ""
            if (rest.contains("<-")) {
                computedExpr = rest.substringAfter("<-").trim()
                typeToken = rest.substringBefore("<-").trim()
            } else if (exprIdx >= 0) {
                typeToken = rest.substring(0, exprIdx).trim()
                defaultText = rest.substring(exprIdx + 1).trim()
            } else {
                typeToken = rest.trim()
            }
            val type = State3ValueType.parse(typeToken.substringBefore('=').trim())
            val default = if (defaultText.isNotEmpty()) parseScalarValue(defaultText, type) else null
            fields += State3FieldDefinition(
                key = key, type = type, defaultValue = default, min = min, max = max,
                expression = computedExpr, label = key, mutable = computedExpr == null,
            )
        }
        if (fields.isEmpty()) {
            return DomainResult.Err(DomainError.Validation("state3_definition_invalid", "无法解析状态 3 定义"))
        }
        return DomainResult.Ok(State3Definition(id = "default", title = title, fields = fields))
    }

    private fun parseField(key: String, obj: JsonObject): State3FieldDefinition {
        val type = State3ValueType.parse(obj.text("type") ?: obj.text("kind"))
        val rawDefault = obj["default"] ?: obj["initial"] ?: obj["value"]
        val expr = obj.text("expression") ?: obj.text("expr") ?: obj.text("formula") ?: obj.text("computed")
        val default = if (expr.isNullOrBlank() && rawDefault != null) coerceForType(rawDefault, type) else rawDefault
        val enumValues = when (val e = obj["enum"] ?: obj["options"] ?: obj["allowed"]) {
            is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> e.contentOrNull?.split("|", ",", " ")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            else -> emptyList()
        }
        val mutableRaw = (obj["mutable"] as? JsonPrimitive)?.booleanOrNull
        val readOnly = (obj["readOnly"] as? JsonPrimitive)?.booleanOrNull ?: (obj["readonly"] as? JsonPrimitive)?.booleanOrNull
        val mutable = when {
            expr != null -> false
            mutableRaw != null -> mutableRaw
            readOnly != null -> !readOnly
            else -> true
        }
        return State3FieldDefinition(
            key = key,
            type = type,
            defaultValue = default,
            min = obj["min"]?.let { asDouble(it) },
            max = obj["max"]?.let { asDouble(it) },
            enumValues = enumValues,
            maxLength = obj.text("maxLength")?.toIntOrNull() ?: obj.text("max_length")?.toIntOrNull(),
            expression = expr,
            label = obj.text("label") ?: obj.text("title") ?: key,
            description = obj.text("description") ?: obj.text("desc") ?: "",
            mutable = mutable,
        )
    }

    private fun isSettlementRuleObject(element: JsonElement): Boolean {
        val obj = element as? JsonObject ?: return false
        return obj.containsKey("when") || obj.containsKey("condition") || obj.containsKey("set") || obj.containsKey("add") || obj.containsKey("increment")
    }

    private fun isValidationRuleObject(element: JsonElement): Boolean {
        val obj = element as? JsonObject ?: return false
        return obj.containsKey("path") || obj.containsKey("field") || obj.containsKey("required") || obj.containsKey("expression") || obj.containsKey("expr")
    }

    private fun parseSettlementRules(array: JsonArray?): List<State3SettlementRule> {
        val rules = array ?: return emptyList()
        return rules.mapIndexedNotNull { index, item ->
            val obj = item as? JsonObject ?: return@mapIndexedNotNull null
            val setMap = LinkedHashMap<String, JsonElement>()
            (obj["set"] as? JsonObject)?.forEach { (k, v) -> setMap[k] = v }
            (obj["assign"] as? JsonObject)?.forEach { (k, v) -> setMap[k] = v }
            val addMap = LinkedHashMap<String, Double>()
            val addRaw = obj["add"] ?: obj["increment"] ?: obj["inc"]
            (addRaw as? JsonObject)?.forEach { (k, v) ->
                asDouble(v)?.let { addMap[k] = it }
            }
            State3SettlementRule(
                name = obj.text("name") ?: obj.text("id") ?: ("rule-" + (index + 1)),
                condition = obj.text("when") ?: obj.text("condition") ?: obj.text("expr") ?: obj.text("expression"),
                set = setMap,
                add = addMap,
                message = obj.text("message") ?: obj.text("note") ?: obj.text("text"),
            )
        }
    }

    private fun parseValidationRules(array: JsonArray?): List<State3ValidationRule> {
        val rules = array ?: return emptyList()
        return rules.mapIndexedNotNull { index, item ->
            val obj = item as? JsonObject ?: return@mapIndexedNotNull null
            State3ValidationRule(
                name = obj.text("name") ?: obj.text("id") ?: ("check-" + (index + 1)),
                path = obj.text("path") ?: obj.text("field") ?: obj.text("key"),
                expression = obj.text("expression") ?: obj.text("expr") ?: obj.text("when"),
                min = obj["min"]?.let { asDouble(it) },
                max = obj["max"]?.let { asDouble(it) },
                required = (obj["required"] as? JsonPrimitive)?.booleanOrNull ?: true,
                message = obj.text("message") ?: obj.text("note"),
            )
        }
    }

    private fun parseScalarValue(text: String, type: State3ValueType): JsonElement {
        val trimmed = text.trim()
        if (trimmed.length >= 2 && ((trimmed.first() == '"' && trimmed.last() == '"') || (trimmed.first() == '\'' && trimmed.last() == '\''))) {
            return JsonPrimitive(trimmed.substring(1, trimmed.length - 1))
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            runCatching { Json.parseToJsonElement(trimmed) }.getOrNull()?.let { return it }
        }
        return coerceForType(when {
            trimmed.equals("true", true) -> JsonPrimitive(true)
            trimmed.equals("false", true) -> JsonPrimitive(false)
            trimmed.equals("null", true) || trimmed == "~" -> JsonNull
            trimmed.toLongOrNull() != null -> JsonPrimitive(trimmed.toLong())
            trimmed.toDoubleOrNull() != null -> JsonPrimitive(trimmed.toDouble())
            else -> JsonPrimitive(trimmed)
        }, type)
    }

    private fun coerceForType(value: JsonElement, type: State3ValueType): JsonElement {
        return when (type) {
            State3ValueType.NUMBER -> {
                val num = asDouble(value)
                if (num != null) numberElement(num) else value
            }
            State3ValueType.BOOLEAN -> {
                val b = (value as? JsonPrimitive)?.let { it.booleanOrNull ?: when (it.contentOrNull?.lowercase()) { "true" -> true; "false" -> false; else -> null } }
                if (b != null) JsonPrimitive(b) else value
            }
            State3ValueType.STRING -> (value as? JsonPrimitive)?.let { JsonPrimitive(if (it.isString) it.content else it.content) } ?: value
            else -> value
        }
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun asDouble(value: JsonElement?): Double? = when (value) {
        is JsonPrimitive -> if (value.isString) value.content.trim().toDoubleOrNull() else value.doubleOrNull ?: value.content.toDoubleOrNull()
        else -> null
    }

    private fun numberElement(value: Double): JsonPrimitive {
        if (!value.isFinite()) return JsonPrimitive(0)
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 9.0E15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    companion object {
        const val MAX_DEFINITION_CHARS = 262_144
    }
}

/** Deterministic bounded expression evaluator for State 3 computed and settlement expressions. */
internal class State3ExpressionEvaluator(
    private val maxSteps: Int = 4096,
    private val maxDepth: Int = 40,
    private val maxStringLength: Int = 32_768,
) {
    class ExpressionException(message: String) : RuntimeException(message)

    private data class Token(val kind: String, val text: String, val number: Double? = null, val string: String? = null)

    fun evaluate(expression: String, state: JsonObject, extra: Map<String, Any?> = emptyMap()): DomainResult<JsonElement> {
        if (expression.isBlank()) return DomainResult.Err(DomainError.Validation("state3_expression_empty", "表达式不能为空"))
        if (expression.length > 8192) return DomainResult.Err(DomainError.Validation("state3_expression_too_long", "表达式过长"))
        return try {
            val tokens = tokenize(expression)
            val parser = Parser(tokens, state, extra)
            val value = parser.parseExpression()
            parser.ensureFinished()
            DomainResult.Ok(toJson(value))
        } catch (error: ExpressionException) {
            DomainResult.Err(DomainError.Validation("state3_expression_failed", error.message ?: "表达式求值失败"))
        } catch (error: Exception) {
            DomainResult.Err(DomainError.Validation("state3_expression_failed", error.message ?: "表达式求值失败"))
        }
    }

    private fun tokenize(source: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c.isWhitespace()) { i++; continue }
            if (tokens.size > 2048) throw ExpressionException("表达式记号过多")
            if (c.isDigit() || (c == '.' && i + 1 < source.length && source[i + 1].isDigit())) {
                val start = i
                var seenDot = false
                while (i < source.length && (source[i].isDigit() || (!seenDot && source[i] == '.'))) {
                    if (source[i] == '.') seenDot = true
                    i++
                }
                val text = source.substring(start, i)
                val num = text.toDoubleOrNull() ?: throw ExpressionException("无效数字：" + text)
                tokens += Token("number", text, number = num)
                continue
            }
            if (c == '"' || c == '\'') {
                val quote = c
                i++
                val sb = StringBuilder()
                var closed = false
                while (i < source.length) {
                    val ch = source[i]
                    if (ch == '\\' && i + 1 < source.length) {
                        i++
                        sb.append(when (source[i]) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> source[i]
                        })
                        i++
                        continue
                    }
                    if (ch == quote) { closed = true; i++; break }
                    sb.append(ch)
                    i++
                }
                if (!closed) throw ExpressionException("字符串缺少结束引号")
                tokens += Token("string", sb.toString(), string = sb.toString())
                continue
            }
            if (c.isLetter() || c == '_' || c == '$') {
                val start = i
                while (i < source.length && (source[i].isLetterOrDigit() || source[i] == '_' || source[i] == '$')) i++
                val text = source.substring(start, i)
                tokens += when (text) {
                    "true" -> Token("bool", text, number = 1.0)
                    "false" -> Token("bool", text, number = 0.0)
                    "null", "nil" -> Token("null", text)
                    "and" -> Token("op", "&&")
                    "or" -> Token("op", "||")
                    "not" -> Token("op", "!")
                    else -> Token("ident", text)
                }
                continue
            }
            if (i + 1 < source.length) {
                val two = source.substring(i, i + 2)
                if (two in setOf("==", "!=", "<=", ">=", "&&", "||", "<>")) {
                    val op = if (two == "<>") "!=" else two
                    tokens += Token("op", op)
                    i += 2
                    continue
                }
            }
            if (c in "+-*/%<>!?:(),.[]") {
                tokens += Token(if (c in "(),.[]") "punct" else "op", c.toString())
                i++
                continue
            }
            throw ExpressionException("不支持的字符：$c")
        }
        return tokens
    }

    private inner class Parser(
        private val tokens: List<Token>,
        private val state: JsonObject,
        private val extra: Map<String, Any?>,
    ) {
        private var index = 0
        private var steps = 0
        private var depth = 0

        private fun tick() {
            steps++
            if (steps > maxSteps) throw ExpressionException("表达式求值步骤超过上限")
        }

        private fun peek(): Token? = tokens.getOrNull(index)
        private fun takeOp(value: String): Boolean {
            val t = peek()
            if (t != null && (t.kind == "op" || t.kind == "punct") && t.text == value) { index++; return true }
            return false
        }
        private fun expectOp(value: String) {
            if (!takeOp(value)) throw ExpressionException("缺少符号 " + value)
        }

        fun parseExpression(): Any? {
            tick()
            depth++
            if (depth > maxDepth) throw ExpressionException("表达式嵌套过深")
            try {
                return parseTernary()
            } finally {
                depth--
            }
        }

        private fun parseTernary(): Any? {
            val condition = parseOr()
            if (takeOp("?")) {
                val whenTrue = parseTernary()
                expectOp(":")
                val whenFalse = parseTernary()
                return if (truth(condition)) whenTrue else whenFalse
            }
            return condition
        }

        private fun parseOr(): Any? {
            var left = parseAnd()
            while (takeOp("||")) {
                val right = parseAnd()
                left = truth(left) || truth(right)
            }
            return left
        }

        private fun parseAnd(): Any? {
            var left = parseEquality()
            while (takeOp("&&")) {
                val right = parseEquality()
                left = truth(left) && truth(right)
            }
            return left
        }

        private fun parseEquality(): Any? {
            var left = parseComparison()
            while (true) {
                if (takeOp("==")) left = equalsValue(left, parseComparison())
                else if (takeOp("!=")) left = !equalsValue(left, parseComparison())
                else break
            }
            return left
        }

        private fun parseComparison(): Any? {
            var left = parseAdditive()
            while (true) {
                val op = when {
                    takeOp("<=") -> "<="
                    takeOp(">=") -> ">="
                    takeOp("<") -> "<"
                    takeOp(">") -> ">"
                    else -> null
                } ?: break
                val right = parseAdditive()
                left = compareValues(left, right, op)
            }
            return left
        }

        private fun parseAdditive(): Any? {
            var left = parseMultiplicative()
            while (true) {
                if (takeOp("+")) {
                    val right = parseMultiplicative()
                    left = if (left is String || right is String) stringOf(left) + stringOf(right) else (toNumber(left) + toNumber(right))
                } else if (takeOp("-")) {
                    left = toNumber(left) - toNumber(parseMultiplicative())
                } else break
            }
            return left
        }

        private fun parseMultiplicative(): Any? {
            var left = parseUnary()
            while (true) {
                if (takeOp("*")) left = toNumber(left) * toNumber(parseUnary())
                else if (takeOp("/")) {
                    val right = toNumber(parseUnary())
                    if (right == 0.0) throw ExpressionException("除数不能为 0")
                    left = toNumber(left) / right
                } else if (takeOp("%")) {
                    val right = toNumber(parseUnary())
                    if (right == 0.0) throw ExpressionException("除数不能为 0")
                    left = toNumber(left) % right
                } else break
            }
            return left
        }

        private fun parseUnary(): Any? {
            tick()
            if (takeOp("!")) return !truth(parseUnary())
            if (takeOp("-")) return -toNumber(parseUnary())
            if (takeOp("+")) return toNumber(parseUnary())
            return parsePostfix()
        }

        private fun parsePostfix(): Any? {
            var value = parsePrimary()
            while (true) {
                if (takeOp(".")) {
                    val name = peek()
                    if (name == null || name.kind != "ident") throw ExpressionException("属性访问缺少名称")
                    index++
                    value = memberAccess(value, name.text)
                } else if (takeOp("[")) {
                    val key = parseExpression()
                    expectOp("]")
                    value = indexAccess(value, key)
                } else break
            }
            return value
        }

        private fun parsePrimary(): Any? {
            tick()
            val token = peek() ?: throw ExpressionException("表达式不完整")
            if (token.kind == "number") { index++; return token.number }
            if (token.kind == "bool") { index++; return token.text == "true" }
            if (token.kind == "null") { index++; return null }
            if (token.kind == "string") { index++; return token.string ?: "" }
            if (token.kind == "punct" && token.text == "(") {
                index++
                val value = parseExpression()
                expectOp(")")
                return value
            }
            if (token.kind == "ident") {
                index++
                if (peek()?.let { it.kind == "punct" && it.text == "(" } == true) {
                    index++
                    val args = mutableListOf<Any?>()
                    if (!(peek()?.let { it.kind == "punct" && it.text == ")" } == true)) {
                        while (true) {
                            args += parseExpression()
                            if (!takeOp(",")) break
                        }
                    }
                    expectOp(")")
                    return callFunction(token.text, args)
                }
                return resolveIdentifier(token.text)
            }
            throw ExpressionException("无法解析的记号：" + token.text)
        }

        private fun resolveIdentifier(name: String): Any? {
            if (name == "state") return state
            extra[name]?.let { return it }
            val direct = XiaobaiStatePaths.read(state, name)
            if (direct != null) return fromJson(direct)
            // bracket/dot path continuation is handled through member access; support direct dotted path if present
            return when (name) {
                "PI" -> Math.PI
                "E" -> Math.E
                else -> null
            }
        }

        private fun memberAccess(value: Any?, name: String): Any? {
            return when (value) {
                null -> null
                is JsonObject -> value[name]?.let { fromJson(it) }
                is Map<*, *> -> value[name]
                is JsonArray -> if (name == "length") value.size.toDouble() else null
                is List<*> -> if (name == "length") value.size.toDouble() else null
                is String -> if (name == "length") value.length.toDouble() else null
                else -> null
            }
        }

        private fun indexAccess(value: Any?, key: Any?): Any? {
            return when (value) {
                null -> null
                is JsonArray -> {
                    val idx = key?.let { toNumberOrNull(it)?.toInt() } ?: return null
                    if (idx in value.indices) fromJson(value[idx]) else null
                }
                is JsonObject -> {
                    val k = key?.let { stringOf(it) } ?: return null
                    value[k]?.let { fromJson(it) }
                }
                is Map<*, *> -> key?.let { value[it.toString()] }
                is List<*> -> {
                    val idx = key?.let { toNumberOrNull(it)?.toInt() } ?: return null
                    if (idx in value.indices) value[idx] else null
                }
                is String -> {
                    val idx = key?.let { toNumberOrNull(it)?.toInt() } ?: return null
                    if (idx in value.indices) value[idx].toString() else null
                }
                else -> null
            }
        }

        private fun callFunction(name: String, args: List<Any?>): Any? {
            fun num(i: Int): Double = toNumber(args.getOrNull(i))
            return when (name.lowercase()) {
                "min" -> args.filterNotNull().map { toNumber(it) }.minOrNull() ?: throw ExpressionException("min 需要参数")
                "max" -> args.filterNotNull().map { toNumber(it) }.maxOrNull() ?: throw ExpressionException("max 需要参数")
                "abs" -> kotlin.math.abs(num(0))
                "floor" -> kotlin.math.floor(num(0))
                "ceil" -> kotlin.math.ceil(num(0))
                "round" -> kotlin.math.round(num(0))
                "clamp" -> {
                    val v = num(0); val lo = num(1); val hi = num(2)
                    v.coerceAtLeast(minOf(lo, hi)).coerceAtMost(maxOf(lo, hi))
                }
                "len", "length" -> when (val v = args.getOrNull(0)) {
                    is String -> v.length.toDouble()
                    is JsonArray -> v.size.toDouble()
                    is JsonObject -> v.size.toDouble()
                    is List<*> -> v.size.toDouble()
                    is Map<*, *> -> v.size.toDouble()
                    null -> 0.0
                    else -> stringOf(v).length.toDouble()
                }
                "contains" -> containsValue(args.getOrNull(0), args.getOrNull(1))
                "if" -> if (args.size >= 3) (if (truth(args[0])) args[1] else args[2]) else throw ExpressionException("if 需要 3 个参数")
                "coalesce" -> args.firstOrNull { it != null }
                "default" -> args.firstOrNull { it != null } ?: args.getOrNull(1)
                "lower" -> stringOf(args.getOrNull(0)).lowercase()
                "upper" -> stringOf(args.getOrNull(0)).uppercase()
                "trim" -> stringOf(args.getOrNull(0)).trim()
                "number", "int" -> toNumberOrNull(args.getOrNull(0))?.let { if (name.lowercase() == "int") kotlin.math.floor(it) else it }
                "string" -> stringOf(args.getOrNull(0))
                "bool" -> truth(args.getOrNull(0))
                "empty" -> when (val v = args.getOrNull(0)) {
                    null -> true
                    is String -> v.isEmpty()
                    is JsonArray -> v.isEmpty()
                    is JsonObject -> v.isEmpty()
                    else -> false
                }
                "exists" -> args.getOrNull(0) != null
                else -> throw ExpressionException("不支持的函数：" + name)
            }
        }

        // Fix bracket/member access through specialized parsePostfix logic
        init {
            // no-op
        }

        fun ensureFinished() {
            if (index != tokens.size) throw ExpressionException("表达式存在多余内容：" + tokens[index].text)
        }

        private fun containsValue(haystack: Any?, needle: Any?): Boolean {
            return when (haystack) {
                null -> false
                is String -> haystack.contains(stringOf(needle))
                is JsonArray -> haystack.any { XiaobaiStatePaths.sameValue(it, toJson(needle)) }
                is List<*> -> haystack.any { equalsValue(it, needle) }
                is JsonObject -> haystack.keys.contains(stringOf(needle))
                is Map<*, *> -> haystack.keys.any { it.toString() == stringOf(needle) }
                else -> stringOf(haystack).contains(stringOf(needle))
            }
        }
    }

    private fun fromJson(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonObject -> element
        is JsonArray -> element
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.content == "true" -> true
            element.content == "false" -> false
            element.content == "null" -> null
            element.doubleOrNull != null -> element.doubleOrNull
            else -> element.content
        }
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Double -> numberElement(value)
        is Float -> numberElement(value.toDouble())
        is Number -> numberElement(value.toDouble())
        else -> JsonPrimitive(value.toString())
    }

    private fun numberElement(value: Double): JsonElement {
        if (!value.isFinite()) return JsonPrimitive(0)
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 9.0E15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    private fun truth(value: Any?): Boolean = when (value) {
        null -> false
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is String -> value.isNotEmpty()
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            value.booleanOrNull != null -> value.booleanOrNull!!
            value.content == "null" -> false
            else -> value.doubleOrNull?.let { it != 0.0 } ?: value.content.isNotEmpty()
        }
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
        is Collection<*> -> value.isNotEmpty()
        is Map<*, *> -> value.isNotEmpty()
        else -> true
    }

    private fun toNumber(value: Any?): Double = toNumberOrNull(value) ?: throw ExpressionException("需要数值，实际为 " + (value?.toString() ?: "空"))

    private fun toNumberOrNull(value: Any?): Double? = when (value) {
        null -> null
        is Boolean -> if (value) 1.0 else 0.0
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        is JsonPrimitive -> if (value.isString) value.content.trim().toDoubleOrNull() else value.doubleOrNull ?: value.content.toDoubleOrNull()
        else -> null
    }

    private fun stringOf(value: Any?): String = when (value) {
        null -> ""
        is Boolean -> value.toString()
        is Number -> if (value.toDouble() == value.toLong().toDouble()) value.toLong().toString() else value.toString()
        is JsonPrimitive -> if (value.isString) value.content else value.content
        else -> value.toString()
    }

    private fun equalsValue(left: Any?, right: Any?): Boolean {
        if (left == null || right == null) return left == null && right == null
        if (left is Number || left is Boolean || right is Number || right is Boolean) {
            val a = toNumberOrNull(left)
            val b = toNumberOrNull(right)
            if (a != null && b != null) return a == b
        }
        if (left is JsonElement || right is JsonElement) {
            return XiaobaiStatePaths.sameValue(toJson(left), toJson(right))
        }
        if (left is String && right is String) return left == right
        if (left is String && (right is Number || right is Boolean)) return left == stringOf(right)
        if (right is String && (left is Number || left is Boolean)) return stringOf(left) == right
        return left == right
    }

    private fun compareValues(left: Any?, right: Any?, op: String): Boolean {
        val a = toNumberOrNull(left)
        val b = toNumberOrNull(right)
        val cmp: Int = if (a != null && b != null) a.compareTo(b) else stringOf(left).compareTo(stringOf(right))
        return when (op) {
            "<" -> cmp < 0
            "<=" -> cmp <= 0
            ">" -> cmp > 0
            ">=" -> cmp >= 0
            else -> false
        }
    }
}

/**
 * lwb-state3 engine: definition compiler, card host view projection, deterministic expression evaluation,
 * bounded settlement pipeline, floor/swipe alignment and LLM tool definitions/dispatcher.
 */
class XiaobaiState3Engine(
    private val stateService: XiaobaiStateService? = null,
    private val maxCheckpointsPerChat: Int = DEFAULT_MAX_CHECKPOINTS,
) {
    private val compiler = State3DefinitionCompiler()
    private val evaluator = State3ExpressionEvaluator()
    private val state2Engine = XiaobaiState2Engine(maxCheckpointsPerChat = maxCheckpointsPerChat)
    private val checkpointsByChat = ConcurrentHashMap<String, ArrayDeque<State3Checkpoint>>()
    private val sequenceCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun compileDefinition(source: String): DomainResult<State3Definition> = compiler.compile(source)
    fun compileDefinition(root: JsonObject): DomainResult<State3Definition> = compiler.compile(root)

    fun initializeState(definition: State3Definition): DomainResult<JsonObject> {
        var state = JsonObject(emptyMap())
        for (field in definition.fields) {
            if (field.computed) continue
            val default = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: defaultForType(field.type)
            state = XiaobaiStatePaths.assign(state, field.key, default) ?: state
        }
        val diagnostics = mutableListOf<State3Diagnostic>()
        val working = normalizeFields(state, definition, clamp = definition.settlement.clamp, diagnostics = diagnostics)
        val computed = recomputeDerived(working, definition, diagnostics)
        return DomainResult.Ok(computed)
    }

    fun evaluateExpression(
        expression: String,
        state: JsonObject = JsonObject(emptyMap()),
        definition: State3Definition? = null,
    ): DomainResult<JsonElement> {
        if (definition != null) {
            val diagnostics = mutableListOf<State3Diagnostic>()
            val normalized = normalizeFields(state, definition, definition.settlement.clamp, diagnostics)
            val computed = recomputeDerived(normalized, definition, diagnostics)
            return evaluator.evaluate(expression, computed)
        }
        return evaluator.evaluate(expression, state)
    }

    fun settle(
        state: JsonObject,
        definition: State3Definition,
        event: String = "turn",
    ): DomainResult<State3SettlementResult> {
        val before = JsonObject(state.mapValues { XiaobaiStatePaths.deepCopy(it.value) })
        val diagnostics = mutableListOf<State3Diagnostic>()
        val clamp = definition.settlement.clamp

        // Seed missing fields and normalize types/bounds
        var working = seedDefaults(state, definition)
        working = normalizeFields(working, definition, clamp, diagnostics)
        working = recomputeDerived(working, definition, diagnostics)

        val appliedRules = mutableListOf<String>()
        if (definition.settlement.enabled && definition.settlement.rules.isNotEmpty()) {
            var steps = 0
            val maxSteps = definition.settlement.maxRuleSteps.coerceIn(1, 1024)
            for (rule in definition.settlement.rules) {
                if (steps >= maxSteps) {
                    diagnostics += State3Diagnostic("rule_limit", null, "结算规则超过步骤上限 " + maxSteps + "，剩余规则未执行", State3DiagnosticSeverity.WARNING)
                    break
                }
                steps++
                val condition = rule.condition
                val matched = if (condition.isNullOrBlank()) true else {
                    when (val evaluated = evaluator.evaluate(condition, working)) {
                        is DomainResult.Err -> {
                            diagnostics += State3Diagnostic("rule_failed", null, "规则「" + rule.name + "」条件求值失败：" + evaluated.error.message, State3DiagnosticSeverity.ERROR)
                            false
                        }
                        is DomainResult.Ok -> truthOf(evaluated.value)
                    }
                }
                if (!matched) continue
                var ruleChanged = false
                for ((path, value) in rule.set) {
                    val assigned = XiaobaiStatePaths.assign(working, path, XiaobaiStatePaths.deepCopy(value))
                    if (assigned == null) {
                        diagnostics += State3Diagnostic("rule_apply_failed", path, "规则「" + rule.name + "」无法写入 " + path, State3DiagnosticSeverity.ERROR)
                    } else {
                        working = assigned
                        ruleChanged = true
                    }
                }
                for ((path, delta) in rule.add) {
                    val current = XiaobaiStatePaths.read(working, path)
                    val numeric = asNumber(current) ?: if (current == null) 0.0 else {
                        diagnostics += State3Diagnostic("rule_apply_failed", path, "规则「" + rule.name + "」需要数值目标 " + path, State3DiagnosticSeverity.ERROR)
                        continue
                    }
                    val next = XiaobaiStatePaths.assign(working, path, numberElement(numeric + delta))
                    if (next == null) {
                        diagnostics += State3Diagnostic("rule_apply_failed", path, "规则「" + rule.name + "」无法写入 " + path, State3DiagnosticSeverity.ERROR)
                    } else {
                        working = next
                        ruleChanged = true
                    }
                }
                if (ruleChanged || rule.message != null) {
                    appliedRules += rule.name
                    rule.message?.takeIf { it.isNotBlank() }?.let { message ->
                        diagnostics += State3Diagnostic("rule_applied", null, message, State3DiagnosticSeverity.INFO)
                    }
                }
            }
            working = normalizeFields(working, definition, clamp, diagnostics)
            working = recomputeDerived(working, definition, diagnostics)
        }

        // Validation rules
        validateRules(working, definition, diagnostics)

        val fields = fieldViews(working, definition)
        val errors = diagnostics.count { it.severity == State3DiagnosticSeverity.ERROR }
        return DomainResult.Ok(
            State3SettlementResult(
                definitionId = definition.id,
                event = event,
                before = before,
                after = working,
                appliedRules = appliedRules,
                diagnostics = diagnostics,
                fields = fields,
                changed = !XiaobaiStatePaths.sameValue(before, working),
                valid = errors == 0,
                diffs = XiaobaiStateDiff.compute(before, working),
            )
        )
    }

    private fun seedDefaults(state: JsonObject, definition: State3Definition): JsonObject {
        var working = state
        for (field in definition.fields) {
            if (field.computed) continue
            val current = XiaobaiStatePaths.read(working, field.key)
            if (current == null) {
                val default = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: defaultForType(field.type)
                working = XiaobaiStatePaths.assign(working, field.key, default) ?: working
            }
        }
        return working
    }

    private fun normalizeFields(
        state: JsonObject,
        definition: State3Definition,
        clamp: Boolean,
        diagnostics: MutableList<State3Diagnostic>,
    ): JsonObject {
        var working = state
        for (field in definition.fields) {
            if (field.computed) continue
            val current = XiaobaiStatePaths.read(working, field.key) ?: continue
            var value: JsonElement = current
            when (field.type) {
                State3ValueType.NUMBER -> {
                    val numeric = asNumber(value)
                    if (numeric == null) {
                        diagnostics += State3Diagnostic("field_type", field.key, "字段「" + field.label + "」需要数值，已恢复默认值", State3DiagnosticSeverity.WARNING)
                        value = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: JsonPrimitive(0)
                    } else {
                        value = numberElement(numeric)
                    }
                }
                State3ValueType.STRING -> {
                    val primitive = value as? JsonPrimitive
                    if (primitive == null) {
                        diagnostics += State3Diagnostic("field_type", field.key, "字段「" + field.label + "」需要文本，已恢复默认值", State3DiagnosticSeverity.WARNING)
                        value = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: JsonPrimitive("")
                    } else if (!primitive.isString) {
                        value = JsonPrimitive(primitive.content)
                    }
                }
                State3ValueType.BOOLEAN -> {
                    val bool = when (val p = value as? JsonPrimitive) {
                        null -> null
                        else -> p.booleanOrNull ?: when (p.content.lowercase()) { "true" -> true; "false" -> false; else -> null }
                    }
                    if (bool == null) {
                        diagnostics += State3Diagnostic("field_type", field.key, "字段「" + field.label + "」需要布尔值，已恢复默认值", State3DiagnosticSeverity.WARNING)
                        value = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: JsonPrimitive(false)
                    } else {
                        value = JsonPrimitive(bool)
                    }
                }
                State3ValueType.ARRAY -> if (value !is JsonArray) {
                    diagnostics += State3Diagnostic("field_type", field.key, "字段「" + field.label + "」需要数组，已恢复默认值", State3DiagnosticSeverity.WARNING)
                    value = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: JsonArray(emptyList())
                }
                State3ValueType.OBJECT -> if (value !is JsonObject) {
                    diagnostics += State3Diagnostic("field_type", field.key, "字段「" + field.label + "」需要对象，已恢复默认值", State3DiagnosticSeverity.WARNING)
                    value = field.defaultValue?.let { XiaobaiStatePaths.deepCopy(it) } ?: JsonObject(emptyMap())
                }
                State3ValueType.ANY -> Unit
            }
            if (field.type == State3ValueType.NUMBER) {
                val numeric = asNumber(value)
                val min = field.min
                val max = field.max
                if (numeric != null && min != null && numeric < min) {
                    if (clamp) {
                        value = numberElement(min)
                        diagnostics += State3Diagnostic("field_clamped", field.key, "字段「" + field.label + "」低于下限，已调整为 " + formatNum(min), State3DiagnosticSeverity.INFO)
                    } else {
                        diagnostics += State3Diagnostic("field_below_min", field.key, "字段「" + field.label + "」低于下限 " + formatNum(min), State3DiagnosticSeverity.ERROR)
                    }
                } else if (numeric != null && max != null && numeric > max) {
                    if (clamp) {
                        value = numberElement(max)
                        diagnostics += State3Diagnostic("field_clamped", field.key, "字段「" + field.label + "」高于上限，已调整为 " + formatNum(max), State3DiagnosticSeverity.INFO)
                    } else {
                        diagnostics += State3Diagnostic("field_above_max", field.key, "字段「" + field.label + "」高于上限 " + formatNum(max), State3DiagnosticSeverity.ERROR)
                    }
                }
            }
            if (field.type == State3ValueType.STRING && value is JsonPrimitive) {
                if (field.maxLength != null && value.content.length > field.maxLength) {
                    diagnostics += State3Diagnostic("field_too_long", field.key, "字段「" + field.label + "」超过最大长度 " + field.maxLength, State3DiagnosticSeverity.ERROR)
                }
                if (field.enumValues.isNotEmpty() && value.content !in field.enumValues) {
                    diagnostics += State3Diagnostic("field_enum", field.key, "字段「" + field.label + "」取值不在允许范围内", State3DiagnosticSeverity.ERROR)
                }
            }
            if (!XiaobaiStatePaths.sameValue(current, value)) {
                working = XiaobaiStatePaths.assign(working, field.key, value) ?: working
            }
        }
        return working
    }

    private fun recomputeDerived(
        state: JsonObject,
        definition: State3Definition,
        diagnostics: MutableList<State3Diagnostic>,
    ): JsonObject {
        val computedFields = definition.fields.filter { it.computed }
        if (computedFields.isEmpty()) return state
        var working = state
        val maxRounds = computedFields.size.coerceIn(1, 16)
        var converged = false
        for (round in 0 until maxRounds) {
            var changed = false
            for (field in computedFields) {
                val expression = field.expression ?: continue
                when (val evaluated = evaluator.evaluate(expression, working)) {
                    is DomainResult.Err -> {
                        diagnostics += State3Diagnostic("computed_failed", field.key, "派生字段「" + field.label + "」计算失败：" + evaluated.error.message, State3DiagnosticSeverity.ERROR)
                    }
                    is DomainResult.Ok -> {
                        var value = evaluated.value
                        if (field.type == State3ValueType.NUMBER) {
                            val numeric = asNumber(value)
                            if (numeric != null) {
                                val min = field.min
                                val max = field.max
                                value = numberElement(
                                    numeric
                                        .coerceAtLeast(min ?: Double.NEGATIVE_INFINITY)
                                        .coerceAtMost(max ?: Double.POSITIVE_INFINITY)
                                )
                            }
                        }
                        val previous = XiaobaiStatePaths.read(working, field.key)
                        if (!XiaobaiStatePaths.sameValue(previous, value)) {
                            val assigned = XiaobaiStatePaths.assign(working, field.key, value)
                            if (assigned != null) {
                                working = assigned
                                changed = true
                            }
                        }
                    }
                }
            }
            if (!changed) {
                converged = true
                break
            }
        }
        if (!converged && maxRounds > 0) {
            diagnostics += State3Diagnostic("computed_unstable", null, "派生字段在有限轮次内未收敛", State3DiagnosticSeverity.WARNING)
        }
        return working
    }

    private fun validateRules(
        state: JsonObject,
        definition: State3Definition,
        diagnostics: MutableList<State3Diagnostic>,
    ) {
        for (rule in definition.settlement.validationRules) {
            val message = rule.message ?: ("校验规则未通过：" + rule.name)
            if (rule.path != null) {
                val value = XiaobaiStatePaths.read(state, rule.path)
                if (rule.required && (value == null || value is JsonNull)) {
                    diagnostics += State3Diagnostic("validation_failed", rule.path, message, State3DiagnosticSeverity.ERROR)
                    continue
                }
                val numeric = asNumber(value)
                if (numeric != null) {
                    if (rule.min != null && numeric < rule.min) {
                        diagnostics += State3Diagnostic("validation_failed", rule.path, message + "（低于下限 " + formatNum(rule.min) + "）", State3DiagnosticSeverity.ERROR)
                        continue
                    }
                    if (rule.max != null && numeric > rule.max) {
                        diagnostics += State3Diagnostic("validation_failed", rule.path, message + "（高于上限 " + formatNum(rule.max) + "）", State3DiagnosticSeverity.ERROR)
                        continue
                    }
                }
            }
            if (!rule.expression.isNullOrBlank()) {
                when (val evaluated = evaluator.evaluate(rule.expression, state)) {
                    is DomainResult.Err -> diagnostics += State3Diagnostic("validation_failed", rule.path, message + "：" + evaluated.error.message, State3DiagnosticSeverity.ERROR)
                    is DomainResult.Ok -> if (!truthOf(evaluated.value)) {
                        diagnostics += State3Diagnostic("validation_failed", rule.path, message, State3DiagnosticSeverity.ERROR)
                    }
                }
            }
        }
    }

    fun fieldViews(state: JsonObject, definition: State3Definition): List<State3FieldView> =
        definition.fields.map { field ->
            var value = XiaobaiStatePaths.read(state, field.key)
            if (value == null && field.computed && !field.expression.isNullOrBlank()) {
                val evaluated = evaluator.evaluate(field.expression!!, state)
                if (evaluated is DomainResult.Ok) value = evaluated.value
            }
            if (value == null) value = field.defaultValue
            State3FieldView(
                key = field.key,
                label = field.label.ifBlank { field.key },
                type = field.type,
                value = value,
                min = field.min,
                max = field.max,
                enumValues = field.enumValues,
                computed = field.computed,
                mutable = field.mutable,
                description = field.description,
            )
        }

    /** Projects engine state into a card-host friendly JSON view. */
    fun projectHostView(state: JsonObject, definition: State3Definition): JsonObject {
        val views = fieldViews(state, definition)
        val values = LinkedHashMap<String, JsonElement>()
        val fieldsArray = mutableListOf<JsonElement>()
        for (view in views) {
            view.value?.let { values[view.key] = it }
            val map = linkedMapOf<String, JsonElement>()
            map["key"] = JsonPrimitive(view.key)
            map["label"] = JsonPrimitive(view.label)
            map["type"] = JsonPrimitive(view.type.name.lowercase())
            map["computed"] = JsonPrimitive(view.computed)
            map["mutable"] = JsonPrimitive(view.mutable)
            view.value?.let { map["value"] = it }
            view.min?.let { map["min"] = JsonPrimitive(it) }
            view.max?.let { map["max"] = JsonPrimitive(it) }
            if (view.enumValues.isNotEmpty()) map["enum"] = JsonArray(view.enumValues.map { JsonPrimitive(it) })
            if (view.description.isNotBlank()) map["description"] = JsonPrimitive(view.description)
            fieldsArray += JsonObject(map)
        }
        val literal = views.joinToString("\n") { view ->
            view.label + "：" + displayValue(view.value)
        }
        return JsonObject(linkedMapOf(
            "id" to JsonPrimitive(definition.id),
            "title" to JsonPrimitive(definition.title.ifBlank { definition.id }),
            "version" to JsonPrimitive(definition.version),
            "fields" to JsonArray(fieldsArray),
            "values" to JsonObject(values),
            "text" to JsonPrimitive(literal),
        ))
    }

    // ------------------------------------------------------------------ tools

    fun toolDefinitions(definition: State3Definition? = null): List<LlmToolDefinition> {
        val stateProperties = linkedMapOf<String, JsonElement>()
        linkedMapOf<String, JsonElement>()
        definition?.fields?.forEach { field ->
            val fieldMap = linkedMapOf<String, JsonElement>()
            fieldMap["type"] = JsonPrimitive(field.type.name.lowercase().replace("any", "string"))
            fieldMap["description"] = JsonPrimitive(field.label.ifBlank { field.key })
            field.min?.let { fieldMap["minimum"] = JsonPrimitive(it) }
            field.max?.let { fieldMap["maximum"] = JsonPrimitive(it) }
            if (field.enumValues.isNotEmpty()) fieldMap["enum"] = JsonArray(field.enumValues.map { JsonPrimitive(it) })
            stateProperties[field.key] = JsonObject(fieldMap)
        }
        return listOf(
            LlmToolDefinition(
                name = TOOL_READ,
                description = "读取 lwb-state3 当前状态、派生字段与卡片宿主视图",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("fields", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                    })
                },
            ),
            LlmToolDefinition(
                name = TOOL_PATCH,
                description = "对 lwb-state3 状态字段执行补丁更新（set/add/sub/toggle/push/merge 等）",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("updates", buildJsonObject { put("type", "array"); put("description", "操作列表：{op, path, value}") })
                        put("state", buildJsonObject { put("type", "object"); put("description", "字段增量对象"); put("properties", JsonObject(stateProperties)) })
                        put("event", buildJsonObject { put("type", "string") })
                    })
                },
            ),
            LlmToolDefinition(
                name = TOOL_SETTLE,
                description = "执行 lwb-state3 回合/事件结算并返回规则、诊断与差异",
                parameters = buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject {
                        put("event", buildJsonObject { put("type", "string") })
                        put("state", buildJsonObject { put("type", "object"); put("properties", JsonObject(stateProperties)) })
                    })
                },
            ),
            LlmToolDefinition(
                name = TOOL_VIEW,
                description = "获取 lwb-state3 的卡片宿主视图投影",
                parameters = buildJsonObject { put("type", "object") },
            ),
        )
    }

    suspend fun dispatchToolCall(
        call: LlmToolCall,
        session: State3ToolSession,
        onStateChanged: suspend (JsonObject) -> Unit = {},
    ): LlmToolResult = try {
        val argsElement = runCatching { Json.parseToJsonElement(call.arguments.ifBlank { "{}" }) }.getOrNull()
        val args = argsElement as? JsonObject ?: JsonObject(emptyMap())
        val name = call.name.lowercase()
        when {
            name == TOOL_READ || name.endsWith(".read") || name == "lwb-state3-read" || name == "state3_read" -> {
                val state = session.state
                val view = projectHostView(state, session.definition)
                val filter = (args["fields"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
                val payload = buildJsonObject {
                    put("ok", true)
                    put("state", state)
                    put("view", view)
                    if (!filter.isNullOrEmpty()) {
                        val filtered = LinkedHashMap<String, JsonElement>()
                        for (key in filter) XiaobaiStatePaths.read(state, key)?.let { filtered[key] = it }
                        put("fields", JsonObject(filtered))
                    }
                }
                LlmToolResult(call.id, call.name, payload.toString(), isError = false)
            }
            name == TOOL_VIEW || name.contains("view") -> {
                val payload = buildJsonObject {
                    put("ok", true)
                    put("view", projectHostView(session.state, session.definition))
                }
                LlmToolResult(call.id, call.name, payload.toString(), isError = false)
            }
            name == TOOL_SETTLE || name.contains("settle") -> {
                val event = (args["event"] as? JsonPrimitive)?.contentOrNull ?: session.event
                val inputState = (args["state"] as? JsonObject) ?: session.state
                val settled = settle(inputState, session.definition, event)
                if (settled is DomainResult.Err) {
                    LlmToolResult(call.id, call.name, errorJson("settle_failed", settled.error.message), isError = true)
                } else {
                    val result = (settled as DomainResult.Ok).value
                    session.state = result.after
                    onStateChanged(result.after)
                    val payload = buildJsonObject {
                        put("ok", true)
                        put("event", result.event)
                        put("appliedRules", JsonArray(result.appliedRules.map { JsonPrimitive(it) }))
                        put("valid", result.valid)
                        put("diagnostics", JsonArray(result.diagnostics.map { diagnosticJson(it) }))
                        put("diffs", JsonArray(result.diffs.map { diffJson(it) }))
                        put("state", result.after)
                        put("view", projectHostView(result.after, session.definition))
                    }
                    LlmToolResult(call.id, call.name, payload.toString(), isError = false)
                }
            }
            name == TOOL_PATCH || name.contains("patch") || name.contains("update") || name.contains("apply") || name.contains("set") -> {
                val event = (args["event"] as? JsonPrimitive)?.contentOrNull ?: session.event
                var current = session.state
                val parsedOps = mutableListOf<State2Operation>()
                val updatesElement = args["updates"] ?: args["ops"] ?: args["operations"]
                if (updatesElement is JsonArray) {
                    val parsed = state2Engine.parseBlock(JsonObject(mapOf("updates" to updatesElement)).toString())
                    if (parsed == null) return LlmToolResult(call.id, call.name, errorJson("patch_parse_failed", "无法解析补丁操作"), isError = true)
                    parsedOps += parsed
                } else if (args["path"] != null && (args["op"] != null || args["action"] != null)) {
                    val parsed = state2Engine.parseBlock(JsonObject(mapOf("op" to (args["op"] ?: args["action"]!!), "path" to args["path"]!!, "value" to (args["value"] ?: JsonNull))).toString())
                    if (parsed != null) parsedOps += parsed
                }
                val patchState = args["state"] as? JsonObject
                var appliedCount = 0
                val rejectedMessages = mutableListOf<String>()
                if (parsedOps.isNotEmpty()) {
                    val filtered = parsedOps.filter { op ->
                        val field = session.definition.fields.firstOrNull { it.key == op.path }
                        if (field != null && !field.mutable) {
                            rejectedMessages += "字段「" + field.label + "」为只读或派生字段，不能直接修改"
                            false
                        } else true
                    }
                    val outcome = state2Engine.execute(current, filtered)
                    current = outcome.state
                    appliedCount += outcome.applied.size
                    rejectedMessages += outcome.diagnostics
                }
                if (patchState != null) {
                    val mutablePatch = LinkedHashMap<String, JsonElement>()
                    for ((key, value) in patchState) {
                        val field = session.definition.fields.firstOrNull { it.key == key }
                        if (field != null && !field.mutable) {
                            rejectedMessages += "字段「" + field.label + "」为只读或派生字段，不能直接修改"
                        } else {
                            mutablePatch[key] = value
                        }
                    }
                    for ((key, value) in mutablePatch) {
                        val assigned = XiaobaiStatePaths.assign(current, key, XiaobaiStatePaths.deepCopy(value))
                        if (assigned == null) rejectedMessages += "无法写入字段 " + key
                        else {
                            current = assigned
                            appliedCount++
                        }
                    }
                }
                if (appliedCount == 0 && rejectedMessages.isNotEmpty()) {
                    return LlmToolResult(call.id, call.name, errorJson("patch_rejected", rejectedMessages.joinToString("; ")), isError = true)
                }
                val settled = settle(current, session.definition, event)
                if (settled is DomainResult.Err) {
                    LlmToolResult(call.id, call.name, errorJson("settle_failed", settled.error.message), isError = true)
                } else {
                    val result = (settled as DomainResult.Ok).value
                    session.state = result.after
                    onStateChanged(result.after)
                    val payload = buildJsonObject {
                        put("ok", result.valid)
                        put("applied", appliedCount)
                        put("rejected", JsonArray(rejectedMessages.map { JsonPrimitive(it) }))
                        put("state", result.after)
                        put("diagnostics", JsonArray(result.diagnostics.map { diagnosticJson(it) }))
                        put("diffs", JsonArray(result.diffs.map { diffJson(it) }))
                    }
                    LlmToolResult(call.id, call.name, payload.toString(), isError = false)
                }
            }
            else -> LlmToolResult(call.id, call.name, errorJson("unknown_tool", "未知的状态 3 工具：" + call.name), isError = true)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        LlmToolResult(call.id, call.name, errorJson("tool_failed", error.message ?: error.javaClass.simpleName), isError = true)
    }

    private fun diagnosticJson(d: State3Diagnostic): JsonObject = JsonObject(linkedMapOf(
        "code" to JsonPrimitive(d.code),
        "severity" to JsonPrimitive(d.severity.name.lowercase()),
        "message" to JsonPrimitive(d.message),
        "path" to (d.path?.let { JsonPrimitive(it) } ?: JsonNull),
    ))

    private fun diffJson(entry: VariableDiffEntry): JsonObject = JsonObject(linkedMapOf(
        "path" to JsonPrimitive(entry.path),
        "kind" to JsonPrimitive(entry.kind.name),
        "oldValue" to (entry.oldValue ?: JsonNull),
        "newValue" to (entry.newValue ?: JsonNull),
    ))

    private fun errorJson(code: String, message: String): String = JsonObject(linkedMapOf(
        "ok" to JsonPrimitive(false),
        "error" to JsonPrimitive(code),
        "message" to JsonPrimitive(message),
    )).toString()

    // ------------------------------------------------------------- checkpoints

    fun appendCheckpoint(
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        floor: Int = -1,
        state: JsonObject,
        definition: State3Definition,
        label: String? = null,
        createdAtEpochMs: Long = System.currentTimeMillis(),
    ): State3Checkpoint {
        val sequence = sequenceCounter.incrementAndGet()
        val cp = State3Checkpoint(
            id = "s3-" + chatId + "-" + sequence,
            chatId = chatId, messageId = messageId, swipeId = swipeId, floor = floor,
            sequence = sequence, createdAtEpochMs = createdAtEpochMs,
            definitionId = definition.id, definitionDigest = definition.digest, label = label,
            state = JsonObject(state.mapValues { XiaobaiStatePaths.deepCopy(it.value) }),
        )
        synchronized(checkpointsByChat) {
            val deque = checkpointsByChat.getOrPut(chatId) { ArrayDeque() }
            deque.addLast(cp)
            while (deque.size > maxCheckpointsPerChat.coerceAtLeast(1)) deque.removeFirst()
        }
        return cp
    }

    fun checkpoints(chatId: String): List<State3Checkpoint> = synchronized(checkpointsByChat) {
        checkpointsByChat[chatId]?.toList() ?: emptyList()
    }

    fun alignSwipe(chatId: String, messageId: String, swipeId: String, currentState: JsonObject): State3Alignment {
        val list = checkpoints(chatId)
        val exact = list.lastOrNull { it.messageId == messageId && it.swipeId == swipeId }
        if (exact != null) {
            return State3Alignment(
                chatId, messageId, swipeId, aligned = true,
                restoredFromMessageId = exact.messageId, restoredFromSwipeId = exact.swipeId,
                state = JsonObject(exact.state), needsRebuild = false,
            )
        }
        val base = list.lastOrNull { it.messageId != messageId }
        return State3Alignment(
            chatId, messageId, swipeId, aligned = false,
            restoredFromMessageId = base?.messageId, restoredFromSwipeId = base?.swipeId,
            state = base?.let { JsonObject(it.state) } ?: currentState,
            needsRebuild = true,
            diagnostics = listOf("未找到候选对应的状态 3 检查点，将从最近检查点重建"),
        )
    }

    fun alignAfterDeleteFloors(chatId: String, remainingMessageIds: List<String>, currentState: JsonObject): State3Alignment {
        val keep = remainingMessageIds.toSet()
        var removed = 0
        val surviving = mutableListOf<State3Checkpoint>()
        synchronized(checkpointsByChat) {
            val deque = checkpointsByChat[chatId]
            if (deque != null) {
                val iter = deque.iterator()
                while (iter.hasNext()) {
                    val cp = iter.next()
                    if (cp.messageId.isBlank() || cp.messageId in keep) surviving += cp else { iter.remove(); removed++ }
                }
            }
        }
        val latest = surviving.lastOrNull()
        return State3Alignment(
            chatId = chatId, messageId = latest?.messageId.orEmpty(), swipeId = latest?.swipeId.orEmpty(),
            aligned = true, restoredFromMessageId = latest?.messageId, restoredFromSwipeId = latest?.swipeId,
            state = latest?.let { JsonObject(it.state) } ?: currentState,
            needsRebuild = latest == null,
            diagnostics = if (removed > 0) listOf("已清理 " + removed + " 个已删除楼层的状态 3 检查点") else emptyList(),
        )
    }

    suspend fun saveState(
        scope: ScopeKey,
        epoch: Long,
        state: JsonObject,
        definition: State3Definition,
    ): DomainResult<JsonObject> {
        val service = stateService ?: return DomainResult.Err(DomainError.Validation("state_service_unavailable", "状态存储服务不可用"))
        val doc = service.readStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE)
        if (doc is DomainResult.Err) return doc
        val existing = (doc as DomainResult.Ok).value.root ?: JsonObject(emptyMap())
        val root = LinkedHashMap<String, JsonElement>()
        root.putAll(existing)
        root["version"] = JsonPrimitive(3)
        root["definitionId"] = JsonPrimitive(definition.id)
        root["definitionDigest"] = JsonPrimitive(definition.digest)
        root["state"] = state
        definition.raw?.let { root["definition"] = it }
        if (!root.containsKey("checkpoints")) root["checkpoints"] = JsonArray(emptyList())
        val saved = service.saveStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE, JsonObject(root))
        if (saved is DomainResult.Err) return saved
        return DomainResult.Ok(state)
    }

    suspend fun loadState(scope: ScopeKey, epoch: Long): DomainResult<JsonObject?> {
        val service = stateService ?: return DomainResult.Ok(null)
        val doc = service.readStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE)
        if (doc is DomainResult.Err) return doc
        val root = (doc as DomainResult.Ok).value.root ?: return DomainResult.Ok(null)
        return DomainResult.Ok((root["state"] as? JsonObject) ?: root)
    }

    suspend fun persistCheckpoint(
        scope: ScopeKey,
        epoch: Long,
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        floor: Int = -1,
        state: JsonObject,
        definition: State3Definition,
        label: String? = null,
    ): DomainResult<State3Checkpoint> {
        val service = stateService
        if (service == null) {
            return DomainResult.Ok(appendCheckpoint(chatId, messageId, swipeId, floor, state, definition, label))
        }
        val doc = service.readStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE)
        if (doc is DomainResult.Err) return doc
        val existing = (doc as DomainResult.Ok).value.root ?: JsonObject(emptyMap())
        val persisted = parseCheckpoints(existing["checkpoints"]).toMutableList()
        val sequence = maxOf(sequenceCounter.incrementAndGet(), (persisted.maxOfOrNull { it.sequence } ?: 0L) + 1L)
        val cp = State3Checkpoint(
            id = "s3-" + chatId + "-" + sequence,
            chatId = chatId, messageId = messageId, swipeId = swipeId, floor = floor,
            sequence = sequence, createdAtEpochMs = System.currentTimeMillis(),
            definitionId = definition.id, definitionDigest = definition.digest, label = label,
            state = JsonObject(state.mapValues { XiaobaiStatePaths.deepCopy(it.value) }),
        )
        persisted += cp
        val chatScoped = persisted.filter { it.chatId == chatId }
        val overflow = chatScoped.size - maxCheckpointsPerChat.coerceAtLeast(1)
        val trimmed = if (overflow > 0) {
            val drop = chatScoped.sortedBy { it.sequence }.take(overflow).map { it.id }.toSet()
            persisted.filterNot { it.id in drop }
        } else persisted
        val root = LinkedHashMap<String, JsonElement>()
        root.putAll(existing)
        root["version"] = JsonPrimitive(3)
        root["definitionId"] = JsonPrimitive(definition.id)
        root["definitionDigest"] = JsonPrimitive(definition.digest)
        root["state"] = state
        definition.raw?.let { root["definition"] = it }
        root["checkpoints"] = checkpointsToJson(trimmed)
        val saved = service.saveStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE, JsonObject(root))
        if (saved is DomainResult.Err) return saved
        synchronized(checkpointsByChat) {
            val deque = checkpointsByChat.getOrPut(chatId) { ArrayDeque() }
            deque.addLast(cp)
            while (deque.size > maxCheckpointsPerChat.coerceAtLeast(1)) deque.removeFirst()
        }
        return DomainResult.Ok(cp)
    }

    suspend fun loadPersistedCheckpoints(scope: ScopeKey, epoch: Long): DomainResult<List<State3Checkpoint>> {
        val service = stateService ?: return DomainResult.Ok(emptyList())
        val doc = service.readStateDocument(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE)
        if (doc is DomainResult.Err) return doc
        val root = (doc as DomainResult.Ok).value.root ?: return DomainResult.Ok(emptyList())
        return DomainResult.Ok(parseCheckpoints(root["checkpoints"]))
    }

    suspend fun alignSwipePersisted(
        scope: ScopeKey,
        epoch: Long,
        chatId: String,
        messageId: String,
        swipeId: String = "0",
        currentState: JsonObject = JsonObject(emptyMap()),
    ): DomainResult<State3Alignment> {
        val service = stateService ?: return DomainResult.Err(DomainError.Validation("state_service_unavailable", "状态存储服务不可用"))
        val aligned = service.alignStateToSwipe(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE, chatId, messageId, swipeId, currentState)
        if (aligned is DomainResult.Err) return aligned
        val value = (aligned as DomainResult.Ok).value
        return DomainResult.Ok(
            State3Alignment(
                chatId = chatId, messageId = messageId, swipeId = swipeId,
                aligned = value.aligned, restoredFromMessageId = value.restoredFromMessageId,
                restoredFromSwipeId = value.restoredFromSwipeId, state = value.state,
                needsRebuild = value.needsRebuild, diagnostics = value.diagnostics,
            )
        )
    }

    suspend fun alignDeletePersisted(
        scope: ScopeKey,
        epoch: Long,
        chatId: String,
        remainingMessageIds: List<String>,
    ): DomainResult<State3Alignment> {
        val service = stateService ?: return DomainResult.Err(DomainError.Validation("state_service_unavailable", "状态存储服务不可用"))
        val aligned = service.alignStateAfterDeleteFloors(scope, epoch, XiaobaiStateService.STATE3_NAMESPACE, chatId, remainingMessageIds)
        if (aligned is DomainResult.Err) return aligned
        val value = (aligned as DomainResult.Ok).value
        return DomainResult.Ok(
            State3Alignment(
                chatId = chatId, messageId = value.messageId, swipeId = value.swipeId,
                aligned = value.aligned, restoredFromMessageId = value.restoredFromMessageId,
                restoredFromSwipeId = value.restoredFromSwipeId, state = value.state,
                needsRebuild = value.needsRebuild, diagnostics = value.diagnostics,
            )
        )
    }

    private fun parseCheckpoints(element: JsonElement?): List<State3Checkpoint> {
        val array = element as? JsonArray ?: return emptyList()
        return array.takeLast(maxCheckpointsPerChat.coerceAtLeast(1) * 4).mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            State3Checkpoint(
                id = id,
                chatId = (obj["chatId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                messageId = (obj["messageId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                swipeId = (obj["swipeId"] as? JsonPrimitive)?.contentOrNull ?: "0",
                floor = (obj["floor"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: -1,
                sequence = (obj["sequence"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                createdAtEpochMs = (obj["createdAtEpochMs"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
                definitionId = (obj["definitionId"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                definitionDigest = (obj["definitionDigest"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                label = (obj["label"] as? JsonPrimitive)?.contentOrNull,
                state = obj["state"] as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
    }

    private fun checkpointsToJson(list: List<State3Checkpoint>): JsonArray = JsonArray(list.map { cp ->
        JsonObject(linkedMapOf(
            "id" to JsonPrimitive(cp.id),
            "chatId" to JsonPrimitive(cp.chatId),
            "messageId" to JsonPrimitive(cp.messageId),
            "swipeId" to JsonPrimitive(cp.swipeId),
            "floor" to JsonPrimitive(cp.floor),
            "sequence" to JsonPrimitive(cp.sequence),
            "createdAtEpochMs" to JsonPrimitive(cp.createdAtEpochMs),
            "definitionId" to JsonPrimitive(cp.definitionId),
            "definitionDigest" to JsonPrimitive(cp.definitionDigest),
            "label" to (cp.label?.let { JsonPrimitive(it) } ?: JsonNull),
            "state" to cp.state,
        ))
    })

    private fun defaultForType(type: State3ValueType): JsonElement = when (type) {
        State3ValueType.NUMBER -> JsonPrimitive(0)
        State3ValueType.STRING -> JsonPrimitive("")
        State3ValueType.BOOLEAN -> JsonPrimitive(false)
        State3ValueType.ARRAY -> JsonArray(emptyList())
        State3ValueType.OBJECT -> JsonObject(emptyMap())
        State3ValueType.ANY -> JsonNull
    }

    private fun asNumber(value: JsonElement?): Double? = when (value) {
        is JsonPrimitive -> if (value.isString) value.content.trim().toDoubleOrNull() else value.doubleOrNull ?: value.content.toDoubleOrNull()
        else -> null
    }

    private fun numberElement(value: Double): JsonElement {
        if (!value.isFinite()) return JsonPrimitive(0)
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 9.0E15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    }

    private fun formatNum(value: Double): String = if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

    private fun truthOf(value: JsonElement): Boolean = when (value) {
        is JsonNull -> false
        is JsonArray -> value.isNotEmpty()
        is JsonObject -> value.isNotEmpty()
        is JsonPrimitive -> when {
            value.isString -> value.content.isNotEmpty()
            value.booleanOrNull != null -> value.booleanOrNull!!
            value.content == "null" -> false
            else -> value.doubleOrNull?.let { it != 0.0 } ?: value.content.isNotEmpty()
        }
    }

    private fun displayValue(value: JsonElement?): String = when (value) {
        null, is JsonNull -> "（空）"
        is JsonPrimitive -> if (value.isString) value.content else value.toString()
        else -> value.toString()
    }

    companion object {
        const val DEFAULT_MAX_CHECKPOINTS = 100
        const val TOOL_READ = "lwb_state3_read"
        const val TOOL_PATCH = "lwb_state3_patch"
        const val TOOL_SETTLE = "lwb_state3_settle"
        const val TOOL_VIEW = "lwb_state3_view"
    }
}
