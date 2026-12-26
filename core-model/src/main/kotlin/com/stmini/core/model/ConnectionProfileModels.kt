package com.stmini.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 连接档案：一份可一键切换的「AI 连接配置快照」（模型池节点、服务商、预设、思考模板与采样覆盖）。
 * 纯 Kotlin 模型，不依赖 Android 或文件系统。
 */
data class ConnectionProfile(
    val id: String,
    val name: String,
    val description: String = "",
    val providerId: String? = null,
    val poolEntryId: String? = null,
    val modelId: String? = null,
    val presetId: String? = null,
    val reasoningTemplateId: String? = null,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    val streamEnabled: Boolean? = null,
    val updatedAtEpochMs: Long = 0L,
)

/** 连接档案集合的持久化状态（含当前激活档案）。 */
data class ConnectionProfilesState(
    val activeProfileId: String? = null,
    val profiles: List<ConnectionProfile> = emptyList(),
)

/** 运行时拥有的连接档案持久化边界；实现可落盘或其他存储。 */
interface ConnectionProfileStorePort {
    suspend fun read(): String?
    suspend fun write(json: String)
}

/** 进程内存储实现（默认兜底与测试用）。 */
class InMemoryConnectionProfileStore : ConnectionProfileStorePort {
    @Volatile
    private var payload: String? = null

    override suspend fun read(): String? = payload

    override suspend fun write(json: String) { payload = json }
}

/**
 * 纯 JVM JSON 编解码。损坏或缺失字段按向后兼容默认值优雅回退，绝不抛异常。
 */
object ConnectionProfileCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(state: ConnectionProfilesState): String = buildJsonObject {
        put("schemaVersion", JsonPrimitive(1))
        put("activeProfileId", state.activeProfileId?.let(::JsonPrimitive) ?: JsonNull)
        put("profiles", JsonArray(state.profiles.map(::encodeProfile)))
    }.toString()

    fun decode(raw: String?): ConnectionProfilesState {
        if (raw.isNullOrBlank()) return ConnectionProfilesState()
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val profiles = (obj["profiles"] as? JsonArray).orEmpty()
                .mapNotNull { element ->
                    (element as? JsonObject)?.let(::decodeProfile)
                }
                .filter { it.id.isNotBlank() && it.name.isNotBlank() }
            val activeId = (obj["activeProfileId"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { id -> id.isNotBlank() && profiles.any { it.id == id } }
            ConnectionProfilesState(activeProfileId = activeId, profiles = profiles)
        }.getOrDefault(ConnectionProfilesState())
    }

    /** 单档案 JSON（/profile-get 等外部接口复用）。 */
    fun encodeProfile(profile: ConnectionProfile): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(profile.id))
        put("name", JsonPrimitive(profile.name))
        put("description", JsonPrimitive(profile.description))
        put("providerId", profile.providerId?.let(::JsonPrimitive) ?: JsonNull)
        put("poolEntryId", profile.poolEntryId?.let(::JsonPrimitive) ?: JsonNull)
        put("modelId", profile.modelId?.let(::JsonPrimitive) ?: JsonNull)
        put("presetId", profile.presetId?.let(::JsonPrimitive) ?: JsonNull)
        put("reasoningTemplateId", profile.reasoningTemplateId?.let(::JsonPrimitive) ?: JsonNull)
        put("temperature", profile.temperature?.let(::JsonPrimitive) ?: JsonNull)
        put("maxOutputTokens", profile.maxOutputTokens?.let(::JsonPrimitive) ?: JsonNull)
        put("streamEnabled", profile.streamEnabled?.let(::JsonPrimitive) ?: JsonNull)
        put("updatedAtEpochMs", JsonPrimitive(profile.updatedAtEpochMs))
    }

    private fun decodeProfile(obj: JsonObject): ConnectionProfile {
        fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull
        return ConnectionProfile(
            id = str("id").orEmpty(),
            name = str("name").orEmpty(),
            description = str("description") ?: "",
            providerId = str("providerId")?.takeIf { it.isNotBlank() },
            poolEntryId = str("poolEntryId")?.takeIf { it.isNotBlank() },
            modelId = str("modelId")?.takeIf { it.isNotBlank() },
            presetId = str("presetId")?.takeIf { it.isNotBlank() },
            reasoningTemplateId = str("reasoningTemplateId")?.takeIf { it.isNotBlank() },
            temperature = (obj["temperature"] as? JsonPrimitive)?.doubleOrNull,
            maxOutputTokens = (obj["maxOutputTokens"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 },
            streamEnabled = (obj["streamEnabled"] as? JsonPrimitive)?.booleanOrNull,
            updatedAtEpochMs = (obj["updatedAtEpochMs"] as? JsonPrimitive)?.longOrNull ?: 0L,
        )
    }
}
