package com.stmini.app.platform

import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.FieldPatch
import com.stmini.core.model.FieldPatchOp
import com.stmini.core.model.GroupActivationStrategy
import com.stmini.core.model.PatchExpected
import com.stmini.core.model.PatchValue
import com.stmini.core.model.ProviderId
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.RemoteModelInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class AppThemeMode { SYSTEM, LIGHT, DARK }

enum class CodeBlockCollapseMode { FRONTEND_ONLY, ALL, DISABLED }

data class ImportedFontMeta(
    val id: String,
    val displayName: String,
    val fileName: String,
    val sizeBytes: Long,
    val addedAtEpochMs: Long,
)

data class DisplayPreferences(
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val displayScale: Float = 1.0f,
    val chatFontSizeSp: Float = 16.0f,
    val lineHeightMultiplier: Float = 1.55f,
    val uiFontScale: Float = 1.0f,
    val chatFontId: String? = null,
    val uiFontId: String? = null,
    val importedFonts: List<ImportedFontMeta> = emptyList(),
)

/** Unified runtime flags persisted inside ExtensionFacade settings document. */
data class ExtensionRuntimeConfig(
    val tavernRendererEnabled: Boolean = true,
    val tavernRenderDepth: Int = 0,
    val tavernIgnoreHiddenFloors: Boolean = false,
    val tavernCodeBlockCollapseMode: CodeBlockCollapseMode = CodeBlockCollapseMode.FRONTEND_ONLY,
    val tavernMaxCardHeightDp: Int = 720,
    val tavernHelperEnabled: Boolean = true,
    val mvuEnabled: Boolean = true,
    val thForceRecommendedWb: Boolean = false,
    val xiaobaiEnabled: Boolean = true,
    val xiaobaiCodeBlockRenderEnabled: Boolean = true,
    val xiaobaiMaxRenderFloors: Int = 10,
    val xiaobaiCompactBorder: Boolean = false,
    val xiaobaiVarsCoreEnabled: Boolean = true,
    val xiaobaiVariablesVersion: String = "3.0",
    val xiaobaiShowVarEntryInChat: Boolean = false,
    val recordChatRequests: Boolean = true,
    val developerMode: Boolean = false,
) {
    /** Converts renderDepth (0 = unlimited) into a valid FloorWindowPolicy active ceiling (1..10). */
    fun effectiveFloorActiveCap(): Int = if (tavernRenderDepth <= 0) 10 else tavernRenderDepth.coerceIn(1, 10)

    fun toPatch(currentDocument: RawJsonDocument, baseRevision: Long = 0L): FieldPatch {
        val root = currentDocument.root as? JsonObject ?: JsonObject(emptyMap())
        fun op(key: String, value: JsonPrimitive): FieldPatchOp {
            val expected = root[key]?.let(PatchExpected.Present::of) ?: PatchExpected.Absent(false)
            return FieldPatchOp.of(listOf(key), expected, PatchValue.Set.of(value))
        }
        return FieldPatch.of(
            baseRevision,
            listOf(
                op("tavernRendererEnabled", JsonPrimitive(tavernRendererEnabled)),
                op("tavernRenderDepth", JsonPrimitive(tavernRenderDepth.coerceAtLeast(0))),
                op("tavernIgnoreHiddenFloors", JsonPrimitive(tavernIgnoreHiddenFloors)),
                op("tavernCodeBlockCollapseMode", JsonPrimitive(tavernCodeBlockCollapseMode.name)),
                op("tavernMaxCardHeightDp", JsonPrimitive(tavernMaxCardHeightDp.coerceIn(240, 2000))),
                op("tavernHelperEnabled", JsonPrimitive(tavernHelperEnabled)),
                op("mvuEnabled", JsonPrimitive(mvuEnabled)),
                op("thForceRecommendedWb", JsonPrimitive(thForceRecommendedWb)),
                op("xiaobaiEnabled", JsonPrimitive(xiaobaiEnabled)),
                op("xiaobaiCodeBlockRenderEnabled", JsonPrimitive(xiaobaiCodeBlockRenderEnabled)),
                op("xiaobaiMaxRenderFloors", JsonPrimitive(xiaobaiMaxRenderFloors.coerceIn(1, 10))),
                op("xiaobaiCompactBorder", JsonPrimitive(xiaobaiCompactBorder)),
                op("xiaobaiVarsCoreEnabled", JsonPrimitive(xiaobaiVarsCoreEnabled)),
                op("xiaobaiVariablesVersion", JsonPrimitive(if (xiaobaiVariablesVersion == "2.0") "2.0" else "3.0")),
                op("xiaobaiShowVarEntryInChat", JsonPrimitive(xiaobaiShowVarEntryInChat)),
                op("recordChatRequests", JsonPrimitive(recordChatRequests)),
                op("developerMode", JsonPrimitive(developerMode)),
            ),
        )
    }

    companion object {
        fun fromDocument(document: RawJsonDocument): ExtensionRuntimeConfig {
            val root = document.root as? JsonObject ?: return ExtensionRuntimeConfig()
            val defaults = ExtensionRuntimeConfig()
            val collapseMode = root.str("tavernCodeBlockCollapseMode")
                ?.let { raw -> runCatching { CodeBlockCollapseMode.valueOf(raw) }.getOrNull() }
                ?: defaults.tavernCodeBlockCollapseMode
            val varsVersion = if (root.str("xiaobaiVariablesVersion") == "2.0") "2.0" else "3.0"
            return ExtensionRuntimeConfig(
                tavernRendererEnabled = root.bool("tavernRendererEnabled") ?: defaults.tavernRendererEnabled,
                tavernRenderDepth = (root.int("tavernRenderDepth") ?: defaults.tavernRenderDepth).coerceAtLeast(0),
                tavernIgnoreHiddenFloors = root.bool("tavernIgnoreHiddenFloors") ?: defaults.tavernIgnoreHiddenFloors,
                tavernCodeBlockCollapseMode = collapseMode,
                tavernMaxCardHeightDp = (root.int("tavernMaxCardHeightDp") ?: defaults.tavernMaxCardHeightDp).coerceIn(240, 2000),
                tavernHelperEnabled = root.bool("tavernHelperEnabled") ?: defaults.tavernHelperEnabled,
                mvuEnabled = root.bool("mvuEnabled") ?: defaults.mvuEnabled,
                thForceRecommendedWb = root.bool("thForceRecommendedWb") ?: defaults.thForceRecommendedWb,
                xiaobaiEnabled = root.bool("xiaobaiEnabled") ?: defaults.xiaobaiEnabled,
                xiaobaiCodeBlockRenderEnabled = root.bool("xiaobaiCodeBlockRenderEnabled") ?: defaults.xiaobaiCodeBlockRenderEnabled,
                xiaobaiMaxRenderFloors = (root.int("xiaobaiMaxRenderFloors") ?: defaults.xiaobaiMaxRenderFloors).coerceIn(1, 10),
                xiaobaiCompactBorder = root.bool("xiaobaiCompactBorder") ?: defaults.xiaobaiCompactBorder,
                xiaobaiVarsCoreEnabled = root.bool("xiaobaiVarsCoreEnabled") ?: defaults.xiaobaiVarsCoreEnabled,
                xiaobaiVariablesVersion = varsVersion,
                xiaobaiShowVarEntryInChat = root.bool("xiaobaiShowVarEntryInChat") ?: defaults.xiaobaiShowVarEntryInChat,
                recordChatRequests = root.bool("recordChatRequests") ?: defaults.recordChatRequests,
                developerMode = root.bool("developerMode") ?: defaults.developerMode,
            )
        }
    }
}

object AppPrefsCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encodeChatGen(prefs: ChatGenPreferences): String = buildJsonObject {
        put("schemaVersion", JsonPrimitive(1))
        put("streamEnabled", JsonPrimitive(prefs.streamEnabled))
        put("maxContextTokens", JsonPrimitive(prefs.maxContextTokens))
        put("defaultMaxResponseTokens", prefs.defaultMaxResponseTokens?.let(::JsonPrimitive) ?: JsonNull)
        put("defaultTemperature", prefs.defaultTemperature?.let(::JsonPrimitive) ?: JsonNull)
        put("defaultTopP", prefs.defaultTopP?.let(::JsonPrimitive) ?: JsonNull)
        put("defaultTopK", prefs.defaultTopK?.let(::JsonPrimitive) ?: JsonNull)
        put("defaultPresencePenalty", prefs.defaultPresencePenalty?.let(::JsonPrimitive) ?: JsonNull)
        put("defaultFrequencyPenalty", prefs.defaultFrequencyPenalty?.let(::JsonPrimitive) ?: JsonNull)
        put("worldInfoScanDepth", JsonPrimitive(prefs.worldInfoScanDepth))
        put("worldInfoTokenBudget", JsonPrimitive(prefs.worldInfoTokenBudget))
        put("worldInfoRecursive", JsonPrimitive(prefs.worldInfoRecursive))
        put("worldInfoCaseSensitive", JsonPrimitive(prefs.worldInfoCaseSensitive))
        put("worldInfoMatchWholeWords", JsonPrimitive(prefs.worldInfoMatchWholeWords))
        put("worldInfoMaxRecursionSteps", JsonPrimitive(prefs.worldInfoMaxRecursionSteps))
        put("collapseThinkingByDefault", JsonPrimitive(prefs.collapseThinkingByDefault))
        put("autoScrollOnSend", JsonPrimitive(prefs.autoScrollOnSend))
        put("enterToSend", JsonPrimitive(prefs.enterToSend))
        put("defaultGroupStrategy", JsonPrimitive(prefs.defaultGroupStrategy.name))
        put("autoRetryEnabled", JsonPrimitive(prefs.autoRetryEnabled))
        put("autoRetryMaxAttempts", JsonPrimitive(prefs.autoRetryMaxAttempts.coerceIn(0, 5)))
        put("autoRetryDelayMs", JsonPrimitive(prefs.autoRetryDelayMs.coerceIn(200L, 10000L)))
        put("completionSoundEnabled", JsonPrimitive(prefs.completionSoundEnabled))
        put("groupAutoModeDelayMs", JsonPrimitive(prefs.groupAutoModeDelayMs.coerceIn(500L, 30000L)))
        put("groupAutoModeMaxTurns", JsonPrimitive(prefs.groupAutoModeMaxTurns.coerceIn(1, 100)))
    }.toString()

    fun decodeChatGen(raw: String?): ChatGenPreferences {
        if (raw.isNullOrBlank()) return ChatGenPreferences()
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val d = ChatGenPreferences()
            val strategy = obj.str("defaultGroupStrategy")
                ?.let { runCatching { GroupActivationStrategy.valueOf(it) }.getOrNull() }
                ?: d.defaultGroupStrategy
            ChatGenPreferences(
                streamEnabled = obj.bool("streamEnabled") ?: d.streamEnabled,
                maxContextTokens = (obj.int("maxContextTokens") ?: d.maxContextTokens).coerceAtLeast(256),
                defaultMaxResponseTokens = obj.int("defaultMaxResponseTokens")?.takeIf { it > 0 },
                defaultTemperature = obj.double("defaultTemperature"),
                defaultTopP = obj.double("defaultTopP"),
                defaultTopK = obj.int("defaultTopK")?.takeIf { it > 0 },
                defaultPresencePenalty = obj.double("defaultPresencePenalty"),
                defaultFrequencyPenalty = obj.double("defaultFrequencyPenalty"),
                worldInfoScanDepth = (obj.int("worldInfoScanDepth") ?: d.worldInfoScanDepth).coerceAtLeast(0),
                worldInfoTokenBudget = (obj.int("worldInfoTokenBudget") ?: d.worldInfoTokenBudget).coerceAtLeast(64),
                worldInfoRecursive = obj.bool("worldInfoRecursive") ?: d.worldInfoRecursive,
                worldInfoCaseSensitive = obj.bool("worldInfoCaseSensitive") ?: d.worldInfoCaseSensitive,
                worldInfoMatchWholeWords = obj.bool("worldInfoMatchWholeWords") ?: d.worldInfoMatchWholeWords,
                worldInfoMaxRecursionSteps = (obj.int("worldInfoMaxRecursionSteps") ?: d.worldInfoMaxRecursionSteps).coerceAtLeast(0),
                collapseThinkingByDefault = obj.bool("collapseThinkingByDefault") ?: d.collapseThinkingByDefault,
                autoScrollOnSend = obj.bool("autoScrollOnSend") ?: d.autoScrollOnSend,
                enterToSend = obj.bool("enterToSend") ?: d.enterToSend,
                defaultGroupStrategy = strategy,
                autoRetryEnabled = obj.bool("autoRetryEnabled") ?: d.autoRetryEnabled,
                autoRetryMaxAttempts = (obj.int("autoRetryMaxAttempts") ?: d.autoRetryMaxAttempts).coerceIn(0, 5),
                autoRetryDelayMs = (obj.long("autoRetryDelayMs") ?: d.autoRetryDelayMs).coerceIn(200L, 10000L),
                completionSoundEnabled = obj.bool("completionSoundEnabled") ?: d.completionSoundEnabled,
                groupAutoModeDelayMs = (obj.long("groupAutoModeDelayMs") ?: d.groupAutoModeDelayMs).coerceIn(500L, 30000L),
                groupAutoModeMaxTurns = (obj.int("groupAutoModeMaxTurns") ?: d.groupAutoModeMaxTurns).coerceIn(1, 100),
            )
        }.getOrDefault(ChatGenPreferences())
    }

    fun encodeDisplay(prefs: DisplayPreferences): String = buildJsonObject {
        put("schemaVersion", JsonPrimitive(1))
        put("themeMode", JsonPrimitive(prefs.themeMode.name))
        put("displayScale", JsonPrimitive(prefs.displayScale.coerceIn(0.85f, 1.20f)))
        put("chatFontSizeSp", JsonPrimitive(prefs.chatFontSizeSp.coerceIn(13f, 24f)))
        put("lineHeightMultiplier", JsonPrimitive(prefs.lineHeightMultiplier.coerceIn(1.3f, 2.0f)))
        put("uiFontScale", JsonPrimitive(prefs.uiFontScale.coerceIn(0.9f, 1.2f)))
        put("chatFontId", prefs.chatFontId?.let(::JsonPrimitive) ?: JsonNull)
        put("uiFontId", prefs.uiFontId?.let(::JsonPrimitive) ?: JsonNull)
        put("importedFonts", JsonArray(prefs.importedFonts.map { meta ->
            buildJsonObject {
                put("id", JsonPrimitive(meta.id))
                put("displayName", JsonPrimitive(meta.displayName))
                put("fileName", JsonPrimitive(meta.fileName))
                put("sizeBytes", JsonPrimitive(meta.sizeBytes))
                put("addedAtEpochMs", JsonPrimitive(meta.addedAtEpochMs))
            }
        }))
    }.toString()

    fun decodeDisplay(raw: String?): DisplayPreferences {
        if (raw.isNullOrBlank()) return DisplayPreferences()
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val d = DisplayPreferences()
            val theme = obj.str("themeMode")?.let { runCatching { AppThemeMode.valueOf(it) }.getOrNull() } ?: d.themeMode
            val fonts = obj["importedFonts"]?.jsonArray.orEmpty().mapNotNull { el ->
                val item = el as? JsonObject ?: return@mapNotNull null
                val id = item.str("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val fileName = item.str("fileName")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                ImportedFontMeta(
                    id = id,
                    displayName = item.str("displayName")?.takeIf(String::isNotBlank) ?: fileName.substringBeforeLast('.'),
                    fileName = fileName,
                    sizeBytes = item.long("sizeBytes") ?: 0L,
                    addedAtEpochMs = item.long("addedAtEpochMs") ?: 0L,
                )
            }
            DisplayPreferences(
                themeMode = theme,
                displayScale = (obj.float("displayScale") ?: d.displayScale).coerceIn(0.85f, 1.20f),
                chatFontSizeSp = (obj.float("chatFontSizeSp") ?: d.chatFontSizeSp).coerceIn(13f, 24f),
                lineHeightMultiplier = (obj.float("lineHeightMultiplier") ?: d.lineHeightMultiplier).coerceIn(1.3f, 2.0f),
                uiFontScale = (obj.float("uiFontScale") ?: d.uiFontScale).coerceIn(0.9f, 1.2f),
                chatFontId = obj.str("chatFontId")?.takeIf(String::isNotBlank),
                uiFontId = obj.str("uiFontId")?.takeIf(String::isNotBlank),
                importedFonts = fonts,
            )
        }.getOrDefault(DisplayPreferences())
    }

    fun encodeProviderModels(models: Map<ProviderId, List<RemoteModelInfo>>): String = buildJsonObject {
        put("schemaVersion", JsonPrimitive(1))
        put("providers", JsonObject(models.mapKeys { it.key.value }.mapValues { (_, list) ->
            JsonArray(list.map { m ->
                buildJsonObject {
                    put("id", JsonPrimitive(m.id))
                    put("displayName", JsonPrimitive(m.displayName))
                    put("contextWindow", m.contextWindow?.let(::JsonPrimitive) ?: JsonNull)
                    put("maxOutputTokens", m.maxOutputTokens?.let(::JsonPrimitive) ?: JsonNull)
                    put("vision", JsonPrimitive(m.vision))
                    put("pdf", JsonPrimitive(m.pdf))
                    put("reasoning", JsonPrimitive(m.reasoning))
                    put("video", JsonPrimitive(m.video))
                }
            })
        }))
    }.toString()

    fun decodeProviderModels(raw: String?): Map<ProviderId, List<RemoteModelInfo>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val providersObj = root["providers"] as? JsonObject ?: return@runCatching emptyMap()
            providersObj.entries.associate { (providerId, el) ->
                val list = (el as? JsonArray).orEmpty().mapNotNull { itemEl ->
                    val item = itemEl as? JsonObject ?: return@mapNotNull null
                    val id = item.str("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    RemoteModelInfo(
                        id = id,
                        displayName = item.str("displayName")?.takeIf(String::isNotBlank) ?: id,
                        contextWindow = item.int("contextWindow"),
                        maxOutputTokens = item.int("maxOutputTokens"),
                        vision = item.bool("vision") ?: false,
                        pdf = item.bool("pdf") ?: false,
                        reasoning = item.bool("reasoning") ?: false,
                        video = item.bool("video") ?: false,
                    )
                }
                ProviderId(providerId) to list
            }
        }.getOrDefault(emptyMap())
    }
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull
private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull
private fun JsonObject.float(key: String): Float? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.floatOrNull
