package com.stmini.core.engine.regex

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.*

/** SillyTavern regex script placement values. */
enum class RegexPlacement(val value: Int) { USER_INPUT(1), AI_OUTPUT(2), SLASH_COMMAND(3), WORLD_INFO(5), REASONING(6) }
enum class RegexSubstitution(val value: Int) { NONE(0), RAW(1), ESCAPED(2) }

/** SillyTavern regex script source layers; merge order is GLOBAL -> PRESET -> SCOPED_CHARACTER. */
enum class RegexScriptScope(val value: Int) { GLOBAL(0), PRESET(2), SCOPED_CHARACTER(1) }

data class RegexScript(
    val scriptName: String = "", val findRegex: String, val replaceString: String = "",
    val trimStrings: List<String> = emptyList(), val placement: Set<Int> = emptySet(),
    val disabled: Boolean = false, val markdownOnly: Boolean = false, val promptOnly: Boolean = false,
    val runOnEdit: Boolean = false, val substituteRegex: Int = 0, val minDepth: Int? = null, val maxDepth: Int? = null,
    val scope: RegexScriptScope = RegexScriptScope.GLOBAL,
)
data class RegexApplyOptions(val placement: RegexPlacement, val isMarkdown: Boolean = false, val isPrompt: Boolean = false, val isEdit: Boolean = false, val depth: Int? = null)

/** Per-scope enable switches for the SillyTavern three-layer regex order (Global -> Preset -> Character). */
data class ScopedRegexSwitches(
    val enableGlobal: Boolean = true,
    val enablePreset: Boolean = true,
    val enableCharacter: Boolean = true,
)

/** Reads global settings arrays, card extensions.regex_scripts and preset extensions.regex_scripts. */
object RegexScriptParser {
    fun parseGlobal(document: RawJsonDocument): List<RegexScript> =
        parseArray((document.root as? JsonObject)?.get("regex") ?: (document.root as? JsonObject)?.get("regex_scripts"), RegexScriptScope.GLOBAL)

    fun parseCard(document: RawJsonDocument): List<RegexScript> {
        val root = document.root as? JsonObject ?: return emptyList()
        val ext = root["data"]?.jsonObjectOrNull()?.get("extensions")?.jsonObjectOrNull()
            ?: root["extensions"]?.jsonObjectOrNull() ?: return emptyList()
        return parseArray(ext["regex_scripts"], RegexScriptScope.SCOPED_CHARACTER)
    }

    /**
     * Parses preset-embedded regex scripts from SillyTavern/OpenAI preset JSON
     * (`extensions.regex_scripts`, plus legacy `data.extensions.regex_scripts` and top-level fallbacks).
     */
    fun parsePreset(document: RawJsonDocument): List<RegexScript> {
        val root = document.root as? JsonObject ?: return emptyList()
        val dataExt = root["data"]?.jsonObjectOrNull()?.get("extensions")?.jsonObjectOrNull()
        val ext = root["extensions"]?.jsonObjectOrNull() ?: dataExt
        val scripts = ext?.get("regex_scripts")
            ?: root["regex_scripts"]
            ?: root["regex"]
        return parseArray(scripts, RegexScriptScope.PRESET)
    }

    fun parseArray(value: JsonElement?): List<RegexScript> = parseArray(value, RegexScriptScope.GLOBAL)

    fun parseArray(value: JsonElement?, scope: RegexScriptScope): List<RegexScript> = value?.jsonArrayOrNull()?.mapNotNull { element ->
        val obj = element.jsonObjectOrNull() ?: return@mapNotNull null
        val find = obj.string("findRegex") ?: return@mapNotNull null
        val placements = obj["placement"]?.let { p ->
            when (p) { is JsonArray -> p.mapNotNull { it.intOrNull() }.toSet(); else -> p.intOrNull()?.let(::setOf) ?: emptySet() }
        } ?: emptySet()
        RegexScript(
            scriptName = obj.string("scriptName") ?: "", findRegex = find, replaceString = obj.string("replaceString") ?: "",
            trimStrings = obj["trimStrings"]?.jsonArrayOrNull()?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
            placement = placements, disabled = obj.bool("disabled"), markdownOnly = obj.bool("markdownOnly"),
            promptOnly = obj.bool("promptOnly"), runOnEdit = obj.bool("runOnEdit"), substituteRegex = obj.int("substituteRegex"),
            minDepth = obj["minDepth"]?.intOrNull(), maxDepth = obj["maxDepth"]?.intOrNull(), scope = scope,
        )
    } ?: emptyList()

    private fun JsonElement?.jsonObjectOrNull() = this as? JsonObject
    private fun JsonElement?.jsonArrayOrNull() = this as? JsonArray
    private fun JsonElement?.intOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0
    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.let { it.booleanOrNull ?: (it.content == "1") } ?: false
}

/** Compiles and applies a JavaScript-style /pattern/flags expression with JVM-compatible translation. */
object RegexEngine {
    /** Convenience bridge to [RegexScriptParser.parsePreset] for preset-scoped regex scripts. */
    fun parsePreset(document: RawJsonDocument): List<RegexScript> = RegexScriptParser.parsePreset(document)

    fun compile(source: String): Regex? = runCatching {
        val parsed = parseLiteral(source) ?: ParsedRegex(source, "")
        val pattern = translateJsPattern(parsed.pattern)
        val options = buildSet {
            if ('i' in parsed.flags) add(RegexOption.IGNORE_CASE)
            if ('m' in parsed.flags) add(RegexOption.MULTILINE)
            if ('s' in parsed.flags) add(RegexOption.DOT_MATCHES_ALL)
        }
        Regex(pattern, options)
    }.getOrNull()

    fun run(script: RegexScript, input: String, macroSubstitution: (String) -> String = { it }, characterOverride: String? = null): String {
        if (script.disabled || script.findRegex.isEmpty() || input.isEmpty()) return input
        val regexSource = when (script.substituteRegex) {
            RegexSubstitution.NONE.value -> script.findRegex
            RegexSubstitution.RAW.value -> macroSubstitution(script.findRegex)
            RegexSubstitution.ESCAPED.value -> substituteEscapedMacros(script.findRegex, macroSubstitution)
            else -> script.findRegex
        }
        val parsed = parseLiteral(regexSource) ?: ParsedRegex(regexSource, "")
        val regex = compile(regexSource) ?: return input
        val global = 'g' in parsed.flags
        var replacements = 0
        return regex.replace(input) { match ->
            if (!global && replacements++ > 0) return@replace match.value
            replacements++
            val replacement = MATCH_REPLACEMENT_REGEX.replace(script.replaceString) { token ->
                if (token.value.equals("{{match}}", ignoreCase = true)) filtered(match.value, script.trimStrings, characterOverride)
                else {
                    val index = token.groupValues[1].toIntOrNull()
                    val value = if (index != null) match.groups.getOrNullSafe(index)?.value
                    else token.groupValues.getOrNull(2)?.takeIf(String::isNotEmpty)?.let { name -> namedGroup(regexSource, match, name) }
                    value?.let { filtered(it, script.trimStrings, characterOverride) } ?: ""
                }
            }
            macroSubstitution(replacement)
        }
    }

    fun apply(scripts: List<RegexScript>, input: String, options: RegexApplyOptions, macroSubstitution: (String) -> String = { it }): String {
        var result = input
        for (script in scripts) {
            val modeMatches = (script.markdownOnly && options.isMarkdown) || (script.promptOnly && options.isPrompt) ||
                (!script.markdownOnly && !script.promptOnly && !options.isMarkdown && !options.isPrompt)
            if (!modeMatches || (options.isEdit && !script.runOnEdit)) continue
            val depth = options.depth
            if (depth != null && ((script.minDepth != null && script.minDepth >= -1 && depth < script.minDepth) ||
                    (script.maxDepth != null && script.maxDepth >= 0 && depth > script.maxDepth))) continue
            if (options.placement.value in script.placement) result = run(script, result, macroSubstitution)
        }
        return result
    }

    /**
     * Merges scoped scripts in SillyTavern execution order: Global -> Preset -> Character Scoped.
     * Preset and character layers can be toggled independently without affecting legacy single-list apply.
     */
    fun collectScopedScripts(
        globalScripts: List<RegexScript>,
        presetScripts: List<RegexScript>,
        characterScripts: List<RegexScript>,
        switches: ScopedRegexSwitches = ScopedRegexSwitches(),
    ): List<RegexScript> = buildList {
        if (switches.enableGlobal) addAll(globalScripts)
        if (switches.enablePreset) addAll(presetScripts)
        if (switches.enableCharacter) addAll(characterScripts)
    }

    fun collectScopedScripts(
        globalScripts: List<RegexScript>,
        presetDocument: RawJsonDocument?,
        characterScripts: List<RegexScript>,
        switches: ScopedRegexSwitches = ScopedRegexSwitches(),
    ): List<RegexScript> = collectScopedScripts(
        globalScripts,
        presetDocument?.let { RegexScriptParser.parsePreset(it) }.orEmpty(),
        characterScripts,
        switches,
    )

    fun applyScoped(
        globalScripts: List<RegexScript>,
        presetScripts: List<RegexScript>,
        characterScripts: List<RegexScript>,
        input: String,
        options: RegexApplyOptions,
        switches: ScopedRegexSwitches = ScopedRegexSwitches(),
        macroSubstitution: (String) -> String = { it },
    ): String = apply(
        collectScopedScripts(globalScripts, presetScripts, characterScripts, switches),
        input,
        options,
        macroSubstitution,
    )

    fun applyScoped(
        globalScripts: List<RegexScript>,
        presetDocument: RawJsonDocument?,
        characterScripts: List<RegexScript>,
        input: String,
        options: RegexApplyOptions,
        switches: ScopedRegexSwitches = ScopedRegexSwitches(),
        macroSubstitution: (String) -> String = { it },
    ): String = applyScoped(
        globalScripts,
        presetDocument?.let { RegexScriptParser.parsePreset(it) }.orEmpty(),
        characterScripts,
        input,
        options,
        switches,
        macroSubstitution,
    )

    private fun substituteEscapedMacros(source: String, macroSubstitution: (String) -> String): String =
        MACRO_TOKEN_REGEX
            .replace(source) { match -> sanitizeRegexMacro(macroSubstitution(match.value)) }

    private fun sanitizeRegexMacro(value: String): String = REGEX_SPECIAL_CHARS
        .replace(value) { match ->
            when (match.value) {
                "\\n" -> "\\n"
                "\\r" -> "\\r"
                "\\t" -> "\\t"
                "\u000B" -> "\\v"
                "\u000C" -> "\\f"
                "\u0000" -> "\\0"
                else -> "\\${match.value}"
            }
        }

    private data class ParsedRegex(val pattern: String, val flags: String)
    private fun parseLiteral(text: String): ParsedRegex? {
        if (!text.startsWith('/')) return null
        var escaped = false; var inClass = false
        for (i in text.lastIndex downTo 1) {
            val ch = text[i]
            if (ch == '/' && !escaped && !inClass) {
                val flags = text.substring(i + 1)
                if (flags.any { it !in "gimsuyd" } || flags.toSet().size != flags.length) return null
                return ParsedRegex(text.substring(1, i), flags)
            }
            if (ch == ']' && !escaped) inClass = true
            if (ch == '[' && !escaped) inClass = false
            escaped = ch == '\\' && !escaped
        }
        return null
    }
    private fun translateJsPattern(p: String): String = JsRegexTranslator.toAndroidIcuPattern(p)
    private fun namedGroup(source: String, match: MatchResult, name: String): String? {
        val names = NAMED_GROUP_REGEX.findAll(source).map { it.groupValues[1] }.toList()
        return names.indexOf(name).takeIf { it >= 0 }?.let { index -> match.groups.getOrNullSafe(index + 1)?.value }
    }
    private fun MatchGroupCollection.getOrNullSafe(index: Int): MatchGroup? = if (index in 0 until size) this[index] else null
    private fun filtered(value: String, trims: List<String>, characterOverride: String?): String = trims.fold(value) { text, trim ->
        val actual = if (characterOverride != null) trim.replace("{{char}}", characterOverride) else trim
        text.replace(actual, "")
    }

    private val MATCH_REPLACEMENT_REGEX = Regex("""(?i)\{\{match\}\}|\$(\d+)|\$<([^>]+)>""")
    private val MACRO_TOKEN_REGEX = Regex("\\{\\{.*?\\}\\}")
    private val REGEX_SPECIAL_CHARS = Regex("[\\n\\r\\t\\u000B\\u000C\\u0000.^$*+?{}\\[\\]\\\\/|()]")
    private val NAMED_GROUP_REGEX = Regex("\\(\\?<([A-Za-z_$][A-Za-z0-9_$]*)>")
}
