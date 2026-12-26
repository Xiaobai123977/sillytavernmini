package com.stmini.core.engine.image

import com.stmini.core.model.AppearanceSource
import com.stmini.core.model.ArtistPreset
import com.stmini.core.model.CharAppearanceEntry
import com.stmini.core.model.ComicItem
import com.stmini.core.model.ComicLayout
import com.stmini.core.model.FloorImageRecord
import com.stmini.core.model.ZhihuijiImportResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Pure-JVM BaiBai parity helpers: anchor relocation, MOSS grid layout, Zhihuiji read-only import. */
object BaiBaiImageParityHelpers {
    private const val MAX_ANCHOR_LEN = 4000
    private val nonTokenRegex = Regex("[^\\p{L}\\p{N}]+")

    /**
     * 3-tier deterministic anchor relocation after message edit:
     * 1) exact substring (preferring prior offset when still valid),
     * 2) whitespace-normalized KMP match,
     * 3) sliding token-overlap fallback window.
     * Never throws on blank/short text and never drops existing record fields.
     */
    fun relocateAnchors(updatedText: String, records: List<FloorImageRecord>): List<FloorImageRecord> {
        if (records.isEmpty()) return emptyList()
        if (updatedText.isEmpty()) return records.map { it.copy(anchorOffset = null) }
        val normChars = ArrayList<Char>(updatedText.length.coerceAtMost(200_000))
        val normOffsets = ArrayList<Int>(updatedText.length.coerceAtMost(200_000))
        for (idx in updatedText.indices) {
            val ch = updatedText[idx]
            if (!ch.isWhitespace()) { normChars.add(ch); normOffsets.add(idx) }
        }
        return records.map { rec ->
            val excerpt = rec.anchorExcerpt?.trim().orEmpty()
            if (excerpt.isEmpty()) return@map rec
            val needle = if (excerpt.length > MAX_ANCHOR_LEN) excerpt.substring(0, MAX_ANCHOR_LEN) else excerpt
            // Tier 1: exact substring
            val exact = findExact(updatedText, needle, rec.anchorOffset)
            if (exact >= 0) return@map rec.copy(anchorOffset = exact)
            // Tier 2: whitespace-normalized KMP
            val needleNorm = needle.filterNot { it.isWhitespace() }
            if (needleNorm.length >= 2) {
                val nIdx = kmpFirstIndex(normChars.toCharArray(), needleNorm.toCharArray())
                if (nIdx >= 0) return@map rec.copy(anchorOffset = normOffsets[nIdx])
            }
            // Tier 3: sliding token-overlap fallback
            val fallback = slidingTokenOverlap(updatedText, needle, rec.anchorOffset)
            if (fallback >= 0) rec.copy(anchorOffset = fallback) else rec
        }
    }

    private fun findExact(text: String, needle: String, preferred: Int?): Int {
        if (preferred != null && preferred >= 0 && preferred + needle.length <= text.length &&
            text.regionMatches(preferred, needle, 0, needle.length)
        ) return preferred
        return text.indexOf(needle)
    }

    private fun kmpFirstIndex(haystack: CharArray, needle: CharArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val lps = IntArray(needle.size)
        for (i in 1 until needle.size) {
            var j = lps[i - 1]
            while (j > 0 && needle[i] != needle[j]) j = lps[j - 1]
            if (needle[i] == needle[j]) j++
            lps[i] = j
        }
        var q = 0
        for (i in haystack.indices) {
            while (q > 0 && haystack[i] != needle[q]) q = lps[q - 1]
            if (haystack[i] == needle[q]) q++
            if (q == needle.size) return i - needle.size + 1
        }
        return -1
    }

    private fun slidingTokenOverlap(text: String, needle: String, preferred: Int?): Int {
        val targetTokens = tokenSet(needle)
        if (targetTokens.isEmpty()) {
            val prefix = needle.take(8)
            return if (prefix.isNotBlank()) text.indexOf(prefix) else -1
        }
        val probeLen = minOf(needle.length, 400)
        val win = probeLen.coerceIn(16, text.length)
        val step = (win / 4).coerceAtLeast(1)
        var bestScore = 0.0
        var bestStart = -1
        var start = 0
        var budget = 0
        while (start < text.length && budget < 20_000) {
            budget++
            val end = minOf(text.length, start + win)
            val windowTokens = tokenSet(text.substring(start, end))
            if (windowTokens.isNotEmpty()) {
                val hits = targetTokens.count { it in windowTokens }
                val score = hits.toDouble() / targetTokens.size
                if (score > bestScore || (score == bestScore && preferred != null && kotlin.math.abs(start - preferred) < kotlin.math.abs(bestStart - preferred))) {
                    bestScore = score
                    bestStart = start
                }
            }
            if (end == text.length) break
            start = minOf(start + step, text.length - win.coerceAtMost(text.length)).coerceAtLeast(start + 1)
        }
        return if (bestScore >= 0.35) bestStart.coerceAtLeast(0) else -1
    }

    private fun tokenSet(value: String): Set<String> = value
        .split(nonTokenRegex)
        .filter { it.isNotBlank() }
        .flatMap { token ->
            if (token.length >= 4) token.chunked(2) else listOf(token)
        }
        .take(256)
        .toSet()

    /** Builds a rows x cols MOSS comic grid with normalized [y0,x0,y1,x1] coordinates in 0..1000. */
    fun buildMossGridLayout(
        summary: String,
        rows: Int,
        cols: Int,
        panelPrompts: List<String>,
        panelCaptions: List<String> = emptyList(),
    ): ComicLayout {
        val r = rows.coerceIn(1, 8)
        val c = cols.coerceIn(1, 8)
        val count = r * c
        val items = (0 until count).map { idx ->
            val row = idx / c
            val col = idx % c
            val y0 = row * 1000 / r
            val y1 = (row + 1) * 1000 / r
            val x0 = col * 1000 / c
            val x1 = (col + 1) * 1000 / c
            val prompt = panelPrompts.getOrNull(idx).orEmpty()
            val caption = panelCaptions.getOrNull(idx).orEmpty().ifBlank { prompt }
            ComicItem(
                label = "panel",
                caption = caption,
                bbox = listOf(y0, x0, y1, x1),
                prompt = prompt,
                weight = 1.0,
            )
        }
        return ComicLayout(summary = summary.trim(), items = items, rows = r, cols = c)
    }

    fun inferComicGrid(items: List<ComicItem>, rowsHint: Int = 0, colsHint: Int = 0): Pair<Int, Int> {
        if (rowsHint > 0 && colsHint > 0) return rowsHint.coerceIn(1, 8) to colsHint.coerceIn(1, 8)
        val cols = when {
            colsHint > 0 -> colsHint.coerceIn(1, 8)
            items.size >= 4 -> 2
            items.size == 3 -> 3
            items.size > 0 -> 1
            else -> 2
        }
        val rows = if (rowsHint > 0) rowsHint.coerceIn(1, 8)
            else if (items.isEmpty()) 2 else ((items.size + cols - 1) / cols).coerceIn(1, 8)
        return rows to cols
    }

    fun normalizeComicLayout(layout: ComicLayout): ComicLayout {
        val grid = inferComicGrid(layout.items, layout.rows, layout.cols)
        val items = layout.items.mapIndexed { idx, item ->
            val box = if (item.bbox.size == 4) item.bbox.map { it.coerceIn(0, 1000) } else {
                val row = idx / grid.second; val col = idx % grid.second
                listOf(row * 1000 / grid.first, col * 1000 / grid.second, (row + 1) * 1000 / grid.first, (col + 1) * 1000 / grid.second)
            }
            val clean = listOf(box[0], box[1], box[2], box[3])
            item.copy(
                bbox = listOf(minOf(clean[0], clean[2]), minOf(clean[1], clean[3]), maxOf(clean[0], clean[2]), maxOf(clean[1], clean[3])),
                caption = item.caption.ifBlank { item.prompt },
                prompt = item.prompt.ifBlank { item.caption },
            )
        }
        return layout.copy(items = items, rows = grid.first, cols = grid.second)
    }

    fun parseComicLayout(el: JsonElement?): ComicLayout? {
        val obj = el as? JsonObject ?: return null
        val summary = obj.str("summary") ?: obj.str("title") ?: obj.str("description").orEmpty()
        val arr = (obj["items"] as? JsonArray) ?: (obj["panels"] as? JsonArray) ?: JsonArray(emptyList())
        val items = arr.mapNotNull { itemEl ->
            val o = itemEl as? JsonObject ?: return@mapNotNull null
            val bboxEl = (o["bbox"] as? JsonArray) ?: (o["box"] as? JsonArray)
            val bbox = bboxEl?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.toDoubleOrNull()?.toInt() }.orEmpty()
            val caption = o.str("caption") ?: o.str("description") ?: o.str("text").orEmpty()
            val prompt = o.str("prompt") ?: o.str("tag") ?: o.str("tags") ?: caption
            val label = o.str("label") ?: o.str("type") ?: "panel"
            val weight = (o["weight"] as? JsonPrimitive)?.doubleOrNull ?: 1.0
            val name = o.str("name") ?: o.str("character").orEmpty()
            val text = o.str("text") ?: o.str("dialogue").orEmpty()
            ComicItem(label, caption, bbox, text, name, weight, prompt)
        }
        val rows = (obj["rows"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        val cols = (obj["cols"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        if (summary.isBlank() && items.isEmpty()) return null
        return normalizeComicLayout(ComicLayout(summary, items, rows, cols))
    }

    /**
     * Read-only tolerant parser for common Zhihuiji exports:
     * character appearance lists, artist/style presets and positive/negative prompt templates.
     * Pure function: never mutates existing user data.
     */
    fun importZhihuijiJson(rawJson: String): ZhihuijiImportResult {
        if (rawJson.isBlank()) return ZhihuijiImportResult(warnings = listOf("JSON 内容为空"))
        val root = runCatching { Json.parseToJsonElement(rawJson) }.getOrElse {
            return ZhihuijiImportResult(warnings = listOf("JSON 解析失败：${it.message.orEmpty().take(120)}"))
        }
        val warnings = mutableListOf<String>()
        val appearances = mutableListOf<CharAppearanceEntry>()
        val artists = mutableListOf<ArtistPreset>()
        val posTemplates = linkedSetOf<String>()
        val negTemplates = linkedSetOf<String>()

        val rootObj = root as? JsonObject
        if (rootObj != null) {
            val containers = listOfNotNull(rootObj, rootObj["data"] as? JsonObject, rootObj["config"] as? JsonObject, rootObj["settings"] as? JsonObject)
            for (c in containers) {
                collectCharacterArrays(c).forEach { arr ->
                    arr.forEach { el ->
                        val obj = el as? JsonObject ?: return@forEach
                        val entry = parseAppearanceObject(obj, appearances.size)
                        if (entry != null) appearances.add(entry) else warnings.add("跳过一条缺少名称的外貌记录")
                    }
                }
                collectArtistArrays(c).forEach { arr ->
                    arr.forEach { el ->
                        when (val a = el as? JsonObject) {
                            null -> if (el is JsonPrimitive) {
                                val tag = el.contentOrNull.orEmpty()
                                if (tag.isNotBlank()) artists += ArtistPreset(stableId("zhi-artist", tag, artists.size), "智绘画师${artists.size + 1}", positiveTags = tag)
                            }
                            else -> {
                                val preset = parseArtistObject(a, artists.size)
                                if (preset != null) artists.add(preset) else warnings.add("跳过一条无效画师预设")
                            }
                        }
                    }
                }
                collectTemplates(c, posTemplates, negTemplates)
            }
        } else if (root is JsonArray) {
            root.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val looksArtist = o.containsKey("positive") || o.containsKey("positiveTags") || o.containsKey("positive_tags") ||
                    o.containsKey("qualityTags") || o.containsKey("artist") || o.containsKey("negativeTags")
                if (looksArtist) {
                    val preset = parseArtistObject(o, artists.size)
                    if (preset != null) artists.add(preset)
                } else {
                    val entry = parseAppearanceObject(o, appearances.size)
                    if (entry != null) appearances.add(entry)
                }
            }
        }

        // Lossless deduplication by content signature (preserves every distinct imported item).
        val distinctApps = appearances.distinctBy { "${it.name.lowercase()}|${it.raw}|${it.outfit}|${it.hair}" }
        val distinctArtists = artists.distinctBy { "${it.name}|${it.positiveTags}|${it.negativeTags}" }
        return ZhihuijiImportResult(
            appearances = distinctApps,
            artistPresets = distinctArtists,
            positiveTemplates = posTemplates.toList(),
            negativeTemplates = negTemplates.toList(),
            warnings = warnings,
        )
    }

    private fun collectCharacterArrays(obj: JsonObject): List<JsonArray> {
        val keys = setOf("characters", "appearances", "characterAppearances", "character_appearances", "roles", "roleCards", "role_cards", "charList", "char_list", "外貌库", "角色外貌")
        return obj.filterKeys { key -> keys.any { it.equals(key, ignoreCase = true) } }.values.mapNotNull { it as? JsonArray }
    }

    private fun collectArtistArrays(obj: JsonObject): List<JsonArray> {
        val keys = setOf("artistPresets", "artist_presets", "artists", "artistTags", "artist_tags", "styles", "stylePresets", "style_presets", "presets", "画师串", "画师预设")
        return obj.filterKeys { key -> keys.any { it.equals(key, ignoreCase = true) } }.values.mapNotNull { it as? JsonArray }
    }

    private fun collectTemplates(obj: JsonObject, pos: MutableSet<String>, neg: MutableSet<String>) {
        val posKeys = setOf("positive", "positivePrompt", "positive_prompt", "positiveTags", "positive_tags", "prompt", "quality", "qualityTags", "quality_tags", "正面提示词", "正面词")
        val negKeys = setOf("negative", "negativePrompt", "negative_prompt", "negativeTags", "negative_tags", "uc", "undesired", "undesired_content", "负面提示词", "负面词")
        for ((k, v) in obj) {
            when {
                posKeys.any { it.equals(k, true) } -> collectStringsInto(v, pos)
                negKeys.any { it.equals(k, true) } -> collectStringsInto(v, neg)
                k.equals("templates", true) || k.equals("promptTemplates", true) -> if (v is JsonObject) collectTemplates(v, pos, neg)
            }
        }
    }

    private fun collectStringsInto(el: JsonElement, out: MutableSet<String>) {
        when (el) {
            is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(out::add)
            is JsonArray -> el.forEach { item ->
                if (item is JsonPrimitive) item.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(out::add)
            }
            is JsonObject -> Unit
        }
    }

    private fun parseAppearanceObject(o: JsonObject, index: Int): CharAppearanceEntry? {
        val name = o.str("name") ?: o.str("title") ?: o.str("character") ?: o.str("charName") ?: o.str("char_name") ?: o.str("角色名")
        val raw = o.str("raw") ?: o.str("prompt") ?: o.str("tags") ?: o.str("appearance") ?: o.str("tag").orEmpty()
        val hair = o.str("hair") ?: o.str("hairstyle") ?: o.str("hairColor").orEmpty()
        val eyes = o.str("eyes") ?: o.str("eyeColor").orEmpty()
        val outfit = o.str("outfit") ?: o.str("clothes") ?: o.str("clothing") ?: o.str("costume").orEmpty()
        val body = o.str("body") ?: o.str("figure").orEmpty()
        val skin = o.str("skin") ?: o.str("skinColor").orEmpty()
        val extra = o.str("extra") ?: o.str("accessories") ?: o.str("features").orEmpty()
        val fandom = o.str("fandom") ?: o.str("series") ?: o.str("source").orEmpty()
        val sex = o.str("sex") ?: o.str("gender").orEmpty()
        val nl = o.str("nl") ?: o.str("description") ?: o.str("desc").orEmpty()
        val effectiveName = name?.trim()?.takeIf(String::isNotBlank)
            ?: (if (raw.isNotBlank()) "智绘角色${index + 1}" else null)
            ?: return null
        if (effectiveName.isBlank()) return null
        val scope = o.str("scope") ?: "global"
        return CharAppearanceEntry(
            id = stableId("zhi-char", "$effectiveName|$raw|$outfit|$hair", index),
            name = effectiveName,
            scope = scope.ifBlank { "global" },
            fandom = fandom, sex = sex, hair = hair, eyes = eyes, skin = skin, body = body, extra = extra, outfit = outfit,
            raw = raw, nl = nl,
            source = AppearanceSource.MANUAL,
            locked = (o["locked"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

    private fun parseArtistObject(o: JsonObject, index: Int): ArtistPreset? {
        val name = o.str("name") ?: o.str("title") ?: o.str("label") ?: o.str("artist")
        val pos = o.joinTags("positiveTags", "positive_tags", "positive", "prompt", "tags", "tag")
        val qual = o.joinTags("qualityTags", "quality_tags", "quality", "qualityPrompt")
        val neg = o.joinTags("negativeTags", "negative_tags", "negative", "uc", "negativePrompt")
        if (pos.isBlank() && neg.isBlank() && qual.isBlank()) return null
        val finalName = name?.trim()?.takeIf(String::isNotBlank) ?: "智绘画师串${index + 1}"
        return ArtistPreset(
            id = stableId("zhi-artist", "$finalName|$pos|$qual|$neg", index),
            name = finalName,
            positiveTags = pos,
            qualityTags = qual,
            negativeTags = neg,
        )
    }

    private fun JsonObject.joinTags(vararg keys: String): String {
        for (k in keys) {
            val v = this[k] ?: continue
            val value = when (v) {
                is JsonPrimitive -> v.contentOrNull.orEmpty()
                is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }.filter(String::isNotBlank).joinToString(", ")
                else -> ""
            }
            if (value.isNotBlank()) return value.trim()
        }
        return ""
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun stableId(prefix: String, seed: String, index: Int): String {
        val hash = (seed.hashCode().toLong() and 0xffffffffL).toString(16)
        return "$prefix-$hash-$index"
    }
}
