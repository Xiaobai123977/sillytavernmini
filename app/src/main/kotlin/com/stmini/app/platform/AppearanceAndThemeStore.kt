package com.stmini.app.platform

import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 聊天正文排版风格。 */
enum class ChatDisplayStyle(val labelZh: String) {
    EDITORIAL("编辑纸感"),
    BUBBLE("气泡对话"),
    COMPACT("紧凑阅读"),
    DOCUMENT("长文纯享");

    companion object {
        fun fromNameOrNull(raw: String?): ChatDisplayStyle? =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

/**
 * 可选的主题调色板覆盖。null 字段继承默认暖象牙/深夜色板。
 * 十六进制颜色支持 #RRGGBB 与 #AARRGGBB。
 */
data class ThemeColorTokens(
    val canvas: String? = null,
    val surface: String? = null,
    val ink: String? = null,
    val mutedInk: String? = null,
    val accent: String? = null,
    val hairline: String? = null,
    val userBubble: String? = null,
    val assistantBubble: String? = null,
) {
    companion object {
        /** 验证十六进制颜色字符串（#RRGGBB / #AARRGGBB），非法返回 null。 */
        fun parseHexOrNull(raw: String?): Int? {
            val value = raw?.trim().orEmpty()
            if (!value.startsWith("#")) return null
            val body = value.substring(1)
            if (body.length != 6 && body.length != 8) return null
            if (body.any { it.lowercaseChar() !in "0123456789abcdef" }) return null
            return body.toLongOrNull(16)?.toInt()
        }
    }
}

/** 主题预设：内置精选或用户自定义。 */
data class ThemePreset(
    val id: String,
    val name: String,
    val description: String = "",
    val isBuiltIn: Boolean = false,
    val preferDark: Boolean? = null,
    val chatStyle: ChatDisplayStyle = ChatDisplayStyle.EDITORIAL,
    val lightTokens: ThemeColorTokens = ThemeColorTokens(),
    val darkTokens: ThemeColorTokens = ThemeColorTokens(),
    val customCardCss: String = "",
)

/** 单条聊天背景图绑定。图片字节存于 RecoverableBlobStore 的 chat_bg:<uuid> blob。 */
data class ChatBackgroundBinding(
    val blobKey: String,
    val displayName: String,
    val opacity: Float = 0.28f,
    val blurDp: Float = 0f,
    val addedAtEpochMs: Long,
)

sealed interface BackgroundScope {
    data object GLOBAL : BackgroundScope
    data class CHARACTER(val characterId: String) : BackgroundScope
    data class CHAT(val chatId: String) : BackgroundScope
}

/** 外观配置：主题预设、排版风格、自定义 CSS 与聊天背景绑定。 */
data class AppearanceConfig(
    val activePresetId: String = DEFAULT_PRESET_ID,
    val customPresets: List<ThemePreset> = emptyList(),
    val chatStyle: ChatDisplayStyle = ChatDisplayStyle.EDITORIAL,
    val customCardCss: String = "",
    val globalBackground: ChatBackgroundBinding? = null,
    val characterBackgrounds: Map<String, ChatBackgroundBinding> = emptyMap(),
    val chatBackgrounds: Map<String, ChatBackgroundBinding> = emptyMap(),
) {
    companion object {
        const val DEFAULT_PRESET_ID = "builtin_warm_ivory"
        const val MAX_CSS_CHARS = 128 * 1024
    }
}

/** AppearanceConfig <-> JSON 手工编解码（app 模块未启用 kotlinx 序列化插件）。 */
object AppAppearanceCodec {
    private val json = Json { ignoreUnknownKeys = true }

    private fun str(value: String?): JsonPrimitive? = value?.let(::JsonPrimitive)

    private fun encodeTokens(tokens: ThemeColorTokens): JsonObject = buildJsonObject {
        tokens.canvas?.let { put("canvas", it) }
        tokens.surface?.let { put("surface", it) }
        tokens.ink?.let { put("ink", it) }
        tokens.mutedInk?.let { put("mutedInk", it) }
        tokens.accent?.let { put("accent", it) }
        tokens.hairline?.let { put("hairline", it) }
        tokens.userBubble?.let { put("userBubble", it) }
        tokens.assistantBubble?.let { put("assistantBubble", it) }
    }

    private fun decodeTokens(obj: JsonObject?): ThemeColorTokens {
        if (obj == null) return ThemeColorTokens()
        fun color(key: String): String? = obj[key]?.jsonPrimitive?.contentOrNull
        return ThemeColorTokens(
            canvas = color("canvas"), surface = color("surface"), ink = color("ink"),
            mutedInk = color("mutedInk"), accent = color("accent"), hairline = color("hairline"),
            userBubble = color("userBubble"), assistantBubble = color("assistantBubble"),
        )
    }

    private fun encodePreset(preset: ThemePreset): JsonObject = buildJsonObject {
        put("id", preset.id)
        put("name", preset.name)
        preset.description.takeIf { it.isNotEmpty() }?.let { put("description", it) }
        put("isBuiltIn", preset.isBuiltIn)
        preset.preferDark?.let { put("preferDark", it) }
        put("chatStyle", preset.chatStyle.name)
        put("lightTokens", encodeTokens(preset.lightTokens))
        put("darkTokens", encodeTokens(preset.darkTokens))
        preset.customCardCss.takeIf { it.isNotEmpty() }?.let { put("customCardCss", it) }
    }

    fun decodePreset(element: JsonObject?): ThemePreset? {
        if (element == null) return null
        val id = element["id"]?.jsonPrimitive?.contentOrNull ?: return null
        val name = element["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val styleRaw = element["chatStyle"]?.jsonPrimitive?.contentOrNull
        return ThemePreset(
            id = id,
            name = name,
            description = element["description"]?.jsonPrimitive?.contentOrNull ?: "",
            isBuiltIn = element["isBuiltIn"]?.jsonPrimitive?.booleanOrNull ?: false,
            preferDark = element["preferDark"]?.jsonPrimitive?.booleanOrNull,
            chatStyle = ChatDisplayStyle.fromNameOrNull(styleRaw) ?: ChatDisplayStyle.EDITORIAL,
            lightTokens = decodeTokens(element["lightTokens"] as? JsonObject),
            darkTokens = decodeTokens(element["darkTokens"] as? JsonObject),
            customCardCss = element["customCardCss"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }

    private fun encodeBinding(binding: ChatBackgroundBinding): JsonObject = buildJsonObject {
        put("blobKey", binding.blobKey)
        put("displayName", binding.displayName)
        put("opacity", JsonPrimitive(binding.opacity.toDouble()))
        put("blurDp", JsonPrimitive(binding.blurDp.toDouble()))
        put("addedAtEpochMs", binding.addedAtEpochMs)
    }

    private fun decodeBinding(element: JsonObject?): ChatBackgroundBinding? {
        if (element == null) return null
        val blobKey = element["blobKey"]?.jsonPrimitive?.contentOrNull ?: return null
        return ChatBackgroundBinding(
            blobKey = blobKey,
            displayName = element["displayName"]?.jsonPrimitive?.contentOrNull ?: "背景图",
            opacity = (element["opacity"]?.jsonPrimitive?.floatOrNull ?: 0.28f).coerceIn(0.02f, 0.95f),
            blurDp = (element["blurDp"]?.jsonPrimitive?.floatOrNull ?: 0f).coerceIn(0f, 30f),
            addedAtEpochMs = element["addedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        )
    }

    private fun encodeBindingMap(map: Map<String, ChatBackgroundBinding>): JsonObject = buildJsonObject {
        map.forEach { (key, binding) -> put(key, encodeBinding(binding)) }
    }

    private fun decodeBindingMap(element: JsonElement?): Map<String, ChatBackgroundBinding> {
        val obj = element as? JsonObject ?: return emptyMap()
        val result = linkedMapOf<String, ChatBackgroundBinding>()
        obj.forEach { (key, value) -> (value as? JsonObject)?.let { decodeBinding(it)?.let { b -> result[key] = b } } }
        return result
    }

    fun encode(config: AppearanceConfig): String = buildJsonObject {
        put("activePresetId", config.activePresetId)
        put("customPresets", JsonArray(config.customPresets.map(::encodePreset)))
        put("chatStyle", config.chatStyle.name)
        put("customCardCss", config.customCardCss)
        config.globalBackground?.let { put("globalBackground", encodeBinding(it)) }
        put("characterBackgrounds", encodeBindingMap(config.characterBackgrounds))
        put("chatBackgrounds", encodeBindingMap(config.chatBackgrounds))
    }.toString()

    fun decode(raw: String): AppearanceConfig {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return AppearanceConfig()
        val presets = (obj["customPresets"] as? JsonArray)
            ?.mapNotNull { decodePreset(it as? JsonObject) }
            .orEmpty()
        return AppearanceConfig(
            activePresetId = obj["activePresetId"]?.jsonPrimitive?.contentOrNull ?: AppearanceConfig.DEFAULT_PRESET_ID,
            customPresets = presets,
            chatStyle = ChatDisplayStyle.fromNameOrNull(obj["chatStyle"]?.jsonPrimitive?.contentOrNull) ?: ChatDisplayStyle.EDITORIAL,
            customCardCss = obj["customCardCss"]?.jsonPrimitive?.contentOrNull ?: "",
            globalBackground = decodeBinding(obj["globalBackground"] as? JsonObject),
            characterBackgrounds = decodeBindingMap(obj["characterBackgrounds"]),
            chatBackgrounds = decodeBindingMap(obj["chatBackgrounds"]),
        )
    }

    /** 导出单个预设为独立 JSON（可再导入）。 */
    fun encodeStandalonePreset(preset: ThemePreset): String = encodePreset(preset).toString()
}

/**
 * 外观与主题持久化存储：原子 RecoverableBlobStore 落盘 + StateFlow 即时响应。
 * key "appearance_config" 存 JSON 配置；背景图字节存 "chat_bg:<uuid>"。
 */
class AppearanceAndThemeStore(
    private val blobStore: RecoverableBlobStore,
    private val clock: Clock,
) {
    private val lock = ReentrantLock()
    private val _config = MutableStateFlow(load())
    val config: StateFlow<AppearanceConfig> = _config.asStateFlow()

    val builtInPresets: List<ThemePreset> = listOf(
        ThemePreset(
            id = "builtin_warm_ivory",
            name = "暖纸编辑",
            description = "STmini 默认暖象牙编辑排版，纸感阅读",
            isBuiltIn = true,
            preferDark = null,
        ),
        ThemePreset(
            id = "builtin_moonlit_echoes",
            name = "月影回响",
            description = "深暮蓝灰与冷银紫点缀的月夜色调",
            isBuiltIn = true,
            preferDark = true,
            lightTokens = ThemeColorTokens(
                canvas = "#232733", surface = "#2C3140", ink = "#E8EAF2", mutedInk = "#A6ABBE",
                accent = "#8F9BC4", hairline = "#3A4052", userBubble = "#373E51", assistantBubble = "#2C3140",
            ),
            darkTokens = ThemeColorTokens(
                canvas = "#1A1D27", surface = "#232733", ink = "#DCE0EC", mutedInk = "#939AB2",
                accent = "#8F9BC4", hairline = "#313648", userBubble = "#2E3549", assistantBubble = "#232733",
            ),
        ),
        ThemePreset(
            id = "builtin_matcha_paper",
            name = "抹茶宣纸",
            description = "柔绿奶油护眼日间阅读配色",
            isBuiltIn = true,
            preferDark = false,
            lightTokens = ThemeColorTokens(
                canvas = "#F2F4E8", surface = "#FBFCF5", ink = "#2C3328", mutedInk = "#6B7361",
                accent = "#7A9A62", hairline = "#DCE1CB", userBubble = "#E4EAD2", assistantBubble = "#FBFCF5",
            ),
        ),
        ThemePreset(
            id = "builtin_midnight_ink",
            name = "深夜墨韵",
            description = "低眩光 OLED 深夜墨色配色",
            isBuiltIn = true,
            preferDark = true,
            darkTokens = ThemeColorTokens(
                canvas = "#000000", surface = "#111111", ink = "#E4E1DA", mutedInk = "#8F8C85",
                accent = "#B58A5E", hairline = "#242424", userBubble = "#1B1B1B", assistantBubble = "#111111",
            ),
        ),
    )

    fun reload() {
        lock.withLock { _config.value = load() }
    }

    fun findPreset(presetId: String): ThemePreset? {
        val current = _config.value
        return (builtInPresets + current.customPresets).firstOrNull { it.id == presetId }
    }

    fun setActivePreset(presetId: String): DomainResult<AppearanceConfig> {
        val preset = findPreset(presetId)
            ?: return DomainResult.Err(DomainError.NotFound("theme_preset", presetId, "主题预设不存在: $presetId"))
        return commit {
            it.copy(
                activePresetId = preset.id,
                chatStyle = preset.chatStyle,
                customCardCss = if (preset.customCardCss.isNotBlank()) preset.customCardCss else it.customCardCss,
            )
        }
    }

    fun setChatStyle(style: ChatDisplayStyle): DomainResult<AppearanceConfig> =
        commit { it.copy(chatStyle = style) }

    fun setCustomCardCss(css: String): DomainResult<AppearanceConfig> {
        if (css.length > AppearanceConfig.MAX_CSS_CHARS) {
            return DomainResult.Err(DomainError.Validation("css_too_large", "自定义 CSS 超过 128 KB 上限"))
        }
        return commit { it.copy(customCardCss = css) }
    }

    fun saveCustomPreset(preset: ThemePreset): DomainResult<ThemePreset> {
        if (preset.id.isBlank()) return DomainResult.Err(DomainError.Validation("preset_id_blank", "预设 id 不能为空"))
        if (preset.name.isBlank()) return DomainResult.Err(DomainError.Validation("preset_name_blank", "预设名称不能为空"))
        if (preset.customCardCss.length > AppearanceConfig.MAX_CSS_CHARS) {
            return DomainResult.Err(DomainError.Validation("css_too_large", "预设自定义 CSS 超过 128 KB 上限"))
        }
        val stored = preset.copy(isBuiltIn = false)
        val result = commit { current ->
            current.copy(customPresets = current.customPresets.filterNot { it.id == stored.id } + stored)
        }
        return when (result) {
            is DomainResult.Ok -> DomainResult.Ok(stored)
            is DomainResult.Err -> result
        }
    }

    fun deleteCustomPreset(presetId: String): DomainResult<AppearanceConfig> {
        if (presetId.startsWith("builtin_")) {
            return DomainResult.Err(DomainError.Validation("builtin_preset_readonly", "内置预设不可删除"))
        }
        return commit { current ->
            val next = current.copy(customPresets = current.customPresets.filterNot { it.id == presetId })
            if (current.activePresetId == presetId) {
                next.copy(activePresetId = AppearanceConfig.DEFAULT_PRESET_ID)
            } else {
                next
            }
        }
    }

    // ---------- JSON 导入导出 ----------

    fun exportPresetJson(presetId: String): String? {
        val preset = findPreset(presetId) ?: return null
        return AppAppearanceCodec.encodeStandalonePreset(preset)
    }

    /** 导入 STmini ThemePreset JSON 或 SillyTavern/MoonlitEchoes 风格主题 JSON，自动另存为自定义预设。 */
    fun importPresetJson(rawJson: String): DomainResult<ThemePreset> {
        val element = runCatching { Json.parseToJsonElement(rawJson) }
            .getOrElse { return DomainResult.Err(DomainError.Validation("theme_json_invalid", "主题 JSON 解析失败: ${it.message}")) }
        val obj = element as? JsonObject
            ?: return DomainResult.Err(DomainError.Validation("theme_json_invalid", "主题 JSON 顶层必须是对象"))

        // STmini 原生 ThemePreset 结构。
        val native = AppAppearanceCodec.decodePreset(obj)
        if (native != null && (obj.containsKey("lightTokens") || obj.containsKey("darkTokens") || obj.containsKey("chatStyle"))) {
            val normalized = native.copy(
                id = native.id.ifBlank { "imported_${uuid()}" },
                isBuiltIn = false,
            )
            return when (val saved = saveCustomPreset(normalized)) {
                is DomainResult.Ok -> saved
                is DomainResult.Err -> DomainResult.Err(saved.error)
            }
        }

        // SillyTavern / MoonlitEchoes 风格键映射。
        fun str(key: String): String? = obj[key]?.jsonPrimitive?.contentOrNull
        fun color(key: String): String? = str(key)?.trim()?.takeIf { ThemeColorTokens.parseHexOrNull(it) != null }
        val name = str("name") ?: return DomainResult.Err(DomainError.Validation("theme_json_invalid", "主题 JSON 缺少 name 字段"))
        val customCss = str("custom_css") ?: str("customCSS") ?: ""
        if (customCss.length > AppearanceConfig.MAX_CSS_CHARS) {
            return DomainResult.Err(DomainError.Validation("css_too_large", "导入的自定义 CSS 超过 128 KB 上限"))
        }
        val lightTokens = ThemeColorTokens(
            canvas = color("chat_tint_color"),
            surface = color("blur_tint_color"),
            ink = color("main_text_color"),
            mutedInk = color("italics_text_color"),
            accent = color("quote_text_color"),
            hairline = null,
            userBubble = color("user_mes_blur_tint_color"),
            assistantBubble = color("bot_mes_blur_tint_color"),
        )
        val preferDarkRaw = obj["preferDark"]?.jsonPrimitive?.booleanOrNull
            ?: str("themeMode")?.let { it.equals("dark", ignoreCase = true) }
        val preset = ThemePreset(
            id = "imported_${uuid()}",
            name = name.take(60),
            description = str("description") ?: "从 SillyTavern/MoonlitEchoes 主题 JSON 导入",
            isBuiltIn = false,
            preferDark = preferDarkRaw,
            chatStyle = ChatDisplayStyle.EDITORIAL,
            lightTokens = lightTokens,
            customCardCss = customCss,
        )
        return when (val saved = saveCustomPreset(preset)) {
            is DomainResult.Ok -> saved
            is DomainResult.Err -> DomainResult.Err(saved.error)
        }
    }

    // ---------- 背景图管理 ----------

    fun saveBackground(
        scope: BackgroundScope,
        fileName: String,
        bytes: ByteArray,
        opacity: Float = 0.28f,
        blurDp: Float = 0f,
    ): DomainResult<ChatBackgroundBinding> {
        if (bytes.isEmpty()) return DomainResult.Err(DomainError.Validation("background_empty", "背景图内容为空"))
        if (bytes.size > MAX_BACKGROUND_BYTES) {
            return DomainResult.Err(DomainError.Validation("background_too_large", "背景图不能超过 16 MiB"))
        }
        val blobKey = "$BLOB_KEY_PREFIX${uuid()}"
        val binding = ChatBackgroundBinding(
            blobKey = blobKey,
            displayName = fileName.take(120).ifBlank { "背景图" },
            opacity = opacity.coerceIn(0.02f, 0.95f),
            blurDp = blurDp.coerceIn(0f, 30f),
            addedAtEpochMs = clock.nowEpochMs(),
        )
        val replaced = mutableListOf<String>()
        val result = commit { current ->
            when (scope) {
                is BackgroundScope.GLOBAL -> {
                    current.globalBackground?.let { replaced += it.blobKey }
                    current.copy(globalBackground = binding)
                }
                is BackgroundScope.CHARACTER -> {
                    current.characterBackgrounds[scope.characterId]?.let { replaced += it.blobKey }
                    current.copy(characterBackgrounds = current.characterBackgrounds + (scope.characterId to binding))
                }
                is BackgroundScope.CHAT -> {
                    current.chatBackgrounds[scope.chatId]?.let { replaced += it.blobKey }
                    current.copy(chatBackgrounds = current.chatBackgrounds + (scope.chatId to binding))
                }
            }
        }
        if (result is DomainResult.Ok) {
            blobStore.put(blobKey, bytes)
            cleanupReplacedBlob(replaced)
        }
        return when (result) {
            is DomainResult.Ok -> DomainResult.Ok(binding)
            is DomainResult.Err -> result
        }
    }

    fun clearBackground(scope: BackgroundScope): DomainResult<AppearanceConfig> {
        val replaced = mutableListOf<String>()
        val result = commit { current ->
            when (scope) {
                is BackgroundScope.GLOBAL -> {
                    current.globalBackground?.let { replaced += it.blobKey }
                    current.copy(globalBackground = null)
                }
                is BackgroundScope.CHARACTER -> {
                    current.characterBackgrounds[scope.characterId]?.let { replaced += it.blobKey }
                    current.copy(characterBackgrounds = current.characterBackgrounds - scope.characterId)
                }
                is BackgroundScope.CHAT -> {
                    current.chatBackgrounds[scope.chatId]?.let { replaced += it.blobKey }
                    current.copy(chatBackgrounds = current.chatBackgrounds - scope.chatId)
                }
            }
        }
        if (result is DomainResult.Ok) cleanupReplacedBlob(replaced)
        return result
    }

    fun updateBackgroundStyle(scope: BackgroundScope, opacity: Float, blurDp: Float): DomainResult<AppearanceConfig> =
        commit { current ->
            val safeOpacity = opacity.coerceIn(0.02f, 0.95f)
            val safeBlur = blurDp.coerceIn(0f, 30f)
            when (scope) {
                is BackgroundScope.GLOBAL -> current.globalBackground?.let {
                    current.copy(globalBackground = it.copy(opacity = safeOpacity, blurDp = safeBlur))
                } ?: current
                is BackgroundScope.CHARACTER -> current.characterBackgrounds[scope.characterId]?.let {
                    current.copy(characterBackgrounds = current.characterBackgrounds + (scope.characterId to it.copy(opacity = safeOpacity, blurDp = safeBlur)))
                } ?: current
                is BackgroundScope.CHAT -> current.chatBackgrounds[scope.chatId]?.let {
                    current.copy(chatBackgrounds = current.chatBackgrounds + (scope.chatId to it.copy(opacity = safeOpacity, blurDp = safeBlur)))
                } ?: current
            }
        }

    /** 背景解析优先级: chatId > characterId > 全局。 */
    fun resolveBackground(chatId: String?, characterId: String?): ChatBackgroundBinding? {
        val current = _config.value
        if (!chatId.isNullOrBlank()) current.chatBackgrounds[chatId]?.let { return it }
        if (!characterId.isNullOrBlank()) current.characterBackgrounds[characterId]?.let { return it }
        return current.globalBackground
    }

    fun readBackgroundBytes(blobKey: String): ByteArray? {
        if (!blobKey.startsWith(BLOB_KEY_PREFIX)) return null
        return runCatching { blobStore.read(blobKey) }.getOrNull()
    }

    /** 当前所有被配置引用的 chat_bg blob key（供备份/数据管家识别）。 */
    fun referencedBackgroundKeys(): Set<String> {
        val current = _config.value
        return buildSet {
            current.globalBackground?.let { add(it.blobKey) }
            current.characterBackgrounds.values.forEach { add(it.blobKey) }
            current.chatBackgrounds.values.forEach { add(it.blobKey) }
        }
    }

    // ---------- 内部实现 ----------

    private fun load(): AppearanceConfig {
        val bytes = runCatching { blobStore.read(CONFIG_KEY) }.getOrNull() ?: return AppearanceConfig()
        return runCatching { AppAppearanceCodec.decode(bytes.decodeToString()) }.getOrDefault(AppearanceConfig())
    }

    /** 在锁内更新 StateFlow 并原子落盘。 */
    private fun commit(transform: (AppearanceConfig) -> AppearanceConfig): DomainResult<AppearanceConfig> {
        val next: AppearanceConfig
        lock.withLock {
            val candidate = transform(_config.value)
            blobStore.put(CONFIG_KEY, AppAppearanceCodec.encode(candidate).toByteArray(Charsets.UTF_8))
            _config.value = candidate
            next = candidate
        }
        return DomainResult.Ok(next)
    }

    private fun cleanupReplacedBlob(replacedKeys: List<String>) {
        val referenced = referencedBackgroundKeys()
        replacedKeys.filter { it.isNotBlank() && it !in referenced }.forEach { key ->
            runCatching { blobStore.remove(key) }
        }
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    companion object {
        const val CONFIG_KEY = "appearance_config"
        const val BLOB_KEY_PREFIX = "chat_bg:"
        const val MAX_BACKGROUND_BYTES = 16 * 1024 * 1024
    }
}
