package com.stmini.core.engine.stscript

import com.stmini.core.engine.ejs.EjsTemplateEngine
import com.stmini.core.engine.prompt.PromptConverters
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.regex.JsRegexTranslator
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.model.CapabilityUnsupportedError
import com.stmini.core.model.PromptPostProcessingMode
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.ScriptCommandContext
import com.stmini.core.model.ScriptCommandExecutor
import com.stmini.core.model.ScriptExecutionResult
import com.stmini.core.model.ScopedVariableRepository
import com.stmini.core.model.VariableCommitResult
import com.stmini.core.model.VariableScopeKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round
import kotlin.random.Random

class StscriptExecutor(
    private val variableRepository: ScopedVariableRepository? = null,
    private val hostBridge: StscriptHostBridge? = null,
    private val maxSteps: Int = 100_000,
    private val abortController: StscriptAbortController = StscriptAbortController(),
    private val tokenizerEngine: TokenizerEngine = TokenizerEngine(),
    private val ejsTemplateEngine: EjsTemplateEngine = EjsTemplateEngine(),
) : ScriptCommandExecutor {
    private var steps = 0
    private val parser = StscriptParser(StscriptCommandNames.upstream100 + StscriptCommandNames.internal)

    fun registry(): StscriptCommandRegistry = StscriptCommandRegistry(this)
    fun abortController(): StscriptAbortController = abortController
    fun abort(reason: String = "Aborted") = abortController.abort(reason)

    suspend fun execute(source: String, context: ScriptCommandContext = ScriptCommandContext.of("script")): DomainResult<ScriptExecutionResult> = try {
        execute(parser.parse(source), context)
    } catch (e: StscriptParseException) {
        DomainResult.Err(DomainError.Validation(e.errorCode, e.message ?: "Invalid STscript"))
    }

    suspend fun execute(program: StscriptProgram, context: ScriptCommandContext = ScriptCommandContext.of("script")): DomainResult<ScriptExecutionResult> {
        steps = 0
        val scope = StscriptScope()
        context.variables.root.let { root ->
            if (root is JsonObject) root.forEach { (key, value) -> if (value is JsonPrimitive) scope.let(key, value.content) }
        }
        return try {
            val outcome = executeProgram(program, scope, context)
            DomainResult.Ok(ScriptExecutionResult(outcome.value, outcome.value?.let { RawJsonDocument.fromJsonString("{\"value\":${JsonPrimitive(it)}}") }, outcome.stop))
        } catch (e: StscriptDomainException) {
            DomainResult.Err(e.error)
        } catch (e: StscriptAbortException) {
            DomainResult.Err(DomainError.Cancelled(e.message ?: "Aborted"))
        } catch (e: StepLimitException) {
            DomainResult.Err(DomainError.Validation("stscript_step_limit", e.message ?: "STscript step limit exceeded"))
        } catch (e: IllegalArgumentException) {
            DomainResult.Err(DomainError.Validation("stscript_execution", e.message ?: "STscript execution failed"))
        }
    }

    override suspend fun execute(context: ScriptCommandContext): DomainResult<ScriptExecutionResult> {
        val command = context.commandName.removePrefix("/")
        return try {
            val outcome = executeCall(StscriptCommandCall(command, unnamedArguments = context.arguments.map { StscriptValue.Text(it) }), StscriptScope(), context, context.input)
            DomainResult.Ok(ScriptExecutionResult(outcome.value, null, outcome.stop))
        } catch (e: StscriptDomainException) {
            DomainResult.Err(e.error)
        } catch (e: StscriptAbortException) {
            DomainResult.Err(DomainError.Cancelled(e.message ?: "Aborted"))
        } catch (e: IllegalArgumentException) {
            DomainResult.Err(DomainError.Validation("stscript_execution", e.message ?: "STscript execution failed"))
        }
    }

    private data class Outcome(val value: String?, val stop: Boolean = false, val returned: Boolean = false, val broke: Boolean = false)
    private class StepLimitException(message: String) : RuntimeException(message)

    private suspend fun executeProgram(program: StscriptProgram, scope: StscriptScope, context: ScriptCommandContext): Outcome {
        var last: String? = scope.pipe
        for (call in program.commands) {
            abortController.check()
            if (++steps > maxSteps) throw StepLimitException("STscript exceeded $maxSteps execution steps")
            val result = executeCall(call, scope, context, if (call.injectPipe) scope.pipe else null)
            if (result.value != null) { scope.pipe = result.value; last = result.value }
            if (result.returned || result.broke || result.stop) return result.copy(value = result.value ?: last)
        }
        return Outcome(last)
    }

    private suspend fun executeCall(call: StscriptCommandCall, scope: StscriptScope, context: ScriptCommandContext, input: String?): Outcome {
        val name = call.name.lowercase()
        val args = call.unnamedArguments.map { resolve(it, scope, context) }.toMutableList()
        val named = call.namedArguments.mapValues { resolve(it.value, scope, context) }
        val closures = call.namedArguments.mapNotNull { (key, value) ->
            (value as? StscriptValue.Closure)?.let { key to it.value }
        }.toMap()
        when (name) {
            "pass" -> return Outcome(if (args.isEmpty()) input ?: "" else args.joinToString(" "))
            "let" -> { val key = named["key"] ?: args.firstOrNull() ?: throw IllegalArgumentException("/let requires a name"); val value = named["value"] ?: args.drop(1).joinToString(" "); scope.let(key, value); return Outcome(value) }
            "var" -> return Outcome(scope.varValue(args.firstOrNull() ?: throw IllegalArgumentException("/var requires a name")) ?: "")
            "return" -> return Outcome(args.lastOrNull() ?: input ?: "", stop = true, returned = true)
            "break" -> return Outcome(args.lastOrNull() ?: input, stop = true, broke = true)
            "abort" -> {
                val bridge = hostBridge ?: return unsupportedResult(name)
                return invokeHost(bridge, name, args, named, closures, context, input)
            }
            "if" -> {
                val condition = args.firstOrNull()?.let(::truthy) ?: false
                val chosen = if (condition) call.namedArguments["then"] else call.namedArguments["else"]
            val chosenClosure = (chosen as? StscriptValue.Closure)?.value
                ?: if (condition) call.unnamedArguments.drop(1).firstOrNull { it is StscriptValue.Closure }?.let { (it as StscriptValue.Closure).value }
                else call.unnamedArguments.drop(2).firstOrNull { it is StscriptValue.Closure }?.let { (it as StscriptValue.Closure).value }
            if (chosenClosure != null) return executeClosure(chosenClosure, scope, context)
            return Outcome(if (condition) named["then"] else named["else"] ?: input ?: "")
            }
            "times" -> {
                val count = (args.firstOrNull()?.toDoubleOrNull()?.toInt() ?: 0).coerceAtLeast(0)
                val closure = findClosure(call, "do", 1) ?: throw IllegalArgumentException("/times requires a closure")
                var last: String? = input
                repeat(count) { abortController.check(); val r = executeClosure(closure, scope, context); last = r.value; if (r.returned) return r; if (r.broke) return Outcome(last) }
                return Outcome(last)
            }
            "while" -> {
                val closure = findClosure(call, "do", 1) ?: throw IllegalArgumentException("/while requires a closure")
                var last: String? = input
                var guard = 0
                val conditionValue = call.unnamedArguments.firstOrNull()
                while (conditionValue != null && truthy(resolve(conditionValue, scope, context)) && guard++ < maxSteps) {
                    val r = executeClosure(closure, scope, context); last = r.value
                    if (r.returned) return r
                    if (r.broke) break
                }
                if (guard >= maxSteps) throw StepLimitException("STscript while loop exceeded $maxSteps iterations")
                return Outcome(last)
            }
            "getvar" -> return Outcome(readVariable(false, args.firstOrNull() ?: "", context))
            "setvar" -> return Outcome(writeVariable(false, args, context))
            "addvar" -> return Outcome(changeVariable(false, args, context, null))
            "incvar" -> return Outcome(changeVariable(false, args, context, 1.0))
            "decvar" -> return Outcome(changeVariable(false, args, context, -1.0))
            "flushvar" -> return Outcome(flushVariable(false, args.firstOrNull(), context))
            "getglobalvar" -> return Outcome(readVariable(true, args.firstOrNull() ?: "", context))
            "setglobalvar" -> return Outcome(writeVariable(true, args, context))
            "addglobalvar" -> return Outcome(changeVariable(true, args, context, null))
            "incglobalvar" -> return Outcome(changeVariable(true, args, context, 1.0))
            "decglobalvar" -> return Outcome(changeVariable(true, args, context, -1.0))
            "flushglobalvar" -> return Outcome(flushVariable(true, args.firstOrNull(), context))
            "len" -> return Outcome((args.firstOrNull() ?: input.orEmpty()).length.toString())
            "trim" -> return Outcome((args.firstOrNull() ?: input.orEmpty()).trim())
            "trimstart" -> return Outcome(trimStartSentence(args.joinToString(" ").ifBlank { input.orEmpty() }))
            "trimend" -> return Outcome(trimEndSentence(args.joinToString(" ").ifBlank { input.orEmpty() }))
            "upper" -> return Outcome((args.firstOrNull() ?: input.orEmpty()).uppercase())
            "lower" -> return Outcome((args.firstOrNull() ?: input.orEmpty()).lowercase())
            "substr" -> { val s = args.getOrElse(0) { input.orEmpty() }; val start = args.getOrNull(1)?.toIntOrNull() ?: 0; val end = args.getOrNull(2)?.toIntOrNull() ?: s.length; return Outcome(s.substring(start.coerceIn(0, s.length), end.coerceIn(start.coerceIn(0, s.length), s.length))) }
            "replace" -> return Outcome((args.getOrElse(0) { input.orEmpty() }).replace(args.getOrElse(1) { "" }, args.getOrElse(2) { "" }))
            "split" -> return Outcome((args.getOrElse(0) { input.orEmpty() }).split(args.getOrElse(1) { "," }).joinToString("\n"))
            "join" -> return Outcome(args.drop(1).joinToString(args.firstOrNull() ?: ","))
            "array-wrap" -> return Outcome(if (args.firstOrNull()?.trim()?.startsWith('[') == true) args.first() else "[${args.joinToString(",") { JsonPrimitive(it).toString() }}]")
            "array-unwrap" -> return Outcome((args.firstOrNull() ?: input.orEmpty()).removePrefix("[").removeSuffix("]").replace(UNWRAP_QUOTE_REGEX, ""))
            "add", "sub", "mul", "div", "mod", "pow", "max", "min" -> return Outcome(
                math(name, if (!input.isNullOrEmpty()) listOf(input) + args else args)
            )
            "round" -> return Outcome(round(args.firstOrNull()?.toDoubleOrNull() ?: 0.0).toLong().toString())
            "abs" -> return Outcome(formatNumber(abs(args.firstOrNull()?.toDoubleOrNull() ?: 0.0)))
            "rand" -> { val low = args.getOrNull(0)?.toIntOrNull() ?: 0; val high = args.getOrNull(1)?.toIntOrNull() ?: 1; return Outcome(Random.nextInt(low, (high + 1).coerceAtLeast(low + 1)).toString()) }
            "not" -> return Outcome((!truthy(args.firstOrNull())).toString())
            "and" -> return Outcome(args.all(::truthy).toString())
            "or" -> return Outcome(args.any(::truthy).toString())
            "xor" -> return Outcome((args.count(::truthy) == 1).toString())
            "test" -> return Outcome(test(args).toString())
            "match", "regex" -> {
                val pattern = args.getOrNull(1) ?: return Outcome("false")
                val compiled = try {
                    Regex(JsRegexTranslator.toAndroidIcuPattern(pattern))
                } catch (e: java.util.regex.PatternSyntaxException) {
                    throw IllegalArgumentException("Invalid regex pattern: ${e.message}", e)
                }
                return Outcome(compiled.containsMatchIn(args.firstOrNull().orEmpty()).toString())
            }
            "delay" -> { kotlinx.coroutines.delay((args.firstOrNull()?.toLongOrNull() ?: 0L).coerceIn(0, 60_000)); return Outcome(input ?: "") }
            "fuzzy" -> return Outcome(fuzzyMatch(named, args.joinToString(" ").ifBlank { input.orEmpty() }))
            "trimtokens" -> return Outcome(trimTokens(named, args.joinToString(" ").ifBlank { input.orEmpty() }))
            "prompt-post-processing" -> return Outcome(applyPostProcessing(args, input))
            "ejs" -> {
                val template = args.joinToString(" ").ifBlank { input.orEmpty() }
                val evaluated = ejsTemplateEngine.evalTemplateSafe(template)
                if (!evaluated.success) {
                    throw StscriptDomainException(DomainError.Validation("ejs_eval_failed", evaluated.error?.message ?: "EJS template evaluation failed"))
                }
                return Outcome(evaluated.output)
            }
            "?" -> return Outcome(if (args.isEmpty()) StscriptCommandNames.upstream100.sorted().joinToString(" ") else if (args.first() in StscriptCommandNames.upstream100) "/${args.first()}" else "")
        }
        if (hostBridge != null) {
            return invokeHost(hostBridge, name, args, named, closures, context, input)
        }
        if (name in StscriptCommandNames.upstream100) return unsupportedResult(name)
        throw IllegalArgumentException("Unknown STscript command /$name")
    }

    private fun trimStartSentence(input: String): String {
        if (input.isEmpty()) return ""
        var first = input.indexOf('.').let { if (it < 0) Int.MAX_VALUE else it }
        val exclamation = input.indexOf('!')
        if (exclamation in 1 until first) first = exclamation
        val question = input.indexOf('?')
        if (question in 1 until first) first = question
        var skipOne = false
        val newline = input.indexOf('\n')
        if (newline in 1 until first) {
            first = newline
            skipOne = true
        }
        if (first in 1 until Int.MAX_VALUE) {
            val start = if (skipOne) first + 1 else first + 2
            if (start <= input.length) return input.substring(start)
        }
        return input
    }

    private fun trimEndSentence(input: String): String {
        if (input.isEmpty()) return ""
        val punctuation = setOf('.', '!', '?', '*', '"', ')', '}', '`', ']', '$', '。', '！', '？', '”', '）', '】', '’', '」', '_')
        var last = -1
        var index = input.length - 1
        while (index >= 0) {
            if (input[index] in punctuation) {
                last = index
                break
            }
            index--
        }
        if (last == -1) return input.trimEnd()
        return input.substring(0, last + 1).trimEnd()
    }

    private suspend fun invokeHost(
        bridge: StscriptHostBridge,
        name: String,
        args: List<String>,
        named: Map<String, String>,
        closures: Map<String, StscriptClosure>,
        context: ScriptCommandContext,
        input: String?,
    ): Outcome {
        val callContext = ScriptCommandContext.of(
            commandName = name,
            arguments = args,
            input = input,
            scopeKey = context.scopeKey,
            variables = context.variables,
            scopeEpoch = context.scopeEpoch,
            chatId = context.chatId,
            messageId = context.messageId,
            swipeIndex = context.swipeIndex,
            extensionId = context.extensionId,
        )
        return when (val result = bridge.execute(name, callContext, named, closures, this)) {
            is DomainResult.Ok -> Outcome(result.value.output ?: result.value.value?.root?.toString() ?: input)
            is DomainResult.Err -> throw StscriptDomainException(result.error)
        }
    }

    /** Evaluates an injection filter closure in a fresh scope; any failure rejects the injection. */
    suspend fun evaluateFilter(
        closure: StscriptClosure,
        context: ScriptCommandContext = ScriptCommandContext.of("filter"),
    ): Boolean = try {
        val fresh = StscriptClosure(closure.program, closure.argumentNames, closure.argumentDefaults)
        truthy(executeClosure(fresh, StscriptScope(), context).value)
    } catch (_: StscriptAbortException) {
        false
    } catch (_: StscriptDomainException) {
        false
    } catch (_: StepLimitException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun trimTokens(named: Map<String, String>, text: String): String {
        if (text.isEmpty()) return ""
        val limit = named["limit"]?.trim()?.toIntOrNull() ?: return text
        if (limit <= 0) return ""
        if (tokenizerEngine.countTokens(text) <= limit) return text
        val fromStart = named["direction"]?.trim()?.equals("start", ignoreCase = true) == true
        return tokenizerEngine.trimTextToTokens(text, limit, fromStart = fromStart)
    }

    private fun applyPostProcessing(args: List<String>, input: String?): String {
        val first = args.firstOrNull()?.trim()
        if (first.isNullOrEmpty()) {
            if (input.isNullOrEmpty()) return "none"
            return postProcessPromptText(input, PromptPostProcessingMode.NONE)
        }
        val mode = PromptPostProcessingMode.fromWire(first)
        val text = args.drop(1).joinToString(" ").ifBlank { input.orEmpty() }
        return postProcessPromptText(text, mode)
    }

    private fun postProcessPromptText(text: String, mode: PromptPostProcessingMode): String {
        if (text.isEmpty() || mode == PromptPostProcessingMode.NONE) return text
        val processed = PromptConverters.postProcessPrompt(listOf(PromptMessage("system", JsonPrimitive(text))), mode)
        return processed.joinToString("\n") { message ->
            when (val content = message.content) {
                is JsonPrimitive -> content.content
                else -> content.toString()
            }
        }
    }

    private fun fuzzyMatch(named: Map<String, String>, searchText: String): String {
        if (searchText.isBlank()) return ""
        val rawList = named["list"]?.trim().orEmpty()
        if (rawList.isEmpty()) return ""
        val list = try {
            (Json.parseToJsonElement(rawList) as? JsonArray)?.mapNotNull { element ->
                (element as? JsonPrimitive)?.content
            }
        } catch (_: IllegalArgumentException) {
            null
        } ?: return ""
        if (list.isEmpty()) return ""
        val threshold = named["threshold"]?.trim()?.toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: 0.4
        val bestMode = named["mode"]?.trim()?.equals("best", ignoreCase = true) == true
        var bestItem: String? = null
        var bestScore = Double.MAX_VALUE
        for (item in list) {
            val score = fuzzySimilarity(item, searchText)
            if (!bestMode) {
                if (score <= threshold) return item
            } else if (score <= threshold && score < bestScore) {
                bestScore = score
                bestItem = item
            }
        }
        return bestItem ?: ""
    }

    private fun fuzzySimilarity(item: String, text: String): Double {
        val needle = item.trim().lowercase()
        val haystack = text.trim().lowercase()
        if (needle.isEmpty()) return 0.0
        if (haystack.contains(needle)) return 0.0
        if (haystack.isEmpty()) return 1.0
        var best = levenshtein(needle, haystack).toDouble() / maxOf(needle.length, haystack.length, 1)
        val minWindow = (needle.length - 2).coerceAtLeast(1)
        val maxWindow = (needle.length + 2).coerceAtMost(haystack.length)
        for (length in minWindow..maxWindow) {
            for (start in 0..(haystack.length - length)) {
                val window = haystack.substring(start, start + length)
                val score = levenshtein(needle, window).toDouble() / maxOf(needle.length, window.length, 1)
                if (score < best) best = score
            }
        }
        return best
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    private suspend fun executeClosure(closure: StscriptClosure, parent: StscriptScope, context: ScriptCommandContext): Outcome {
        val child = StscriptScope(closure.capturedScope ?: parent)
        closure.capture(parent)
        closure.argumentDefaults.forEach { (name, value) -> child.let(name, resolve(value, parent, context)) }
        return executeProgram(closure.program, child, context)
    }

    private fun resolve(value: StscriptValue, scope: StscriptScope, context: ScriptCommandContext): String = when (value) {
        is StscriptValue.Text -> expand(value.value, scope)
        is StscriptValue.Closure -> "[Closure]"
    }
    private fun closureValue(value: String): StscriptValue? = null
    private fun findClosure(call: StscriptCommandCall, named: String, unnamedIndex: Int): StscriptClosure? =
        (call.namedArguments[named] as? StscriptValue.Closure)?.value ?: (call.unnamedArguments.getOrNull(unnamedIndex) as? StscriptValue.Closure)?.value
    private fun expand(value: String, scope: StscriptScope): String = TEMPLATE_VAR_REGEX.replace(value) { match ->
        val key = match.groupValues[1]
        when {
            key == "pipe" -> scope.pipe
            key.startsWith("var::") -> scope.varValue(key.substringAfter("var::")).orEmpty()
            key.startsWith("getvar::") -> scope.varValue(key.substringAfter("getvar::")).orEmpty()
            else -> match.value
        }
    }
    private fun truthy(value: String?): Boolean = value != null && value.lowercase() !in setOf("", "false", "0", "null", "no")
    private fun math(name: String, args: List<String>): String {
        val numbers = args.map { it.toDoubleOrNull() ?: 0.0 }
        val result = when (name) { "add" -> numbers.sum(); "sub" -> numbers.drop(1).fold(numbers.firstOrNull() ?: 0.0) { a, b -> a - b }; "mul" -> numbers.fold(1.0, Double::times); "div" -> numbers.drop(1).fold(numbers.firstOrNull() ?: 0.0) { a, b -> a / b }; "mod" -> numbers.drop(1).fold(numbers.firstOrNull() ?: 0.0) { a, b -> a % b }; "pow" -> (numbers.firstOrNull() ?: 0.0).pow(numbers.getOrElse(1) { 1.0 }); "max" -> numbers.maxOrNull() ?: 0.0; else -> numbers.minOrNull() ?: 0.0 }
        return formatNumber(result)
    }
    private fun formatNumber(number: Double): String = if (number.isFinite() && number == number.toLong().toDouble()) number.toLong().toString() else number.toString()
    private fun test(args: List<String>): Boolean {
        if (args.size < 3) return truthy(args.firstOrNull())
        val a = args[0]; val op = args[1]; val b = args[2]
        val numeric = a.toDoubleOrNull() != null && b.toDoubleOrNull() != null
        return when (op) { "=", "==" -> a == b; "!=", "<>" -> a != b; ">" -> if (numeric) a.toDouble() > b.toDouble() else a > b; "<" -> if (numeric) a.toDouble() < b.toDouble() else a < b; ">=" -> if (numeric) a.toDouble() >= b.toDouble() else a >= b; "<=" -> if (numeric) a.toDouble() <= b.toDouble() else a <= b; else -> false }
    }

    private fun scopeKey(global: Boolean, context: ScriptCommandContext): ScopeKey = if (global) ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global") else context.scopeKey ?: throw StscriptDomainException(DomainError.Validation("missing_variable_scope", "A chat or extension variable scope is required"))
    private suspend fun readVariable(global: Boolean, name: String, context: ScriptCommandContext): String {
        val repo = variableRepository ?: throw StscriptDomainException(CapabilityUnsupportedError("stscript.variables"))
        return when (val result = repo.read(scopeKey(global, context), context.scopeEpoch)) {
            is DomainResult.Ok -> (result.value.data.root as? JsonObject)?.get(name)?.jsonPrimitive?.content.orEmpty()
            is DomainResult.Err -> throw StscriptDomainException(result.error)
        }
    }
    private suspend fun writeVariable(global: Boolean, args: List<String>, context: ScriptCommandContext): String {
        require(args.size >= 2) { "Variable write requires name and value" }
        return mutateVariable(global, args[0], args.drop(1).joinToString(" "), context)
    }
    private suspend fun changeVariable(global: Boolean, args: List<String>, context: ScriptCommandContext, delta: Double?): String {
        require(args.isNotEmpty()) { "Variable change requires a name" }
        val current = readVariable(global, args[0], context)
        val addition = args.getOrNull(1) ?: ""
        val value = if (delta != null) formatNumber((current.toDoubleOrNull() ?: 0.0) + delta) else if (current.toDoubleOrNull() != null && addition.toDoubleOrNull() != null) formatNumber(current.toDouble() + addition.toDouble()) else current + addition
        return mutateVariable(global, args[0], value, context)
    }
    private suspend fun flushVariable(global: Boolean, name: String?, context: ScriptCommandContext): String {
        if (name == null) return ""
        return mutateVariable(global, name, "", context)
    }
    private suspend fun mutateVariable(global: Boolean, name: String, value: String, context: ScriptCommandContext): String {
        val repo = variableRepository ?: throw StscriptDomainException(CapabilityUnsupportedError("stscript.variables"))
        val key = scopeKey(global, context)
        val snapshot = when (val result = repo.read(key, context.scopeEpoch)) { is DomainResult.Ok -> result.value; is DomainResult.Err -> throw StscriptDomainException(result.error) }
        val data = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
        (snapshot.data.root as? JsonObject)?.forEach { (k, v) -> data[k] = v }
        data[name] = JsonPrimitive(value)
        when (val result = repo.write(key, context.scopeEpoch, snapshot.revision, RawJsonDocument.fromJsonObject(JsonObject(data)))) {
            is DomainResult.Ok -> when (val commit = result.value) {
                is VariableCommitResult.Committed -> Unit
                is VariableCommitResult.Conflict -> throw StscriptDomainException(DomainError.Conflict.of("variable", name, setOf("revision"), "Variable revision changed"))
                is VariableCommitResult.ExpiredEpoch -> throw StscriptDomainException(DomainError.Conflict.of("variable", name, setOf("scopeEpoch"), "expired_epoch"))
            }
            is DomainResult.Err -> throw StscriptDomainException(result.error)
        }
        return value
    }
    private fun unsupportedResult(name: String): Outcome = throw StscriptDomainException(CapabilityUnsupportedError("stscript.$name"))
    private class StscriptDomainException(val error: DomainError) : RuntimeException(error.message)

    private companion object {
        val UNWRAP_QUOTE_REGEX = Regex("^\\\"|\\\"$")
        val TEMPLATE_VAR_REGEX = Regex("\\{\\{([^{}]+)\\}\\}")
    }
}
