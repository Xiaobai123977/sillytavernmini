package com.stmini.core.engine.macro

/**
 * Standard macro categories for documentation, grouping, and extension discovery.
 * Mirrors SillyTavern's `MacroCategory`.
 */
enum class MacroCategory(val key: String) {
    UTILITY("utility"),
    RANDOM("random"),
    NAMES("names"),
    CHARACTER("character"),
    CHAT("chat"),
    TIME("time"),
    VARIABLE("variable"),
    PROMPTS("prompts"),
    STATE("state"),
    MISC("misc"),
    UNCATEGORIZED("uncategorized"),
}

/**
 * Argument and return value types supported by [MacroRegistry] validation.
 */
enum class MacroValueType {
    STRING,
    INTEGER,
    NUMBER,
    BOOLEAN,
}

data class MacroAliasDef(
    val alias: String,
    val visible: Boolean = true,
)

data class MacroArgDef(
    val name: String,
    val optional: Boolean = false,
    val defaultValue: String? = null,
    val types: Set<MacroValueType> = setOf(MacroValueType.STRING),
    val description: String = "",
)

data class MacroListSpec(
    val min: Int = 0,
    val max: Int? = null,
)

/**
 * Thrown on strict argument arity/type validation failures; caught by [MacroEngine] to preserve raw macro text.
 */
class MacroRuntimeException(message: String) : RuntimeException(message)

typealias MacroHandler = (MacroExecutionContext) -> String

/**
 * Immutable metadata + handler definition for a registered macro.
 */
data class MacroDefinition(
    val name: String,
    val aliases: List<MacroAliasDef> = emptyList(),
    val category: MacroCategory = MacroCategory.UNCATEGORIZED,
    val unnamedArgDefs: List<MacroArgDef> = emptyList(),
    val list: MacroListSpec? = null,
    val strictArgs: Boolean = true,
    val description: String = "",
    val returns: String? = null,
    val returnTypes: Set<MacroValueType> = setOf(MacroValueType.STRING),
    val delayArgResolution: Boolean = false,
    val handler: MacroHandler,
    val aliasOf: String? = null,
    val aliasVisible: Boolean? = null,
) {
    val minArgs: Int = unnamedArgDefs.indexOfFirst { it.optional }.let { if (it < 0) unnamedArgDefs.size else it }
    val maxArgs: Int = unnamedArgDefs.size
}

/**
 * Context passed into every [MacroHandler] invocation.
 */
class MacroExecutionContext(
    val name: String,
    val args: List<String>,
    val unnamedArgs: List<String>,
    val list: List<String>?,
    val flags: MacroFlags,
    val isScoped: Boolean,
    val raw: String,
    val rawOriginal: String,
    val rawArgs: List<String>,
    val range: IntRange,
    val globalOffset: Int,
    val env: MacroEnv,
    val registry: MacroRegistry,
    private val resolveFn: (text: String, offsetDelta: Int) -> String,
    private val trimContentFn: (content: String, trimIndent: Boolean) -> String,
) {
    fun resolve(text: String, offsetDelta: Int = 0): String = resolveFn(text, offsetDelta)

    fun trimContent(content: String, trimIndent: Boolean = true): String = trimContentFn(content, trimIndent)
}

/**
 * Extensible macro registry supporting categories, aliases, arity/type validation,
 * delayed argument resolution (`delayArgResolution`), and safe instance cloning for extensions.
 */
class MacroRegistry {
    private val macros: LinkedHashMap<String, MacroDefinition> = linkedMapOf()

    fun registerMacro(
        name: String,
        aliases: List<MacroAliasDef> = emptyList(),
        category: MacroCategory = MacroCategory.UNCATEGORIZED,
        unnamedArgs: List<MacroArgDef> = emptyList(),
        list: MacroListSpec? = null,
        strictArgs: Boolean = true,
        description: String = "",
        returns: String? = null,
        returnTypes: Set<MacroValueType> = setOf(MacroValueType.STRING),
        delayArgResolution: Boolean = false,
        handler: MacroHandler,
    ): MacroDefinition {
        val trimmedName = name.trim()
        require(isIdentifierValid(trimmedName)) {
            "Macro name \"$trimmedName\" is invalid. Must start with a letter, followed by word characters or hyphens (or be \"//\")."
        }

        // Validate optional args form a contiguous suffix
        var seenOptional = false
        for ((index, argDef) in unnamedArgs.withIndex()) {
            require(argDef.name.isNotBlank()) { "Macro \"$trimmedName\" unnamedArgs[$index].name must be non-blank." }
            if (seenOptional && !argDef.optional) {
                throw IllegalArgumentException("Macro \"$trimmedName\" unnamedArgs[$index] is required after an optional argument.")
            }
            if (argDef.optional) seenOptional = true
        }

        if (list != null) {
            require(list.min >= 0) { "Macro \"$trimmedName\" list.min must be >= 0." }
            require(list.max == null || list.max >= list.min) { "Macro \"$trimmedName\" list.max must be >= list.min." }
        }

        val normalizedAliases = aliases.map { aliasDef ->
            val aliasName = aliasDef.alias.trim()
            require(isIdentifierValid(aliasName)) { "Alias \"$aliasName\" for macro \"$trimmedName\" is invalid." }
            require(!aliasName.equals(trimmedName, ignoreCase = true)) {
                "Alias \"$aliasName\" cannot be the same as primary macro \"$trimmedName\"."
            }
            MacroAliasDef(aliasName, aliasDef.visible)
        }

        val definition = MacroDefinition(
            name = trimmedName,
            aliases = normalizedAliases,
            category = category,
            unnamedArgDefs = unnamedArgs,
            list = list,
            strictArgs = strictArgs,
            description = description,
            returns = returns,
            returnTypes = returnTypes.ifEmpty { setOf(MacroValueType.STRING) },
            delayArgResolution = delayArgResolution,
            handler = handler,
        )

        macros[trimmedName.lowercase()] = definition
        for (aliasDef in normalizedAliases) {
            macros[aliasDef.alias.lowercase()] = definition.copy(
                name = aliasDef.alias,
                aliasOf = trimmedName,
                aliasVisible = aliasDef.visible,
            )
        }
        return definition
    }

    fun registerMacroAlias(targetMacroName: String, aliasName: String, visible: Boolean = true): Boolean {
        val targetKey = targetMacroName.trim()
        val alias = aliasName.trim()
        if (!isIdentifierValid(alias)) return false
        if (alias.equals(targetKey, ignoreCase = true)) return false
        val primary = getPrimaryMacro(targetKey) ?: return false
        macros[alias.lowercase()] = primary.copy(
            name = alias,
            aliasOf = primary.name,
            aliasVisible = visible,
        )
        return true
    }

    fun unregisterMacro(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        return macros.remove(trimmed.lowercase()) != null
    }

    fun hasMacro(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        return macros.containsKey(trimmed.lowercase())
    }

    fun getMacro(name: String): MacroDefinition? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        return macros[trimmed.lowercase()]
    }

    fun getPrimaryMacro(name: String): MacroDefinition? {
        val def = getMacro(name) ?: return null
        return def.aliasOf?.let(::getMacro) ?: def
    }

    fun getAllMacros(excludeAliases: Boolean = false, excludeHiddenAliases: Boolean = false): List<MacroDefinition> {
        val all = macros.values.toList()
        return when {
            excludeAliases -> all.filter { it.aliasOf == null }
            excludeHiddenAliases -> all.filter { it.aliasOf == null || it.aliasVisible != false }
            else -> all
        }
    }

    fun copy(): MacroRegistry {
        val clone = MacroRegistry()
        clone.macros.putAll(this.macros)
        return clone
    }

    internal fun executeMacro(
        name: String,
        args: List<String>,
        flags: MacroFlags,
        isScoped: Boolean,
        rawInner: String,
        rawWithBraces: String,
        rawArgs: List<String>,
        range: IntRange,
        globalOffset: Int,
        env: MacroEnv,
        defOverride: MacroDefinition? = null,
        resolveFn: (text: String, offsetDelta: Int) -> String,
        trimContentFn: (content: String, trimIndent: Boolean) -> String,
    ): String {
        val def = defOverride ?: getMacro(name)
            ?: throw MacroRuntimeException("Macro \"$name\" is not registered.")

        if (!isArgsValid(def, args)) {
            if (def.strictArgs) {
                throw MacroRuntimeException("Macro \"${def.name}\" called with ${args.size} unnamed arguments.")
            }
        }

        val unnamedCount = minOf(args.size, def.maxArgs)
        val unnamedValues = args.subList(0, unnamedCount)
        val listValues = if (def.list == null) null else if (args.size > def.maxArgs) args.subList(def.maxArgs, args.size) else emptyList()

        validateArgTypes(def, unnamedValues)

        val executionContext = MacroExecutionContext(
            name = def.name,
            args = args,
            unnamedArgs = unnamedValues,
            list = listValues,
            flags = flags,
            isScoped = isScoped,
            raw = rawInner,
            rawOriginal = rawWithBraces,
            rawArgs = rawArgs,
            range = range,
            globalOffset = globalOffset,
            env = env,
            registry = this,
            resolveFn = resolveFn,
            trimContentFn = trimContentFn,
        )

        return def.handler(executionContext)
    }

    private fun isArgsValid(def: MacroDefinition, args: List<String>): Boolean {
        val listSpec = def.list ?: return args.size in def.minArgs..def.maxArgs
        val minRequired = def.minArgs + listSpec.min
        if (args.size < minRequired) return false
        val listCount = (args.size - def.maxArgs).coerceAtLeast(0)
        if (listSpec.max != null && listCount > listSpec.max) return false
        return true
    }

    private fun validateArgTypes(def: MacroDefinition, unnamedArgs: List<String>) {
        if (def.unnamedArgDefs.isEmpty()) return
        val count = minOf(def.unnamedArgDefs.size, unnamedArgs.size)
        for (i in 0 until count) {
            val argDef = def.unnamedArgDefs[i]
            val value = unnamedArgs[i]
            val matches = argDef.types.any { isValueOfType(value, it) }
            if (!matches && def.strictArgs) {
                throw MacroRuntimeException(
                    "Macro \"${def.name}\" argument \"${argDef.name}\" expected type ${argDef.types} but got \"$value\".",
                )
            }
        }
    }

    companion object {
        private val INTEGER_REGEX = Regex("""^-?\d+$""")

        fun createDefault(): MacroRegistry = MacroRegistry().also(MacroDefinitions::registerAllBuiltins)

        fun isIdentifierValid(name: String, allowComment: Boolean = true): Boolean {
            if (name.isBlank()) return false
            if (allowComment && name == "//") return true
            return MacroLexer.MACRO_IDENTIFIER_REGEX.matches(name)
        }

        fun isTrueBoolean(value: String?): Boolean {
            val normalized = value?.trim()?.lowercase() ?: return false
            return normalized == "on" || normalized == "true" || normalized == "1"
        }

        fun isFalseBoolean(value: String?): Boolean {
            val normalized = value?.trim()?.lowercase() ?: return false
            return normalized == "off" || normalized == "false" || normalized == "0"
        }

        fun isValueOfType(value: String, type: MacroValueType): Boolean {
            val trimmed = value.trim()
            return when (type) {
                MacroValueType.STRING -> true
                MacroValueType.INTEGER -> INTEGER_REGEX.matches(trimmed)
                MacroValueType.NUMBER -> trimmed.isNotEmpty() && trimmed.toDoubleOrNull()?.isFinite() == true
                MacroValueType.BOOLEAN -> isTrueBoolean(trimmed) || isFalseBoolean(trimmed)
            }
        }
    }
}
