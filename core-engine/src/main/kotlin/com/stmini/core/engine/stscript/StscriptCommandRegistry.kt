package com.stmini.core.engine.stscript

import com.stmini.core.model.DomainResult
import com.stmini.core.model.ScriptCommandContext
import com.stmini.core.model.ScriptCommandExecutor
import com.stmini.core.model.ScriptCommandRegistry
import com.stmini.core.model.ScriptExecutionResult

fun interface StscriptHostBridge {
    suspend fun execute(commandName: String, context: ScriptCommandContext): DomainResult<ScriptExecutionResult>

    /**
     * Rich host call carrying resolved named arguments, lazy filter closures and the calling executor.
     * Existing single-method lambdas keep working via this default delegation.
     */
    suspend fun execute(
        commandName: String,
        context: ScriptCommandContext,
        namedArguments: Map<String, String>,
        closures: Map<String, StscriptClosure> = emptyMap(),
        caller: StscriptExecutor? = null,
    ): DomainResult<ScriptExecutionResult> = execute(commandName, context)
}

object StscriptCommandNames {
    val upstream100: Set<String> = linkedSetOf(
        "api", "impersonate", "delchat", "renamechat", "getchatname", "closechat", "tempchat", "panels", "forcesave",
        "instruct", "instruct-on", "instruct-off", "instruct-state", "context", "chat-manager", "?", "bg", "char-find",
        "char-create", "char-update", "char-duplicate", "char-get", "char-delete", "message-role", "message-name", "sendas",
        "sys", "sysname", "comment", "single", "bubble", "flat", "continue", "regenerate", "swipe", "go", "rename-char",
        "sysgen", "ask", "delname", "send", "trigger", "hide", "unhide", "member-get", "member-disable", "member-enable",
        "member-add", "member-remove", "member-up", "member-down", "member-peek", "member-count", "delswipe", "echo", "gen",
        "genraw", "addswipe", "stop", "abort", "fuzzy", "pass", "delay", "input", "run", "messages", "setinput", "popup",
        "buttons", "trimtokens", "trimstart", "trimend", "inject", "listinjects", "flushinject", "tokens", "model",
        "getpromptentry", "setpromptentry", "pm-render", "pick-icon", "api-url", "tokenizer", "upper", "lower", "substr",
        "is-mobile", "chat-render", "chat-reload", "replace", "test", "match", "chat-jump", "clipboard-get", "clipboard-set",
        "prompt-post-processing", "reroll-pick", "beep", "array-wrap", "array-unwrap",
    )

    val browserUi: Set<String> = setOf("echo", "panels", "bg", "input", "setinput", "popup", "buttons", "pick-icon", "is-mobile", "clipboard-get", "clipboard-set", "beep")
    val facade: Set<String> = upstream100 - browserUi - setOf("pass", "delay", "fuzzy", "trimtokens", "trimstart", "trimend", "upper", "lower", "substr", "replace", "test", "match", "array-wrap", "array-unwrap", "prompt-post-processing", "?")
    val internal: Set<String> = setOf(
        "let", "var", "return", "break", "if", "times", "while", "setvar", "getvar", "addvar", "incvar", "decvar", "flushvar",
        "getglobalvar", "setglobalvar", "addglobalvar", "incglobalvar", "decglobalvar", "flushglobalvar", "len", "trim", "split", "join",
        "add", "sub", "mul", "div", "mod", "pow", "max", "min", "round", "abs", "rand", "not", "and", "or", "xor", "regex",
        "ejs",
    )
}

class StscriptCommandRegistry(
    private val executorFactory: (String) -> ScriptCommandExecutor,
) : ScriptCommandRegistry {
    constructor() : this({ StscriptExecutor() })
    constructor(executor: ScriptCommandExecutor) : this({ executor })
    private val upstreamCommands = StscriptCommandNames.upstream100
    private val executableCommands = upstreamCommands + StscriptCommandNames.internal

    /** The exact upstream compatibility matrix, retained at 100 names. */
    fun upstreamCommandNames(): Set<String> = upstreamCommands

    /** Every command accepted by [executor], including runtime control primitives. */
    fun executableCommandNames(): Set<String> = executableCommands

    override fun commandNames(): Set<String> = upstreamCommandNames()
    override fun executor(commandName: String): ScriptCommandExecutor? =
        if (commandName in executableCommands) executorFactory(commandName) else null
}
