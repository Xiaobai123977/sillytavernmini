package com.stmini.core.engine.stscript

import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.SlashClassification
import com.stmini.core.model.SlashCommandPort
import com.stmini.core.model.SlashPermissionTier

/** Performs a complete, side-effect-free permission scan over a parsed STscript program. */
class StscriptPermissionScanner(
    private val parser: StscriptParser = StscriptParser(),
) {
    fun classify(script: String): DomainResult<SlashClassification> = try {
        val program = parser.parse(script)
        var highest = SlashPermissionTier.READ
        var forbidden: String? = null
        lateinit var visitValue: (StscriptValue) -> Unit
        val visitProgram: (StscriptProgram, Collection<StscriptValue>) -> Unit = { nested, defaults ->
            defaults.forEach(visitValue)
            nested.commands.forEach { call ->
                val command = call.name.lowercase()
                val tier = when {
                    command in WRITE_COMMANDS -> SlashPermissionTier.WRITE_CHAT
                    command in READ_COMMANDS -> SlashPermissionTier.READ
                    else -> SlashPermissionTier.FORBIDDEN
                }
                if (tier == SlashPermissionTier.FORBIDDEN && forbidden == null) forbidden = command
                if (tier.ordinal > highest.ordinal) highest = tier
                call.namedArguments.values.forEach(visitValue)
                call.unnamedArguments.forEach(visitValue)
            }
        }
        visitValue = { value ->
            when (value) {
                is StscriptValue.Text -> Unit
                is StscriptValue.Closure -> visitProgram(value.value.program, value.value.argumentDefaults.values)
            }
        }
        visitProgram(program, emptyList())
        return if (forbidden != null) {
            DomainResult.Ok(SlashClassification(SlashPermissionTier.FORBIDDEN, null, forbidden))
        } else {
            DomainResult.Ok(SlashClassification(highest, if (highest == SlashPermissionTier.WRITE_CHAT) "stscript.write_chat" else "stscript.read"))
        }
    } catch (error: StscriptParseException) {
        DomainResult.Err(DomainError.Validation(error.errorCode, error.message ?: "Invalid STscript"))
    } catch (error: IllegalArgumentException) {
        DomainResult.Err(DomainError.Validation("stscript_parse", error.message ?: "Invalid STscript"))
    }

    companion object {
        private val READ_COMMANDS = setOf(
            "echo", "getvar", "getglobalvar", "len", "pass", "if", "times", "while", "let", "var",
            "return", "break", "delay", "fuzzy", "trim", "trimstart", "trimend", "upper", "lower",
            "substr", "replace", "split", "join", "array-wrap", "array-unwrap", "add", "sub", "mul",
            "div", "mod", "pow", "max", "min", "round", "abs", "rand", "not", "and", "or", "xor",
            "test", "match", "regex", "trimtokens", "prompt-post-processing", "?",
        )
        private val WRITE_COMMANDS = setOf("setvar", "addvar", "incvar", "decvar", "flushvar", "send", "sendas", "hide", "unhide")
    }
}

/** Core-engine adapter that exposes the scanner and executor through the model port. */
class StscriptSlashBridge(
    private val executor: StscriptExecutor,
    private val scanner: StscriptPermissionScanner = StscriptPermissionScanner(),
) : SlashCommandPort {
    override fun classify(script: String): DomainResult<SlashClassification> = scanner.classify(script)

    override suspend fun execute(
        script: String,
        chatId: com.stmini.core.model.ChatId?,
        messageId: com.stmini.core.model.MessageId?,
        swipeIndex: Int?,
        extensionId: String?,
        scopeEpoch: Long,
    ): DomainResult<String> {
        val classification = when (val result = classify(script)) {
            is DomainResult.Err -> return result
            is DomainResult.Ok -> result.value
        }
        if (classification.tier == SlashPermissionTier.FORBIDDEN) {
            return DomainResult.Err(DomainError.Validation("stscript_command_forbidden", "STscript command is forbidden: ${classification.forbiddenCommand ?: "unknown"}"))
        }
        val scopeKey = chatId?.let { com.stmini.core.model.ScopeKey.of(com.stmini.core.model.VariableScopeKind.CHAT, chatId = it) }
        val context = com.stmini.core.model.ScriptCommandContext.of(
            commandName = "triggerSlash",
            input = script,
            scopeKey = scopeKey,
            chatId = chatId,
            messageId = messageId,
            swipeIndex = swipeIndex,
            extensionId = extensionId,
            scopeEpoch = scopeEpoch,
        )
        return when (val result = executor.execute(script, context)) {
            is DomainResult.Err -> result
            is DomainResult.Ok -> DomainResult.Ok(result.value.output ?: result.value.value?.root?.toString().orEmpty())
        }
    }
}
