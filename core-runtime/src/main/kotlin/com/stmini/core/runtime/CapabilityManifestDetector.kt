package com.stmini.core.runtime

import com.stmini.core.model.*
import kotlinx.serialization.json.*

/** Detects known extension features from card structure and executable markup from string values. */
class CapabilityManifestDetector {
    private val known = setOf("tavern_helper", "th_scripts", "LittleWhiteBox", "lwb-state3", "LittleWhiteBox_state2", "regex_scripts", "world", "varevent", "mvu")
    private val implemented = setOf("regex_scripts")

    fun detect(raw: RawJsonDocument): CapabilityManifest {
        val root = raw.root as? JsonObject
        val data = root?.get("data") as? JsonObject ?: root
        val extensions = data?.get("extensions") as? JsonObject
        val caps = linkedSetOf<String>()
        val formats = linkedMapOf<String, String>()
        extensions?.keys?.filter { it in known }?.forEach(caps::add)
        extensions?.get("th_scripts")?.let { formats["th_scripts"] = format(it) }
        val urls = linkedSetOf<String>()
        var markup = false
        fun inspect(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    element.keys.forEach { key ->
                        when {
                            key in known -> caps += key
                            key.equals("LittleWhiteBox", ignoreCase = true) -> caps += "LittleWhiteBox"
                            key.equals("world", ignoreCase = true) -> caps += "world"
                            key.equals("varevent", ignoreCase = true) -> caps += "varevent"
                        }
                    }
                    element.values.forEach(::inspect)
                }
                is JsonArray -> element.forEach(::inspect)
                is JsonPrimitive -> if (element.isString) {
                    val text = element.content
                    if (HTML_SCRIPT_TAG_REGEX.containsMatchIn(text) || VAREVENT_TAG_REGEX.containsMatchIn(text)) {
                        if (VAREVENT_TAG_REGEX.containsMatchIn(text)) caps += "varevent" else markup = true
                    }
                    if (XB_GETVAR_REGEX.containsMatchIn(text)) caps += "LittleWhiteBox"
                    if (MVU_BRACKET_TAG_REGEX.containsMatchIn(text) || MVU_UPDATE_TOKEN_REGEX.containsMatchIn(text)) caps += "mvu"
                    if (URL_REGEX.findAll(text).any { it.value.startsWith("https://", true) }) {
                        if (EXTERNAL_RESOURCE_REGEXES.any { it.containsMatchIn(text) }) caps += "external_https_resources"
                    }
                    URL_REGEX.findAll(text).forEach { urls += it.value }
                }
            }
        }
        inspect(raw.root)
        if (markup) caps += "html_script"
        if (urls.isNotEmpty()) caps += "external_urls"
        val unsupported = caps.filterNot { it in implemented }.toSet()
        val level = when {
            caps.isEmpty() -> CapabilityLevel.L0
            caps.any { it in setOf("mvu", "world", "LittleWhiteBox", "lwb-state3", "LittleWhiteBox_state2") } -> CapabilityLevel.L3
            caps.any { it in setOf("html_script", "th_scripts", "tavern_helper") } -> CapabilityLevel.L2
            else -> CapabilityLevel.L1
        }
        return CapabilityManifest.of(level, caps, unsupported, formats, urls.toList())
    }

    private fun format(element: JsonElement): String = when (element) {
        is JsonPrimitive -> if (element.isString) "string" else "scalar"
        is JsonObject -> "object"
        is JsonArray -> {
            val types = element.map { item -> when (item) {
                is JsonPrimitive -> if (item.isString) "string" else "scalar"
                is JsonObject -> "object"
                is JsonArray -> "array"
            } }.toSet()
            when { types.isEmpty() -> "array_empty"; types.size > 1 -> "array_mixed"; else -> "array_${types.single()}" }
        }
    }

    private companion object {
        val HTML_SCRIPT_TAG_REGEX = Regex("<\\s*(html|script|iframe)\\b", RegexOption.IGNORE_CASE)
        val VAREVENT_TAG_REGEX = Regex("<\\s*varevent\\b", RegexOption.IGNORE_CASE)
        val XB_GETVAR_REGEX = Regex("\\bxbgetvar(?:\\s*::|\\s*\\()", RegexOption.IGNORE_CASE)
        val MVU_BRACKET_TAG_REGEX = Regex("\\[(?:initvar|mvu_update|mvu\\b)[^\\]]*\\]", RegexOption.IGNORE_CASE)
        val MVU_UPDATE_TOKEN_REGEX = Regex("\\bmvu_update\\b", RegexOption.IGNORE_CASE)
        val URL_REGEX = Regex("https?://[^\\\"\\s<>]+", RegexOption.IGNORE_CASE)
        val EXTERNAL_RESOURCE_REGEXES = listOf(
            Regex("<\\s*link\\b(?=[^>]*\\bhref\\s*=\\s*['\"]https://)[^>]*>", options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
            Regex("<\\s*script\\b(?=[^>]*\\bsrc\\s*=\\s*['\"]https://)[^>]*>", options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
            Regex("<\\s*img\\b(?=[^>]*\\bsrc\\s*=\\s*['\"]https://)[^>]*>", options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
            Regex("@font-face\\s*\\{[^}]*url\\(\\s*['\"]?https://", options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        )
    }
}
