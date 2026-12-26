package com.stmini.core.storage.repository

import com.stmini.core.model.EnaPlanSnapshot
import com.stmini.core.model.EnaPlannerConfig
import com.stmini.core.model.EnaPlannerStyle
import com.stmini.core.model.SecondaryTextApiBinding
import com.stmini.core.model.SecondaryTextApiPresets
import com.stmini.core.model.SecondaryTextApiPurpose
import com.stmini.core.model.StoryActStatus
import com.stmini.core.model.StoryOutlineAct
import com.stmini.core.model.StoryOutlineDocument
import com.stmini.core.model.XiaobaiCreativeState
import com.stmini.core.model.XiaobaiCreativeStorePort
import com.stmini.core.storage.store.RecoverableBlobStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 小白X 剧情创作套件仓储：整份 XiaobaiCreativeState 编码为单键
 * "xiaobaix_creative_state" 原子持久化于 RecoverableBlobStore，
 * 自动进入 ZipBackupService OVERWRITE/MERGE 备份与恢复。
 *
 * 容量守卫：每聊天幕数上限 MAX_ACTS_PER_CHAT(50)、聊天文档数上限
 * MAX_CHAT_RECORDS(120)（按 updatedAt 淘汰最旧），Ena 快照数上限一致，
 * 保证个人自用场景下不会无界增长，也没有 OOM 风险。
 *
 * 损坏 JSON 一律优雅回退为默认空状态，绝不抛异常（No crashes）。
 */
class JvmXiaobaiCreativeStore(private val blobStore: RecoverableBlobStore) : XiaobaiCreativeStorePort {

    val maxActsPerChat: Int get() = MAX_ACTS_PER_CHAT
    val maxChatRecords: Int get() = MAX_CHAT_RECORDS

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Any()
    private var cached: XiaobaiCreativeState = loadState()

    override suspend fun load(): XiaobaiCreativeState = synchronized(mutex) { cached }

    override suspend fun save(state: XiaobaiCreativeState) {
        synchronized(mutex) {
            val capped = capState(state)
            blobStore.put(KEY, encode(capped).toString().toByteArray(Charsets.UTF_8))
            cached = capped
        }
    }

    /** 从存储重新加载（模拟重启恢复 / 测试断言）。 */
    fun reloadFromStore() {
        synchronized(mutex) { cached = loadState() }
    }

    // ---------- 容量上限 ----------

    private fun capState(state: XiaobaiCreativeState): XiaobaiCreativeState {
        val outlines = state.outlinesByChat.entries
            .sortedByDescending { it.value.updatedAtEpochMs }
            .take(MAX_CHAT_RECORDS)
            .associate { it.key to it.value.copy(acts = it.value.acts.takeLast(MAX_ACTS_PER_CHAT)) }
        val plans = state.enaPlansByChat.entries
            .sortedByDescending { it.value.generatedAtEpochMs }
            .take(MAX_CHAT_RECORDS)
            .associate { it.key to it.value }
        return state.copy(outlinesByChat = outlines, enaPlansByChat = plans)
    }

    // ---------- 编解码 ----------

    private fun loadState(): XiaobaiCreativeState = runCatching {
        blobStore.read(KEY)?.let { bytes -> decode(json.parseToJsonElement(bytes.decodeToString()).jsonObject) }
    }.getOrNull() ?: XiaobaiCreativeState()

    private fun decode(root: JsonObject): XiaobaiCreativeState {
        val presets = decodePresets(root["secondaryApiPresets"] as? JsonObject)
        val outlines = (root["outlinesByChat"] as? JsonObject)?.entries?.mapNotNull { (chatId, el) ->
            (el as? JsonObject)?.let { decodeOutline(chatId, it) }
        }?.filter { it.chatId.isNotBlank() }?.associateBy { it.chatId } ?: emptyMap()
        val enaConfig = decodeEnaConfig(root["enaConfig"] as? JsonObject)
        val plans = (root["enaPlansByChat"] as? JsonObject)?.entries?.mapNotNull { (chatId, el) ->
            (el as? JsonObject)?.let { decodePlan(chatId, it) }
        }?.filter { it.chatId.isNotBlank() && it.planText.isNotBlank() }?.associateBy { it.chatId } ?: emptyMap()
        return XiaobaiCreativeState(secondaryApiPresets = presets, outlinesByChat = outlines, enaConfig = enaConfig, enaPlansByChat = plans)
    }

    private fun decodePresets(obj: JsonObject?): SecondaryTextApiPresets {
        if (obj == null) return SecondaryTextApiPresets()
        val default = decodeBinding(obj["defaultBinding"] as? JsonObject) ?: SecondaryTextApiBinding()
        val overrides = (obj["purposeOverrides"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            val purpose = SecondaryTextApiPurpose.entries.firstOrNull { it.name == k } ?: return@mapNotNull null
            purpose to ((v as? JsonObject)?.let(::decodeBinding) ?: SecondaryTextApiBinding())
        }?.toMap() ?: emptyMap()
        return SecondaryTextApiPresets(defaultBinding = default, purposeOverrides = overrides)
    }

    private fun decodeBinding(obj: JsonObject?): SecondaryTextApiBinding? {
        if (obj == null) return null
        fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull
        return SecondaryTextApiBinding(
            connectionProfileId = str("connectionProfileId")?.takeIf { it.isNotBlank() },
            poolEntryId = str("poolEntryId")?.takeIf { it.isNotBlank() },
            temperature = obj["temperature"]?.jsonPrimitive?.doubleOrNull ?: 0.7,
            maxOutputTokens = obj["maxOutputTokens"]?.jsonPrimitive?.intOrNull ?: 1200,
            customSystemPrefix = str("customSystemPrefix") ?: "",
        )
    }

    private fun decodeOutline(chatId: String, obj: JsonObject): StoryOutlineDocument {
        val acts = (obj["acts"] as? JsonArray).orEmpty().mapNotNull { el ->
            val a = el as? JsonObject ?: return@mapNotNull null
            val id = (a["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            StoryOutlineAct(
                id = id,
                actNumber = a["actNumber"]?.jsonPrimitive?.intOrNull ?: 0,
                title = (a["title"] as? JsonPrimitive)?.contentOrNull ?: "",
                summary = (a["summary"] as? JsonPrimitive)?.contentOrNull ?: "",
                keyBeats = (a["keyBeats"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
                status = StoryActStatus.fromWire((a["status"] as? JsonPrimitive)?.contentOrNull),
            )
        }
        return StoryOutlineDocument(
            chatId = chatId,
            premise = (obj["premise"] as? JsonPrimitive)?.contentOrNull ?: "",
            acts = acts,
            enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
            injectDepth = obj["injectDepth"]?.jsonPrimitive?.intOrNull ?: 2,
            updatedAtEpochMs = obj["updatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        )
    }

    private fun decodeEnaConfig(obj: JsonObject?): EnaPlannerConfig {
        if (obj == null) return EnaPlannerConfig()
        val style = EnaPlannerStyle.entries.firstOrNull {
            it.name == (obj["style"] as? JsonPrimitive)?.contentOrNull
        } ?: EnaPlannerStyle.TENSION_CONFLICT
        return EnaPlannerConfig(
            enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
            style = style,
            contextWindowFloors = obj["contextWindowFloors"]?.jsonPrimitive?.intOrNull ?: 8,
            ignoreHiddenMessages = obj["ignoreHiddenMessages"]?.jsonPrimitive?.booleanOrNull ?: true,
            stripHtmlBlocks = obj["stripHtmlBlocks"]?.jsonPrimitive?.booleanOrNull ?: true,
            maxContextChars = obj["maxContextChars"]?.jsonPrimitive?.intOrNull ?: 6000,
            autoConsumeAfterTurn = obj["autoConsumeAfterTurn"]?.jsonPrimitive?.booleanOrNull ?: true,
            customDirective = (obj["customDirective"] as? JsonPrimitive)?.contentOrNull ?: "",
        )
    }

    private fun decodePlan(chatId: String, obj: JsonObject): EnaPlanSnapshot = EnaPlanSnapshot(
        chatId = chatId,
        planText = (obj["planText"] as? JsonPrimitive)?.contentOrNull ?: "",
        conflictPoints = (obj["conflictPoints"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
        foreshadowHooks = (obj["foreshadowHooks"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
        characterDirectives = (obj["characterDirectives"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
        activeForInjection = obj["activeForInjection"]?.jsonPrimitive?.booleanOrNull ?: false,
        generatedAtEpochMs = obj["generatedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: 0L,
    )

    private fun encode(state: XiaobaiCreativeState): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("secondaryApiPresets", encodePresets(state.secondaryApiPresets))
        put("outlinesByChat", JsonObject(state.outlinesByChat.mapValues { (_, doc) -> encodeOutline(doc) }))
        put("enaConfig", encodeEnaConfig(state.enaConfig))
        put("enaPlansByChat", JsonObject(state.enaPlansByChat.mapValues { (_, plan) -> encodePlan(plan) }))
    }

    private fun encodePresets(presets: SecondaryTextApiPresets): JsonObject = buildJsonObject {
        put("defaultBinding", encodeBinding(presets.defaultBinding))
        put("purposeOverrides", JsonObject(presets.purposeOverrides.map { (p, b) -> p.name to encodeBinding(b) }.toMap()))
    }

    private fun encodeBinding(b: SecondaryTextApiBinding): JsonObject = buildJsonObject {
        put("connectionProfileId", b.connectionProfileId?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
        put("poolEntryId", b.poolEntryId?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
        put("temperature", JsonPrimitive(b.temperature))
        put("maxOutputTokens", JsonPrimitive(b.maxOutputTokens))
        put("customSystemPrefix", JsonPrimitive(b.customSystemPrefix))
    }

    private fun encodeOutline(doc: StoryOutlineDocument): JsonObject = buildJsonObject {
        put("premise", JsonPrimitive(doc.premise))
        put("acts", JsonArray(doc.acts.map { act ->
            buildJsonObject {
                put("id", JsonPrimitive(act.id))
                put("actNumber", JsonPrimitive(act.actNumber))
                put("title", JsonPrimitive(act.title))
                put("summary", JsonPrimitive(act.summary))
                put("keyBeats", JsonArray(act.keyBeats.map { JsonPrimitive(it) }))
                put("status", JsonPrimitive(act.status.wire))
            }
        }))
        put("enabled", JsonPrimitive(doc.enabled))
        put("injectDepth", JsonPrimitive(doc.injectDepth))
        put("updatedAtEpochMs", JsonPrimitive(doc.updatedAtEpochMs))
    }

    private fun encodeEnaConfig(cfg: EnaPlannerConfig): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(cfg.enabled))
        put("style", JsonPrimitive(cfg.style.name))
        put("contextWindowFloors", JsonPrimitive(cfg.contextWindowFloors))
        put("ignoreHiddenMessages", JsonPrimitive(cfg.ignoreHiddenMessages))
        put("stripHtmlBlocks", JsonPrimitive(cfg.stripHtmlBlocks))
        put("maxContextChars", JsonPrimitive(cfg.maxContextChars))
        put("autoConsumeAfterTurn", JsonPrimitive(cfg.autoConsumeAfterTurn))
        put("customDirective", JsonPrimitive(cfg.customDirective))
    }

    private fun encodePlan(plan: EnaPlanSnapshot): JsonObject = buildJsonObject {
        put("planText", JsonPrimitive(plan.planText))
        put("conflictPoints", JsonArray(plan.conflictPoints.map { JsonPrimitive(it) }))
        put("foreshadowHooks", JsonArray(plan.foreshadowHooks.map { JsonPrimitive(it) }))
        put("characterDirectives", JsonArray(plan.characterDirectives.map { JsonPrimitive(it) }))
        put("activeForInjection", JsonPrimitive(plan.activeForInjection))
        put("generatedAtEpochMs", JsonPrimitive(plan.generatedAtEpochMs))
    }

    private companion object {
        const val KEY = "xiaobaix_creative_state"
        const val MAX_ACTS_PER_CHAT = 50
        const val MAX_CHAT_RECORDS = 120
    }
}
