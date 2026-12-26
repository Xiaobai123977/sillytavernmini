package com.stmini.core.engine.macro

/**
 * SillyTavern Macro System 2.0 compatible evaluation engine.
 *
 * Preserves 100% backward compatibility with legacy `MacroEngine.evaluate(...)` and `MacroEngine.resolve(...)`,
 * while adding a modular Lexer/Parser/AST Walker, [MacroRegistry], [MacroEnvBuilder], [MacroFlags],
 * scoped macros, delayed evaluation (`{{if}}`/`{{else}}`), variable shorthand (`.x`/`$x`),
 * JSON multi-level variable access, and CCv3 CBS support.
 */
class MacroEngine(
    val registry: MacroRegistry = MacroRegistry.createDefault(),
    val envBuilder: MacroEnvBuilder = MacroEnvBuilder(),
) {
    private data class Processor(
        val priority: Int,
        val source: String,
        val handler: (String, MacroEnv) -> String,
    )

    private val preProcessors = mutableListOf<Processor>()
    private val postProcessors = mutableListOf<Processor>()

    init {
        registerCorePreProcessors()
        registerCorePostProcessors()
    }

    fun addPreProcessor(priority: Int = 100, source: String = "custom", handler: (String, MacroEnv) -> String) {
        preProcessors += Processor(priority, source, handler)
        preProcessors.sortBy { it.priority }
    }

    fun addPostProcessor(priority: Int = 100, source: String = "custom", handler: (String, MacroEnv) -> String) {
        postProcessors += Processor(priority, source, handler)
        postProcessors.sortBy { it.priority }
    }

    /**
     * Evaluates all macros in [source] with copied local/global variable maps.
     * Input variable maps are never mutated in place.
     */
    fun evaluate(
        source: String,
        context: MacroContext = MacroContext(),
        localVariables: Map<String, String> = emptyMap(),
        globalVariables: Map<String, String> = emptyMap(),
    ): MacroResult {
        val local = localVariables.toMutableMap()
        val global = globalVariables.toMutableMap()
        if (source.isEmpty()) {
            return MacroResult("", local.toMap(), global.toMap())
        }

        val env = envBuilder.build(source, context, local, global)
        val preProcessed = runPreProcessors(source, env)
        val doc = MacroParser.parseDocument(preProcessed)
        val walker = MacroWalker(
            registry = registry,
            resolveMacro = ::resolveInvocation,
            trimContent = ::trimScopedContent,
            maxNesting = MAX_NESTING,
        )
        val evaluated = walker.evaluateDocument(
            text = preProcessed,
            doc = doc,
            contextOffset = 0,
            env = env,
            depth = 0,
        )
        val output = runPostProcessors(evaluated, env)
        return MacroResult(output, local.toMap(), global.toMap())
    }

    /**
     * Evaluates a single macro body (without surrounding `{{` and `}}`), returning its resolved string.
     */
    fun resolve(
        body: String,
        context: MacroContext = MacroContext(),
        localVariables: Map<String, String> = emptyMap(),
        globalVariables: Map<String, String> = emptyMap(),
    ): String = evaluate("{{$body}}", context, localVariables, globalVariables).text

    private fun resolveInvocation(call: MacroWalker.MacroCallInvocation, depth: Int): String {
        val raw = "{{${call.rawInner}}}"
        if (call.name.isEmpty() || depth > MAX_NESTING) return raw

        val defOverride = resolveDynamicOverride(call.name, call.env)
        if (defOverride == null && !registry.hasMacro(call.name)) {
            return raw
        }

        return try {
            val result = registry.executeMacro(
                name = call.name,
                args = call.args,
                flags = call.flags,
                isScoped = call.isScoped,
                rawInner = call.rawInner,
                rawWithBraces = call.rawWithBraces,
                rawArgs = call.rawArgs,
                range = call.range,
                globalOffset = call.globalOffset,
                env = call.env,
                defOverride = defOverride,
                resolveFn = call.resolveSubText,
                trimContentFn = ::trimScopedContent,
            )
            runCatching { call.env.postProcess(result) }.getOrDefault(result)
        } catch (_: MacroRuntimeException) {
            raw
        }
    }

    private fun resolveDynamicOverride(name: String, env: MacroEnv): MacroDefinition? {
        val dynamic = env.dynamicMacros[name.lowercase()] ?: return null
        return when (dynamic) {
            is MacroDynamicValue.Text -> MacroDefinition(
                name = name,
                category = MacroCategory.MISC,
                handler = { dynamic.value },
            )
            is MacroDynamicValue.Handler -> MacroDefinition(
                name = name,
                category = MacroCategory.MISC,
                handler = dynamic.handler,
            )
            is MacroDynamicValue.Definition -> dynamic.definition
        }
    }

    private fun runPreProcessors(text: String, env: MacroEnv): String {
        var result = text
        for (processor in preProcessors) {
            result = processor.handler(result, env)
        }
        return result
    }

    private fun runPostProcessors(text: String, env: MacroEnv): String {
        var result = text
        for (processor in postProcessors) {
            result = processor.handler(result, env)
        }
        return result
    }

    private fun registerCorePreProcessors() {
        // Legacy {{time_UTC+2}} / {{time_UTC-10}} -> {{time::UTC+2}}
        addPreProcessor(priority = 10, source = "core:legacy-time-syntax") { text, _ ->
            if (!text.contains("time_", ignoreCase = true)) text
            else LEGACY_TIME_UTC_REGEX.replace(text) { match -> "{{time::${match.groupValues[1]}}}" }
        }

        // Legacy non-curly markers (<USER>, <BOT>, <CHAR>, <GROUP>, <CHARIFNOTGROUP>)
        addPreProcessor(priority = 20, source = "core:legacy-markers") { text, _ ->
            if ('<' !in text) text
            else text
                .replace(LEGACY_USER_MARKER, "{{user}}")
                .replace(LEGACY_BOT_MARKER, "{{char}}")
                .replace(LEGACY_CHAR_MARKER, "{{char}}")
                .replace(LEGACY_GROUP_MARKER, "{{group}}")
                .replace(LEGACY_CHAR_IF_NOT_GROUP_MARKER, "{{charIfNotGroup}}")
        }
    }

    private fun registerCorePostProcessors() {
        // Legacy {{trim}} strips surrounding newlines
        addPostProcessor(priority = 20, source = "core:legacy-trim") { text, _ ->
            if (!text.contains("trim", ignoreCase = true)) text
            else TRIM_MACRO_REGEX.replace(text, "")
        }

        // Clean up any stray {{else}} marker outside {{if}}
        addPostProcessor(priority = 30, source = "core:cleanup-else-marker") { text, _ ->
            if (MacroDefinitions.ELSE_MARKER !in text) text
            else text.replace(MacroDefinitions.ELSE_MARKER, "")
        }
    }

    /**
     * Trims scoped content with optional indentation dedent, mirroring SillyTavern's `trimScopedContent`.
     */
    fun trimScopedContent(content: String, trimIndent: Boolean = true): String {
        if (content.isEmpty()) return ""
        if (!trimIndent) return content.trim()

        val lines = content.split('\n')
        var baseIndent = 0
        for (line in lines) {
            if (line.trim().isNotEmpty()) {
                var i = 0
                while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
                baseIndent = i
                break
            }
        }
        if (baseIndent == 0) return content.trim()

        val dedented = lines.map { line ->
            var indent = 0
            while (indent < line.length && (line[indent] == ' ' || line[indent] == '\t')) indent++
            if (indent >= baseIndent) line.substring(baseIndent) else line.trimStart()
        }
        return dedented.joinToString("\n").trim()
    }

    companion object {
        const val MAX_NESTING: Int = 64

        private val TRIM_MACRO_REGEX = Regex("""(?:\r?\n)*\{\{trim\}\}(?:\r?\n)*""", RegexOption.IGNORE_CASE)
        private val LEGACY_TIME_UTC_REGEX = Regex("""\{\{time_(UTC[+-]\d+(?::?\d{2})?)\}\}""", RegexOption.IGNORE_CASE)
        private val LEGACY_USER_MARKER = Regex("""<USER>""", RegexOption.IGNORE_CASE)
        private val LEGACY_BOT_MARKER = Regex("""<BOT>""", RegexOption.IGNORE_CASE)
        private val LEGACY_CHAR_MARKER = Regex("""<CHAR>""", RegexOption.IGNORE_CASE)
        private val LEGACY_GROUP_MARKER = Regex("""<GROUP>""", RegexOption.IGNORE_CASE)
        private val LEGACY_CHAR_IF_NOT_GROUP_MARKER = Regex("""<CHARIFNOTGROUP>""", RegexOption.IGNORE_CASE)
    }
}
