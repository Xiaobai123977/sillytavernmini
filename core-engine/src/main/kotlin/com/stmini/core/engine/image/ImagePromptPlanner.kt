package com.stmini.core.engine.image
import com.stmini.core.model.CharAppearanceEntry
import kotlinx.serialization.json.*
/** Protocol parsing and prompt-template utilities for the native image planner. */
class ImagePromptPlanner {
    data class PlannedImage(val tag:String,val nl:String="",val negative:String="",val characters:List<Pair<String,String>> = emptyList(),val size:String?=null,val comicLayout:com.stmini.core.model.ComicLayout?=null)
    data class AppearanceChange(val name:String,val fields:Map<String,String>,val isNew:Boolean=false)
    data class Plan(val images:List<PlannedImage>,val comic:JsonElement?=null,val changes:List<AppearanceChange> = emptyList())
    fun buildLibraryText(global:List<CharAppearanceEntry>,chat:List<CharAppearanceEntry>):String {
        val merged=LinkedHashMap<String,CharAppearanceEntry>()
        global.forEach { merged[it.name.lowercase()]=it.copy(locked=true) }
        chat.forEach { if (!merged[it.name.lowercase()]?.locked.orFalse()) merged[it.name.lowercase()]=it }
        return merged.values.joinToString("\n") { e ->
            val fields=listOf(e.fandom,e.sex,e.hair,e.eyes,e.skin,e.body,e.extra,e.outfit).filter(String::isNotBlank).joinToString(", ")
            "${e.name}: ${if(e.locked) "[locked] " else ""}${if(e.raw.isNotBlank()) e.raw else fields}${if(e.nl.isNotBlank()) " | ${e.nl}" else ""}".trim()
        }
    }
    private fun Boolean?.orFalse()=this==true
    fun renderTemplate(template:String,nlEnabled:Boolean):String {
        return NL_SECTION_REGEX.replace(template) { match ->
            val enabled=match.groupValues[1]=="#"
            if(enabled==nlEnabled) match.groupValues[2] else ""
        }.replace("{{nl}}",if(nlEnabled) "natural language" else "")
    }
    fun parse(raw:String):Plan? {
        val clean=raw.replace(THINK_BLOCK_REGEX,"").trim()
        val candidates=FENCE_JSON_REGEX.findAll(clean).map{it.groupValues[1].trim()} + sequenceOf(clean)
        for(candidate in candidates) try {
            val root=Json.parseToJsonElement(candidate).jsonObject
            val images=root["images"]?.jsonArray.orEmpty().mapNotNull { el -> runCatching {
                val o=el.jsonObject
                val tag=o["tag"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                val chars=o["characters"]?.jsonArray.orEmpty().mapNotNull { c -> runCatching { val co=c.jsonObject; (co["name"]?.jsonPrimitive?.contentOrNull ?: co["character"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null) to (co["tag"]?.jsonPrimitive?.contentOrNull ?: "") }.getOrNull() }
                val itemComic = o["comic"]?.let(BaiBaiImageParityHelpers::parseComicLayout) ?: o["panels"]?.let { BaiBaiImageParityHelpers.parseComicLayout(buildJsonObject { put("summary", tag); put("items", it) }) }
                PlannedImage(tag,o["nl"]?.jsonPrimitive?.contentOrNull.orEmpty(),o["negative"]?.jsonPrimitive?.contentOrNull.orEmpty(),chars,o["size"]?.jsonPrimitive?.contentOrNull,itemComic)
            }.getOrNull() }
            val changes=root["changes"]?.jsonArray.orEmpty().mapNotNull { el -> runCatching { val o=el.jsonObject; val name=o["name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null; val f=o["fields"]?.jsonObject ?: o["appearance"]?.jsonObject ?: buildJsonObject { }; AppearanceChange(name,f.mapNotNull { (k,v)->v.jsonPrimitive.contentOrNull?.let{k to it} }.toMap(),o["new"]?.jsonPrimitive?.booleanOrNull==true) }.getOrNull() }
            val rawComic = (root["comic"] ?: root["mossLayout"] ?: root["moss"]) ?: (root["layout"] as? JsonObject)?.takeIf { it.containsKey("panels") || it.containsKey("rows") }?.let { obj -> buildJsonObject { put("summary", obj["summary"]?.jsonPrimitive?.contentOrNull ?: ""); obj["rows"]?.let { put("rows", it) }; obj["cols"]?.let { put("cols", it) }; put("items", obj["panels"] ?: JsonArray(emptyList())) } }
            val perImageComic = images.firstNotNullOfOrNull { it.comicLayout?.let(::comicToJson) }
            val comicEl = rawComic?.let(BaiBaiImageParityHelpers::parseComicLayout)?.let(::comicToJson) ?: perImageComic ?: rawComic
            return Plan(images,comicEl,changes)
        } catch (_:Exception) { }
        return null
    }
    fun replaceCharacterFallback(text:String,names:Map<String,String>):String = names.entries.fold(text){s,(name,tags)->s.replace("@$name",tags)}
    fun buildMemoryContextBlock(memorySummary: String?): String {
        val clean = memorySummary?.trim().orEmpty()
        if (clean.isEmpty()) return ""
        val concise = clean.take(MAX_MEMORY_CHARS)
        return buildString {
            appendLine("Memory & continuity context (keep clothing, injuries and scene state consistent):")
            appendLine(concise)
        }
    }
    fun buildFocusedExcerptSection(fullMessageText: String, selectedExcerpt: String, extraHint: String = ""): String = buildString {
        val cleanExcerpt = selectedExcerpt.trim()
        val full = fullMessageText
        val focusStart = if (cleanExcerpt.isNotEmpty()) full.indexOf(cleanExcerpt).coerceAtLeast(0) else 0
        val focusEnd = if (cleanExcerpt.isNotEmpty() && full.indexOf(cleanExcerpt) >= 0) (focusStart + cleanExcerpt.length) else minOf(full.length, MAX_CONTEXT_SIDE)
        val beforeStart = (focusStart - MAX_CONTEXT_SIDE).coerceAtLeast(0)
        val afterEnd = minOf(full.length, focusEnd + MAX_CONTEXT_SIDE)
        if (beforeStart > 0 || afterEnd < full.length || full.length > cleanExcerpt.length) {
            appendLine("Surrounding scene context (for continuity only; do NOT illustrate events outside the focused excerpt):")
            if (beforeStart < focusStart) appendLine("[Before] " + full.substring(beforeStart, focusStart))
            if (afterEnd > focusEnd) appendLine("[After] " + full.substring(focusEnd, afterEnd))
            appendLine()
        }
        appendLine("Focused illustration excerpt (illustrate THIS excerpt only):")
        appendLine(cleanExcerpt.ifBlank { full.take(MAX_FOCUS_CHARS) })
        if (extraHint.isNotBlank()) {
            appendLine()
            appendLine("Style / composition note from user: " + extraHint.trim().take(500))
        }
    }
    fun buildFocusedExcerptUserPrompt(
        fullMessageText: String,
        selectedExcerpt: String,
        extraHint: String = "",
        libraryText: String = "",
        memoryBlock: String = "",
    ): String = buildString {
        if (libraryText.isNotBlank()) { appendLine("Character appearance library:"); appendLine(libraryText); appendLine() }
        if (memoryBlock.isNotBlank()) { appendLine(memoryBlock.trim()); appendLine() }
        append(buildFocusedExcerptSection(fullMessageText, selectedExcerpt, extraHint))
    }
    private fun comicToJson(layout: com.stmini.core.model.ComicLayout): JsonObject = buildJsonObject {
        put("summary", layout.summary)
        put("rows", layout.rows)
        put("cols", layout.cols)
        put("items", JsonArray(layout.items.map { item -> buildJsonObject {
            put("label", item.label); put("caption", item.caption)
            put("bbox", JsonArray(item.bbox.map { JsonPrimitive(it) }))
            put("prompt", item.prompt); put("text", item.text); put("name", item.name); put("weight", item.weight)
        } }))
    }
    private companion object {
        const val MAX_MEMORY_CHARS = 1800
        const val MAX_CONTEXT_SIDE = 900
        const val MAX_FOCUS_CHARS = 3000
        val NL_SECTION_REGEX = Regex("\\{\\{([#^])nl\\}\\}([\\s\\S]*?)\\{\\{/nl\\}\\}")
        val THINK_BLOCK_REGEX = Regex("(?s)<think>.*?</think>")
        val FENCE_JSON_REGEX = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    }
}
