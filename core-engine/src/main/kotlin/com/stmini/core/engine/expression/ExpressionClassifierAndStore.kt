package com.stmini.core.engine.expression

import com.stmini.core.model.AudioChannelKind
import com.stmini.core.model.AudioChannelState
import com.stmini.core.model.AudioPlayerState
import com.stmini.core.model.AudioRepeatMode
import com.stmini.core.model.AudioTrackItem
import com.stmini.core.model.CharacterSpriteBinding
import com.stmini.core.model.ExpressionCatalog
import com.stmini.core.model.ExpressionConfig
import com.stmini.core.model.ExpressionDisplayMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** 轻量表情分类器：显式标签 > 中英关键词计分 > 可用立绘回退，零回溯且忽略 <think> 块。 */
object ExpressionClassifier {
    private val thinkBlock = Regex("<think>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val tagBracket = Regex("""\[(?:emotion|表情)\s*[:：=]\s*([^\]\n]+)\]""", RegexOption.IGNORE_CASE)
    private val tagAngle = Regex("""<emotion>\s*([^<\n]+?)\s*</emotion\s*>""", RegexOption.IGNORE_CASE)
    private val tagMacro = Regex("""\{\{emotion::([^{}]+)\}\}""", RegexOption.IGNORE_CASE)
    private val tagParen = Regex("""\((?:emotion|表情)\s*[:：]\s*([^)\n]+)\)""", RegexOption.IGNORE_CASE)

    private val aliases: Map<String, String> = buildMap {
        val groups = mapOf(
            "neutral" to listOf("neutral", "normal", "calm", "平静", "平常", "普通", "无表情", "淡定"),
            "joy" to listOf("joy", "happy", "happiness", "smile", "smiling", "glad", "cheerful", "开心", "高兴", "微笑", "快乐", "喜悦", "愉快", "欢喜"),
            "sadness" to listOf("sadness", "sad", "sorrow", "cry", "crying", "tearful", "难过", "悲伤", "伤心", "哭", "哭泣", "低落", "委屈"),
            "anger" to listOf("anger", "angry", "mad", "furious", "irritated", "生气", "愤怒", "发怒", "恼火", "怒火", "气恼"),
            "fear" to listOf("fear", "scared", "afraid", "frightened", "terrified", "害怕", "恐惧", "惊恐", "畏惧", "惊吓"),
            "surprise" to listOf("surprise", "surprised", "shocked", "astonished", "amazed", "惊讶", "震惊", "吃惊", "诧异"),
            "love" to listOf("love", "loving", "affection", "adore", "爱", "喜欢", "心动", "爱意", "恋爱", "爱慕"),
            "embarrassment" to listOf("embarrassment", "embarrassed", "shy", "blush", "blushing", "害羞", "脸红", "尴尬", "羞涩", "腼腆"),
            "amusement" to listOf("amusement", "amused", "funny", "laugh", "laughing", "好笑", "有趣", "逗乐", "忍俊不禁", "打趣"),
            "curiosity" to listOf("curiosity", "curious", "inquisitive", "好奇", "探询"),
            "caring" to listOf("caring", "care", "tender", "gentle", "关心", "关怀", "体贴", "温柔"),
            "pride" to listOf("pride", "proud", "得意", "骄傲", "自豪"),
            "relief" to listOf("relief", "relieved", "安心", "松一口气", "放心", "宽慰"),
            "confusion" to listOf("confusion", "confused", "puzzled", "perplexed", "困惑", "疑惑", "不解", "迷茫"),
            "nervousness" to listOf("nervousness", "nervous", "anxious", "tense", "紧张", "慌张", "不安", "局促"),
            "annoyance" to listOf("annoyance", "annoyed", "annoying", "烦躁", "厌烦", "不耐烦", "不满"),
            "excitement" to listOf("excitement", "excited", "thrilled", "thrilling", "兴奋", "激动", "期待"),
            "gratitude" to listOf("gratitude", "grateful", "thankful", "thanks", "感谢", "感激", "感恩", "谢谢"),
        )
        groups.forEach { (canonical, words) ->
            words.forEach { put(it.lowercase(), canonical) }
        }
    }

    private val keywordWeights: Map<String, List<String>> = mapOf(
        "joy" to listOf("开心", "高兴", "微笑", "笑着", "笑了", "欢笑", "喜悦", "快乐", "哈哈", "笑眯眯", "happy", "smile", "smiling", "laugh", "laughing", "joyful", "cheerful", "grin"),
        "sadness" to listOf("难过", "悲伤", "伤心", "哭", "眼泪", "落泪", "哭泣", "哽咽", "沮丧", "低落", "sad", "cry", "crying", "tear", "tears", "sorrow", "sob", "weep"),
        "anger" to listOf("生气", "愤怒", "怒吼", "发火", "恼火", "咬牙", "暴怒", "怒视", "angry", "anger", "furious", "yell", "shout", "glare"),
        "fear" to listOf("害怕", "恐惧", "惊恐", "发抖", "颤抖", "退缩", "心惊", "吓坏", "afraid", "scared", "fear", "tremble", "shiver", "terrified"),
        "surprise" to listOf("惊讶", "震惊", "吃惊", "愣住", "瞪大", "不敢相信", "诧异", "surprised", "surprise", "shocked", "astonished", "gasp"),
        "love" to listOf("喜欢", "爱你", "心动", "爱意", "亲吻", "拥抱", "脸红心跳", "love", "adore", "kiss", "hug", "affection"),
        "embarrassment" to listOf("害羞", "脸红", "脸颊发烫", "不好意思", "羞涩", "耳根红", "尴尬", "shy", "blush", "blushing", "embarrassed", "flustered"),
        "amusement" to listOf("好笑", "有趣", "逗乐", "噗嗤", "忍俊不禁", "调侃", "坏笑", "funny", "amused", "amusement", "chuckle", "giggle", "tease"),
        "curiosity" to listOf("好奇", "疑问", "探询", "歪头", "询问", "为什么", "curious", "curiosity", "wonder", "inquire"),
        "caring" to listOf("关心", "关怀", "体贴", "照顾好", "轻柔", "抚慰", "心疼", "caring", "care for", "gentle", "soothe", "comfort"),
        "pride" to listOf("得意", "骄傲", "自豪", "昂首", "夸我", "proud", "pride", "smug", "boast"),
        "relief" to listOf("安心", "松一口气", "松了一口气", "放心", "宽慰", "relieved", "relief"),
        "confusion" to listOf("困惑", "疑惑", "不解", "迷茫", "费解", "摸不着头脑", "confused", "confusion", "puzzled", "bewildered"),
        "nervousness" to listOf("紧张", "慌张", "不安", "手心出汗", "局促", "手足无措", "忐忑", "nervous", "anxious", "nervously", "fidget"),
        "annoyance" to listOf("烦躁", "厌烦", "不耐烦", "烦人", "无语", "annoyed", "annoyance", "irritated"),
        "excitement" to listOf("兴奋", "激动", "期待", "跃跃欲试", "迫不及待", "太好了", "excited", "excitement", "thrilled", "eager"),
        "gratitude" to listOf("感谢", "感激", "感恩", "谢谢", "多谢", "道谢", "thank you", "thanks", "grateful", "gratitude", "thankful"),
    )

    private val standardOrder: Map<String, Int> = ExpressionCatalog.standardEmotions.withIndex().associate { it.value to it.index }

    fun normalizeEmotion(raw: String, availableEmotions: Set<String> = emptySet()): String? {
        val trimmed = raw.trim().trim('"', '\'', '`').trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        val matchedCustom = availableEmotions.firstOrNull { it.equals(trimmed, ignoreCase = true) }
        if (matchedCustom != null && matchedCustom !in ExpressionCatalog.standardEmotions) return matchedCustom
        aliases[lower]?.let { return it }
        if (lower in ExpressionCatalog.standardEmotions) return lower
        if (matchedCustom != null) return matchedCustom
        if (trimmed.length in 1..32 && !trimmed.contains(' ') && !trimmed.contains('\n') && !trimmed.contains(' ')) return trimmed
        return null
    }

    private fun stripThinkTags(text: String): String {
        val closed = thinkBlock.replace(text, " ")
        val lower = closed.lowercase()
        val lastOpen = lower.lastIndexOf("<think>")
        val lastClose = lower.lastIndexOf("</think>")
        return if (lastOpen >= 0 && lastOpen > lastClose) closed.substring(0, lastOpen) else closed
    }

    fun visibleText(replyText: String): String {
        var out = stripThinkTags(replyText)
        out = tagBracket.replace(out, " ")
        out = tagAngle.replace(out, " ")
        out = tagMacro.replace(out, " ")
        out = tagParen.replace(out, " ")
        return out
    }

    fun detectEmotion(replyText: String, availableEmotions: Set<String>, fallback: String = "neutral"): String {
        val cleanAvailable = availableEmotions.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        val availSet = cleanAvailable.toSet()
        val withoutThink = stripThinkTags(replyText)
        val candidates = listOf(tagBracket, tagAngle, tagMacro, tagParen)
            .flatMap { regex -> regex.findAll(withoutThink).toList().map { it.groupValues[1] } }
        val clean = visibleText(replyText)
        for (raw in candidates) {
            val normalized = normalizeEmotion(raw, availSet) ?: continue
            val resolved = availSet.firstOrNull { it.equals(normalized, ignoreCase = true) } ?: normalized
            if (cleanAvailable.isEmpty() || resolved in availSet) return resolved
        }

        val allowed = if (cleanAvailable.isNotEmpty()) {
            availSet
        } else {
            ExpressionCatalog.standardEmotions.toSet()
        }
        val lower = clean.lowercase()
        val scores = LinkedHashMap<String, Int>()
        for (emotion in ExpressionCatalog.standardEmotions) {
            if (emotion !in allowed) continue
            var score = 0
            for (word in keywordWeights[emotion].orEmpty()) {
                var idx = lower.indexOf(word)
                var count = 0
                while (idx >= 0 && count < 20) {
                    count++
                    idx = lower.indexOf(word, idx + word.length)
                }
                score += count
            }
            if (score > 0) scores[emotion] = score
        }
        for (custom in allowed) {
            if (custom !in standardOrder && custom.isNotBlank() && lower.contains(custom.lowercase())) {
                scores[custom] = (scores[custom] ?: 0) + 1
            }
        }
        val best = scores.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }
                .thenBy { standardOrder[it.key] ?: Int.MAX_VALUE }
                .thenBy { it.key })
            .firstOrNull()
        if (best != null) return best.key

        if (cleanAvailable.isNotEmpty()) {
            val fbNorm = normalizeEmotion(fallback, availSet)
            val fb = fbNorm?.let { n -> availSet.firstOrNull { it.equals(n, ignoreCase = true) } ?: n }
            if (fb != null && fb in availSet) return fb
            if ("neutral" in availSet) return "neutral"
            return cleanAvailable.first()
        }
        return normalizeEmotion(fallback)?.takeIf { it in ExpressionCatalog.standardEmotions } ?: "neutral"
    }
}

private val codecJson = Json { ignoreUnknownKeys = true }

private fun objOf(vararg pairs: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*pairs))
private fun s(key: String, v: String) = key to JsonPrimitive(v)
private fun n(key: String, v: Number) = key to JsonPrimitive(v)
private fun b(key: String, v: Boolean) = key to JsonPrimitive(v)
private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

object ExpressionConfigCodec {
    fun encode(config: ExpressionConfig): String {
        val sprites = LinkedHashMap<String, JsonElement>()
        config.spritesByCharacter.forEach { (charId, byEmotion) ->
            val emoMap = LinkedHashMap<String, JsonElement>()
            byEmotion.forEach { (emo, binding) ->
                emoMap[emo] = objOf(
                    s("characterId", binding.characterId),
                    s("emotion", binding.emotion),
                    s("blobKey", binding.blobKey),
                    s("fileName", binding.fileName),
                    n("updatedAtEpochMs", binding.updatedAtEpochMs),
                )
            }
            sprites[charId] = JsonObject(emoMap)
        }
        return objOf(
            n("version", 1),
            s("displayMode", config.displayMode.name),
            s("defaultEmotion", config.defaultEmotion),
            b("autoDetectFromReply", config.autoDetectFromReply),
            n("spriteHeightDp", config.spriteHeightDp),
            "spritesByCharacter" to JsonObject(sprites),
        ).toString()
    }

    fun decode(raw: String): ExpressionConfig {
        val root = runCatching { codecJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return ExpressionConfig()
        val mode = root.str("displayMode")?.let { name ->
            ExpressionDisplayMode.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        } ?: ExpressionDisplayMode.FLOATING
        val defaultEmotion = root.str("defaultEmotion")?.trim()?.takeIf { it.isNotEmpty() } ?: "neutral"
        val autoDetect = (root["autoDetectFromReply"] as? JsonPrimitive)?.booleanOrNull ?: true
        val height = ((root["spriteHeightDp"] as? JsonPrimitive)?.intOrNull ?: 220).coerceIn(80, 640)
        val sprites = LinkedHashMap<String, Map<String, CharacterSpriteBinding>>()
        val spritesObj = root["spritesByCharacter"] as? JsonObject
        if (spritesObj != null) {
            for ((charId, emoEl) in spritesObj) {
                if (charId.isBlank()) continue
                val emoObj = emoEl as? JsonObject ?: continue
                val bindings = LinkedHashMap<String, CharacterSpriteBinding>()
                for ((emo, bEl) in emoObj) {
                    val obj = bEl as? JsonObject ?: continue
                    val blobKey = obj.str("blobKey")?.takeIf { it.isNotBlank() } ?: continue
                    val emotion = obj.str("emotion")?.takeIf { it.isNotBlank() } ?: emo
                    if (emotion.isBlank()) continue
                    bindings[emotion] = CharacterSpriteBinding(
                        characterId = obj.str("characterId")?.takeIf { it.isNotBlank() } ?: charId,
                        emotion = emotion,
                        blobKey = blobKey,
                        fileName = obj.str("fileName")?.takeIf { it.isNotBlank() } ?: "$emotion.png",
                        updatedAtEpochMs = (obj["updatedAtEpochMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
                    )
                }
                if (bindings.isNotEmpty()) sprites[charId] = bindings.toMap()
            }
        }
        return ExpressionConfig(
            displayMode = mode,
            defaultEmotion = defaultEmotion,
            autoDetectFromReply = autoDetect,
            spriteHeightDp = height,
            spritesByCharacter = sprites,
        )
    }
}

object AudioTrackCodec {
    fun encode(tracks: List<AudioTrackItem>): String = JsonArray(tracks.map(::encodeItem)).toString()

    fun decode(raw: String): List<AudioTrackItem> = runCatching {
        val el = codecJson.parseToJsonElement(raw)
        val arr = when (el) {
            is JsonArray -> el
            is JsonObject -> (el["tracks"] as? JsonArray) ?: (el["playlist"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        decodeArray(arr)
    }.getOrDefault(emptyList())

    fun encodeItem(item: AudioTrackItem): JsonObject = objOf(
        s("id", item.id),
        s("title", item.title),
        s("sourceUrl", item.sourceUrl),
        "blobKey" to (item.blobKey?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull),
        s("channel", item.channel.name),
    )

    fun decodeItem(obj: JsonObject, defaultChannel: AudioChannelKind = AudioChannelKind.BGM): AudioTrackItem? {
        val url = obj.str("sourceUrl") ?: obj.str("url") ?: return null
        val channel = obj.str("channel")?.let { raw ->
            AudioChannelKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
        } ?: defaultChannel
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: "track_${url.hashCode().toUInt().toString(16)}"
        return AudioTrackItem(
            id = id,
            title = obj.str("title")?.takeIf { it.isNotBlank() } ?: titleFromUrl(url),
            sourceUrl = url,
            blobKey = obj.str("blobKey")?.takeIf { it.isNotBlank() },
            channel = channel,
        )
    }

    fun decodeArray(arr: JsonArray, defaultChannel: AudioChannelKind = AudioChannelKind.BGM): List<AudioTrackItem> =
        arr.mapNotNull { (it as? JsonObject)?.let { obj -> decodeItem(obj, defaultChannel) } }

    fun encodeChannel(state: AudioChannelState): JsonObject = objOf(
        s("channel", state.channel.name),
        n("volume", state.volume),
        b("muted", state.muted),
        s("repeatMode", state.repeatMode.name),
        n("currentIndex", state.currentIndex),
        "tracks" to JsonArray(state.playlist.map(::encodeItem)),
    )

    fun decodeChannel(obj: JsonObject?, kind: AudioChannelKind): AudioChannelState {
        if (obj == null) return AudioChannelState(kind)
        val tracksEl = obj["tracks"] as? JsonArray ?: obj["playlist"] as? JsonArray
        val tracks = tracksEl?.let { decodeArray(it, kind) } ?: emptyList()
        val repeat = obj.str("repeatMode")?.let { name -> AudioRepeatMode.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
            ?: obj.str("mode")?.let { tavernModeToRepeat(it) }
            ?: AudioRepeatMode.LOOP_LIST
        val volume = (obj["volume"] as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.65f
        val muted = (obj["muted"] as? JsonPrimitive)?.booleanOrNull ?: false
        val idx = (obj["currentIndex"] as? JsonPrimitive)?.intOrNull ?: 0
        return AudioChannelState(
            channel = kind,
            playing = false,
            muted = muted,
            volume = volume,
            repeatMode = repeat,
            currentIndex = if (tracks.isEmpty()) 0 else idx.coerceIn(0, tracks.lastIndex),
            playlist = tracks,
        )
    }

    fun encodePlayerState(state: AudioPlayerState): String = objOf(
        n("version", 1),
        "bgm" to encodeChannel(state.bgm),
        "ambient" to encodeChannel(state.ambient),
    ).toString()

    fun decodePlayerState(raw: String): AudioPlayerState {
        val obj = runCatching { codecJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return AudioPlayerState()
        return AudioPlayerState(
            bgm = decodeChannel(obj["bgm"] as? JsonObject, AudioChannelKind.BGM),
            ambient = decodeChannel(obj["ambient"] as? JsonObject, AudioChannelKind.AMBIENT),
        )
    }

    fun tavernModeToRepeat(mode: String): AudioRepeatMode = when (mode.trim().lowercase()) {
        "repeat_one", "loop_one", "single", "one", "repeat_single" -> AudioRepeatMode.LOOP_ONE
        "shuffle", "random", "loop_random" -> AudioRepeatMode.SHUFFLE
        "once", "play_once", "none", "off" -> AudioRepeatMode.ONCE
        else -> AudioRepeatMode.LOOP_LIST
    }

    fun repeatToTavernMode(mode: AudioRepeatMode): String = when (mode) {
        AudioRepeatMode.LOOP_LIST -> "repeat_all"
        AudioRepeatMode.LOOP_ONE -> "repeat_one"
        AudioRepeatMode.SHUFFLE -> "shuffle"
        AudioRepeatMode.ONCE -> "once"
    }

    fun titleFromUrl(url: String): String =
        url.substringAfterLast('/').substringBefore('?').substringBefore('#').ifBlank { url }.ifBlank { "音频" }
}
