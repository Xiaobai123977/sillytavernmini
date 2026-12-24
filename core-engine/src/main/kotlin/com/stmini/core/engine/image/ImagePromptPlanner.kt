package com.stmini.core.engine.image

import com.stmini.core.model.CharAppearanceEntry
import kotlinx.serialization.json.*

/** Protocol parsing and prompt-template utilities for the native image planner. */
class ImagePromptPlanner {
    data class PlannedImage(val tag:String,val nl:String="",val negative:String="",val characters:List<Pair<String,String>> = emptyList(),val size:String?=null)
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
                PlannedImage(tag,o["nl"]?.jsonPrimitive?.contentOrNull.orEmpty(),o["negative"]?.jsonPrimitive?.contentOrNull.orEmpty(),chars,o["size"]?.jsonPrimitive?.contentOrNull)
            }.getOrNull() }
            val changes=root["changes"]?.jsonArray.orEmpty().mapNotNull { el -> runCatching { val o=el.jsonObject; val name=o["name"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null; val f=o["fields"]?.jsonObject ?: o["appearance"]?.jsonObject ?: buildJsonObject { }; AppearanceChange(name,f.mapNotNull { (k,v)->v.jsonPrimitive.contentOrNull?.let{k to it} }.toMap(),o["new"]?.jsonPrimitive?.booleanOrNull==true) }.getOrNull() }
            return Plan(images,root["comic"],changes)
        } catch (_:Exception) { }
        return null
    }
    fun replaceCharacterFallback(text:String,names:Map<String,String>):String = names.entries.fold(text){s,(name,tags)->s.replace("@$name",tags)}

    private companion object {
        val NL_SECTION_REGEX = Regex("\\{\\{([#^])nl\\}\\}([\\s\\S]*?)\\{\\{/nl\\}\\}")
        val THINK_BLOCK_REGEX = Regex("(?s)<think>.*?</think>")
        val FENCE_JSON_REGEX = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
    }
}
