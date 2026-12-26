package com.stmini.core.engine.worldinfo

import com.stmini.core.engine.regex.JsRegexTranslator
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Fields addressable by the worldbook global search & batch replace. */
enum class WorldInfoSearchField(val labelZh: String) {
    COMMENT("标题"),
    PRIMARY_KEYS("主关键词"),
    SECONDARY_KEYS("次关键词"),
    CONTENT("正文"),
    ;

    companion object {
        val DEFAULT_SET: Set<WorldInfoSearchField> = entries.toSet()
    }
}

data class WorldInfoSearchOptions(
    val query: String,
    val fields: Set<WorldInfoSearchField> = WorldInfoSearchField.DEFAULT_SET,
    val useRegex: Boolean = false,
    val caseSensitive: Boolean = false,
    val maxMatches: Int = DEFAULT_MAX_MATCHES,
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxMatches in 1..MAX_ALLOWED_MATCHES) { "maxMatches must be in 1..$MAX_ALLOWED_MATCHES" }
        require(maxEntries in 1..MAX_ALLOWED_ENTRIES) { "maxEntries must be in 1..$MAX_ALLOWED_ENTRIES" }
    }

    companion object {
        const val DEFAULT_MAX_MATCHES = 2000
        const val MAX_ALLOWED_MATCHES = 20000
        const val DEFAULT_MAX_ENTRIES = 500
        const val MAX_ALLOWED_ENTRIES = 5000
    }
}

data class WorldInfoFieldMatches(val field: WorldInfoSearchField, val count: Int, val preview: String)

data class WorldInfoEntryMatch(
    val storageKey: String,
    val comment: String,
    val fields: List<WorldInfoFieldMatches>,
    val matchCount: Int,
) {
    val preview: String get() = fields.firstOrNull()?.preview.orEmpty()
}

data class WorldInfoSearchResult(
    val entries: List<WorldInfoEntryMatch>,
    val totalMatches: Int,
    val truncated: Boolean,
    val targetKind: String,
) {
    val matchedEntryCount: Int get() = entries.size
}

data class WorldInfoReplaceResult(
    val document: RawJsonDocument,
    val totalReplacements: Int,
    val modifiedEntryCount: Int,
    val truncated: Boolean,
)

/** One mutable transform step over a single field of an entry. */
private class FieldStep(
    val field: WorldInfoSearchField,
    val containerKey: String,
    val name: String,
    val value: String,
    val asArray: Boolean,
    val inExtensions: Boolean,
)

private class Matcher(private val query: String, private val caseSensitive: Boolean, regex: Regex?) {
    var regex: Regex? = regex
        private set

    fun matchesIn(value: String): Int = regex?.findAll(value)?.count() ?: countLiteral(value)

    private fun countLiteral(value: String): Int {
        if (query.isEmpty()) return 0
        var index = 0
        var count = 0
        while (true) {
            val found = value.indexOf(query, index, ignoreCase = !caseSensitive)
            if (found < 0) break
            count++
            index = found + query.length
            if (count >= WorldInfoSearchOptions.MAX_ALLOWED_MATCHES) break
        }
        return count
    }

    fun firstRange(value: String): IntRange? {
        val r = regex
        if (r != null) return r.find(value)?.range
        val at = value.indexOf(query, ignoreCase = !caseSensitive)
        return if (at < 0) null else at..(at + query.length - 1)
    }

    fun replaceIn(value: String, replacement: String, limit: Int): String {
        val r = regex
        if (r != null) {
            val sb = StringBuilder()
            var cursor = 0
            var done = 0
            val it = r.findAll(value).iterator()
            while (done < limit && it.hasNext()) {
                val m = it.next()
                sb.append(value, cursor, m.range.first).append(replacement)
                cursor = m.range.last + 1
                done++
            }
            sb.append(value, cursor, value.length)
            return sb.toString()
        }
        val sb = StringBuilder()
        var index = 0
        var replaced = 0
        while (replaced < limit) {
            val found = value.indexOf(query, index, ignoreCase = !caseSensitive)
            if (found < 0) break
            sb.append(value, index, found).append(replacement)
            index = found + query.length
            replaced++
        }
        sb.append(value, index, value.length)
        return sb.toString()
    }
}

/** Pure-JVM, lossless global search & batch replace over raw Worldbook JSON. */
object WorldInfoSearchReplace {

    fun search(document: RawJsonDocument, options: WorldInfoSearchOptions): DomainResult<WorldInfoSearchResult> {
        val root = document.root as? JsonObject
            ?: return DomainResult.Err(DomainError.Validation("worldinfo_root_type", "世界书根节点不是对象"))
        val matcher = options.compile() ?: return DomainResult.Ok(WorldInfoSearchResult(emptyList(), 0, false, "对象"))
        val state = State(options, matcher)
        transformObject(root, "", state, apply = false)
        return DomainResult.Ok(WorldInfoSearchResult(state.matches, state.total, state.truncated, state.targetKind))
    }

    fun replace(
        document: RawJsonDocument,
        options: WorldInfoSearchOptions,
        replacement: String,
    ): DomainResult<WorldInfoReplaceResult> {
        val matcher = options.compile() ?: return DomainResult.Err(
            DomainError.Validation("worldinfo_invalid_regex", "正则表达式无效，请检查语法"),
        )
        val root = document.root as? JsonObject
            ?: return DomainResult.Err(DomainError.Validation("worldinfo_root_type", "世界书根节点不是对象"))
        val state = State(options, matcher, replacement)
        state.applyMode = true
        val rebuilt = transformObject(root, "", state, apply = true)
        return DomainResult.Ok(
            WorldInfoReplaceResult(RawJsonDocument.of(rebuilt), state.replacements, state.modifiedEntries, state.truncated),
        )
    }

    private class State(
        val options: WorldInfoSearchOptions,
        val matcher: Matcher,
        val replacement: String? = null,
    ) {
        val matches = mutableListOf<WorldInfoEntryMatch>()
        var total = 0
        var replacements = 0
        var modifiedEntries = 0
        var truncated = false
        var targetKind = "对象"
        var entriesSeen = 0
        var applyMode = false

        fun stepLimitReached(): Boolean = total >= options.maxMatches || entriesSeen >= options.maxEntries
    }

    /** Immutable tree rebuild: every untouched key/value is preserved identically. */
    private fun transformObject(
        obj: JsonObject,
        prefix: String,
        state: State,
        apply: Boolean,
    ): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        obj.forEach { (key, value) ->
            if (key == "entries" || key == "entry") {
                out[key] = transformEntries(value, prefix, state, apply)
            } else if ((key == "character_book" || key == "data") && value is JsonObject) {
                out[key] = transformObject(value, "$prefix$key.", state, apply)
            } else {
                out[key] = value
            }
        }
        return JsonObject(out)
    }

    private fun transformEntries(
        element: JsonElement,
        prefix: String,
        state: State,
        apply: Boolean,
    ): JsonElement {
        val asArray = element is JsonArray
        if (asArray) state.targetKind = "数组"
        val pairs: List<Pair<String, JsonObject>> = when (element) {
            is JsonObject -> element.entries.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }
            is JsonArray -> element.mapIndexedNotNull { i, v -> (v as? JsonObject)?.let { i.toString() to it } }
            else -> return element
        }
        val rebuilt = ArrayList<Pair<String, JsonObject>>(pairs.size)
        for ((storageKey, entry) in pairs) {
            if (state.entriesSeen >= state.options.maxEntries) {
                state.truncated = true
                rebuilt += storageKey to entry
                continue
            }
            state.entriesSeen++
            val result = transformEntry(entry, prefix + storageKey, state, apply)
            rebuilt += storageKey to result.entry
            if (result.fieldHits.isNotEmpty()) {
                state.matches += WorldInfoEntryMatch(
                    storageKey = prefix + storageKey,
                    comment = commentOf(entry),
                    fields = result.fieldHits,
                    matchCount = result.fieldHits.sumOf { it.count },
                )
            }
        }
        return if (asArray) JsonArray(rebuilt.map { it.second })
        else JsonObject(LinkedHashMap<String, JsonElement>().apply { rebuilt.forEach { (k, v) -> put(k, v) } })
    }

    private data class EntryTransform(val entry: JsonObject, val fieldHits: List<WorldInfoFieldMatches>)

    private fun transformEntry(entry: JsonObject, storageKey: String, state: State, apply: Boolean): EntryTransform {
        val ext = entry["extensions"] as? JsonObject
        val steps = collectSteps(entry, ext, state.options.fields)
        val hits = mutableListOf<WorldInfoFieldMatches>()
        val rootMap = LinkedHashMap<String, JsonElement>(entry)
        val extMap = ext?.let { LinkedHashMap(it) }
        var entryChanged = false
        for (step in steps) {
            if (state.replacements >= state.options.maxMatches) { state.truncated = true; break }
            val target = if (step.inExtensions) extMap ?: continue else rootMap
            val current = target[step.name] ?: continue
            val text = if (step.asArray) {
                (current as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString("\n").orEmpty()
            } else (current as? JsonPrimitive)?.contentOrNull.orEmpty()
            val budget = (state.options.maxMatches - state.replacements).coerceAtLeast(0)
            val count = minOf(state.matcher.matchesIn(text), budget)
            if (count == 0) continue
            val updatedText = if (state.applyMode) state.matcher.replaceIn(text, state.replacement ?: count.toString(), count) else text
            if (state.applyMode && updatedText != text) {
                target[step.name] = encodeField(step.asArray || current is JsonArray, updatedText)
                state.replacements++
                entryChanged = true
            }
            if (state.applyMode) {
                val hitCount = state.matcher.matchesIn(updatedText)
                hits += WorldInfoFieldMatches(step.field, hitCount, snippet(updatedText, state.matcher))
            } else {
                hits += WorldInfoFieldMatches(step.field, count, snippet(text, state.matcher))
            }
            state.total += count
        }
        if (extMap != null) rootMap["extensions"] = JsonObject(extMap)
        val rebuilt = JsonObject(rootMap)
        if (state.applyMode && entryChanged) state.modifiedEntries++
        return EntryTransform(rebuilt, hits)
    }

    private fun collectSteps(entry: JsonObject, ext: JsonObject?, fields: Set<WorldInfoSearchField>): List<FieldStep> {
        val steps = mutableListOf<FieldStep>()
        fun add(field: WorldInfoSearchField, names: List<String>, arrays: Boolean) {
            if (field !in fields) return
            for (name in names) {
                val inExt = ext?.get(name)?.takeUnless { it is JsonNull } != null
                val inRoot = entry[name]?.takeUnless { it is JsonNull } != null
                if (!inExt && !inRoot) continue
                val value = if (inExt) ext!![name] else entry[name]
                val isArray = value is JsonArray
                steps += FieldStep(field, if (inExt) "extensions" else "", name,
                    "", isArray, inExt)
                return
            }
        }
        add(WorldInfoSearchField.COMMENT, listOf("comment", "name"), false)
        add(WorldInfoSearchField.CONTENT, listOf("content", "entry"), false)
        add(WorldInfoSearchField.PRIMARY_KEYS, listOf("key", "keys"), true)
        add(WorldInfoSearchField.SECONDARY_KEYS, listOf("keysecondary", "secondary_keys", "keySecondary"), true)
        return steps
    }

    private fun encodeField(asArray: Boolean, value: String): JsonElement =
        if (asArray) JsonArray(value.split('\n').map(::JsonPrimitive)) else JsonPrimitive(value)

    private fun commentOf(entry: JsonObject): String =
        listOf("comment", "name").firstNotNullOfOrNull { (entry[it] as? JsonPrimitive)?.contentOrNull }.orEmpty()

    private fun snippet(value: String, matcher: Matcher): String {
        val range = matcher.firstRange(value) ?: return value.take(80)
        val start = (range.first - 36).coerceAtLeast(0)
        val end = (range.last + 48).coerceAtMost(value.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < value.length) "…" else ""
        return prefix + value.substring(start, end).replace('\n', ' ') + suffix
    }

    private fun WorldInfoSearchOptions.compile(): Matcher? {
        if (query.isEmpty()) return null
        val flags = if (caseSensitive) emptySet<RegexOption>() else setOf(RegexOption.IGNORE_CASE)
        val translated = JsRegexTranslator.toAndroidIcuPattern(query)
        return try {
            Matcher(query, caseSensitive, if (useRegex) Regex(translated, flags) else null)
        } catch (_: Throwable) {
            null
        }
    }
}
